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
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.shared.api.CarNumbers
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarFacts
import yabrp.shared.plan.VehiclePlug
import java.io.File

/** The page of an own car on a narrow phone, with normal and with the largest text. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w320dp-h900dp-xhdpi")
class OwnCarPictureTest {
    @get:Rule(order = 0) val empty = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }
    @get:Rule(order = 1) val app = createAndroidComposeRule<ComponentActivity>()
    private val numbers = CarNumbers("Volkswagen e-Golf 2019", 32.0, 35.8, 190.0, 1615.0, 7.2, 40.0, setOf(VehiclePlug.TYPE2, VehiclePlug.CCS2))
    private val golf = VehicleSummary("vw-e-golf-2019", numbers.name, CarFacts(190.0, 32.0, 35.8), numbers)
    private val server = TinyServer { 200 to Json.encodeToString(listOf(golf)) }
    private val saved = mutableMapOf("server" to server.url, "vehicle" to Json.encodeToString(golf))
    private val store = object : Store {
        override fun get(name: String) = saved[name]
        override fun set(name: String, value: String?) { if (value == null) saved -= name else saved[name] = value }
    }
    private val model = Model(store, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), { MapKey.NONE }, { null }, { listOf(it) }, { 1_798_000_000_000 })

    @Before fun answers() = app.registerIdlingResource(NoCalls)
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

    /** Whole, and inside the screen. */
    private fun SemanticsNodeInteraction.fits() {
        val width = app.onRoot().fetchSemanticsNode().size.width
        val bounds = performScrollTo().fetchSemanticsNode().boundsInRoot
        assertTrue("$bounds in $width", bounds.left >= 0f && bounds.right <= width + 0.5f && bounds.width > 0f)
    }

    private fun walk(name: String) {
        app.setContent {
            val state by model.state.collectAsState()
            YabrpTheme(true) {
                Column(Modifier.fillMaxSize().background(LocalColours.current.panel).verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp)) {
                    OwnCar(state, model, OwnCarStart.CHOSEN, {}, {})
                }
            }
        }
        app.onNodeWithText("My Volkswagen e-Golf 2019").assertExists()
        app.onNodeWithContentDescription("Consumption at 110 km/h in kWh per 100 km").fits()
        app.onNodeWithContentDescription("About these numbers").fits()
        for (text in listOf("Type 2", "CCS", "CHAdeMO", "Save", "Start empty")) app.onNodeWithText(text).fits()
        picture("own-car-$name")
        app.onNodeWithContentDescription("About these numbers").performClick()
        app.onNodeWithText("yabrp guesses", substring = true).fits()
        picture("own-car-$name-info")
    }

    @Test fun `the page fits with normal text`() = walk("320")

    @Test @Config(fontScale = 2.0f)
    fun `the page fits with the largest text`() = walk("320-largest")
}
