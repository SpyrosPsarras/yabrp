package yabrp.android.drive

import android.Manifest
import android.location.Location
import android.location.LocationManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.semantics.getOrNull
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
    fun `nothing blinks during 10 minutes of a DC charge`() = steady(everyS = 30, kw = 38, dcfc = 1, from = 50.0)

    /** Not enough for the next stop yet, and that is no news while it charges. */
    @Test
    fun `nothing blinks during 10 minutes of a DC charge that begins nearly empty`() = steady(everyS = 30, kw = 38, dcfc = 1, from = 20.0)

    @Test
    fun `nothing blinks during 10 minutes of an AC charge`() = steady(everyS = 60, kw = 7, dcfc = 0, from = 20.0)

    /** The real rhythm: a position every 5 seconds that knows nothing of a charge, and between them a value of the dongle without a position. */
    private fun steady(everyS: Int, kw: Int, dcfc: Int, from: Double) {
        shadowOf(app.activity.application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
        app.runOnUiThread {
            app.activity.model.setLocation(true)
            driving.begin(roadPlan(), activity = null)
            app.activity.model.openNavigation()
        }
        goTo(98.0)
        val gps = shadowOf(app.activity.getSystemService(LocationManager::class.java))
        fun fix(second: Int) {
            // It stands, but GPS moves it by some metres, and once it says 6 km/h.
            val here = at(100.0 + listOf(0, 6, -4, 9, -7)[second / 5 % 5] / 1_000.0)
            for (provider in listOf("fused", "gps")) gps.simulateLocation(Location(provider).apply { latitude = here.lat; longitude = here.lon; accuracy = 12f; speed = if (second == 305) 1.7f else second / 5 % 3 * 0.2f; time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() })
        }
        fun shown(): List<String> {
            app.waitForIdle()
            fun first(text: String) = app.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString() ?: "no $text"
            val chip = app.onAllNodes(androidx.compose.ui.test.hasContentDescription("Battery now", substring = true)).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription)?.joinToString()
            return listOf(first("Charging"), "$chip", first(" kW"), first(" min to "), LiveService.ongoing(app.activity).extras.getCharSequence("android.title").toString(), "notice ${state.notice?.kind}", "low ${state.low?.kind}", "plan ${state.replanning || state.rerouting || state.seeking}")
        }
        fix(0)
        wait(3.0)
        var before: List<String>? = null
        val seen = mutableListOf<List<String>>()
        val blinks = mutableListOf<String>()
        for (second in 1..600) {
            if (second % 5 == 0) fix(second)
            val value = second % everyS == 2
            // As much as goes into 32 kWh.
            if (value) app.runOnUiThread { driving.dongle.show(LiveSample(System.currentTimeMillis() / 1000.0, from + second * kw / 3600.0 / 32 * 100, power = -kw.toDouble(), isCharging = 1, isDcfc = dcfc, source = "obd")) }
            wait(1.0)
            if (second < 3) continue
            val now = shown()
            if (!value && before != null && now != before) blinks += "at $second s, ${(second - 2) % everyS} s after a value: $before -> $now"
            before = now
            seen += now
        }
        assertTrue("${blinks.size} changes between two values:\n" + blinks.joinToString("\n"), blinks.isEmpty())
        assertEquals(listOf("$kw kW"), seen.map { it[2] }.distinct())
        assertEquals(listOf("Charging"), seen.map { it[0] }.distinct())
        assertEquals(listOf("notice null", "low null", "plan false"), seen.flatMap { it.drop(5) }.distinct())
        val percent = seen.map { Regex("\\d+").find(it[1])!!.value.toInt() }
        assertEquals("it only goes up", percent.sorted(), percent)
        assertEquals("the notification says the same", percent, seen.map { Regex("\\d+").find(it[4])!!.value.toInt() })
        val minutes = seen.map { Regex("(\\d+) min to").find(it[3])!!.groupValues[1].toInt() }
        assertEquals("they only go down", minutes.sortedDescending(), minutes)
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
