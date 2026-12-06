package cn.yuketang.multisign

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

class YuketangClient {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val longPollClient = client.newBuilder()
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

        val response = postJson(account.region, "/api/v3/user/login/app", body, account.session.cookies)
        val json = response.json
        if (response.status == 0) {
            return LoginResult(false, response.message, needsQr = false)
        }

        val success = response.ok && isBusinessSuccess(json)
        if (!success) {
            val message = response.message.ifBlank { "账号或密码登录失败" }
            val code = readCode(json)
            val needsQr = containsVerificationHint(message) ||
                (code != null && code in setOf(50201, 50202))
            return LoginResult(false, message, needsQr = needsQr)
        }

        var cookies = mergeCookies("", response.cookies)
        if (!cookies.contains("sessionid=", ignoreCase = true)) {
            val sessionId = findString(json, setOf("sessionid", "session_id"))
            if (!sessionId.isNullOrBlank()) cookies = mergeCookiePair(cookies, "sessionid", sessionId)
        }

        val userId = findString(json, setOf("UserID", "userId", "user_id", "id")).orEmpty()
        val auth = findString(json, setOf("Auth", "auth")).orEmpty()
        if (!cookies.contains("sessionid=", ignoreCase = true) && userId.isNotBlank() && auth.isNotBlank()) {
            val exchange = exchangeWebLogin(account.region, userId, auth)
            if (exchange.status > 0 && exchange.ok) {
                cookies = exchange.cookies.orEmpty()
            }
        }

        if (!cookies.contains("sessionid=", ignoreCase = true)) {
            return LoginResult(false, response.message.ifBlank { "登录成功但服务器未返回 sessionid" }, needsQr = true)
        }

