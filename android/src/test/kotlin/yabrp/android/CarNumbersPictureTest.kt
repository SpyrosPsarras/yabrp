package yabrp.android

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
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
import yabrp.shared.api.ShownReply
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarFacts
import yabrp.shared.car.CarSettings
import yabrp.shared.car.Learned
import java.io.File

/** The consumption and the battery on the page of the car, as a user goes through them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w390dp-h1000dp-xhdpi")
class CarNumbersPictureTest {
    /** An empty screen, which the manifest of the app does not have. */
    @get:Rule(order = 0) val empty = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }
    @get:Rule(order = 1) val app = createAndroidComposeRule<ComponentActivity>()
    private val golf = VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019", CarFacts(190.0, 32.0, 35.8))
    private var shown = ShownReply(197.0, 30.0, 145.0, false, 193.0, "The 19 kWh/100 km of the profile fits as well.")
    private val server = TinyServer { asked ->
        when {
            "/settings" in asked.line -> 200 to asked.body
            "/shown" in asked.line -> 200 to Json.encodeToString(shown)
            else -> 200 to Json.encodeToString(listOf(golf))
        }
    }
    private val saved = mutableMapOf("server" to server.url, "vehicle" to Json.encodeToString(golf))
    private val store = object : Store {
        override fun get(name: String) = saved[name]
        override fun set(name: String, value: String?) { if (value == null) saved -= name else saved[name] = value }
    }
    private val model = Model(store, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), { MapKey.NONE }, { null }, { listOf(it) }, { 1_798_000_000_000 })

    @After fun stop() = server.close()

    private fun picture(name: String) {
        app.waitForIdle()
        val view = app.activity.window.decorView
        app.runOnUiThread {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/pictures").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun open(dark: Boolean) = app.setContent {
        val state by model.state.collectAsState()
        YabrpTheme(dark) {
            Column(Modifier.fillMaxSize().background(LocalColours.current.panel).verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp)) { CarNumbers(state, model) }
        }
    }

    @Test
    fun `automatic, undo, manual and the default again`() {
        model.changeCar { copy(learned = Learned(201.0, 0.08, 243.0, 3, changedMs - 1_000_000_000, changedMs, before = Learned(196.0, 0.1, 150.0, 2, changedMs - 1_000_000_000, 0))) }
        open(dark = true)
        app.onNodeWithText("20.1 kWh/100 km").assertExists()
        picture("car-numbers-automatic-dark")
        app.onNodeWithText("Undo last drive").performScrollTo().performClick()
        app.onNodeWithText("19.6 kWh/100 km").assertExists()
        app.onNodeWithText("Manual").performClick()
        picture("car-numbers-manual-dark")
        assertEquals(196.0, model.state.value.car.values().referenceWhPerKm!!, 0.0)
        app.onNodeWithText("Back to 19 kWh/100 km").performScrollTo().performClick()
        assertEquals(190.0, model.state.value.car.values().referenceWhPerKm!!, 0.0)
    }

    @Test
    fun `an average that fits to the profile changes nothing`() {
        open(dark = false)
        picture("car-numbers-default-light")
        app.onNodeWithText("What your car shows").performScrollTo().performClick()
        app.onAllNodes(hasSetTextAction())[0].performTextInput("155")
        app.onNodeWithText("Work it out").performScrollTo().performClick()
        app.waitUntil(10_000) { app.onAllNodesWithText("OK").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(app.onAllNodesWithText("Use", substring = true).fetchSemanticsNodes().isEmpty())
        assertEquals(155.0, Json.decodeFromString<yabrp.shared.api.ShownAverage>(server.asked.last { "/shown" in it.line }.body).whPerKm, 0.0)
        picture("car-numbers-shown-light")
        app.onNodeWithText("OK").performScrollTo().performClick()
        assertEquals(CarSettings().values(), model.state.value.car.values())
    }

    @Test
    fun `an average that does not fit can be used`() {
        shown = ShownReply(250.0, 24.0, 160.0, true, 228.0, "So your car differs from the 19 kWh/100 km of the profile.")
        open(dark = false)
        app.onNodeWithText("What your car shows").performScrollTo().performClick()
        app.onAllNodes(hasSetTextAction())[0].performTextInput("19,0")
        app.onNodeWithText("Work it out").performScrollTo().performClick()
        app.waitUntil(10_000) { app.onAllNodesWithText("Use 22.8 kWh/100 km").fetchSemanticsNodes().isNotEmpty() }
        app.onNodeWithText("Use 22.8 kWh/100 km").performScrollTo().performClick()
        assertEquals(228.0, model.state.value.car.values().referenceWhPerKm!!, 0.0)
    }
}
