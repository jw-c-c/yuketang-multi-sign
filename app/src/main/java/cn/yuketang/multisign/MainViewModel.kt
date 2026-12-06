package cn.yuketang.multisign

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

data class UiState(
    val accounts: List<Account> = emptyList(),
    val busy: Boolean = false,
    val checkOnLaunch: Boolean = true,
    val statusMessage: String = "",
    val results: List<AccountResult> = emptyList(),
    val qrLogin: QrLoginState? = null,
    val webLogin: WebLoginState? = null,
    val accountWritePending: Boolean = false,
    val accountEditError: String = ""
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = AccountRepository(application)
    private val client = YuketangClient()
    private val accountWrites = Mutex()
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var qrPollingJob: Job? = null
    private var preparedScanIds: Set<String>? = null
    private val accountStorageReady: Boolean

    init {
        val loaded = runCatching { repository.load() }
        accountStorageReady = loaded.isSuccess
        val checkOnLaunch = repository.checkOnLaunch()
        _state.value = UiState(
            accounts = loaded.getOrDefault(emptyList()),
            checkOnLaunch = checkOnLaunch,
            statusMessage = if (accountStorageReady) "" else ACCOUNT_STORAGE_ERROR
        )
        if (checkOnLaunch && _state.value.accounts.any { it.participatesInBatch }) {
            viewModelScope.launch { checkAll() }
        }
    }

    fun addAccount(account: Account, onSaved: () -> Unit) {
        editAccounts("账号已保存", onSaved) { it + account }
    }

    fun updateAccount(account: Account, onSaved: () -> Unit) {
        editAccounts("账号已更新", onSaved) { accounts ->
            accounts.map { current ->
                when {
                    current.id != account.id -> current
                    current.region != account.region || current.identifier != account.identifier -> Account(
                        region = account.region,
                        identifier = account.identifier,
                        displayName = account.displayName,
                        password = account.password,
                        enabled = current.enabled
                    )
                    else -> current.copy(displayName = account.displayName, password = account.password)
                }
            }
        }
    }

    fun removeAccount(accountId: String, onSaved: () -> Unit) {
        if (_state.value.qrLogin?.accountId == accountId) cancelQrLogin()
        editAccounts("账号及本机会话已删除", onSaved) { accounts -> accounts.filterNot { it.id == accountId } }
    }

    fun toggleAccount(accountId: String, enabled: Boolean) {
        editAccounts("") { accounts ->
            accounts.map { if (it.id == accountId) it.copy(enabled = enabled) else it }
        }
    }

    fun clearAccountEditError() {
        _state.update { it.copy(accountEditError = "") }
    }

    fun setCheckOnLaunch(enabled: Boolean) {
        repository.setCheckOnLaunch(enabled)
        _state.update { it.copy(checkOnLaunch = enabled) }
    }

    fun loginAll() {
        if (networkBusy()) return
        val accounts = _state.value.accounts.filter { it.participatesInBatch && it.hasSavedCredentials }
        if (accounts.isEmpty()) {
            showStatus("没有可沿用已存密码的启用账号，可在账号卡片单独补登")
            return
        }
        _state.update {
            it.copy(
                busy = true,
                results = emptyList(),
                statusMessage = "正在校验 ${accounts.size} 个账号，并为失效会话尝试已保存的账密…"
            )
        }

        launchBusy {
            val semaphore = Semaphore(8)
            val results = supervisorScope {
                accounts.map { account ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            ensureLoggedIn(account)
                        }
                    }
                }.awaitAll()
            }
            val resultMap = results.associateBy { it.first.id }
            val saved = persistNetworkResults(results.map { it.first }) ?: return@launchBusy
            val accountResults = saved.map { account ->
                AccountResult(account.id, account.title, resultMap.getValue(account.id).second, account.stateMessage)
            }
            val success = accountResults.count { it.success }
            _state.update {
                it.copy(
                    results = accountResults,
                    statusMessage = "登录完成：成功 $success / ${accountResults.size}"
                )
            }
        }
    }

    fun checkAll() {
        if (networkBusy()) return
        val accounts = _state.value.accounts.filter { it.participatesInBatch }
        if (accounts.isEmpty()) {
            showStatus("没有启用且未主动退出的账号")
            return
        }
        _state.update {
            it.copy(
                busy = true,
                results = emptyList(),
                statusMessage = "正在检查 ${accounts.size} 个登录态…"
            )
        }
        launchBusy {
            val saved = checkAccounts(accounts) ?: return@launchBusy
            val accountResults = saved.map {
                AccountResult(it.id, it.title, it.state == SessionState.VALID, it.stateMessage)
            }
            val valid = accountResults.count { it.success }
            _state.update {
                it.copy(
                    results = accountResults,
                    statusMessage = "登录态检查完成：有效 $valid / ${accountResults.size}"
                )
            }
        }
    }

    fun checkOne(accountId: String) {
        if (networkBusy()) return
        val account = _state.value.accounts.firstOrNull { it.id == accountId } ?: return
        _state.update { it.copy(busy = true, statusMessage = "正在检查 ${account.title}…") }
        launchBusy {
            val checked = withContextIo { checkOnly(account) }
            val saved = persistNetworkResults(listOf(checked))?.singleOrNull() ?: return@launchBusy
            _state.update { it.copy(statusMessage = "${saved.title}：${saved.stateMessage}") }
        }
    }

    fun loginOne(accountId: String, replacement: Account? = null) {
        if (networkBusy()) return
        val account = _state.value.accounts.firstOrNull { it.id == accountId } ?: return
        _state.update { it.copy(busy = true, statusMessage = "正在登录 ${account.title}…") }
        launchBusy {
            val result = if (replacement == null) {
                ensureLoggedIn(account)
            } else {
                loginWithCredentials(account, replacement.identifier, replacement.password)
            }
            val saved = persistNetworkResults(
                listOf(result.first),
                replaceCredentialsFor = account.takeIf { replacement != null && result.second }
            )?.singleOrNull() ?: return@launchBusy
            _state.update { it.copy(statusMessage = "${saved.title}：${saved.stateMessage}") }
        }
    }

    fun logout(accountId: String) {
        if (networkBusy()) return
        val account = _state.value.accounts.firstOrNull { it.id == accountId && it.session.hasSession } ?: return
        _state.update { it.copy(busy = true, statusMessage = "正在退出 ${account.title} 的当前会话…") }
        launchBusy {
            val outcome = client.logoutCurrentSession(account)
            if (!outcome.ended) {
                showStatus("${account.title}：${outcome.message}，未删除本机会话")
                return@launchBusy
            }
            val changed = account.clearSession(true, "服务端已确认退出；需手动补登", System.currentTimeMillis())
            val saved = persistNetworkResults(listOf(changed))?.singleOrNull() ?: return@launchBusy
            _state.update { state ->
                state.copy(
                    results = state.results.filterNot { it.accountId == saved.id },
                    statusMessage = "${saved.title}：${saved.stateMessage}"
                )
            }
        }
    }

    fun prepareCameraScan(onReady: () -> Unit) {
        if (networkBusy()) return
        preparedScanIds = null
        startCheckInValidation()
        launchBusy {
            val verified = verifyForCheckIn() ?: return@launchBusy
            preparedScanIds = verified.map { it.id }.toSet()
            onReady()
        }
    }

    fun handleCameraScan(payload: String?) {
        val verifiedIds = preparedScanIds.orEmpty()
        preparedScanIds = null
        if (payload.isNullOrBlank()) return
        if (networkBusy()) {
            showStatus("正在处理账号，请稍后重新扫码")
            return
        }
        val accounts = selectVerifiedAccounts(_state.value.accounts, verifiedIds)
        if (accounts.isEmpty()) {
            showStatus("没有已核验的有效会话，请补登或重新打开扫码")
            return
        }
        _state.update { it.copy(busy = true) }
        launchBusy { submitCheckIn(accounts, payload) }
    }

    fun scanAndCheckIn(payload: String) {
        if (networkBusy()) return
        startCheckInValidation()
        launchBusy {
            val verified = verifyForCheckIn() ?: return@launchBusy
            submitCheckIn(verified, payload)
        }
    }

    private fun startCheckInValidation() {
        _state.update { it.copy(busy = true, results = emptyList(), statusMessage = "正在核验可用于签到的会话…") }
    }

    private suspend fun verifyForCheckIn(): List<Account>? {
        val active = _state.value.accounts.filter { it.participatesInBatch }
        val candidates = active.filter { it.session.hasSession }
        if (candidates.isEmpty()) {
            showStatus("没有可核验的会话，请先登录或补登")
            return null
        }
        val checked = checkAccounts(candidates) ?: return null
        val selected = checked.filter { it.hasUsableSession }
        if (selected.isEmpty()) {
            showStatus("没有通过校验的会话；可补登已失效的账号，或稍后再检查")
            return null
        }
        val skipped = (active.size - selected.size).coerceAtLeast(0)
        showStatus("已核验 ${selected.size} 个有效会话，跳过 $skipped 个不可用账号")
        return selected
    }

    private suspend fun checkAccounts(accounts: List<Account>): List<Account>? {
        val semaphore = Semaphore(8)
        val checked = supervisorScope {
            accounts.map { account -> async { semaphore.withPermit { checkOnly(account) } } }.awaitAll()
        }
        return persistNetworkResults(checked)
    }

    private suspend fun submitCheckIn(accounts: List<Account>, payload: String) {
        _state.update {
            it.copy(
                results = emptyList(),
                statusMessage = "正在为 ${accounts.size} 个已核验账号提交签到…"
            )
        }
        val semaphore = Semaphore(16)
        val outcomes = supervisorScope {
            accounts.map { account -> async { semaphore.withPermit { scanForOne(account, payload) } } }.awaitAll()
        }
        val byId = outcomes.associate { (account, outcome) -> account.id to outcome }
        val saved = persistNetworkResults(outcomes.map { it.first }) ?: return
        val results = saved.map { account ->
            val outcome = byId.getValue(account.id)
            AccountResult(account.id, account.title, outcome.success, outcome.message)
        }
        val success = results.count { it.success }
        _state.update {
            it.copy(results = results, statusMessage = "有效会话的签到请求完成：成功 $success / ${results.size}")
        }
    }

    fun beginWebLogin(region: Region, accountId: String? = null) {
        if (networkBusy()) return
        val account = _state.value.accounts.firstOrNull { it.id == accountId && it.region == region }
        if (accountId != null && account == null) return
        _state.update {
            it.copy(busy = true, webLogin = WebLoginState(region, accountId, account?.title ?: region.label))
        }
    }

    fun saveWebLogin(attemptId: String, cookieHeader: String) {
        val attempt = _state.value.webLogin?.takeIf { it.attemptId == attemptId && !it.verifying } ?: return
        val account = _state.value.accounts.firstOrNull { it.id == attempt.accountId && it.region == attempt.region }
        if (attempt.accountId != null && account == null) {
            cancelWebLogin()
            showStatus("这个账号已删除，未保存会话")
            return
        }
        _state.update { it.copy(webLogin = attempt.copy(status = "正在校验会话…", verifying = true, error = false)) }
        viewModelScope.launch {
            try {
                val login = client.verifyEmbeddedWebLogin(attempt.region, cookieHeader, account?.session?.userId.orEmpty())
                if (!login.success) {
                    webLoginFailed(attempt, login.message)
                    return@launch
                }
                val saved = saveAuthenticatedAccount(attempt.region, account, login, "网页登录成功，会话已保存")
                if (saved == null) {
                    webLoginFailed(attempt, "未能保存会话，请重试")
                    return@launch
                }
                _state.update {
                    it.copy(webLogin = null, busy = false, statusMessage = "${saved.title}：${saved.stateMessage}")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                webLoginFailed(attempt, "会话校验或保存失败，请重试")
            }
        }
    }

    fun cancelWebLogin() {
        val login = _state.value.webLogin ?: return
        if (!login.verifying) _state.update { it.copy(webLogin = null, busy = false) }
    }

    private fun webLoginFailed(attempt: WebLoginState, message: String) {
        _state.update { it.copy(webLogin = attempt.copy(status = message, verifying = false, error = true)) }
    }

    fun beginQrLogin(accountId: String) {
        val account = _state.value.accounts.firstOrNull { it.id == accountId } ?: return
        startQrLogin(account.region, account)
    }

    fun beginQrAdd(region: Region) = startQrLogin(region, null)

    private fun startQrLogin(region: Region, account: Account?) {
        if (networkBusy()) return
        val qr = QrLoginState(account?.id, account?.title ?: region.label)
        _state.update { it.copy(busy = true, qrLogin = qr) }
        qrPollingJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                runQrLogin(region, account)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                showStatus("扫码登录未完成，请重试")
            } finally {
                if (qrPollingJob === coroutineContext[Job]) {
                    qrPollingJob = null
                    _state.update { it.copy(qrLogin = null, busy = false) }
                }
            }
        }
        qrPollingJob?.start()
    }

    fun cancelQrLogin() {
        val job = qrPollingJob ?: return
        if (_state.value.qrLogin?.saving == true) return
        qrPollingJob = null
        job.cancel()
        _state.update { it.copy(qrLogin = null, busy = false, statusMessage = "已取消扫码登录") }
    }

    fun clearResults() {
        _state.update { it.copy(results = emptyList()) }
    }

    fun clearStatus() {
        _state.update { it.copy(statusMessage = "") }
    }

    private suspend fun runQrLogin(region: Region, account: Account?) {
        val ticket = client.requestQrTicket(region).getOrElse { error ->
            _state.update { it.copy(statusMessage = error.message ?: "获取登录二维码失败") }
            return
        }
        _state.update {
            it.copy(qrLogin = it.qrLogin?.copy(qrContent = ticket.qrContent, status = "请扫码并在微信中确认登录"))
        }
        val deadline = ticket.issuedAt + 280_000L
        while (System.currentTimeMillis() < deadline) {
            val poll = client.pollQrLogin(region, ticket)
            if (poll.success) {
                finishQrLogin(region, account, poll)
                return
            }
            if (!poll.pending) {
                _state.update { it.copy(statusMessage = poll.message) }
                return
            }
            _state.update { it.copy(qrLogin = it.qrLogin?.copy(status = poll.message)) }
            delay(1_000)
        }
        _state.update { it.copy(statusMessage = "登录二维码已过期，请重试") }
    }

    private suspend fun finishQrLogin(region: Region, account: Account?, poll: QrPollResult) {
        val expectedId = account?.session?.userId.orEmpty()
        if (expectedId.isNotBlank() && poll.userId.isNotBlank() && expectedId != poll.userId) {
            _state.update { it.copy(statusMessage = "扫码确认的用户与原账号不一致，请用对应账号补登") }
            return
        }
        _state.update {
            it.copy(qrLogin = it.qrLogin?.copy(status = "扫码已确认，正在校验会话…"))
        }
        val login = client.completeQrLogin(region, poll)
        val session = login.session
        if (!login.success || session == null) {
            _state.update { it.copy(statusMessage = login.message) }
            return
        }
        if (expectedId.isNotBlank() && expectedId != session.userId) {
            showStatus("无法确认是原账号，请使用对应账号补登；不同账号请单独添加")
            return
        }
        _state.update { it.copy(qrLogin = it.qrLogin?.copy(status = "正在加密保存会话…", saving = true)) }
        val saved = saveAuthenticatedAccount(region, account, login, "扫码登录成功，会话已保存") ?: return
        showStatus("${saved.title}：${saved.stateMessage}")
    }

    private suspend fun saveAuthenticatedAccount(
        region: Region,
        account: Account?,
        login: LoginResult,
        message: String
    ): Account? {
        val session = login.session ?: return null
        val entry = account ?: Account(region = region, identifier = "")
        val updated = entry.copy(
            profileName = login.displayName.ifBlank { entry.profileName },
            session = session,
            state = SessionState.VALID,
            loginPaused = false,
            stateMessage = message,
            lastCheckedAt = System.currentTimeMillis()
        )
        return if (account == null) {
            saveAuthenticatedAddedAccount(updated)
        } else {
            persistNetworkResults(listOf(updated))?.singleOrNull()
        }
    }

    private suspend fun saveAuthenticatedAddedAccount(account: Account): Account? {
        var savedId = account.id
        if (!persistAccounts { accounts ->
                val known = accounts.firstOrNull {
                    account.session.userId.isNotBlank() && it.region == account.region &&
                        it.session.userId == account.session.userId
                }
                if (known == null) {
                    accounts + account
                } else {
                    savedId = known.id
                    accounts.map {
                        if (it.id == known.id) {
                            it.copy(
                                profileName = account.profileName.ifBlank { it.profileName },
                                session = account.session,
                                loginPaused = false,
                                state = SessionState.VALID,
                                stateMessage = "该账号已在列表中，已更新会话",
                                lastCheckedAt = account.lastCheckedAt
                            )
                        } else it
                    }
                }
            }) return null
        return _state.value.accounts.firstOrNull { it.id == savedId }
    }

    private fun launchBusy(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _state.update { it.copy(statusMessage = "操作未完成，请重试") }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private suspend fun ensureLoggedIn(account: Account): Pair<Account, Boolean> {
        val checked = if (account.session.hasSession) checkOnly(account) else account
        if (checked.session.hasSession) {
            return checked to (checked.state == SessionState.VALID)
        }
        return loginWithCredentials(checked, checked.identifier, checked.password)
    }

    private suspend fun loginWithCredentials(account: Account, identifier: String, password: String): Pair<Account, Boolean> {
        if (identifier.isBlank() || password.isBlank()) {
            return loginFailed(account, "没有可用账密，请扫码或输入账密补登")
        }
        val login = client.loginWithPassword(account.copy(identifier = identifier), password)
        val session = login.session
        if (!login.success || session == null || !session.hasSession) {
            return loginFailed(account, login.message)
        }
        val expectedId = account.session.userId
        if (expectedId.isNotBlank() && expectedId != session.userId) {
            return loginFailed(account, "无法确认是原账号；不同账号请单独添加")
        }
        return account.copy(
            identifier = identifier,
            password = password,
            profileName = login.displayName.ifBlank { account.profileName },
            session = session,
            state = SessionState.VALID,
            loginPaused = false,
            stateMessage = "密码登录成功，会话已保存",
            lastCheckedAt = System.currentTimeMillis()
        ) to true
    }

    private fun loginFailed(account: Account, message: String): Pair<Account, Boolean> = account.copy(
        state = when {
            account.loginPaused -> SessionState.SIGNED_OUT
            account.session.hasSession -> account.state
            else -> SessionState.NEEDS_QR
        },
        stateMessage = message
    ) to false

    private suspend fun checkOnly(account: Account): Account {
        if (account.loginPaused) return account
        if (!account.session.hasSession) {
            if (account.state == SessionState.INVALID) return account
            return account.copy(state = SessionState.NEEDS_QR, stateMessage = "没有已保存的有效会话。是否补登？")
        }
        val validation = client.validateSession(account)
        return when {
            validation.valid -> account.copy(
                profileName = validation.displayName.ifBlank { account.profileName },
                session = validation.session ?: account.session,
                state = SessionState.VALID,
                stateMessage = "登录有效",
                lastCheckedAt = System.currentTimeMillis()
            )
            validation.invalid -> account.clearSession(
                signedOut = false,
                message = "旧会话已失效并清除。是否补登？",
                checkedAt = System.currentTimeMillis()
            )
            else -> account.copy(
                state = SessionState.NETWORK_ERROR,
                stateMessage = validation.message,
                lastCheckedAt = System.currentTimeMillis()
            )
        }
    }

    private suspend fun scanForOne(account: Account, payload: String): Pair<Account, ScanOutcome> {
        if (!account.session.hasSession) {
            val failed = account.copy(
                state = SessionState.NEEDS_QR,
                stateMessage = "没有可用 session，请先登录"
            )
            return failed to ScanOutcome(false, failed.stateMessage)
        }
        val outcome = client.scanAndCheckIn(account, payload)
        if (!outcome.success && (outcome.message.contains("失效") || outcome.message.contains("尚未登录"))) {
            // The attendance endpoint may use a similar message for permission errors.
            return checkOnly(account) to outcome
        }
        val updated = account.copy(
            session = outcome.cookies?.let { account.session.copy(cookies = it) } ?: account.session,
            stateMessage = outcome.message,
            lastCheckedAt = System.currentTimeMillis()
        )
        return updated to outcome
    }

    private fun networkBusy(): Boolean = _state.value.busy || _state.value.accountWritePending

    private fun showStatus(message: String) {
        _state.update { it.copy(statusMessage = message) }
    }

    private suspend fun <T> withContextIo(block: suspend () -> T): T =
        kotlinx.coroutines.withContext(Dispatchers.IO) { block() }

    private fun editAccounts(
        successMessage: String,
        onSaved: () -> Unit = {},
        change: (List<Account>) -> List<Account>
    ) {
        if (_state.value.accountWritePending) return
        _state.update { it.copy(accountWritePending = true, accountEditError = "") }
        viewModelScope.launch {
            val saved = persistAccounts(change)
            _state.update { state ->
                if (saved) {
                    val ids = state.accounts.mapTo(mutableSetOf()) { it.id }
                    state.copy(
                        accountWritePending = false,
                        statusMessage = successMessage.ifBlank { state.statusMessage },
                        results = state.results.filter { it.accountId in ids }
                    )
                } else {
                    state.copy(accountWritePending = false, accountEditError = ACCOUNT_STORAGE_ERROR)
                }
            }
            if (saved) onSaved()
        }
    }

    private suspend fun persistNetworkResults(updates: List<Account>, replaceCredentialsFor: Account? = null): List<Account>? {
        val byId = updates.associateBy { it.id }
        val saved = persistAccounts { accounts ->
            accounts.map { current ->
                val result = byId[current.id] ?: return@map current
                val replace = replaceCredentialsFor != null && current.id == replaceCredentialsFor.id &&
                    current.identifier == replaceCredentialsFor.identifier && current.password == replaceCredentialsFor.password
                // A late network result must not revert an edit or restore a deleted account.
                current.copy(
                    identifier = if (replace) result.identifier else current.identifier,
                    password = if (replace) result.password else current.password,
                    profileName = result.profileName,
                    session = result.session,
                    loginPaused = result.loginPaused,
                    state = result.state,
                    stateMessage = result.stateMessage,
                    lastCheckedAt = result.lastCheckedAt
                )
            }
        }
        return if (saved) _state.value.accounts.filter { it.id in byId } else null
    }

    private suspend fun persistAccounts(change: (List<Account>) -> List<Account>): Boolean = accountWrites.withLock {
        val current = _state.value.accounts
        val updated = change(current)
        try {
            check(accountStorageReady)
            if (updated != current) withContextIo { repository.save(updated) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            _state.update { it.copy(statusMessage = ACCOUNT_STORAGE_ERROR) }
            return@withLock false
        }
        _state.update { it.copy(accounts = updated) }
        true
    }

    override fun onCleared() {
        qrPollingJob?.cancel()
        super.onCleared()
    }

    private companion object {
        const val ACCOUNT_STORAGE_ERROR = "无法读取或保存加密账号数据；本次更改未应用"
    }
}

