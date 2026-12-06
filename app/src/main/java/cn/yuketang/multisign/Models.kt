package cn.yuketang.multisign

import org.json.JSONObject
import java.util.UUID

enum class Region(val host: String, val label: String) {
    STANDARD("www.yuketang.cn", "标准雨课堂"),
    HETANG("pro.yuketang.cn", "荷塘雨课堂"),
    CHANGJIANG("changjiang.yuketang.cn", "长江雨课堂"),
    HUANGHE("huanghe.yuketang.cn", "黄河雨课堂");

    companion object {
        fun fromHost(host: String): Region = entries.firstOrNull { it.host == host } ?: STANDARD
        fun fromName(name: String): Region = entries.firstOrNull { it.name == name } ?: STANDARD
    }
}

enum class SessionState(val label: String) {
    UNKNOWN("未检查"),
    VALID("登录有效"),
    INVALID("登录失效"),
    SIGNED_OUT("已退出"),
    LOGGING_IN("登录中"),
    NEEDS_QR("需要补登"),
    NETWORK_ERROR("网络错误")
}

data class Session(
    val cookies: String = "",
    val userId: String = "",
    val savedAt: Long = 0L
) {
    val hasSession: Boolean get() = cookieValue(cookies, "sessionid") != null

    override fun toString(): String = "Session(hasSession=$hasSession, savedAt=$savedAt)"
}

data class Account(
    val id: String = UUID.randomUUID().toString(),
    val region: Region = Region.STANDARD,
    val identifier: String,
    val displayName: String = "",
    val password: String = "",
    val enabled: Boolean = true,
    val session: Session = Session(),
    val state: SessionState = SessionState.UNKNOWN,
    val stateMessage: String = "",
    val lastCheckedAt: Long = 0L,
    val profileName: String = "",
    val loginPaused: Boolean = false
) {
    val title: String
        get() = displayName.ifBlank { profileName.ifBlank { maskIdentifier(identifier) } }

    val hasSavedCredentials: Boolean get() = identifier.isNotBlank() && password.isNotBlank()
    val participatesInBatch: Boolean get() = enabled && !loginPaused
    val hasUsableSession: Boolean
        get() = participatesInBatch && session.hasSession && state == SessionState.VALID

    // Keep only the verified identity, never the revoked/expired cookie.
    fun clearSession(signedOut: Boolean, message: String, checkedAt: Long): Account = copy(
        session = Session(userId = session.userId),
        state = if (signedOut) SessionState.SIGNED_OUT else SessionState.INVALID,
        loginPaused = signedOut || loginPaused,
        stateMessage = message,
        lastCheckedAt = checkedAt
    )

    override fun toString(): String =
        "Account(id=$id, region=$region, identifier=${maskIdentifier(identifier)}, state=$state)"
}

data class AccountResult(
    val accountId: String,
    val title: String,
    val success: Boolean,
    val message: String
)

data class QrLoginState(
    val accountId: String?,
    val accountTitle: String,
    val qrContent: String = "",
    val status: String = "正在获取登录二维码…",
    val saving: Boolean = false
)

data class ApiResult(
    val ok: Boolean,
    val status: Int,
    val message: String,
    val json: JSONObject? = null,
    val cookies: String? = null,
    val headerAuth: String = ""
)

data class LoginResult(
    val success: Boolean,
    val message: String,
    val displayName: String = "",
    val session: Session? = null,
    val needsQr: Boolean = false
)

data class ValidationResult(
    val valid: Boolean,
    val invalid: Boolean,
    val message: String,
    val displayName: String = "",
    val session: Session? = null
)

data class ScanOutcome(
    val success: Boolean,
    val message: String,
    val cookies: String? = null
)

data class QrTicket(
    val qrContent: String,
    val token: String,
    val issuedAt: Long = System.currentTimeMillis()
)

data class QrPollResult(
    val success: Boolean,
    val pending: Boolean,
    val message: String,
    val userId: String = "",
    val auth: String = "",
    val displayName: String = "",
    val cookies: String = ""
)

internal fun cookieValue(cookies: String, name: String): String? = cookies.splitToSequence(';')
    .map { it.trim() }
    .filter { it.substringBefore('=', "").equals(name, ignoreCase = true) }
    .map { it.substringAfter('=', "").trim() }
    .lastOrNull()
    ?.takeIf { it.isNotEmpty() }

internal fun selectVerifiedAccounts(accounts: List<Account>, verifiedIds: Set<String>): List<Account> =
    accounts.filter { it.id in verifiedIds && it.hasUsableSession }

fun maskIdentifier(value: String): String {
    if (value.isBlank()) return "未命名账号"
    return when {
        value.contains('@') -> {
            val parts = value.split('@', limit = 2)
            val local = parts[0]
            val masked = if (local.length <= 2) "**" else local.take(2) + "***"
            "$masked@${parts.getOrElse(1) { "" }}"
        }
        value.length >= 7 -> value.take(3) + "****" + value.takeLast(4)
        else -> value
    }
}

