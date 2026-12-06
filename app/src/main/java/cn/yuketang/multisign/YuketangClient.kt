package cn.yuketang.multisign

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class LogoutResult(val ended: Boolean, val message: String)

class YuketangClient internal constructor(httpClient: OkHttpClient) {
    constructor() : this(OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build())

    private val client = httpClient.newBuilder()
        .addNetworkInterceptor { chain -> chain.proceed(chain.request().restrictRegionCookies()) }
        .build()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val browserUserAgent =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    // Never forward authentication credentials via an HTTP redirect.
    private val loginClient = client.newBuilder().followRedirects(false).build()

    private val longPollClient = loginClient.newBuilder()
        .readTimeout(40, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()

    suspend fun loginWithPassword(account: Account, password: String): LoginResult {
        val identifier = account.identifier.trim()
        if (identifier.isBlank() || password.isBlank()) {
            return LoginResult(false, "账号或密码为空", needsQr = true)
        }

        val body = JSONObject().apply {
            if (looksLikePhone(identifier)) {
                put("mobile_number", identifier)
            } else {
                put("e-mail", identifier)
            }
            put("password", password)
            put("hcaptchaToken", "")
        }

        val response = postJson(
            account.region, "/api/v3/user/login/app", body, "",
            httpClient = loginClient, userAgent = "Android"
        )
        val json = response.json
        if (response.status == 0) {
            return LoginResult(false, response.failureAt("提交密码登录请求"))
        }
        if (response.status in 500..599) {
            return LoginResult(
                false,
                "${response.passwordFailureAt("提交密码登录请求")}。可改用应用内网页登录或扫码登录。",
                needsQr = true
            )
        }

        if (!response.ok || !isBusinessSuccess(json)) {
            val code = readCode(json)
            val needsQr = containsVerificationHint(response.message) || code == 50201 || code == 50202
            val failure = response.passwordFailureAt("提交密码登录请求")
            val hint = if (needsQr) "。可改用应用内网页登录或扫码登录。" else ""
            return LoginResult(false, failure + hint, needsQr = needsQr)
        }

        var cookies = mergeCookies("", response.cookies)
        if (cookieValue(cookies, "sessionid") == null) {
            val sessionId = findString(json, setOf("sessionid", "session_id"))
            if (!sessionId.isNullOrBlank()) cookies = mergeCookiePair(cookies, "sessionid", sessionId)
        }

        val userId = findString(json, setOf("UserID", "userId", "user_id")).orEmpty()
        val auth = findString(json, setOf("Auth", "auth")).orEmpty()
        if (cookieValue(cookies, "sessionid") == null && userId.isNotBlank() && auth.isNotBlank()) {
            val exchange = exchangeWebLogin(account.region, userId, auth)
            if (exchange.isLoginExchangeResponse()) {
                cookies = exchange.cookies.orEmpty()
            } else {
                return LoginResult(false, exchange.passwordFailureAt("建立密码登录会话"), needsQr = true)
            }
        }

        val session = Session(cookies, userId, System.currentTimeMillis())
        if (!session.hasSession) {
            return LoginResult(false, "密码已确认，但服务器未返回可用会话。请尝试扫码补登。", needsQr = true)
        }

        val validation = validateSession(account.region, session)
        val verifiedSession = validation.session
        if (!validation.valid || verifiedSession == null) {
            return LoginResult(false, "密码登录会话未通过校验：${validation.message}", needsQr = true)
        }
        return LoginResult(
            success = true,
            message = "密码登录成功",
            displayName = validation.displayName,
            session = verifiedSession
        )
    }

    suspend fun logoutCurrentSession(account: Account): LogoutResult {
        val session = account.session
        if (!session.hasSession) return LogoutResult(true, "没有当前登录会话")

        val response = getJson(account.region, "/pc/web_logout", session.cookies, httpClient = loginClient)
        val acknowledged = response.ok && response.json?.opt("success") == true

        // The logout response (including any Set-Cookie) does not prove revocation.
        val validation = validateSession(account.region, session)
        return when {
            validation.invalid -> LogoutResult(true, if (acknowledged) "已退出当前会话" else "当前会话已失效")
            validation.valid -> LogoutResult(false, "当前会话仍然有效")
            else -> LogoutResult(false, "无法确认退出：${validation.message}")
        }
    }

    suspend fun validateSession(account: Account): ValidationResult = validateSession(account.region, account.session)

    internal suspend fun verifyEmbeddedWebLogin(region: Region, cookieHeader: String, expectedId: String): LoginResult {
        val candidate = webSessionCandidate(cookieHeader)
            ?: return LoginResult(false, "还没有网页登录会话。请先在页面内完成登录和验证。")
        val validation = validateSession(region, candidate, requireProfile = true)
        val verified = validation.session
        if (!validation.valid || verified == null) {
            return LoginResult(false, "未能确认网页登录：${validation.message}")
        }
        if (expectedId.isNotBlank() && verified.userId != expectedId) {
            return LoginResult(false, "无法确认网页登录的是原账号，未替换旧会话。请用匹配的账号或扫码补登。")
        }
        val session = webSessionCandidate(verified.cookies, verified.savedAt)?.copy(userId = verified.userId)
            ?: return LoginResult(false, "网站未返回可保存的会话")
        return LoginResult(true, "网页登录成功", validation.displayName, session)
    }

    private suspend fun validateSession(region: Region, session: Session, requireProfile: Boolean = false): ValidationResult {
        if (!session.hasSession) {
            return ValidationResult(false, true, "没有保存的 session")
        }
        val first = getJson(region, WEB_PROFILE_PATH, session.cookies, httpClient = loginClient)
        if (isDefinitelyInvalidSession(first)) {
            return ValidationResult(false, true, "登录已失效")
        }
        val profile = validProfile(first, session, requireProfile)
        if (profile != null && (!requireProfile || !profile.session?.userId.isNullOrBlank())) return profile
        if (first.status == 0 || first.status == 429 || first.status in 500..599) {
            return ValidationResult(false, false, first.failureAt("检查登录态"))
        }

        val fallbackSession = profile?.session ?: session
        val fallback = getJson(region, "/api/v3/user/basic-info", fallbackSession.cookies, httpClient = loginClient)
        if (isDefinitelyInvalidSession(fallback)) {
            return profile ?: ValidationResult(false, true, "登录已失效")
        }
        val complete = validProfile(fallback, fallbackSession, requireProfile)
        return complete?.copy(displayName = profile?.displayName.orEmpty().ifBlank { complete.displayName })
            ?: profile ?: ValidationResult(false, false, fallback.failureAt("检查登录态"))
    }

    private fun validProfile(response: ApiResult, session: Session, requireProfile: Boolean): ValidationResult? {
        if (!response.ok || readCode(response.json) != 0) return null
        val validated = validSession(response, session)
        if (!requireProfile) return validated
        val name = findName(response.json?.opt("data")).orEmpty()
        return if (name.isNotBlank() || !validated.session?.userId.isNullOrBlank()) {
            validated.copy(displayName = name)
        } else null
    }

    private fun validSession(response: ApiResult, session: Session): ValidationResult {
        val cookies = mergeCookies(session.cookies, response.cookies)
        val userId = session.userId.ifBlank { findProfileUserId(response.json).orEmpty() }
        return ValidationResult(
            true, false, "登录有效", findName(response.json).orEmpty(), session.copy(cookies = cookies, userId = userId)
        )
    }

    suspend fun requestQrTicket(region: Region): Result<QrTicket> {
        val response = getJson(region, "/api/v3/user/login/app-web-pre-info", "", httpClient = loginClient)
        if (response.status == 0 || !response.ok || !isBusinessSuccess(response.json)) {
            return Result.failure(IOException(response.failureAt("获取登录二维码")))
        }
        val data = response.json?.optJSONObject("data")
        val content = data?.optString("qrContent").orEmpty()
        val token = data?.optString("token").orEmpty()
        if (content.isBlank() || token.isBlank()) {
            return Result.failure(IOException("登录二维码响应字段不完整"))
        }
        return Result.success(QrTicket(content, token))
    }

    suspend fun pollQrLogin(region: Region, ticket: QrTicket): QrPollResult {
        val body = JSONObject().put("token", ticket.token)
        val response = postJson(
            region = region,
            path = "/api/v3/user/login/app-web-login",
            body = body,
            cookies = "",
            referer = "${base(region)}/web",
            httpClient = longPollClient
        )
        if (response.status == 0) {
            return QrPollResult(false, true, "未收到确认，请在微信中确认登录；正在继续等待…")
        }
        if (!response.ok) {
            return QrPollResult(false, false, response.failureAt("等待扫码确认"))
        }

        val code = readCode(response.json)
        if (code == 0) {
            val data = response.json?.optJSONObject("data")
            val userId = findString(data, setOf("UserID", "userId", "user_id")).orEmpty()
            val auth = findString(data, setOf("Auth", "auth")).orEmpty()
            val name = findName(data).orEmpty()
            val cookies = response.cookies.orEmpty()
            if (cookieValue(cookies, "sessionid") == null && (userId.isBlank() || auth.isBlank())) {
                return QrPollResult(false, false, "扫码已确认，但服务器没有返回可用的会话或登录凭据")
            }
            return QrPollResult(true, false, "扫码成功", userId, auth, name, cookies)
        }
        if (code == 50201 || code == 50202) {
            return QrPollResult(false, false, "平台要求额外安全验证，请在雨课堂或微信内完成后重试")
        }
        return QrPollResult(false, true, "等待扫码并在微信中确认登录…")
    }

    suspend fun completeQrLogin(region: Region, poll: QrPollResult): LoginResult {
        val directSession = Session(poll.cookies, poll.userId, System.currentTimeMillis())
        if (directSession.hasSession) {
            // The confirmation response can issue a session without a second login request.
            return verifyQrSession(region, directSession, poll.displayName)
        }
        if (poll.userId.isBlank() || poll.auth.isBlank()) {
            return LoginResult(false, "服务器未建立扫码登录会话", needsQr = true)
        }
        val exchange = exchangeWebLogin(region, poll.userId, poll.auth)
        if (!exchange.isLoginExchangeResponse()) {
            return LoginResult(false, exchange.failureAt("建立扫码登录会话"), needsQr = true)
        }
        val session = directSession.copy(cookies = mergeCookies(poll.cookies, exchange.cookies))
        return verifyQrSession(region, session, poll.displayName)
    }

    private suspend fun verifyQrSession(region: Region, session: Session, name: String): LoginResult {
        if (!session.hasSession) {
            return LoginResult(false, "扫码已确认，但服务器未返回可用会话", needsQr = true)
        }
        val validation = validateSession(region, session)
        return if (validation.valid) {
            LoginResult(true, "扫码登录成功", validation.displayName.ifBlank { name }, validation.session)
        } else {
            LoginResult(false, "扫码已确认，但会话未通过校验：${validation.message}", needsQr = true)
        }
    }

    suspend fun scanAndCheckIn(account: Account, payload: String): ScanOutcome {
        val raw = payload.trim()
        if (raw.isBlank()) return ScanOutcome(false, "二维码内容为空")
        if (raw.matches(Regex("^[A-Za-z0-9]{5}$"))) {
            return checkInWithShortCode(account, raw)
        }
        if (raw.matches(Regex("^[A-Za-z0-9]{6}$"))) {
            val result = joinClassroom(account.region, raw, account.session.cookies)
            return ScanOutcome(result.ok, result.message, mergeCookies(account.session.cookies, result.cookies))
        }
        if (!account.session.hasSession) return ScanOutcome(false, "账号尚未登录")

        val scanBody = JSONObject().put("scan_url", raw)
        val scan = postJson(
            region = account.region,
            path = "/api/v3/app/scan",
            body = scanBody,
            cookies = account.session.cookies,
            referer = "${base(account.region)}/web"
        )
        var cookies = mergeCookies(account.session.cookies, scan.cookies)
        if (isUnauthenticated(scan)) {
            return ScanOutcome(false, "登录已失效，请先补登", cookies)
        }
        if (scan.status == 0) return ScanOutcome(false, scan.message, cookies)

        if (!scan.ok || !isBusinessSuccess(scan.json)) {
            if (raw.startsWith("https://")) {
                val followed = followScannedUrl(account.region, raw, cookies)
                if (followed.status > 0) return ScanOutcome(followed.ok, followed.message, cookies)
            }
            return ScanOutcome(false, scan.message.ifBlank { "服务器拒绝扫描内容" }, cookies)
        }

        val scanType = findString(scan.json, setOf("scan_type", "scanType")).orEmpty().lowercase()
        val directUrl = findString(
            scan.json,
            setOf("scan_url", "scanUrl", "qrUrl", "redirect_url", "url")
        )
        val lessonId = findString(
            scan.json,
            setOf("lessonId", "lessonid", "lesson_id")
        )
        val inviteCode = findString(
            scan.json,
            setOf("inviteCode", "invite_code", "classroomCode", "classroom_code")
        ).orEmpty()

        return when (scanType) {
            "checkin" -> {
                if (!lessonId.isNullOrBlank()) {
                    val checked = checkInLesson(account.region, lessonId, cookies)
                    cookies = mergeCookies(cookies, checked.cookies)
                    ScanOutcome(checked.ok, checked.message, cookies)
                } else {
                    val target = directUrl?.takeIf { it.startsWith("https://") } ?: raw
                    val followed = followScannedUrl(account.region, target, cookies)
                    ScanOutcome(
                        followed.ok,
                        followed.message.ifBlank { scan.message.ifBlank { "签到请求已提交" } },
                        cookies
                    )
                }
            }
            "enterlesson" -> {
                val target = directUrl?.takeIf { it.startsWith("https://") } ?: raw
                val followed = followScannedUrl(account.region, target, cookies)
                ScanOutcome(followed.ok, followed.message.ifBlank { "已进入课堂" }, cookies)
            }
            "joinclassroom" -> {
                if (inviteCode.isBlank() && raw.startsWith("https://")) {
                    val followed = followScannedUrl(account.region, raw, cookies)
                    ScanOutcome(followed.ok, followed.message.ifBlank { scan.message }, cookies)
                } else {
                    val join = joinClassroom(account.region, inviteCode.ifBlank { raw }, cookies)
                    cookies = mergeCookies(cookies, join.cookies)
                    ScanOutcome(join.ok, join.message, cookies)
                }
            }
            "location_checkin_setup", "location_checkin" -> {
                val target = directUrl?.takeIf { it.startsWith("https://") } ?: raw
                val followed = followScannedUrl(account.region, target, cookies)
                ScanOutcome(followed.ok, followed.message.ifBlank { scan.message }, cookies)
            }
            else -> {
                if (!lessonId.isNullOrBlank()) {
                    val checked = checkInLesson(account.region, lessonId, cookies)
                    ScanOutcome(checked.ok, checked.message, mergeCookies(cookies, checked.cookies))
                } else if (raw.startsWith("https://")) {
                    val followed = followScannedUrl(account.region, raw, cookies)
                    if (followed.status > 0) {
                        ScanOutcome(followed.ok, followed.message.ifBlank { scan.message }, cookies)
                    } else {
                        ScanOutcome(true, scan.message.ifBlank { "扫描请求成功" }, cookies)
                    }
                } else {
                    ScanOutcome(true, scan.message.ifBlank { "扫描请求成功" }, cookies)
                }
            }
        }
    }

    private suspend fun checkInWithShortCode(account: Account, code: String): ScanOutcome {
        val path = if (code.first().isDigit()) {
            "/api/v3/lesson/notkn/checkin"
        } else {
            "/api/lesson/web_check_in"
        }
        val body = if (code.first().isDigit()) {
            JSONObject().put("source", 14).put("inviteCode", code)
        } else {
            JSONObject().put("source", 14).put("invite_code", code)
        }
        val response = postJson(account.region, path, body, account.session.cookies)
        val cookies = mergeCookies(account.session.cookies, response.cookies)
        val success = response.ok && (isBusinessSuccess(response.json) || response.message == "OK")
        return ScanOutcome(success, friendlyMessage(response), cookies)
    }

    private suspend fun joinClassroom(region: Region, code: String, cookies: String): ApiResult {
        if (code.isBlank()) return ApiResult(false, 0, "缺少班级邀请码")
        val body = JSONObject().put("id", code.filter { it.isLetterOrDigit() })
        return postJson(region, "/v/course_meta/join_classroom", body, cookies)
    }

    private suspend fun checkInLesson(region: Region, lessonId: String, cookies: String): ApiResult {
        val firstBody = JSONObject()
            .put("source", 14)
            .put("lessonId", lessonId)
            .put("joinIfNotIn", true)
        var response = postJson(
            region,
            "/api/v3/lesson/checkin",
            firstBody,
            cookies,
            referer = "${base(region)}/lesson/fullscreen/v3/$lessonId?source=14"
        )
        if (response.status == 0 || response.ok && isBusinessSuccess(response.json)) return response

        val secondBody = JSONObject().put("source", 5).put("lessonId", lessonId)
        response = postJson(
            region,
            "/api/v3/lesson/checkin",
            secondBody,
            mergeCookies(cookies, response.cookies),
            referer = "${base(region)}/lesson/fullscreen/v3/$lessonId?source=5"
        )
        return response
    }

    private suspend fun followScannedUrl(region: Region, url: String, cookies: String): ApiResult {
        val uri = runCatching { Uri.parse(url) }.getOrNull()
        val host = uri?.host.orEmpty()
        val trustedHost = host == "yuketang.cn" || host.endsWith(".yuketang.cn")
        if (uri?.scheme != "https" || !trustedHost) {
            return ApiResult(false, 0, "二维码链接不是受信任的雨课堂地址")
        }
        val request = Request.Builder()
            .url(url)
            .tag(Region::class.java, region)
            .headers(baseHeaders(cookies, "${base(region)}/web"))
            .get()
            .build()
        return execute(request)
    }

    private suspend fun exchangeWebLogin(region: Region, userId: String, auth: String): ApiResult {
        val form = FormBody.Builder()
            .add("UserID", userId)
            .add("Auth", auth)
            .build()
        val request = Request.Builder()
            .url("${base(region)}/pc/web_login")
            .headers(baseHeaders("", "${base(region)}/web?next=/v2/web/index&type=3"))
            .post(form)
            .build()
        // A 302/303 can carry the session on the original response before navigation.
        return execute(request, loginClient)
    }

    private suspend fun getJson(
        region: Region,
        path: String,
        cookies: String,
        referer: String = "${base(region)}/web",
        httpClient: OkHttpClient = client
    ): ApiResult {
        val request = Request.Builder()
            .url(base(region) + path)
            .tag(Region::class.java, region)
            .headers(baseHeaders(cookies, referer))
            .get()
            .build()
        return execute(request, httpClient)
    }

    private suspend fun postJson(
        region: Region,
        path: String,
        body: JSONObject,
        cookies: String,
        referer: String = "${base(region)}/web",
        httpClient: OkHttpClient = client,
        userAgent: String = browserUserAgent
    ): ApiResult {
        val request = Request.Builder()
            .url(base(region) + path)
            .tag(Region::class.java, region)
            .headers(baseHeaders(cookies, referer, userAgent))
            .post(body.toString().toRequestBody(jsonMedia))
            .build()
        return execute(request, httpClient)
    }

    private fun baseHeaders(cookies: String, referer: String, userAgent: String = browserUserAgent): Headers {
        val builder = Headers.Builder()
            .add("Accept", "application/json, text/plain, */*")
            .add("Accept-Language", "zh-CN,zh;q=0.9")
            .add("User-Agent", userAgent)
            .add("Referer", referer)
            .add("xtbz", "ykt")
            .add("x-client", "app")
            .add("xtua", "client=app")
        if (cookies.isNotBlank()) builder.add("Cookie", cookies)
        cookieValue(cookies, "csrftoken")?.let { builder.add("X-CSRFToken", it) }
        return builder.build()
    }

    private suspend fun execute(request: Request, httpClient: OkHttpClient = client): ApiResult =
        withContext(Dispatchers.IO) {
            try {
                httpClient.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    val json = text.takeIf { it.isNotBlank() }?.let {
                        runCatching { JSONObject(it) }.getOrNull()
                    }
                    val message = messageOf(json).ifBlank {
                        if (response.isSuccessful) "OK" else "HTTP ${response.code}"
                    }
                    ApiResult(
                        ok = response.isSuccessful,
                        status = response.code,
                        message = message,
                        json = json,
                        cookies = if (response.request.url.host == request.url.host) collectCookies(response) else null,
                        headerAuth = response.header("Set-Auth")
                            ?: response.header("Set-Auth".lowercase()).orEmpty()
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                ApiResult(false, 0, "网络错误: ${error.message ?: error.javaClass.simpleName}")
            } catch (error: Exception) {
                ApiResult(false, 0, "请求失败: ${error.message ?: error.javaClass.simpleName}")
            }
        }

    private fun collectCookies(response: okhttp3.Response): String? {
        val url = response.request.url
        val origin = url.newBuilder().encodedPath("/").query(null).build()
        val now = System.currentTimeMillis()
        return Cookie.parseAll(url, response.headers)
            .filter { it.matches(origin) }
            .associateBy { it.name.lowercase() }
            .values
            .filter { it.expiresAt > now && it.value.isNotEmpty() }
            .joinToString("; ") { "${it.name}=${it.value}" }
            .ifBlank { null }
    }

    private fun base(region: Region): String = "https://${region.host}"

    private fun looksLikePhone(value: String): Boolean =
        value.count { it.isDigit() } >= 7 && value.all { it.isDigit() || it in "+- ()" }

    private fun containsVerificationHint(message: String): Boolean {
        val lower = message.lowercase()
        return listOf("captcha", "verify", "verification", "安全", "验证码", "风控", "绑定").any {
            lower.contains(it.lowercase())
        }
    }

}

private fun ApiResult.isLoginExchangeResponse(): Boolean = ok || status == 302 || status == 303

private fun ApiResult.failureAt(step: String): String = when {
    status == 0 -> "$step 失败：网络请求未完成"
    !ok -> "$step 失败（HTTP $status）"
    else -> "$step 失败：未收到预期的成功响应"
}

private fun ApiResult.passwordFailureAt(step: String): String {
    if (status == 0) return failureAt(step)
    // Do not surface raw server text in case it includes sensitive request fields.
    val code = readCode(json)?.takeIf { it != 0 }?.let { "，业务码 $it" }.orEmpty()
    return "${step}失败（HTTP $status$code）"
}

private fun readCode(json: JSONObject?): Int? {
    if (json == null) return null
    for (key in listOf("code", "errcode", "errorcode", "errorCode")) {
        if (!json.has(key) || json.isNull(key)) continue
        when (val value = json.opt(key)) {
            is Number -> return value.toInt()
            is String -> value.toIntOrNull()?.let { return it }
        }
    }
    return null
}

private fun isBusinessSuccess(json: JSONObject?): Boolean {
    if (json == null) return false
    val code = readCode(json)
    if (code != null) return code == 0
    if (json.has("success")) return json.optBoolean("success", false)
    return json.optString("msg").equals("OK", ignoreCase = true)
}

private fun messageOf(json: JSONObject?): String {
    if (json == null) return ""
    for (key in listOf("msg", "errmsg", "error_msg", "message", "error")) {
        val value = json.optString(key)
        if (value.isNotBlank() && value != "null") return value
    }
    return ""
}

private fun friendlyMessage(result: ApiResult): String {
    return when (readCode(result.json)) {
        50000 -> "登录失效，请先补登"
        50019 -> "需要先绑定学校身份"
        50096 -> "教师禁止通过二维码或邀请码加入"
        50070, 50004, 10042 -> "课堂已结束"
        50021, 10028 -> "班级人数已满"
        50017, 10026 -> "班级设置了加入限制"
        50023, 50003, 10037, 10038 -> "课堂暗号不存在或已过期"
        else -> result.message.ifBlank { if (result.ok) "请求成功" else "请求失败" }
    }
}

private val invalidSessionCodes = setOf(401000, 401002, 50000, 10005)
private val explicitSessionErrors = setOf("unauthenticated", "session not exists", "cookie has no sessionid")

private fun isDefinitelyInvalidSession(result: ApiResult): Boolean {
    if (result.status == 401) return true
    if (result.json == null || result.status !in 200..499 || result.status in 300..399 || result.status == 429) {
        return false
    }
    val code = readCode(result.json)
    return (code != null && code in invalidSessionCodes) ||
        result.message.trim().removeSuffix(".").lowercase() in explicitSessionErrors
}

private fun isUnauthenticated(result: ApiResult): Boolean {
    if (result.status == 401 || result.status == 403) return true
    val code = readCode(result.json)
    if (code != null && code in invalidSessionCodes) return true
    val message = result.message.lowercase()
    return explicitSessionErrors.any { message.contains(it) }
}

private fun findProfileUserId(json: JSONObject?): String? {
    val profile = json?.optJSONObject("data") ?: json?.optJSONArray("data")?.optJSONObject(0)
    for (entry in listOfNotNull(profile, json)) {
        for (key in listOf("UserID", "userId", "user_id")) {
            val id = when (val value = entry.opt(key)) {
                is String -> value.trim()
                is Int, is Long -> value.toString()
                else -> continue
            }
            if (id.isNotEmpty() && !id.equals("null", ignoreCase = true)) return id
        }
    }
    return null
}

private fun findName(value: Any?): String? {
    return findString(
        value,
        setOf("Name", "name", "realname", "realName", "nickname", "userName", "user_name")
    )
}

private fun findString(value: Any?, keys: Set<String>, depth: Int = 0): String? {
    if (value == null || depth > 6) return null
    when (value) {
        is JSONObject -> {
            for (key in keys) {
                if (!value.has(key) || value.isNull(key)) continue
                val candidate = value.opt(key)
                if (candidate is String && candidate.isNotBlank() && candidate != "null") return candidate
                if (candidate is Number) return candidate.toString()
            }
            val iterator = value.keys()
            while (iterator.hasNext()) {
                findString(value.opt(iterator.next()), keys, depth + 1)?.let { return it }
            }
        }
        is JSONArray -> {
            for (index in 0 until value.length()) {
                findString(value.opt(index), keys, depth + 1)?.let { return it }
            }
        }
    }
    return null
}

private fun mergeCookies(existing: String, incoming: String?): String {
    if (incoming.isNullOrBlank()) return existing
    var result = existing
    incoming.split(';').forEach { part ->
        val pair = part.trim()
        if (!pair.contains('=')) return@forEach
        val name = pair.substringBefore('=').trim()
        val value = pair.substringAfter('=', "").trim()
        if (name.isNotBlank()) result = mergeCookiePair(result, name, value)
    }
    return result
}

private fun mergeCookiePair(existing: String, name: String, value: String): String {
    val pairs = linkedMapOf<String, String>()
    existing.split(';').forEach { part ->
        val pair = part.trim()
        if (pair.contains('=')) {
            pairs[pair.substringBefore('=').trim()] = pair.substringAfter('=', "").trim()
        }
    }
    pairs[name] = value
    return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

