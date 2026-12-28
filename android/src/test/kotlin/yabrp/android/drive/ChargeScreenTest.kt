package yabrp.android.drive

import android.Manifest
import android.location.Location
import android.location.LocationManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.android.MainActivity
import yabrp.android.model
import yabrp.shared.api.LiveSample

/** The real charge page of a drive, while the dongle reads the charge: battery and power are the largest, then the minutes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = DriveApp::class, qualifiers = "w360dp-h640dp-xhdpi")
class ChargeScreenTest {
    @get:Rule(order = 0) val sketch = yabrp.android.SketchMap()
    @get:Rule(order = 1) val app = createAndroidComposeRule<MainActivity>()
    private val driving get() = app.activity.driving
    private val state get() = driving.live.state.value

    @After
    fun end() {
        app.runOnUiThread { driving.end() }
        wait(1.0)
    }

    private fun goTo(km: Double) {
        val gps = shadowOf(app.activity.getSystemService(LocationManager::class.java))
        val here = at(km)
        for (provider in listOf("fused", "gps")) {
            gps.simulateLocation(Location(provider).apply { latitude = here.lat; longitude = here.lon; accuracy = 5f; speed = 25f; time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() })
        }
        wait(6.0)
    }

    private fun height(text: String, substring: Boolean = false): Dp {
        val all = app.onAllNodes(hasText(text, substring))
        val shown = (0 until all.fetchSemanticsNodes().size).map { all[it] }.firstOrNull { it.isDisplayed() } ?: throw AssertionError("no $text shown in ${app.onRoot(useUnmergedTree = false).printToString()}")
        return shown.getUnclippedBoundsInRoot().run { bottom - top }
    }

    @Test
    fun `at a charger battery and kW are the largest, then the minutes, and the notification says the same`() {
        shadowOf(app.activity.application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
        app.runOnUiThread {
            app.activity.model.setLocation(true)
            driving.begin(roadPlan(), activity = null)
            app.activity.model.openNavigation()
        }
        goTo(98.0)
        app.runOnUiThread { driving.live.add(at(100.0).let { LiveSample(System.currentTimeMillis() / 1000.0, lat = it.lat, lon = it.lon, speed = 0.0) }) }
        wait(1.0)
        assertTrue("$state", state.atCharger)
        // As the reader sends it: no position, power below zero.
        app.runOnUiThread { driving.dongle.show(LiveSample(System.currentTimeMillis() / 1000.0, 50.0, power = -38.0, isCharging = 1, isDcfc = 1, source = "obd")) }
        wait(1.0)
        app.waitForIdle()
        assertTrue("$state", state.charging)

        val battery = height("50%")
        val kw = height("38 kW")
        val minutes = height(" min to ", substring = true)
        val title = app.onNodeWithText("Charging").assertIsDisplayed().getUnclippedBoundsInRoot().run { bottom - top }
        for ((name, other) in listOf("minutes" to minutes, "title" to title)) {
            assertTrue("$name $other is below battery $battery and kW $kw", other < battery && other < kw)
        }
        assertTrue(minutes > Dp(0f))

        val title2 = LiveService.ongoing(app.activity).extras.getCharSequence("android.title").toString()
        assertTrue(title2, Regex("50% · 38 kW · \\d+ min").matches(title2))
    }

    @Test
    fun `without a drive the notification shows the charge, and an old value its age instead of the kW`() {
        val now = 10_000.0
        val sample = LiveSample(now, 50.0, power = -11.0, isCharging = 1, isDcfc = 0, source = "obd")
        assertEquals("50% · 11 kW", ongoingText(DriveState(), sample, nowS = now + 60).first)
        assertEquals("50% · 2 min ago", ongoingText(DriveState(), sample, nowS = now + 120).first)
        assertEquals("not a charge", "Battery 50%, live", ongoingText(DriveState(), sample.copy(isCharging = 0), nowS = now).first)
        assertEquals("50% · 38 kW · 18 min", chargeLine(sample.copy(power = -38.0), now + 30, 18.0))
    }
}
