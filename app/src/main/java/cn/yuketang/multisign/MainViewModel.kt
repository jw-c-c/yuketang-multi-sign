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
    val autoLoginOnLaunch: Boolean = true,
    val statusMessage: String = "",
    val results: List<AccountResult> = emptyList(),
    val qrLogin: QrLoginState? = null,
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
    private val accountStorageReady: Boolean

    init {
        val loaded = runCatching { repository.load() }
        accountStorageReady = loaded.isSuccess
        val autoLogin = repository.autoLoginOnLaunch()
        _state.value = UiState(
            accounts = loaded.getOrDefault(emptyList()),
            autoLoginOnLaunch = autoLogin,
            statusMessage = if (accountStorageReady) "" else ACCOUNT_STORAGE_ERROR
        )
        if (autoLogin && _state.value.accounts.any { it.enabled }) {
            viewModelScope.launch { loginAll() }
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

    fun setAutoLoginOnLaunch(enabled: Boolean) {
        repository.setAutoLoginOnLaunch(enabled)
        _state.update { it.copy(autoLoginOnLaunch = enabled) }
    }

    fun loginAll() {
        if (_state.value.busy) return
        val accounts = _state.value.accounts.filter { it.enabled }
        if (accounts.isEmpty()) {
            _state.update { it.copy(statusMessage = "请先添加并启用账号") }
            return
        }
        _state.update {
            it.copy(
                busy = true,
                results = emptyList(),
                statusMessage = "正在校验并登录 ${accounts.size} 个账号…"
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
        if (_state.value.busy) return
        val accounts = _state.value.accounts.filter { it.enabled }
        if (accounts.isEmpty()) {
            _state.update { it.copy(statusMessage = "没有启用的账号") }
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
            val semaphore = Semaphore(10)
            val checked = supervisorScope {
                accounts.map { account ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit { checkOnly(account) }
                    }
                }.awaitAll()
            }
            val saved = persistNetworkResults(checked) ?: return@launchBusy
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
        if (_state.value.busy) return
        val account = _state.value.accounts.firstOrNull { it.id == accountId } ?: return
        _state.update { it.copy(busy = true, statusMessage = "正在检查 ${account.title}…") }
        launchBusy {
            val checked = withContextIo { checkOnly(account) }
            val saved = persistNetworkResults(listOf(checked))?.singleOrNull() ?: return@launchBusy
            _state.update { it.copy(statusMessage = "${saved.title}：${saved.stateMessage}") }
        }
    }

    fun loginOne(accountId: String) {
        if (_state.value.busy) return
        val account = _state.value.accounts.firstOrNull { it.id == accountId } ?: return
        _state.update { it.copy(busy = true, statusMessage = "正在登录 ${account.title}…") }
        launchBusy {
            val result = withContextIo { ensureLoggedIn(account) }
            val saved = persistNetworkResults(listOf(result.first))?.singleOrNull() ?: return@launchBusy
            _state.update { it.copy(statusMessage = "${saved.title}：${saved.stateMessage}") }
        }
    }

    fun scanAndCheckIn(payload: String) {
        if (_state.value.busy) return
        val accounts = _state.value.accounts.filter { it.enabled }
        if (accounts.isEmpty()) {
            _state.update { it.copy(statusMessage = "没有启用的账号") }
            return
        }
        _state.update {
            it.copy(
                busy = true,
                results = emptyList(),
                statusMessage = "正在为 ${accounts.size} 个账号提交同一份签到码…"
            )
        }
        launchBusy {
            val semaphore = Semaphore(16)
            val outcomes = supervisorScope {
                accounts.map { account ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit { scanForOne(account, payload) }
                    }
                }.awaitAll()
            }
            val map = outcomes.associateBy { it.first.id }
            val saved = persistNetworkResults(outcomes.map { it.first }) ?: return@launchBusy
            val results = saved.map { account ->
                val outcome = map.getValue(account.id).second
                AccountResult(account.id, account.title, outcome.success, outcome.message)
            }
            val success = results.count { it.success }
            _state.update {
                it.copy(
                    results = results,
                    statusMessage = "签到请求完成：成功 $success / ${results.size}"
                )
            }
        }
    }

    fun beginQrLogin(accountId: String) {
        if (_state.value.busy || _state.value.accountWritePending) return
        val account = _state.value.accounts.firstOrNull { it.id == accountId } ?: return
        _state.update { it.copy(busy = true, qrLogin = QrLoginState(account.id, account.title)) }
        qrPollingJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                runQrLogin(account)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _state.update { it.copy(statusMessage = "扫码补登未完成，请重试") }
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

    private suspend fun runQrLogin(account: Account) {
        val ticket = client.requestQrTicket(account.region).getOrElse { error ->
            _state.update { it.copy(statusMessage = error.message ?: "获取登录二维码失败") }
            return
        }
        _state.update {
            it.copy(qrLogin = it.qrLogin?.copy(qrContent = ticket.qrContent, status = "请扫码并在微信中确认登录"))
        }
        val deadline = ticket.issuedAt + 280_000L
        while (System.currentTimeMillis() < deadline) {
            val poll = client.pollQrLogin(account.region, ticket)
            if (poll.success) {
                finishQrLogin(account, poll)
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

    private suspend fun finishQrLogin(account: Account, poll: QrPollResult) {
        val expectedId = account.session.userId
        if (expectedId.isNotBlank() && poll.userId.isNotBlank() && expectedId != poll.userId) {
            _state.update { it.copy(statusMessage = "扫码确认的用户与原账号不一致，请用对应账号补登") }
            return
        }
        _state.update {
            it.copy(qrLogin = it.qrLogin?.copy(status = "扫码已确认，正在校验会话…"))
        }
        val login = client.completeQrLogin(account.region, poll)
        val session = login.session
        if (!login.success || session == null) {
            _state.update { it.copy(statusMessage = login.message) }
            return
        }
        _state.update { it.copy(qrLogin = it.qrLogin?.copy(status = "正在加密保存会话…", saving = true)) }
        val updated = account.copy(
            profileName = login.displayName.ifBlank { account.profileName },
            session = session.copy(userId = session.userId.ifBlank { expectedId }),
            state = SessionState.VALID,
            stateMessage = "扫码登录成功，会话已保存",
            lastCheckedAt = System.currentTimeMillis()
        )
        val saved = persistNetworkResults(listOf(updated))?.singleOrNull() ?: return
        _state.update { it.copy(statusMessage = "${saved.title}：${saved.stateMessage}") }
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
        if (!account.session.hasSession) {
            return loginWithSavedPassword(account)
        }
        val validation = client.validateSession(account)
        if (validation.valid) {
            return account.copy(
                profileName = validation.displayName.ifBlank { account.profileName },
                session = validation.session ?: account.session,
                state = SessionState.VALID,
                stateMessage = "登录有效",
                lastCheckedAt = System.currentTimeMillis()
            ) to true
        }
        if (!validation.invalid) {
            return account.copy(
                state = SessionState.NETWORK_ERROR,
                stateMessage = validation.message,
                lastCheckedAt = System.currentTimeMillis()
            ) to false
        }
        return loginWithSavedPassword(account.copy(state = SessionState.INVALID, stateMessage = validation.message))
    }

    private suspend fun loginWithSavedPassword(account: Account): Pair<Account, Boolean> {
        if (account.password.isBlank()) {
            return account.copy(
                state = SessionState.NEEDS_QR,
                stateMessage = "登录失效且未保存密码，请扫码补登",
                lastCheckedAt = System.currentTimeMillis()
            ) to false
        }
        val login = client.loginWithPassword(account, account.password)
        if (login.success && login.session != null) {
            return account.copy(
                profileName = login.displayName.ifBlank { account.profileName },
                session = login.session,
                state = SessionState.VALID,
                stateMessage = "密码登录成功",
                lastCheckedAt = System.currentTimeMillis()
            ) to true
        }
        return account.copy(
            state = if (login.needsQr) SessionState.NEEDS_QR else SessionState.INVALID,
            stateMessage = login.message,
            lastCheckedAt = System.currentTimeMillis()
        ) to false
    }

    private suspend fun checkOnly(account: Account): Account {
        val validation = client.validateSession(account)
        return when {
            validation.valid -> account.copy(
                profileName = validation.displayName.ifBlank { account.profileName },
                session = validation.session ?: account.session,
                state = SessionState.VALID,
                stateMessage = "登录有效",
                lastCheckedAt = System.currentTimeMillis()
            )
            validation.invalid -> account.copy(
                state = SessionState.INVALID,
                stateMessage = validation.message,
                lastCheckedAt = System.currentTimeMillis()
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
        val invalid = outcome.message.contains("登录已失效") || outcome.message.contains("尚未登录")
        val updated = account.copy(
            session = outcome.cookies?.let { account.session.copy(cookies = it) } ?: account.session,
            state = if (invalid) SessionState.INVALID else account.state,
            stateMessage = outcome.message,
            lastCheckedAt = System.currentTimeMillis()
        )
        return updated to outcome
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

    private suspend fun persistNetworkResults(updates: List<Account>): List<Account>? {
        val byId = updates.associateBy { it.id }
        val saved = persistAccounts { accounts ->
            accounts.map { current ->
                val result = byId[current.id] ?: return@map current
                // A late network result must not revert an edit or restore a deleted account.
                current.copy(
                    profileName = result.profileName,
                    session = result.session,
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

