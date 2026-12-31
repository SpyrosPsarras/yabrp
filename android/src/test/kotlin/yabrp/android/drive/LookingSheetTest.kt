package yabrp.android.drive

import android.Manifest
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.android.MainActivity
import yabrp.android.TinyServer
import yabrp.android.json
import yabrp.android.model
import yabrp.shared.api.PlanWhy
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarFacts
import java.time.Duration
import java.util.concurrent.CountDownLatch

/**
 * On a slow line a new road takes long. The sheet keeps the arrival and the battery meanwhile, paler, with a small sign. Only beside the
 * road: a kilometre away the trip knows no arrival.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = DriveApp::class, qualifiers = "w360dp-h640dp-xhdpi")
class LookingSheetTest {
    @get:Rule(order = 0) val sketch = yabrp.android.SketchMap()
    @get:Rule(order = 1) val app = createAndroidComposeRule<MainActivity>()
    private val driving get() = app.activity.driving
    private val state get() = driving.live.state.value
    private val gate = CountDownLatch(1)
    private val server = TinyServer { asked ->
        when {
            "/status" in asked.line -> 200 to """{"version":"1","sources":"dev","chargers":10}"""
            "/vehicles/catalogue" in asked.line -> 200 to json.encodeToString(listOf(VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019", CarFacts(190.0, 32.0, 35.8))))
            // The new road is still on its way.
            "/replan" in asked.line -> { gate.await(); 404 to """{"code":"NOT_FOUND","message":"x"}""" }
            else -> 404 to """{"code":"NOT_FOUND","message":"x"}"""
        }
    }

    @After
    fun end() {
        gate.countDown()
        app.runOnUiThread { driving.end() }
        wait(1.0)
        server.close()
    }

    /** [settled]: every answer arrives. Not while the server holds one, or the test would wait for it. */
    private fun goTo(km: Double, eastKm: Double = 0.0, settled: Boolean = true) {
        val gps = shadowOf(app.activity.getSystemService(LocationManager::class.java))
        val here = at(km, eastKm)
        for (provider in listOf("fused", "gps")) {
            gps.simulateLocation(Location(provider).apply { latitude = here.lat; longitude = here.lon; accuracy = 5f; speed = 25f; time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() })
        }
        if (settled) wait(6.0) else repeat(24) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250)) }
    }

    @Test
    fun `while a new road is on its way the sheet keeps the arrival and the battery`() {
        shadowOf(app.activity.application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
        app.runOnUiThread { app.activity.model.connect(server.url, "x") }
        wait(1.0)
        app.runOnUiThread {
            app.activity.model.setLocation(true)
            driving.begin(roadPlan(), activity = null)
            app.activity.model.openNavigation()
        }
        goTo(20.0)
        // 300 m beside the road, where the turns stop: Driving then asks for a new road, as after a missed turn.
        goTo(20.2, eastKm = 0.3)
        app.runOnUiThread { driving.live.reroute(PlanWhy.BESIDE_ROAD) }
        goTo(20.3, eastKm = 0.3, settled = false)
        app.waitForIdle()
        assertTrue("$state", state.looksForRoad)
        val facts = "stops ${state.status?.stops?.map { it.index }}, passed ${state.passed}, distance ${state.status?.distanceM}"
        val tree = { app.onRoot(useUnmergedTree = true).printToString() }
        fun shown(description: String) = app.onAllNodesWithContentDescription(description, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        assertTrue("no arrival while looking, $facts: ${tree()}", shown("Battery on arrival"))
        assertTrue(shown("Looking for a new road"))
    }
}
