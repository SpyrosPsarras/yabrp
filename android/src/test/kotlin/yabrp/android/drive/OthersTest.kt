package yabrp.android.drive

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.android.MainActivity
import yabrp.android.SketchMap
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.StopForecast
import yabrp.shared.plan.Correction

/** Near a charger, without a connection: the server never says which others there are. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = DriveApp::class, qualifiers = "w360dp-h640dp-xhdpi")
class OthersTest {
    @get:Rule(order = 0) val sketch = SketchMap()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()
    private val app = RuntimeEnvironment.getApplication() as DriveApp

    @After
    fun end() {
        compose.runOnUiThread { app.driving.end() }
        wait(1.0)
    }

    private fun near() {
        val plan = roadPlan()
        val stop = plan.plan.stops[1]
        val status = LiveStatus(
            utc = 1_000.0, batteryPercent = 50.0, batteryLive = false, batteryAgeS = null, expectedPercent = 50.0, distanceM = 99_500.0, offRoute = false,
            correction = Correction(), stops = listOf(StopForecast(1, stop.kind, stop.name, 500.0, 49.0, 49.0, 10.0, 49.0), StopForecast(2, plan.plan.stops[2].kind, "End", 80_500.0, 40.0, 40.0, 10.0, 40.0)),
            why = null, notices = emptyList(), replan = false, chargeStop = 1,
        )
        compose.runOnUiThread {
            app.model.setLocation(true)
            (app.driving.live.state as MutableStateFlow<DriveState>).value = DriveState(plan, demo = true, status = status, position = at(99.5), speedKmh = 20.0)
            app.model.openNavigation()
        }
        wait(1.0)
        compose.waitForIdle()
    }

    @Test
    fun `without a network Others says so at once`() {
        near()
        compose.runOnUiThread { app.driving.offline.value = true }
        compose.onNodeWithText("Others").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Looking for chargers").assertDoesNotExist()
        compose.onNodeWithText("Skip").assertExists()
        assertEquals("Offline", app.driving.elsewhere.value!!.problem!!.lines().first())
        compose.runOnUiThread { app.driving.offline.value = false }
    }

    @Test
    fun `Skip and a way back stay after Others found nothing`() {
        near()
        compose.onNodeWithText("Others").performClick()
        settle()
        compose.waitForIdle()
        compose.onNodeWithText("Skip").assertExists()
        compose.onNodeWithText("Back").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Others").performClick()
        settle()
        compose.waitForIdle()
        compose.onNodeWithText("Skip").performClick()
        assertEquals("the charger is skipped", 1, app.driving.live.state.value.passed)
    }
}
