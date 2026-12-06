package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.nextRequest
import com.jtn.frigateviewer.ui.testRoutes
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The auth cookie goes to the Frigate server and nowhere else, redirects included. */
class AuthCookieTest {
    @get:Rule val frigateRule = MockWebServerRule()

    @get:Rule val otherRule = MockWebServerRule()
    private val frigate: MockWebServer get() = frigateRule.server
    private val other: MockWebServer get() = otherRule.server

    @Test
    fun aStandaloneCleartextClientWithoutRouteAuthorityFailsBeforeSendingAnything() = runTest {
        val base = frigate.url("/").toString()
        val auth = AuthToken(base, "frigate_token", "tok")
        val result = remote { FrigateApi(buildHttpClient(auth, null), base).version() }
        assertEquals(Remote.Failed(Failure.Offline), result)
        assertEquals(0, frigate.requestCount)
    }

    @Test
    fun aRedirectToAnotherServerDoesNotCarryTheCookie() = runTest {
        frigate.enqueue(MockResponse.Builder().code(302).addHeader("Location", other.url("/api/version").toString()).build())
        other.enqueue(MockResponse.Builder().body("0.17.0").build())
        val auth = AuthToken(frigate.url("/").toString(), "frigate_token", "tok")

        assertEquals("0.17.0", FrigateApi(buildHttpClient(auth, pin = null, testRoutes), frigate.url("/").toString()).version())

        assertEquals("frigate_token=tok", frigate.nextRequest().headers["Cookie"])
        assertNull("The other server got the token", other.nextRequest().headers["Cookie"])
    }

    @Test
    fun losingTrustDuringTheResponseDiscardsTheCookieAndReleasesTheConnection() = runTest {
        val base = frigate.url("/").toString()
        val path = java.util.concurrent.atomic.AtomicReference(HttpPath("home"))
        val session = Session(
            ServerSettings(baseUrl = base, token = "old"),
            CleartextAccess(CleartextRoutes { path.get() }, frigate.url("/").host, setOf("home"), false),
        )
        val released = java.util.concurrent.atomic.AtomicBoolean()
        val client = session.client.newBuilder().eventListener(object : okhttp3.EventListener() {
            override fun responseHeadersEnd(call: okhttp3.Call, response: okhttp3.Response) {
                path.set(HttpPath("away"))
            }
            override fun connectionReleased(call: okhttp3.Call, connection: okhttp3.Connection) {
                released.set(true)
            }
        }).build()
        frigate.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "frigate_token=new").body("body").build())
        assertEquals(Remote.Failed(Failure.Offline), remote { FrigateApi(client, base).version() })
        assertEquals("old", session.token)
        assertTrue(released.get())
    }

    @Test
    fun anotherServerCannotReplaceTheToken() = runTest {
        frigate.enqueue(MockResponse.Builder().code(302).addHeader("Location", other.url("/api/version").toString()).build())
        other.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "frigate_token=planted; Path=/").body("0.17.0").build())
        val renewed = mutableListOf<String>()
        val auth = AuthToken(frigate.url("/").toString(), "frigate_token", "tok", renewed::add)

        FrigateApi(buildHttpClient(auth, pin = null, testRoutes), frigate.url("/").toString()).version()

        assertEquals("tok", auth.current)
        assertTrue(renewed.isEmpty())
    }

    @Test
    fun aRedirectWithinTheServerKeepsTheCookie() = runTest {
        frigate.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/api/version/").build())
        frigate.enqueue(MockResponse.Builder().body("0.17.0").build())
        val auth = AuthToken(frigate.url("/").toString(), "frigate_token", "tok")

        FrigateApi(buildHttpClient(auth, pin = null, testRoutes), frigate.url("/").toString()).version()

        assertEquals("frigate_token=tok", frigate.nextRequest().headers["Cookie"])
        assertEquals("frigate_token=tok", frigate.nextRequest().headers["Cookie"])
    }

    @Test
    fun onlyTheSameSchemeHostAndPortGetTheToken() {
        val auth = AuthToken("https://nvr.lan:8971", "frigate_token", "tok")
        assertTrue(auth.belongsTo("https://nvr.lan:8971/api/version".toHttpUrl()))
        assertFalse("A downgrade to plain HTTP", auth.belongsTo("http://nvr.lan:8971/api/version".toHttpUrl()))
        assertFalse("Another port", auth.belongsTo("https://nvr.lan:8443/api/version".toHttpUrl()))
        assertFalse("Another host", auth.belongsTo("https://evil.example:8971/api/version".toHttpUrl()))
        assertFalse("A default port is still another port", auth.belongsTo("https://nvr.lan/api/version".toHttpUrl()))
    }

    @Test
    fun anAddressThatCannotBeParsedGetsNoToken() {
        assertFalse(AuthToken("", "frigate_token", "tok").belongsTo("http://nvr.lan:5000/".toHttpUrl()))
    }
}
