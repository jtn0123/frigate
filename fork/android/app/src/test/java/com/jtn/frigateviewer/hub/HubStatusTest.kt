package com.jtn.frigateviewer.hub

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.CleartextRoutes
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.HttpPath
import com.jtn.frigateviewer.data.ReviewData
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.installTestContainer
import com.jtn.frigateviewer.nextRequest
import com.jtn.frigateviewer.runWithDeadline
import com.jtn.frigateviewer.ui.UiText
import com.jtn.frigateviewer.ui.json
import com.jtn.frigateviewer.ui.text
import com.jtn.frigateviewer.ui.uiText
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HubStatusTest {
    @get:Rule val temp = TemporaryFolder()

    @get:Rule val serverRule = MockWebServerRule()

    private val server get() = serverRule.server
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val container by lazy { installTestContainer(temp.root, scope) }
    private val store get() = container.settingsStore

    @After
    fun tearDown() = scope.cancel()

    private fun alert(id: String, start: Double, reviewed: Boolean = false) =
        ReviewItem(id, "front", start, null, reviewed, "alert", "t", ReviewData(objects = listOf("person")))

    private fun line(vararg alerts: ReviewItem, trackReviews: Boolean = true) =
        alertsLine(alerts.toList(), trackReviews, hours24 = true, ZoneOffset.UTC).resolve(context.resources)

    private fun signIn(change: (ServerSettings) -> ServerSettings = { it }) = runWithDeadline("the sign-in to be saved") {
        store.save(change(ServerSettings(baseUrl = server.url("/").toString())))
    }

    private fun ask(timeoutMs: Long = 5_000) = runWithDeadline("the status") { container.hubStatus(hours24 = true, timeoutMs) }

    private fun answer(vararg alerts: ReviewItem) = server.enqueue(json(Json.encodeToString(alerts.toList())))

    private fun unknown(text: Int) = HubStatus(HubStatus.Level.UNKNOWN, uiText(text))

    private fun problem(failure: Failure) = HubStatus(HubStatus.Level.PROBLEM, failure.text)

    @Test
    fun countsTheAlertsAndNamesTheNewest() {
        // 16:12 on 1 January 1970.
        val newest = alert("a", 58_320.0)
        assertEquals("2 alerts to review · Person 16:12", line(alert("b", 2.0), newest))
        assertEquals("1 alert to review · Person 16:12", line(newest))
        assertEquals("1 alert in 24 hours · Person 16:12", line(newest, trackReviews = false))
        assertEquals("No alerts to review", line())
        assertEquals("No alerts in 24 hours", line(trackReviews = false))
        assertEquals("99+ alerts to review · Person 16:12", line(newest, *Array(99) { alert("$it", it.toDouble()) }))
    }

    @Test
    fun asksForTheAlertsLeftToReview() {
        signIn()
        answer(alert("seen", 200.0, reviewed = true), alert("new", 100.0))
        val status = ask()
        assertEquals(HubStatus.Level.OK, status.level)
        assertTrue(status.text.resolve(context.resources).startsWith("1 alert to review · Person "))
        val url = server.nextRequest().url
        assertEquals("/api/review", url.encodedPath)
        assertEquals("alert", url.queryParameter("severity"))
        assertEquals("0", url.queryParameter("reviewed"))
    }

    @Test
    fun asksForEveryAlertWhenReviewsAreNotTracked() {
        signIn { it.copy(trackReviews = false) }
        answer(alert("seen", 200.0, reviewed = true))
        assertTrue(ask().text.resolve(context.resources).startsWith("1 alert in 24 hours · Person "))
        assertEquals(null, server.nextRequest().url.queryParameter("reviewed"))
    }

    @Test
    fun signedOutOrLockedAsksNothing() {
        assertEquals(unknown(R.string.widget_sign_in), ask())
        signIn { it.copy(appLock = true) }
        assertEquals(unknown(R.string.hub_locked), ask())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aForeignNetworkGetsNoCookie() {
        signIn { it.copy(token = "saved", trustedNetworks = setOf("home")) }
        store.routes = CleartextRoutes { HttpPath("away") }
        assertEquals(problem(Failure.Offline), ask())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aRenewedTokenIsSavedBeforeTheAnswer() {
        signIn { it.copy(token = "old", trustedNetworks = setOf("fixture")) }
        server.enqueue(MockResponse.Builder().body("[]").addHeader("Set-Cookie", "frigate_token=new; Path=/").build())
        assertEquals(HubStatus.Level.OK, ask().level)
        assertEquals("new", runWithDeadline("the saved token") { store.settings.first().token })
    }

    @Test
    fun aServerThatNeverAnswersIsGivenUpOn() {
        signIn()
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
        assertEquals(problem(Failure.Timeout), ask(timeoutMs = 300))
    }

    @Test
    fun failuresAreTold() {
        signIn()
        server.enqueue(json("{}", code = 401))
        assertEquals(unknown(R.string.widget_sign_in), ask())
        server.enqueue(json("{}", code = 500))
        assertEquals(HubStatus(HubStatus.Level.PROBLEM, uiText(R.string.failure_http, 500)), ask())
        server.enqueue(json("not reviews"))
        assertEquals(problem(Failure.BadResponse), ask())
    }

    @Test
    fun withATunnelAnUnreachableServerIsNoProblemYet() {
        signIn()
        runWithDeadline("the tunnel to be saved") { store.saveTunnel(TunnelSettings("[Interface]", "home", enabled = true)) }
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
        assertEquals(unknown(R.string.hub_open_to_connect), ask(timeoutMs = 300))
        // It answered, so the phone is not away.
        server.enqueue(json("{}", code = 500))
        assertEquals(HubStatus.Level.PROBLEM, ask().level)
    }

    @Test
    fun theHubGetsOneRow() {
        HubStatus(HubStatus.Level.OK, UiText.Plain("No alerts")).row(context.resources, now = 7).use { row ->
            assertTrue(row.moveToFirst())
            assertEquals(listOf("level", "text", "as_of_ms"), row.columnNames.toList())
            assertEquals(listOf("ok", "No alerts", "7"), List(row.columnCount, row::getString))
            assertEquals(1, row.count)
        }
    }

    @Test
    fun onlyTheHubMayReadAndNothingMayWrite() {
        val provider = Robolectric.setupContentProvider(HubStatusProvider::class.java)
        assertThrows(SecurityException::class.java) { provider.query(Uri.EMPTY, null, null, null, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.insert(Uri.EMPTY, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.delete(Uri.EMPTY, null, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.update(Uri.EMPTY, null, null, null) }
    }

    @Test
    fun theHubFindsTheProviderByTheAppsName() {
        val declared = context.packageManager.getProviderInfo(ComponentName(context, HubStatusProvider::class.java), 0)
        assertEquals("${context.packageName}.hubstatus", declared.authority)
        assertTrue(declared.exported)
    }

    @Test
    fun theHubIsKnownByItsNameAndItsCertificateTogether() {
        val hubCertificate = "9a3ba1fbd81f962ff3fa5eed02b641f724e8efb9e4b3089aa6cc0077628ebdb5"
        assertTrue(HubApp.isHub("com.jtn.hub") { name, sha256 -> name == "com.jtn.hub" && sha256.toHexString() == hubCertificate })
        assertFalse(HubApp.isHub("com.jtn.hub") { _, _ -> false })
        assertFalse(HubApp.isHub("com.example.other") { _, _ -> true })
        assertFalse(HubApp.isHub(null) { _, _ -> true })
    }
}
