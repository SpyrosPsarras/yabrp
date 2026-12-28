package yabrp.android.drive

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.android.MainActivity
import yabrp.android.TestApp
import yabrp.android.YabrpTheme
import yabrp.android.obd.Dongle
import yabrp.android.obd.DongleState
import yabrp.android.obd.StopReason

/** The question at a DC charge and the switch to read while charging, on a narrow phone with normal and with the largest text. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w360dp-h640dp-xhdpi")
class ReadChargeTest {
    @get:Rule(order = 0) val sketch = yabrp.android.SketchMap()
    @get:Rule(order = 1) val app = createAndroidComposeRule<MainActivity>()
    private var taps = 0

    private fun fits() {
        app.runOnUiThread { app.activity.setContent { YabrpTheme(dark = false) { ReadCharge { taps++ } } } }
        val width = app.onRoot().getUnclippedBoundsInRoot().right
        // Screen readers get the whole sentence.
        val hint = app.onNodeWithContentDescription(StopReason.FAST_CHARGING.text).assertIsDisplayed().getUnclippedBoundsInRoot()
        val read = app.onNodeWithText("Read").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Read is below the words", read.top >= hint.bottom)
        assertTrue(hint.right <= width && read.right <= width)
        app.onNodeWithText("Read").performClick()
        assertEquals(1, taps)
    }

    @Test fun `normal text`() = fits()

    @Test @Config(fontScale = 2f)
    fun `the largest text`() = fits()

    private fun switchFits() {
        app.runOnUiThread { app.activity.setContent { YabrpTheme(dark = false) { Column { ChargeCard(DongleState.Stopped(StopReason.AC_CHARGING), false, {}, {}) } } } }
        val width = app.onRoot().getUnclippedBoundsInRoot().right
        app.onNodeWithContentDescription(StopReason.AC_CHARGING.text).assertIsDisplayed()
        val line = app.onNodeWithText("Can set off a car alarm.").assertIsDisplayed().getUnclippedBoundsInRoot()
        val switch = app.onNodeWithText("Read battery while charging", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("$line $width", line.right <= width)
        assertTrue("$switch $width", switch.right <= width)
        assertTrue("$line $switch", line.top >= switch.bottom)
        val dongle = app.activity.driving.dongle
        dongle.readWhileCharging(false)
        app.onNodeWithText("Read battery while charging").assertIsOff().performClick().assertIsOn()
        assertTrue(dongle.readWhileCharging.value)
        dongle.readWhileCharging(false)
    }

    @Test fun `the switch with normal text`() = switchFits()

    @Test @Config(fontScale = 2f)
    fun `the switch with the largest text`() = switchFits()

    @Test
    fun `the switch is off by default and kept over a restart`() {
        // A new Dongle reads its settings again, as after a restart of the app.
        fun restart(): Dongle {
            Dongle::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
            return Dongle.of(app.activity)
        }
        assertFalse(restart().readWhileCharging.value)
        restart().readWhileCharging(true)
        assertTrue(restart().readWhileCharging.value)
        restart().readWhileCharging(false)
        assertFalse(restart().readWhileCharging.value)
    }

    @Test
    fun `after a tap on Read it offers Always once, while that reading lasts`() {
        var always = 0
        var state: DongleState by mutableStateOf(DongleState.Reading)
        app.runOnUiThread { app.activity.setContent { YabrpTheme(dark = false) { Column { ChargeCard(state, true, {}) { always++ } } } } }
        app.onNodeWithContentDescription("Always read the battery while charging").assertIsDisplayed().performClick()
        assertEquals(1, always)
        app.runOnUiThread { state = DongleState.Stopped(StopReason.CAR_OFF) }
        app.onNodeWithText("Always").assertDoesNotExist()
    }
}
