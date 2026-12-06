package cn.yuketang.multisign

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class UiState(
    val accounts: List<Account> = emptyList(),
    val busy: Boolean = false,
    val autoLoginOnLaunch: Boolean = true,
    val statusMessage: String = "",
    val results: List<AccountResult> = emptyList(),
    val qrLogin: QrLoginState? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = AccountRepository(application)
    private val client = YuketangClient()
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var qrPollingJob: Job? = null
    private var autoLoginStarted = false

    init {
        val loaded = runCatching { repository.load() }
        val autoLogin = repository.autoLoginOnLaunch()
        _state.value = UiState(
            accounts = loaded.getOrDefault(emptyList()),
            autoLoginOnLaunch = autoLogin,
            statusMessage = loaded.exceptionOrNull()?.let { "读取账号失败: ${it.message}" }.orEmpty()
        )
        if (autoLogin && _state.value.accounts.any { it.enabled }) {
            autoLoginStarted = true
            viewModelScope.launch {
                delay(250)
                loginAll()
            }
        }
    }

    fun addAccount(account: Account) {
        val updated = _state.value.accounts + account.copy(state = SessionState.UNKNOWN, stateMessage = "")
        persist(updated)
        _state.update { it.copy(accounts = updated, statusMessage = "账号已保存") }
    }

    fun updateAccount(account: Account) {
        val updated = _state.value.accounts.map { if (it.id == account.id) account else it }
        persist(updated)
        _state.update { it.copy(accounts = updated, statusMessage = "账号已更新") }
    }

    fun removeAccount(accountId: String) {
        if (_state.value.qrLogin?.accountId == accountId) cancelQrLogin()
        val updated = _state.value.accounts.filterNot { it.id == accountId }
        persist(updated)
        _state.update { it.copy(accounts = updated, statusMessage = "账号已删除") }
    }

    fun toggleAccount(accountId: String, enabled: Boolean) {
        val updated = _state.value.accounts.map {
            if (it.id == accountId) it.copy(enabled = enabled) else it
        }
        persist(updated)
        _state.update { it.copy(accounts = updated) }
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
                statusMessage = "正在校验并登录 ${accounts.size} 个账号…",
                accounts = it.accounts.map { account ->
                    if (account.enabled) account.copy(state = SessionState.LOGGING_IN, stateMessage = "")
                    else account
                }
            )
        }

        viewModelScope.launch {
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
            val finalAccounts = _state.value.accounts.map { resultMap[it.id]?.first ?: it }
            val accountResults = results.map { (account, result) ->
                AccountResult(account.id, account.title, result, account.stateMessage)
            }
            persist(finalAccounts)
            val success = accountResults.count { it.success }
            _state.update {
                it.copy(
                    accounts = finalAccounts,
                    busy = false,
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
        viewModelScope.launch {
            val semaphore = Semaphore(10)
            val checked = supervisorScope {
                accounts.map { account ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit { checkOnly(account) }
                    }
                }.awaitAll()
            }
            val map = checked.associateBy { it.id }
            val finalAccounts = _state.value.accounts.map { map[it.id] ?: it }
            val accountResults = checked.map {
                AccountResult(it.id, it.title, it.state == SessionState.VALID, it.stateMessage)
            }
            persist(finalAccounts)
            val valid = checked.count { it.state == SessionState.VALID }
            _state.update {
                it.copy(
                    accounts = finalAccounts,
                    busy = false,
                    results = accountResults,
                    statusMessage = "登录态检查完成：有效 $valid / ${checked.size}"
                )
            }
        }
    }

    fun checkOne(accountId: String) {
        if (_state.value.busy) return
        val account = _state.value.accounts.firstOrNull { it.id == accountId } ?: return
        _state.update { it.copy(busy = true, statusMessage = "正在检查 ${account.title}…") }
        viewModelScope.launch {
            val checked = withContextIo { checkOnly(account) }
            val finalAccounts = replaceAccount(checked)
            persist(finalAccounts)
            _state.update {
                it.copy(
                    accounts = finalAccounts,
                    busy = false,
                    statusMessage = "${checked.title}：${checked.stateMessage}"
                )
            }
        }
    }

    fun loginOne(accountId: String) {
        if (_state.value.busy) return
        val account = _state.value.accounts.firstOrNull { it.id == accountId } ?: return
        _state.update { it.copy(busy = true, statusMessage = "正在登录 ${account.title}…") }
        viewModelScope.launch {
            val result = withContextIo { ensureLoggedIn(account) }
            val finalAccounts = replaceAccount(result.first)
            persist(finalAccounts)
            _state.update {
                it.copy(
                    accounts = finalAccounts,
                    busy = false,
                    statusMessage = "${result.first.title}：${result.first.stateMessage}"
                )
            }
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
        viewModelScope.launch {
            val semaphore = Semaphore(16)
            val outcomes = supervisorScope {
                accounts.map { account ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit { scanForOne(account, payload) }
                    }
                }.awaitAll()
            }
            val map = outcomes.associateBy { it.first.id }
            val finalAccounts = _state.value.accounts.map { map[it.id]?.first ?: it }
            val results = outcomes.map { (account, outcome) ->
                AccountResult(account.id, account.title, outcome.success, outcome.message)
            }
            persist(finalAccounts)
            val success = results.count { it.success }
            _state.update {
                it.copy(
                    accounts = finalAccounts,
                    busy = false,
                    results = results,
                    statusMessage = "签到请求完成：成功 $success / ${results.size}"
                )
            }
        }
    }

    fun beginQrLogin(accountId: String) {
        val account = _state.value.accounts.firstOrNull { it.id == accountId } ?: return
        qrPollingJob?.cancel()
        _state.update { it.copy(statusMessage = "正在获取 ${account.title} 的登录二维码…") }
        viewModelScope.launch {
            val ticketResult = client.requestQrTicket(account.region)
            val ticket = ticketResult.getOrElse {
                _state.update { state -> state.copy(statusMessage = "获取二维码失败: ${it.message}") }
                return@launch
            }
            _state.update {
                it.copy(
                    qrLogin = QrLoginState(account.id, account.title, ticket.qrContent, ticket.token),
                    statusMessage = "请用微信扫描 ${account.title} 的登录二维码"
                )
            }
            startQrPolling(account, ticket)
        }
    }

    fun cancelQrLogin() {
        qrPollingJob?.cancel()
        qrPollingJob = null
        _state.update { it.copy(qrLogin = null, statusMessage = "已取消扫码登录") }
    }

    fun clearResults() {
        _state.update { it.copy(results = emptyList()) }
    }

    fun clearStatus() {
        _state.update { it.copy(statusMessage = "") }
    }

    private fun startQrPolling(account: Account, initialTicket: QrTicket) {
        qrPollingJob?.cancel()
        qrPollingJob = viewModelScope.launch {
            var ticket = initialTicket
            val deadline = initialTicket.issuedAt + 280_000L
            while (System.currentTimeMillis() < deadline) {
                val poll = client.pollQrLogin(account.region, ticket)
                if (poll.success) {
                    _state.update { state ->
                        state.copy(qrLogin = state.qrLogin?.copy(status = "扫码成功，正在读取账号…"))
                    }
                    val login = client.completeQrLogin(account.region, poll)
                    if (login.success && login.session != null) {
                        val current = _state.value.accounts.firstOrNull { it.id == account.id }
                        if (current != null) {
                            val updated = current.copy(
                                displayName = login.displayName.ifBlank { current.displayName },
                                session = login.session,
                                state = SessionState.VALID,
                                stateMessage = "扫码登录成功",
                                lastCheckedAt = System.currentTimeMillis()
                            )
                            val accounts = replaceAccount(updated)
                            persist(accounts)
                            _state.update {
                                it.copy(
                                    accounts = accounts,
                                    qrLogin = null,
                                    statusMessage = "${updated.title} 扫码登录成功"
                                )
                            }
                        }
                        return@launch
                    }
                    _state.update { it.copy(statusMessage = login.message, qrLogin = null) }
                    return@launch
                }

                if (!poll.pending) {
                    if (poll.needsQr) {
                        _state.update { it.copy(statusMessage = poll.message, qrLogin = null) }
                        return@launch
                    }
                    delay(800)
                    continue
                }

                if (System.currentTimeMillis() >= deadline) break
                delay(1_000)
            }
            _state.update { it.copy(qrLogin = null, statusMessage = "登录二维码已过期，请重试") }
        }
    }

    private suspend fun ensureLoggedIn(account: Account): Pair<Account, Boolean> {
        if (!account.session.hasSession) {
            return loginWithSavedPassword(account)
        }
        val validation = client.validateSession(account)
        if (validation.valid) {
            return account.copy(
                displayName = validation.displayName.ifBlank { account.displayName },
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
                displayName = login.displayName.ifBlank { account.displayName },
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
                displayName = validation.displayName.ifBlank { account.displayName },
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

    private fun replaceAccount(account: Account): List<Account> =
        _state.value.accounts.map { if (it.id == account.id) account else it }

    private fun persist(accounts: List<Account>) {
        runCatching { repository.save(accounts) }
    }

    override fun onCleared() {
        qrPollingJob?.cancel()
        super.onCleared()
    }
}

