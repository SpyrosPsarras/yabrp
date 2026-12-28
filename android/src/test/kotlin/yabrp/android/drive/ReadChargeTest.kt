package yabrp.android.drive

import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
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
import yabrp.android.obd.StopReason

/** The question at a DC charge, on a narrow phone with normal and with the largest text. */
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
}
