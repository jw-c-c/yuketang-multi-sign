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

class WebLoginTest {
    private val region = Region.CHANGJIANG

    @Test
    fun verifiesAndKeepsOnlySessionCookiesForTheSelectedRegion() = runBlocking {
        val client = fakeClient { request ->
            assertEquals(region.webProfileUrl, request.url.toString())
            assertEquals("sessionid=test-web; csrftoken=test-csrf", request.header("Cookie"))
            request.respond(200, """{"errcode":0,"data":[{"name":"Test","user_id":7}]}""")
        }
        val login = client.verifyEmbeddedWebLogin(
            region, "csrftoken=test-csrf; unrelated=ignore; sessionid=test-web", expectedId = "7"
        )
        assertTrue(login.success)
        assertEquals("Test", login.displayName)
        assertEquals("7", login.session?.userId)
        assertEquals("sessionid=test-web; csrftoken=test-csrf", login.session?.cookies)
    }

    @Test
    fun usesBasicInfoIfWebProfileDoesNotIncludeAnId() = runBlocking {
        val client = fakeClient { request ->
            when (request.url.encodedPath) {
                WEB_PROFILE_PATH -> request.respond(200, """{"errcode":0,"data":[{"name":"Test"}]}""")
                "/api/v3/user/basic-info" -> request.respond(200, """{"code":0,"data":{"userId":"7"}}""")
                else -> error("Unexpected request")
            }
        }
        val login = client.verifyEmbeddedWebLogin(region, "sessionid=test-web", expectedId = "7")
        assertTrue(login.success)
        assertEquals("Test", login.displayName)
        assertEquals("7", login.session?.userId)
    }

    @Test
    fun rejectsADifferentAuthenticatedAccountDuringRelogin() = runBlocking {
        val client = fakeClient { it.respond(200, """{"errcode":0,"data":[{"name":"Other","userId":"8"}]}""") }
        val login = client.verifyEmbeddedWebLogin(region, "sessionid=test-web", expectedId = "7")
        assertFalse(login.success)
        assertNull(login.session)
    }

    @Test
    fun zeroCodeWithoutAProfileDoesNotProveLogin() = runBlocking {
        val client = fakeClient { it.respond(200, """{"code":0,"data":[]}""") }
        val login = client.verifyEmbeddedWebLogin(region, "sessionid=test-web", expectedId = "")
        assertFalse(login.success)
        assertNull(login.session)
    }

    @Test
    fun noSessionDoesNotContactTheServer() = runBlocking {
        val client = fakeClient { error("No request without a session cookie") }
        val login = client.verifyEmbeddedWebLogin(region, "sessionid=; csrftoken=test-csrf", expectedId = "")
        assertFalse(login.success)
        assertNull(login.session)
    }

    @Test
    fun webOriginAllowsOnlyTheSelectedHttpsOrigin() {
        assertTrue(region.matchesWebOrigin(region.officialWebLoginUrl))
        assertFalse(region.matchesWebOrigin(Region.STANDARD.officialWebLoginUrl))
        assertFalse(region.matchesWebOrigin("https://${region.host}.example.test/web"))
        assertFalse(region.matchesWebOrigin("https://person@${region.host}/web"))
        assertFalse(region.matchesWebOrigin("http://${region.host}/web"))
        assertFalse(region.matchesWebOrigin("https://${region.host}:8443/web"))
    }

    @Test
    fun credentialsStayOnTheirRegionWhenRequestUrlChanges() {
        val request = Request.Builder()
            .url(region.webProfileUrl)
            .tag(Region::class.java, region)
            .header("Cookie", "sessionid=test-web")
            .header("X-CSRFToken", "test-csrf")
            .build()
        assertEquals("sessionid=test-web", request.restrictRegionCookies().header("Cookie"))

        val redirected = request.newBuilder().url(Region.STANDARD.webProfileUrl).build().restrictRegionCookies()
        assertNull(redirected.header("Cookie"))
        assertNull(redirected.header("X-CSRFToken"))
    }

    private fun fakeClient(respond: (Request) -> Response) =
        YuketangClient(OkHttpClient.Builder().addInterceptor { respond(it.request()) }.build())

    private fun Request.respond(status: Int, json: String) = Response.Builder()
        .request(this)
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("Test response")
        .body(json.toResponseBody("application/json".toMediaType()))
        .build()
}
