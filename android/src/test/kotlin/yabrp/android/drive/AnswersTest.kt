package yabrp.android.drive

import android.Manifest
import android.os.Looper
import androidx.car.app.HandshakeInfo
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.testing.ScreenController
import androidx.car.app.testing.TestCarContext
import androidx.car.app.versioning.CarAppApiLevels
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import yabrp.android.Calls
import yabrp.android.CarMap
import yabrp.android.MainOnly
import yabrp.android.SearchScreen
import yabrp.android.TinyServer
import yabrp.android.json
import yabrp.shared.api.VehicleSummary
import java.util.concurrent.CountDownLatch

/**
 * An answer always comes from a thread of the network. Wherever it goes on in the app, it has to be the main thread again, or Android
 * ends the app. The server holds each answer until the app waits for it, because a very quick one never leaves the main thread.
 * PicturesTest has the page of the car, which has its scope from Compose.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = DriveApp::class)
class AnswersTest {
    private val app = RuntimeEnvironment.getApplication() as DriveApp
    private val model = app.model
    private val state get() = app.driving.live.state.value

    @Volatile
    private var gate = CountDownLatch(0)
    private val server = TinyServer { asked ->
        gate.await()
        when {
            "/status" in asked.line -> 200 to """{"version":"1","sources":"dev","chargers":10}"""
            "/vehicles/catalogue" in asked.line -> 200 to json.encodeToString(listOf(VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019")))
            "/search" in asked.line -> 200 to """[{"label":"Hamar, Norway","lat":60.79,"lon":11.07}]"""
            "/replan" in asked.line -> 200 to json.encodeToString(roadPlan(chargerKm = 60, endKm = 120).copy(id = "p2"))
            "/chargers" in asked.line -> 200 to "[]"
            else -> 200 to asked.body
        }
    }

    @Before
    fun connect() {
        model.connect(server.url, "x")
        wait(1.0)
        assertTrue(model.state.value.connected)
    }

    @After
    fun stop() {
        gate.countDown()
        app.driving.end()
        wait(1.0)
        server.close()
    }

    /** Does [ask], and lets the answer go only when the app waits for it. */
    private fun late(ask: () -> Unit) {
        gate = CountDownLatch(1)
        ask()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("nothing was asked", Calls.none)
        gate.countDown()
    }

    @Test
    fun `this test sees an answer that goes on on another thread`() {
        late { CoroutineScope(Dispatchers.Unconfined).launch { model.client().status() } }
        Calls.await()
        assertTrue(MainOnly.others().isNotEmpty())
    }

    @Test
    fun `the pages of the phone`() {
        late { model.openSearch(1); model.search("hamar") }
        settle()
        assertEquals("Hamar, Norway", model.state.value.results!!.single().label)
        late(model::refresh)
        settle()
        assertNotNull(model.state.value.status)
    }

    @Test
    fun `the search in the car`() {
        val car = TestCarContext.createCarContext(app)
        car.updateHandshakeInfo(HandshakeInfo("test", CarAppApiLevels.LEVEL_7))
        lateinit var screen: SearchScreen
        late {
            screen = SearchScreen(car, CarMap(car), "hamar")
            ScreenController(screen).moveToState(Lifecycle.State.STARTED)
        }
        settle()
        val rows = (screen.onGetTemplate() as SearchTemplate).itemList!!.items
        assertEquals("Hamar", (rows.single() as Row).title.toString())
        // Another text: what was found for the old one goes, and one search comes after a moment.
        val before = server.asked.count { "/search" in it.line }
        fun type(text: String) = (screen.onGetTemplate() as SearchTemplate).searchCallbackDelegate.sendSearchTextChanged(text, object : androidx.car.app.OnDoneCallback { })
        type("osl")
        type("oslo")
        assertTrue("results of another text", (screen.onGetTemplate() as SearchTemplate).itemList!!.items.isEmpty())
        wait(2.0)
        assertEquals(before + 1, server.asked.count { "/search" in it.line })
        assertEquals(1, (screen.onGetTemplate() as SearchTemplate).itemList!!.items.size)
    }

    @Test
    fun `a new plan during a drive`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        app.driving.demo(roadPlan(), DemoKind.NORMAL, 20)
        repeat(200) { if ((state.status?.distanceM ?: 0.0) < 3_000) wait(0.25) }
        app.driving.paused.value = true
        late(app.driving.live::replan)
        settle()
        assertEquals("p2", state.plan!!.id)
    }
}
