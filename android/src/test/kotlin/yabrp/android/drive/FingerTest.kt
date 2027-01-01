package yabrp.android.drive

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.android.MainActivity
import yabrp.android.SketchMap
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.Notice
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.StopForecast
import yabrp.shared.plan.Correction

/** F15: Google Maps leads with old stops, the driver taps Send, and the low battery question comes while the finger is on it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = DriveApp::class, qualifiers = "w411dp-h914dp-xhdpi")
class FingerTest {
    @get:Rule(order = 0) val sketch = SketchMap()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()
    private val app = RuntimeEnvironment.getApplication() as DriveApp
    private val live get() = app.driving.live.state as MutableStateFlow<DriveState>
    private val plan = roadPlan()

    @After
    fun end() {
        compose.runOnUiThread { app.driving.end() }
        wait(1.0)
    }

    private fun frames() {
        wait(0.1)
        compose.waitForIdle()
    }

    /** Far before the charger, with Google Maps leading to stops that changed. */
    private fun newStops() {
        val stops = plan.plan.stops
        val status = LiveStatus(
            utc = 1_000.0, batteryPercent = 50.0, batteryLive = false, batteryAgeS = null, expectedPercent = 50.0, distanceM = 50_000.0, offRoute = false,
            correction = Correction(), stops = listOf(StopForecast(1, stops[1].kind, stops[1].name, 50_000.0, 27.0, 27.0, 10.0, 27.0), StopForecast(2, stops[2].kind, "End", 130_000.0, 40.0, 40.0, 10.0, 40.0)),
            why = null, notices = emptyList(), replan = false, chargeStop = 1,
        )
        compose.runOnUiThread {
            app.model.setLocation(true)
            live.value = DriveState(plan, demo = true, status = status, position = at(50.0), speedKmh = 80.0, headingDeg = 0.0)
            app.driving.yielded.value = true
            app.driving.handed.value = emptyList()
            app.model.openNavigation()
        }
        wait(1.0)
        compose.waitForIdle()
        compose.onNodeWithText("New stops").assertExists()
    }

    private fun question() = compose.runOnUiThread {
        val notice = Notice(NoticeKind.LOW_ARRIVAL, 1_000.0, 1, 5.0, 27.0, 10.0, text = "Arrive Charger A at 5%, below your 10%. Replan?")
        live.value = live.value.run { copy(notice = notice, status = status!!.copy(notices = listOf(notice))) }
    }

    private fun asked() = compose.onAllNodesWithText("Ignore").fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `a tap on Send is carried out when the question comes while the finger is down`() {
        newStops()
        val send = compose.onNodeWithText("Send").fetchSemanticsNode().boundsInRoot.center
        // The clock of the frames stands still, or the limit for a finger that rests on the glass comes first.
        compose.mainClock.autoAdvance = false
        compose.onRoot().performTouchInput { down(send) }
        question()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(1_000)
        assertTrue("no question under the finger", !asked())
        compose.onNodeWithText("Send").assertExists()
        compose.onRoot().performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        val opened = shadowOf(app).nextStartedActivity
        assertTrue("Google Maps got the stops: ${opened?.dataString}", opened?.dataString.orEmpty().startsWith("https://www.google.com/maps/dir/"))
        // After the finger, the question comes within half a second.
        frames()
        assertTrue(asked())
    }

    @Test
    fun `a question that is open stays when a finger comes down`() {
        newStops()
        question()
        frames()
        assertTrue(asked())
        compose.onRoot().performTouchInput { down(center) }
        compose.runOnUiThread { live.value = live.value.copy(speedKmh = 70.0) }
        frames()
        assertTrue(asked())
        compose.onRoot().performTouchInput { up() }
    }

    @Test
    fun `a question waits half a second after a tap, and not longer`() {
        newStops()
        // A tap on the map, where nothing changes.
        val map = compose.onRoot().fetchSemanticsNode().boundsInRoot.run { androidx.compose.ui.geometry.Offset(center.x, height * 0.3f) }
        compose.mainClock.autoAdvance = false
        compose.onRoot().performTouchInput { down(map); up() }
        question()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        assertTrue("not just after the tap", !asked())
        compose.mainClock.advanceTimeBy(600)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeByFrame()
        assertTrue("half a second later", asked())
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun `something that rests on the glass holds a question back for 3 seconds at most`() {
        newStops()
        val map = compose.onRoot().fetchSemanticsNode().boundsInRoot.run { androidx.compose.ui.geometry.Offset(center.x, height * 0.3f) }
        compose.mainClock.autoAdvance = false
        compose.onRoot().performTouchInput { down(map) }
        question()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(2_000)
        assertTrue("not after 2 s", !asked())
        compose.mainClock.advanceTimeBy(1_200)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeByFrame()
        assertTrue("after 3 s", asked())
        compose.onRoot().performTouchInput { up() }
        compose.mainClock.autoAdvance = true
    }

    /** The clock of the frames stands still from here, and [question] comes at once. */
    private fun quietClock() {
        compose.mainClock.autoAdvance = false
    }

    private fun comes() {
        question()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun after(ms: Long): Boolean {
        compose.mainClock.advanceTimeBy(ms)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeByFrame()
        return asked()
    }

    @Test
    fun `a touch that Android takes away counts as a finger that left`() {
        newStops()
        val map = compose.onRoot().fetchSemanticsNode().boundsInRoot.run { androidx.compose.ui.geometry.Offset(center.x, height * 0.3f) }
        quietClock()
        compose.onRoot().performTouchInput { down(map) }
        comes()
        assertTrue("not under the finger", !after(1_000))
        compose.onRoot().performTouchInput { cancel() }
        assertTrue("half a second after, not 3 seconds", after(700))
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun `with two fingers it waits for the second one`() {
        newStops()
        val map = compose.onRoot().fetchSemanticsNode().boundsInRoot.run { androidx.compose.ui.geometry.Offset(center.x, height * 0.3f) }
        quietClock()
        compose.onRoot().performTouchInput { down(0, map); down(1, map.copy(y = map.y / 2)) }
        comes()
        compose.onRoot().performTouchInput { up(0) }
        assertTrue("one is still there", !after(1_000))
        compose.onRoot().performTouchInput { up(1) }
        assertTrue(after(700))
        compose.mainClock.autoAdvance = true
    }

    private fun place(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot
    private fun link() = shadowOf(app).nextStartedActivity?.dataString

    /** The question opens, and [ms] later the finger comes down at [down] and up at [up]. */
    private fun late(ms: Long, down: androidx.compose.ui.geometry.Offset, up: androidx.compose.ui.geometry.Offset = down) {
        quietClock()
        comes()
        assertTrue("the question is there", after(ms))
        compose.onRoot().performTouchInput { down(down); if (up != down) moveTo(up); up() }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(100)
    }

    private fun sends() {
        newStops()
        late(50, place("Send").center)
        assertTrue("Google Maps got the stops", link().orEmpty().startsWith("https://www.google.com/maps/dir/"))
        assertTrue("the question stays for when he comes back", asked() && live.value.notice != null)
        compose.mainClock.advanceTimeBy(1_000)
        assertTrue(asked())
        compose.mainClock.autoAdvance = true
    }

    @Test fun `a tap on Send just after the question opened still sends`() = sends()

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `a tap on Send just after the question opened still sends in landscape`() = sends()

    @Test
    fun `the button Google Maps of the sheet too, unless a button of the question lies there`() {
        newStops()
        // In a demo the button is below the edge.
        compose.runOnUiThread { app.driving.yielded.value = false; app.driving.handed.value = null; live.value = live.value.copy(demo = false) }
        wait(1.0)
        compose.waitForIdle()
        assertTrue("in sight", place("Google Maps").height > 0f)
        val at = place("Google Maps").center
        late(50, at)
        val covered = listOf("Accept", "Ignore").any { at in place(it) }
        println("The button of the sheet, covered by the question: $covered")
        assertEquals("covered=$covered", !covered, link() != null)
        assertTrue("and never answers it", asked() && live.value.notice != null)
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun `half a second later it is a tap on what is there now`() {
        newStops()
        late(700, place("Send").center)
        assertEquals(null, link())
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun `a finger that leaves the place of Send sends nothing`() {
        newStops()
        val send = place("Send")
        late(50, send.center, send.center.copy(y = send.bottom + 200f))
        assertEquals(null, link())
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun `a touch on Send that Android takes away sends nothing`() {
        newStops()
        val send = place("Send").center
        quietClock()
        comes()
        assertTrue(after(50))
        compose.onRoot().performTouchInput { down(send); cancel() }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(100)
        assertEquals(null, link())
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun `no other button works after it has gone, and the question is not answered`() {
        newStops()
        val own = place("Use yabrp").center
        late(50, own)
        assertEquals(null, link())
        assertTrue("Google Maps still leads", app.driving.yielded.value)
        for (answer in listOf("Accept", "Ignore")) {
            compose.onRoot().performTouchInput { down(place(answer).center); up() }
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue("$answer in the first half second", asked() && live.value.notice != null)
        }
        compose.mainClock.autoAdvance = true
    }

    /** The same place on both pages, which no screen has today. */
    @Test
    fun `where the new page has a button the tap does nothing`() {
        for (covered in listOf(false, true)) {
            var sent = 0
            val finger = yabrp.android.Finger(control = { covered })
            finger.gone(yabrp.android.HandOver().apply { place = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 400f); tap = { sent++ } })
            compose.runOnUiThread { compose.activity.setContent { androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().then(finger.watch)) } }
            compose.waitForIdle()
            compose.onRoot().performTouchInput { down(androidx.compose.ui.geometry.Offset(50f, 50f)); up() }
            assertEquals("no sheet has just opened", 0, sent)
            finger.opening = 1
            compose.onRoot().performTouchInput { down(androidx.compose.ui.geometry.Offset(50f, 50f)); up() }
            assertEquals(if (covered) 0 else 1, sent)
            compose.onRoot().performTouchInput { down(androidx.compose.ui.geometry.Offset(50f, 50f)); up() }
            assertEquals("once", if (covered) 0 else 1, sent)
        }
    }

    @Test
    fun `without a finger the question opens at once`() {
        newStops()
        question()
        compose.waitForIdle()
        assertEquals(true, asked())
    }
}
