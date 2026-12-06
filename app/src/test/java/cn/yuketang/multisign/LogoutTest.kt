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
import java.io.IOException

class LogoutTest {
    private val account = Account(
        identifier = "student@example.test",
        region = Region.CHANGJIANG,
        session = Session("sessionid=original; csrftoken=original-csrf")
    )

    @Test
    fun acknowledgedLogoutChecksOriginalCookieOnTheAccountRegion() = runBlocking {
        val http = FakeHttp { request ->
            when (request.url.encodedPath) {
                "/pc/web_logout" -> request.respond(
                    200, """{"success":true}""",
                    "Set-Cookie" to "sessionid=logout-response; Path=/; Secure"
                )
                "/v2/api/web/userinfo" -> request.respond(401, "")
                else -> error("Unexpected request path")
            }
        }

        assertTrue(http.client.logoutCurrentSession(account).ended)
        assertEquals(listOf("/pc/web_logout", "/v2/api/web/userinfo"), http.paths)
        http.requests.forEach { request ->
            assertEquals("GET", request.method)
            assertEquals("https", request.url.scheme)
            assertEquals(Region.CHANGJIANG.host, request.url.host)
            assertEquals(account.session.cookies, request.header("Cookie"))
        }
    }

    @Test
    fun acknowledgementDoesNotEndAStillValidSession() = runBlocking {
        val http = FakeHttp { request ->
            when (request.url.encodedPath) {
                "/pc/web_logout" -> request.respond(200, """{"success":true}""")
                "/v2/api/web/userinfo" -> request.respond(200, """{"errcode":0,"data":[{"name":"Demo"}]}""")
                else -> error("Unexpected request path")
            }
        }

        assertFalse(http.client.logoutCurrentSession(account).ended)
        assertEquals(listOf("/pc/web_logout", "/v2/api/web/userinfo"), http.paths)
    }

    @Test
    fun ambiguousVerificationDoesNotEndTheSession() = runBlocking {
        val outcomes: List<(Request) -> Response> = listOf(
            { request -> request.respond(429, """{"message":"Too many requests"}""") },
            { request -> request.respond(503, """{"message":"Service unavailable"}""") },
            { request -> request.respond(500, """{"code":50000,"message":"Unauthenticated"}""") },
            { request -> request.respond(200, "<html>Sign-in page</html>") },
            { throw IOException("Simulated transport failure") }
        )
        for (verify in outcomes) {
            val http = FakeHttp { request ->
                when (request.url.encodedPath) {
                    "/pc/web_logout" -> request.respond(200, """{"success":true}""")
                    "/v2/api/web/userinfo", "/api/v3/user/basic-info" -> verify(request)
                    else -> error("Unexpected request path")
                }
            }

            assertFalse(http.client.logoutCurrentSession(account).ended)
            assertEquals(listOf("/pc/web_logout", "/v2/api/web/userinfo"), http.paths.take(2))
        }
    }

    @Test
    fun genericForbiddenIsNotProofOfInvalidSession() = runBlocking {
        val http = FakeHttp { request -> request.respond(403, """{"message":"Forbidden"}""") }

        val result = http.client.validateSession(account)

        assertFalse(result.valid)
        assertFalse(result.invalid)
        assertEquals(listOf("/v2/api/web/userinfo", "/api/v3/user/basic-info"), http.paths)
    }

    @Test
    fun knownAuthErrorInFallbackConfirmsSessionIsInvalid() = runBlocking {
        val http = FakeHttp { request ->
            when (request.url.encodedPath) {
                "/v2/api/web/userinfo" -> request.respond(403, """{"message":"Forbidden"}""")
                "/api/v3/user/basic-info" -> request.respond(403, """{"code":50000}""")
                else -> error("Unexpected request path")
            }
        }

        assertTrue(http.client.validateSession(account).invalid)
        assertEquals(listOf("/v2/api/web/userinfo", "/api/v3/user/basic-info"), http.paths)
    }

    @Test
    fun absentSessionNeedsNoServerRequest() = runBlocking {
        val http = FakeHttp { error("Unexpected request without a current session") }

        assertTrue(http.client.logoutCurrentSession(account.copy(session = Session(userId = "7"))).ended)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun passwordLoginCannotReturnARejectedCandidateCookie() = runBlocking {
        val http = passwordLoginHttp { request -> request.respond(401, "") }

        val result = http.client.loginWithPassword(account, "fixture-password")

        assertFalse(result.success)
        assertNull(result.session)
        assertEquals(listOf("/api/v3/user/login/app", "/v2/api/web/userinfo"), http.paths)
    }

    @Test
    fun passwordLoginUsesOnlyExplicitUserIdsFromVerifiedProfiles() = runBlocking {
        val profiles = listOf(
            """{"errcode":0,"data":[{"name":"Demo","user_id":7}]}""" to "7",
            """{"errcode":0,"id":9,"data":[{"name":"Demo","course":{"id":10,"user_id":11}}]}""" to ""
        )
        for ((body, userId) in profiles) {
            val http = passwordLoginHttp { request -> request.respond(200, body) }

            val result = http.client.loginWithPassword(account, "fixture-password")

            assertTrue(result.success)
            assertEquals("sessionid=candidate", result.session?.cookies)
            assertEquals(userId, result.session?.userId)
        }
    }

    private fun passwordLoginHttp(profile: (Request) -> Response) = FakeHttp { request ->
        when (request.url.encodedPath) {
            "/api/v3/user/login/app" -> {
                assertNull(request.header("Cookie"))
                request.respond(200, """{"code":0}""", "Set-Cookie" to "sessionid=candidate; Path=/; Secure")
            }
            "/v2/api/web/userinfo" -> {
                assertEquals("sessionid=candidate", request.header("Cookie"))
                profile(request)
            }
            else -> error("Unexpected request path")
        }
    }

    private class FakeHttp(respond: (Request) -> Response) {
        val requests = mutableListOf<Request>()
        val paths get() = requests.map { it.url.encodedPath }
        val client = YuketangClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            respond(request)
        }.build())
    }

    private fun Request.respond(code: Int, body: String, vararg headers: Pair<String, String>): Response =
        Response.Builder()
            .request(this)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Fake response")
            .body(body.toResponseBody("application/json".toMediaType()))
            .apply { headers.forEach { (name, value) -> addHeader(name, value) } }
            .build()
}
