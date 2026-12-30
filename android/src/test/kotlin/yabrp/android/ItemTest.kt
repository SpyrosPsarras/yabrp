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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The stops of the drive sheet with the largest text: names wrap between words, and the time beside them gives way first. The font here
 * is narrower than on the emulated phone, so the screen is too.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w300dp-h800dp-xhdpi", fontScale = 2.0f)
class ItemTest {
    @get:Rule(order = 0) val empty = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }
    @get:Rule(order = 1) val app = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `no word breaks in the middle with the largest text`() {
        app.setContent {
            YabrpTheme(true) {
                Column(Modifier.padding(16.dp)) {
                    ListBox(listOf(
                        { Item(R.drawable.ic_zap, "Charger 137", value = "23:12", second = "10% to 15% · 3 min") {} },
                        { Item(R.drawable.ic_map_pin, "Shopping", value = "23:22", second = "8%") {} },
                    ))
                }
            }
        }
        for (words in listOf("Charger 137", "10% to 15% · 3 min", "Shopping", "8%")) {
            val node = app.onNodeWithText(words, useUnmergedTree = true).fetchSemanticsNode()
            val layout = mutableListOf<TextLayoutResult>().apply { node.config[SemanticsActions.GetTextLayoutResult].action!!(this) }.single()
            var start = 0
            for (word in words.split(' ')) {
                val at = words.indexOf(word, start).also { start = it + word.length }
                assertEquals("\"$word\" of \"$words\" on one line", layout.getLineForOffset(at), layout.getLineForOffset(at + word.length - 1))
            }
        }
        app.onNodeWithText("23:12", useUnmergedTree = true).assertIsDisplayed()
        app.onNodeWithText("23:22", useUnmergedTree = true).assertIsDisplayed()
    }
}
