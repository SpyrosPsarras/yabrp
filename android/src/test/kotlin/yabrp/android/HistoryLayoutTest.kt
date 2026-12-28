package yabrp.android

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertFalse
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
import yabrp.android.drive.ChargeRecord
import yabrp.android.drive.DrivePoint
import yabrp.android.drive.DriveRecord
import yabrp.shared.car.CarSettings
import yabrp.shared.car.ChargeLearned
import java.io.File

/** A drive and the charging speed on a narrow phone: short texts, and nothing on top of its neighbour, also with the largest text. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w360dp-h2000dp-xhdpi")
class HistoryLayoutTest {
    @get:Rule(order = 0) val empty = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }
    @get:Rule(order = 1) val app = createAndroidComposeRule<ComponentActivity>()
    private val store = object : Store {
        override fun get(name: String): String? = null
        override fun set(name: String, value: String?) {}
    }
    private val model = Model(store, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), { MapKey.NONE }, { null }, { listOf(it) }, { 1_798_000_000_000 })

    private val record = DriveRecord(
        1_798_000_000_000, 1_798_009_000_000, "Oslo sentrum, Oslo", "Lillehammer skysstasjon, Lillehammer", 182_000.0, 90.0, 31.0,
        listOf(ChargeRecord("Charger A with a long name of the network", 12.0, 80.0, 1_798_004_000_000, 1_798_005_800_000)), 32.0, live = true,
        points = (0..20).map { DrivePoint(1_798_000_000_000 + it * 400_000L, it * 9_100.0, 90.0 - it * 2.9, expected = 90.0 - it * 2.8) },
    )

    private fun show(content: @Composable ColumnScope.() -> Unit) = app.setContent {
        YabrpTheme(true) { Column(Modifier.fillMaxSize().background(LocalColours.current.panel).verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp)) { content() } }
    }

    /** Every text and every described leaf stays on the screen and off its neighbours. */
    private fun fits(name: String) {
        app.waitForIdle()
        val width = app.onRoot().fetchSemanticsNode().boundsInRoot.width
        val leaves = app.onAllNodes(SemanticsMatcher("text or description") { it.children.isEmpty() && (SemanticsProperties.Text in it.config || SemanticsProperties.ContentDescription in it.config) }, useUnmergedTree = true)
            .fetchSemanticsNodes()
        assertTrue("${leaves.size} leaves", leaves.size > 20)
        for (leaf in leaves) assertTrue("${leaf.config} is off the screen: ${leaf.boundsInRoot}", leaf.boundsInRoot.left >= 0 && leaf.boundsInRoot.right <= width + 1)
        for (a in leaves) for (b in leaves) if (a.id < b.id) assertFalse("${a.config} on ${b.config}", a.boundsInRoot.overlaps(b.boundsInRoot))
        val view = app.activity.window.decorView
        app.runOnUiThread {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/pictures").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun pages(name: String) {
        show {
            OneDrive(record) {}
            ChargeSpeed(CarSettings(charge = ChargeLearned(0.96, 0.05, 3, 1_797_000_000_000, 1_798_000_000_000, 0.93)), model)
            InfoHeading("Replan while driving", "When the next stop gets too low, yabrp asks before it plans again.")
            Segments("Replan while driving", listOf(false to "Ask me", true to "By itself"), false) {}
        }
        app.onNodeWithText("−2%").assertExists()
        app.onNodeWithText("96%").assertExists()
        // The explanation waits behind its button, and a screen reader hears it anyway.
        app.onNodeWithContentDescription("Charging speed. Learned from 3 charges", substring = true).assertExists()
        assertTrue(app.onAllNodes(SemanticsMatcher("explanation") { node -> node.config.getOrElseNullable(SemanticsProperties.Text) { null }.orEmpty().any { "Learned from" in it.text } }).fetchSemanticsNodes().isEmpty())
        fits("$name-closed")
        app.onNodeWithContentDescription("About Charging speed").performClick()
        app.onNodeWithText("Learned from 3 charges", substring = true).assertExists()
        fits("$name-open")
    }

    @Test fun `normal text`() = pages("history-360")

    @Test @Config(fontScale = 2.0f)
    fun `the largest text`() = pages("history-360-largest")
}
