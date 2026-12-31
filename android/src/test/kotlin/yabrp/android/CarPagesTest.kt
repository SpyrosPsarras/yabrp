package yabrp.android

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.shared.api.VehicleSummary
import java.io.File

/** The cars in steps and with the search, with the real catalogue. Every step leaves a picture in build/pictures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w390dp-h844dp-xhdpi")
class CarPagesTest {
    @get:Rule(order = 0) val sketch = SketchMap()
    @get:Rule(order = 1) val app = createAndroidComposeRule<MainActivity>()
    private val mine = E_GOLF.copy(id = "own-1", name = "Our Golf", own = true, kind = null)
    private var cars: List<VehicleSummary> = listOf(mine) + REAL_CARS
    private val server = TinyServer { asked -> 200 to if ("/settings" in asked.line) asked.body else Json.encodeToString(cars) }
    private val saved = mutableMapOf("server" to server.url, "vehicle" to Json.encodeToString(E_GOLF), "cars used" to """["vw-e-golf-2019","tesla-model-3-long-range-2024","gone"]""")
    private val store = object : Store {
        override fun get(name: String) = saved[name]
        override fun set(name: String, value: String?) { if (value == null) saved -= name else saved[name] = value }
    }
    private val model by lazy { Model(store, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), { MapKey.NONE }, { null }, { listOf(it) }, { 1_798_000_000_000 }) }
    private val pages = PageStack(listOf("SETTINGS 0", "VEHICLE 0"))
    private var name = "cars-390-dark"

    @Before fun answers() = app.registerIdlingResource(NoCalls)
    @After fun stop() = server.close()

    private fun open(dark: Boolean = true) {
        app.runOnUiThread {
            model.loadCars()
            app.activity.setContent { val state by model.state.collectAsState(); YabrpTheme(dark) { Pages(pages, state, model) } }
        }
        app.waitForIdle()
        app.runOnUiThread { pages.open(Page.CARS) }
        app.waitForIdle()
    }

    private fun picture(step: String) {
        app.waitForIdle()
        val view = app.activity.window.decorView
        app.runOnUiThread {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/pictures").apply { mkdirs() }.resolve("$name-$step.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun row(text: String) = app.onNodeWithText(text)
    private fun field() = app.onNode(hasSetTextAction())
    private fun back() { app.runOnUiThread { app.activity.onBackPressedDispatcher.onBackPressed() }; app.waitForIdle() }

    private fun walk(dark: Boolean = true) {
        open(dark)
        picture("1-makes")
        row("Volkswagen").performScrollTo().performClick()
        picture("2-models")
        row("ID.3").performScrollTo().performClick()
        picture("3-versions")
        back()
        back()
        row("Mercedes-Benz").performScrollTo().performClick()
        picture("2b-mercedes")
        row("EQS").performScrollTo().performClick()
        picture("3b-eqs")
        back()
        back()
        field().performTextInput("id4")
        picture("4-search")
        assertTrue(app.onAllNodesWithText("Makes").fetchSemanticsNodes().isEmpty())
        field().performTextClearance()
        field().performTextInput("quattroporte")
        row("No such car").assertIsDisplayed()
        row("New own car").assertIsDisplayed()
        picture("5-none")
        // Back leaves the search, and only then the page.
        back()
        assertEquals(Page.CARS, pages.top)
        row("Makes").assertExists()
        back()
        assertEquals(Page.VEHICLE, pages.top)
    }

    @Test fun `the steps, dark`() = walk()

    @Test fun `the steps, by day`() { name = "cars-390-light"; walk(dark = false) }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2f)
    fun `the steps with the largest text`() { name = "cars-360-largest"; walk() }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `the steps in landscape`() { name = "cars-land"; walk() }

    /** The keyboard of the emulated phone in landscape leaves 133 dp. */
    private fun typeOnALowScreen(first: Boolean) {
        name = "keyboard-" + name
        var closed = 0
        val keyboard = object : SoftwareKeyboardController {
            override fun show() = Unit
            override fun hide() { closed++ }
        }
        if (first) saved -= "vehicle" else pages.open(Page.CARS)
        app.runOnUiThread { model.loadCars(); app.activity.setContent { val state by model.state.collectAsState(); CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard) { YabrpTheme(true) { if (first) FirstCarScreen(state, model) else Pages(pages, state, model) } } } }
        app.waitForIdle()
        field().performClick()
        app.activity.keyboard(202)
        field().assertIsFocused()
        field().performTextInput("id")
        field().performTextInput("4")
        app.waitForIdle()
        picture(if (first) "first" else "settings")
        field().assertIsFocused()
        for (found in CarIndex(cars).find("id4").take(2)) {
            val box = row(found.place()!!.run { "$make $model $version" }).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$found $box", box.top >= 24.dp && box.bottom <= (360 - 202).dp)
        }
        // The key of the keyboard closes it, and the title is there again.
        field().performImeAction()
        assertEquals("the app closes the keyboard itself", 1, closed)
        app.activity.keyboard(0)
        app.waitForIdle()
        row(if (first) "Choose your car" else "Choose car").assertIsDisplayed()
        assertEquals("id4", field().fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text)
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `two results are above the keyboard in landscape`() { name = "800x360"; typeOnALowScreen(first = false) }

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi", fontScale = 2f)
    fun `two results are above the keyboard in landscape with the largest text`() { name = "800x360-largest"; typeOnALowScreen(first = false) }

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi", fontScale = 2f)
    fun `two results are above the keyboard on the first start`() { name = "800x360-largest"; typeOnALowScreen(first = true) }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `two results are above the keyboard on a small phone in landscape`() { name = "640x360"; typeOnALowScreen(first = false) }

    @Test
    fun `cars that were used are on top, also after another choice, and a deleted one is gone`() {
        open()
        assertEquals(listOf("vw-e-golf-2019", "tesla-model-3-long-range-2024", "gone"), model.state.value.usedCars)
        row("Tesla Model 3 Long Range").assertIsDisplayed()
        row("Our Golf").assertIsDisplayed()
        row("Rimac Nevera").performScrollTo().performClick()
        app.waitForIdle()
        assertEquals("a make with one car is that car", "rimac-nevera-2023", model.state.value.vehicle?.id)
        assertEquals("back at the car after a choice", Page.VEHICLE, pages.top)
        assertEquals("rimac-nevera-2023", model.state.value.usedCars.first())
        assertTrue("tesla-model-3-long-range-2024" in saved["cars used"]!!)
    }

    @Test
    fun `the makes stand where they were after Back, and a new step starts at its top`() {
        open()
        row("Tesla").performScrollTo()
        val was = row("Tesla").getUnclippedBoundsInRoot().top
        row("Tesla").performClick()
        row("Model Y").performClick()
        back()
        back()
        assertEquals(was, row("Tesla").getUnclippedBoundsInRoot().top)
        row("Mercedes-Benz").performScrollTo().performClick()
        row("EQA").assertIsDisplayed()
        back()
        back()
        app.runOnUiThread { pages.open(Page.CARS) }
        row("Your cars").assertIsDisplayed()
    }

    @Test
    fun `a screen reader hears what the numbers are`() {
        open()
        val index = CarIndex(REAL_CARS)
        val models = index.models("Audi").single { it.text == "Q4 e-tron" }.cars.size
        app.onNodeWithContentDescription("Audi, ${index.makes.single { it.text == "Audi" }.cars.size} cars").performScrollTo().performClick()
        app.onNodeWithContentDescription("Q4 e-tron, $models cars").performClick()
        for (label in listOf("Usable battery", "Fastest charging")) assertTrue(label, app.onAllNodes(androidx.compose.ui.test.hasContentDescription(label, substring = true)).fetchSemanticsNodes().size >= models)
        app.onNodeWithContentDescription("Search a car").assertIsDisplayed()
    }

    @Test
    fun `the first start has the same steps, and an own car`() {
        saved -= "vehicle"
        saved -= "cars used"
        name = "cars-first"
        app.runOnUiThread {
            model.loadCars()
            app.activity.setContent { val state by model.state.collectAsState(); YabrpTheme(true) { FirstCarScreen(state, model) } }
        }
        picture("1-makes")
        row("New own car").performScrollTo().performClick()
        row("Own car").assertIsDisplayed()
        back()
        field().performTextInput("model")
        field().performTextInput("3")
        picture("2-search")
        row("Tesla Model 3 Performance").performClick()
        app.waitForIdle()
        assertEquals("tesla-model-3-performance-2024", model.state.value.vehicle?.id)
        assertEquals(Screen.HOME, model.state.value.screen)
    }

    @Test
    fun `an older server without makes, and 411 cars, open at once`() {
        cars = REAL_CARS.map { it.copy(kind = null) } + (1..158).map { VehicleSummary("m$it", "Make${it % 40} Model $it 2020") }
        app.runOnUiThread {
            model.loadCars()
            app.activity.setContent { val state by model.state.collectAsState(); YabrpTheme(true) { Pages(pages, state, model) } }
        }
        app.waitForIdle()
        val times = (1..6).map {
            val started = System.nanoTime()
            app.runOnUiThread { pages.open(Page.CARS) }
            app.waitForIdle()
            val took = (System.nanoTime() - started) / 1_000_000
            app.runOnUiThread { pages.back() }
            app.waitForIdle()
            took
        }
        println("OPEN ${cars.size} cars: $times ms")
        app.runOnUiThread { pages.open(Page.CARS) }
        row("Mercedes-Benz").performScrollTo().performClick()
        row("EQS 53 AMG").assertExists()
    }
}
