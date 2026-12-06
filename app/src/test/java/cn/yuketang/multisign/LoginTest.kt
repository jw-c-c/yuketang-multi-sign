package cn.yuketang.multisign

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoginTest {
    @Test
    fun confirmsQrAndKeepsCookiesWithoutAnExchange() = runBlocking {
        val client = fakeClient { request ->
            when (request.url.encodedPath) {
                "/api/v3/user/login/app-web-login" -> request.respond(
                    200, """{"code":0,"data":{"UserID":"7"}}""",
                    "Set-Cookie" to "sessionid=fixture; Path=/; Secure; HttpOnly"
                )
                "/v2/api/web/userinfo" -> {
                    assertEquals("sessionid=fixture", request.header("Cookie"))
                    request.respond(
                        200, """{"errcode":0,"data":[{"name":"Demo"}]}""",
                        "Set-Cookie" to "csrftoken=fixture-csrf; Path=/; Secure"
                    )
                }
                else -> error("Unexpected request path")
            }
        }

        val poll = client.pollQrLogin(Region.STANDARD, QrTicket("test-qr", "test-token"))
        assertTrue(poll.success)
        val login = client.completeQrLogin(Region.STANDARD, poll)
        assertTrue(login.success)
        assertEquals("Demo", login.displayName)
        assertEquals("7", login.session?.userId)
        assertEquals("sessionid=fixture; csrftoken=fixture-csrf", login.session?.cookies)
    }

    @Test
    fun retainsCookieOnExchangeRedirectAndStillValidatesIt() = runBlocking {
        val client = fakeClient { request ->
            when (request.url.encodedPath) {
                "/pc/web_login" -> request.respond(
                    302, "", "Location" to "/web", "Set-Cookie" to "sessionid=fixture; Path=/; Secure"
                )
                "/v2/api/web/userinfo" -> {
                    assertEquals("sessionid=fixture", request.header("Cookie"))
                    request.respond(body = """{"errcode":0,"data":[{"name":"Demo"}]}""")
                }
                else -> error("Unexpected request path")
            }
        }

        val login = client.completeQrLogin(Region.STANDARD, QrPollResult(true, false, "", "7", "fixture"))
        assertTrue(login.success)
        assertEquals("sessionid=fixture", login.session?.cookies)
    }

    @Test
    fun http500SuggestsUserConfirmedLoginWithoutReusingStaleCookies() = runBlocking {
        val client = fakeClient { request ->
            assertEquals("Android", request.header("User-Agent"))
            assertEquals("ykt", request.header("xtbz"))
            assertEquals("app", request.header("x-client"))
            assertEquals("client=app", request.header("xtua"))
            assertNull(request.header("Cookie"))
            assertNull(request.header("X-CSRFToken"))
            request.respond(500, """{"code":50202,"msg":"fixture-private-value"}""")
        }
        val account = Account(identifier = "student@example.test", session = Session("sessionid=stale; csrftoken=stale"))

        val result = client.loginWithPassword(account, "fixture")
        assertFalse(result.success)
        assertTrue(result.needsQr)
        assertTrue(result.message.contains("提交密码登录请求失败（HTTP 500，业务码 50202）"))
        assertFalse(result.message.contains("fixture-private-value"))
        assertNull(result.session)
    }

    @Test
    fun requiresAnExactNonEmptySessionCookie() {
        assertFalse(Session("not_sessionid=fixture").hasSession)
        assertFalse(Session("sessionid=; csrftoken=fixture").hasSession)
        assertTrue(Session("sessionid=fixture").hasSession)
    }

    private fun fakeClient(respond: (Request) -> Response): YuketangClient =
        YuketangClient(OkHttpClient.Builder().addInterceptor { respond(it.request()) }.build())

    private fun Request.respond(code: Int = 200, body: String, vararg headers: Pair<String, String>): Response =
        Response.Builder()
            .request(this)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Fake response")
            .body(body.toResponseBody("application/json".toMediaType()))
            .apply { headers.forEach { (name, value) -> addHeader(name, value) } }
            .build()
}
