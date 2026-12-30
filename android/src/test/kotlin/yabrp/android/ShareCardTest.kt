package yabrp.android

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The choice after Share and the card while Google Maps leads, on a narrow phone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w360dp-h740dp-xhdpi")
class ShareCardTest {
    @get:Rule(order = 0) val sketch = SketchMap()
    @get:Rule(order = 1) val app = createAndroidComposeRule<MainActivity>()

    private fun picture(name: String) {
        app.waitForIdle()
        val view = app.activity.window.decorView
        app.runOnUiThread {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/pictures").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun looks(name: String) {
        val sent = mutableListOf<Boolean>()
        app.runOnUiThread {
            app.activity.setContent {
                YabrpTheme(true) {
                    Column(Modifier.fillMaxSize().background(LocalColours.current.control).padding(8.dp), Arrangement.spacedBy(8.dp)) {
                        OtherLeads(google = true, stale = false, {}, {}, {})
                        OtherLeads(google = true, stale = true, {}, {}, {})
                        ShareCard(listOf(Way("Google Maps", "First 10 of 12 stops") {}), canLink = true, busy = false, problem = null) { sent += it }
                    }
                }
            }
        }
        picture(name)
        app.onNodeWithText("Google Maps").assertIsDisplayed()
        // The first one is on the card above.
        val send = app.onAllNodesWithText("Send").onLast()
        send.assertIsDisplayed().performClick()
        app.onNodeWithText("With plan link").assertIsOff().performClick()
        send.performClick()
        assertEquals("the address of the server goes only with the switch on", listOf(false, true), sent)
    }

    @Test fun `with normal letters`() = looks("62-share")

    @Test @Config(fontScale = 2f)
    fun `with the largest letters`() = looks("62-share-large")

    private fun demo(name: String) {
        app.runOnUiThread {
            app.activity.setContent {
                YabrpTheme(true) { Column(Modifier.fillMaxSize().background(LocalColours.current.panel).padding(16.dp), Arrangement.spacedBy(12.dp)) { yabrp.android.drive.DemoChoice(yabrp.android.drive.DemoKind.MORE_USE, 20, {}, {}) } }
            }
        }
        picture(name)
        for (text in listOf("Battery", "+25% use", "Pace", "100x")) app.onNodeWithText(text).assertIsDisplayed()
    }

    @Test fun `the demo has a row for the battery and one for the pace`() = demo("64-demo")

    @Test @Config(fontScale = 2f)
    fun `also with the largest letters`() = demo("64-demo-large")
}
