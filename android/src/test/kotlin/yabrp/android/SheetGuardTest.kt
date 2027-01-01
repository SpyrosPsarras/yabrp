package yabrp.android

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A sheet that opens by itself can come just under a finger that was meant for something else. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w360dp-h640dp-xhdpi")
class SheetGuardTest {
    @get:Rule(order = 0) val empty = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }
    @get:Rule(order = 1) val app = createAndroidComposeRule<ComponentActivity>()

    private var taps = 0

    private var page by mutableStateOf(SheetPage("drive", head = { Text("On the way") }, summary = { Text("12 km") }))

    /** The drive page first, and then the question comes. */
    private fun show(byItself: Boolean) {
        app.setContent { YabrpTheme(true) { MapWithSheet(page, buttons = {}) { _, _ -> Text("map") } } }
        app.waitForIdle()
        app.mainClock.autoAdvance = false
        page = SheetPage("question", byItself = byItself, head = { Text("Arrive with only 8%") }, summary = { WideButton("Ignore") { taps++ } })
        Snapshot.sendApplyNotifications()
        // A few frames, far from half a second, for the sheet to find its height.
        repeat(5) { app.mainClock.advanceTimeByFrame() }
    }

    @Test
    fun `a sheet that came by itself takes no tap in its first half second`() {
        show(byItself = true)
        app.onNodeWithText("Ignore").performClick()
        assertEquals(0, taps)
        app.mainClock.advanceTimeBy(600)
        app.onNodeWithText("Ignore").performClick()
        assertEquals(1, taps)
    }

    @Test
    fun `a sheet that the driver opened takes the first tap`() {
        show(byItself = false)
        app.onNodeWithText("Ignore").performClick()
        assertEquals(1, taps)
    }
}
