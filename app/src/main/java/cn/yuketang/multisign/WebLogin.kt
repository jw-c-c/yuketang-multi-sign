package cn.yuketang.multisign

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.util.UUID

data class WebLoginState(
    val region: Region,
    val accountId: String?,
    val accountTitle: String,
    val attemptId: String = UUID.randomUUID().toString(),
    val status: String = "在官方页面完成登录后，点「保存会话」。",
    val verifying: Boolean = false,
    val error: Boolean = false
)

internal const val WEB_PROFILE_PATH = "/v2/api/web/userinfo"
internal val Region.officialWebLoginUrl: String get() = "https://$host/web"
internal val Region.webCookieUrl: String get() = "https://$host/"
internal val Region.webProfileUrl: String get() = "https://$host$WEB_PROFILE_PATH"

internal fun Region.matchesWebOrigin(url: String): Boolean = url.toHttpUrlOrNull()?.let { matchesWebOrigin(it) } == true

private fun Region.matchesWebOrigin(url: HttpUrl): Boolean =
    url.isHttps && url.host == host && url.port == 443 && url.username.isEmpty() && url.password.isEmpty()

// The captcha and credentials stay in the official page. Keep only the cookies used by the account client.
internal fun webSessionCandidate(header: String, savedAt: Long = System.currentTimeMillis()): Session? {
    fun usableValue(name: String) = cookieValue(header, name)?.takeIf { value -> value.all { it in '!'..'~' } }
    val sessionId = usableValue("sessionid") ?: return null
    val csrf = usableValue("csrftoken")?.let { "; csrftoken=$it" }.orEmpty()
    return Session(cookies = "sessionid=$sessionId$csrf", savedAt = savedAt)
}

// OkHttp may follow a redirect using the original explicit Cookie header. Apply scope to each wire request.
internal fun Request.restrictRegionCookies(): Request {
    val region = tag(Region::class.java) ?: return this
    if (region.matchesWebOrigin(url)) return this
    return newBuilder().removeHeader("Cookie").removeHeader("X-CSRFToken").build()
}