        val name = fetchDisplayName(account.region, cookies)
        return LoginResult(
            success = true,
            message = "密码登录成功",
            displayName = name,
            session = Session(cookies, userId, auth, System.currentTimeMillis())
        )
    }

    suspend fun validateSession(account: Account): ValidationResult {
        if (!account.session.hasSession) {
            return ValidationResult(false, true, "没有保存的 session")
        }
        val first = getJson(account.region, "/v2/api/web/userinfo", account.session.cookies)
        if (first.status == 0) {
            return ValidationResult(false, false, first.message)
        }
        if (isInvalidResponse(first)) {
            return ValidationResult(false, true, authErrorMessage(first))
        }
        if (first.ok && isBusinessSuccess(first.json)) {
            val name = findName(first.json).orEmpty()
            if (first.json != null) return ValidationResult(true, false, "登录有效", name)
        }

        val fallback = getJson(account.region, "/api/v3/user/basic-info", account.session.cookies)
        if (fallback.status == 0) return ValidationResult(false, false, fallback.message)
        if (isInvalidResponse(fallback)) {
            return ValidationResult(false, true, authErrorMessage(fallback))
        }
        if (fallback.ok && isBusinessSuccess(fallback.json)) {
            return ValidationResult(true, false, "登录有效", findName(fallback.json).orEmpty())
        }
        return ValidationResult(false, false, fallback.message.ifBlank { first.message })
    }

    suspend fun requestQrTicket(region: Region): Result<QrTicket> {
        val response = getJson(region, "/api/v3/user/login/app-web-pre-info", "", referer = "${base(region)}/web")
        if (response.status == 0 || !response.ok || !isBusinessSuccess(response.json)) {
            return Result.failure(IOException(response.message.ifBlank { "获取登录二维码失败" }))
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
            useLongPoll = true
        )
        if (response.status == 0) return QrPollResult(false, true, response.message)

        val code = readCode(response.json)
        if (response.ok && code == 0) {
            val data = response.json?.optJSONObject("data")
            val userId = findString(data, setOf("UserID", "userId", "user_id")).orEmpty()
            val auth = findString(data, setOf("Auth", "auth")).orEmpty()
            val name = findName(data).orEmpty()
            if (userId.isBlank() || auth.isBlank()) {
                return QrPollResult(false, false, "扫码已确认，但缺少 UserID/Auth")
            }
            return QrPollResult(true, false, "扫码成功", userId, auth, name)
        }
        if (code == 50201 || code == 50202) {
            return QrPollResult(false, false, response.message.ifBlank { "扫码后需要额外安全验证" }, needsQr = true)
        }
        return QrPollResult(false, false, response.message.ifBlank { "二维码尚未确认" })
    }

    suspend fun completeQrLogin(region: Region, poll: QrPollResult): LoginResult {
        val exchange = exchangeWebLogin(region, poll.userId, poll.auth)
        if (exchange.status == 0) return LoginResult(false, exchange.message, needsQr = true)
        if (!exchange.ok) return LoginResult(false, exchange.message.ifBlank { "换取 session 失败" }, needsQr = true)
        val cookies = exchange.cookies.orEmpty()
        if (!cookies.contains("sessionid=", ignoreCase = true)) {
            return LoginResult(false, "扫码成功但未取得 sessionid", needsQr = true)
        }
        val name = poll.displayName.ifBlank { fetchDisplayName(region, cookies) }
        return LoginResult(
            true,
            "扫码登录成功",
            name,
            Session(cookies, poll.userId, poll.auth, System.currentTimeMillis())
        )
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
        return execute(request)
    }

    private suspend fun fetchDisplayName(region: Region, cookies: String): String {
        val response = getJson(region, "/v2/api/web/userinfo", cookies)
        if (response.ok) findName(response.json)?.let { return it }
        val fallback = getJson(region, "/api/v3/user/basic-info", cookies)
        return if (fallback.ok) findName(fallback.json).orEmpty() else ""
    }

    private suspend fun getJson(
        region: Region,
        path: String,
        cookies: String,
        referer: String = "${base(region)}/web"
    ): ApiResult {
        val request = Request.Builder()
            .url(base(region) + path)
            .headers(baseHeaders(cookies, referer))
            .get()
            .build()
        return execute(request)
    }

    private suspend fun postJson(
        region: Region,
        path: String,
        body: JSONObject,
        cookies: String,
        referer: String = "${base(region)}/web",
        useLongPoll: Boolean = false
    ): ApiResult {
        val request = Request.Builder()
            .url(base(region) + path)
            .headers(baseHeaders(cookies, referer))
            .post(body.toString().toRequestBody(jsonMedia))
            .build()
        return execute(request, useLongPoll)
    }

    private fun baseHeaders(cookies: String, referer: String): Headers {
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

    private suspend fun execute(request: Request, useLongPoll: Boolean = false): ApiResult =
        withContext(Dispatchers.IO) {
            try {
                (if (useLongPoll) longPollClient else client).newCall(request).execute().use { response ->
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
                        cookies = collectCookies(response),
                        headerAuth = response.header("Set-Auth")
                            ?: response.header("Set-Auth".lowercase()).orEmpty()
                    )
                }
            } catch (error: IOException) {
                ApiResult(false, 0, "网络错误: ${error.message ?: error.javaClass.simpleName}")
            } catch (error: Exception) {
                ApiResult(false, 0, "请求失败: ${error.message ?: error.javaClass.simpleName}")
            }
        }

    private fun collectCookies(response: okhttp3.Response): String? {
        val values = response.headers.values("Set-Cookie")
        if (values.isEmpty()) return null
        var result = ""
        values.forEach { header -> result = applySetCookieHeader(result, header) }
        return result.ifBlank { null }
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

    private companion object {
        const val MAX_DEPTH = 6
    }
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

private fun isInvalidResponse(result: ApiResult): Boolean {
    if (result.status == 401 || result.status == 403) return true
    val code = readCode(result.json)
    if (code != null && code in setOf(401000, 401002, 50000, 10005)) return true
    val message = result.message.lowercase()
    return message.contains("unauthenticated") ||
        message.contains("session not exists") ||
        message.contains("cookie has no sessionid")
}

private fun isUnauthenticated(result: ApiResult): Boolean = isInvalidResponse(result)

private fun authErrorMessage(result: ApiResult): String =
    if (result.message.isBlank()) "登录已失效" else friendlyMessage(result)

private fun findName(value: Any?): String? {
    return findString(
        value,
        setOf("name", "realname", "realName", "nickname", "userName", "user_name")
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

private fun applySetCookieHeader(existing: String, header: String): String {
    val firstPair = header.substringBefore(';').trim()
    val name = firstPair.substringBefore('=', "").trim()
    val value = firstPair.substringAfter('=', "").trim()
    if (name.isBlank()) return existing
    val expired = header.lowercase().contains("max-age=0") ||
        header.lowercase().contains("expires=thu, 01 jan 1970")
    if (expired) return removeCookie(existing, name)
    return mergeCookiePair(existing, name, value)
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

private fun removeCookie(existing: String, name: String): String {
    val pairs = linkedMapOf<String, String>()
    existing.split(';').forEach { part ->
        val pair = part.trim()
        if (pair.contains('=')) {
            val key = pair.substringBefore('=').trim()
            if (!key.equals(name, ignoreCase = true)) {
                pairs[key] = pair.substringAfter('=', "").trim()
            }
        }
    }
    return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

private fun cookieValue(cookies: String, name: String): String? {
    cookies.split(';').forEach { part ->
        val pair = part.trim()
        if (pair.substringBefore('=').equals(name, ignoreCase = true)) {
            return pair.substringAfter('=', "").trim().ifBlank { null }
        }
    }
    return null
}

