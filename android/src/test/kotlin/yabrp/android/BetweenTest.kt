package yabrp.android

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Two buttons side by side, as "Add stop" and "Reverse" on Your trip. With the largest text each one stays whole. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w320dp-h640dp-xhdpi", fontScale = 2.0f)
class BetweenTest {
    @get:Rule(order = 0) val empty = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }
    @get:Rule(order = 1) val app = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `add stop and reverse stay whole with the largest text`() {
        app.setContent {
            YabrpTheme(true) {
                Column(Modifier.padding(16.dp)) {
                    Between {
                        PlainButton(R.drawable.ic_add, "Add stop") {}
                        PlainButton(R.drawable.ic_arrow_up_down, "Reverse") {}
                    }
                }
            }
        }
        for (words in listOf("Add stop", "Reverse")) {
            val node = app.onNodeWithText(words, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
            val layout = mutableListOf<TextLayoutResult>().apply { node.config[SemanticsActions.GetTextLayoutResult].action!!(this) }.single()
            assertEquals("\"$words\" on one line", 1, layout.lineCount)
            assertTrue("\"$words\" is wider than its place", layout.size.width <= node.boundsInRoot.width + 1)
        }
    }
}
