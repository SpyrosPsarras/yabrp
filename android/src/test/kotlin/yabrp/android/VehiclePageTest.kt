package yabrp.android

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.android.drive.driving
import yabrp.android.obd.DongleState
import yabrp.android.obd.PairedDongle
import yabrp.android.obd.StopReason
import yabrp.shared.api.CarNumbers
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarFacts
import yabrp.shared.plan.VehiclePlug
import java.io.File

/** The page of the car: the chosen car, then the dongle. All cars are on a page of their own. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w390dp-h844dp-xhdpi")
class VehiclePageTest {
    @get:Rule(order = 0) val sketch = SketchMap()
    @get:Rule(order = 1) val app = createAndroidComposeRule<MainActivity>()
    private val golf = VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019", CarFacts(190.0, 32.0, 35.8), CarNumbers("Volkswagen e-Golf 2019", 32.0, 35.8, 190.0, 1615.0, 7.2, 40.0, setOf(VehiclePlug.CCS2)))
    private val mine = golf.copy(id = "own-1", name = "Our Golf", own = true)
    private var cars = REAL_CARS
    private val server = TinyServer { asked ->
        200 to when {
            "/settings" in asked.line -> asked.body
            asked.line.startsWith("POST /api/v1/vehicles ") -> Json.encodeToString(mine).also { cars = listOf(mine) + cars }
            else -> Json.encodeToString(cars)
        }
    }
    private val saved = mutableMapOf("server" to server.url, "vehicle" to Json.encodeToString(golf))
    private val store = object : Store {
        override fun get(name: String) = saved[name]
        override fun set(name: String, value: String?) { if (value == null) saved -= name else saved[name] = value }
    }
    private val model = Model(store, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), { MapKey.NONE }, { null }, { listOf(it) }, { 1_798_000_000_000 })
    private val pages = PageStack(listOf("SETTINGS 0", "VEHICLE 0"))
    private val dongle get() = app.activity.driving.dongle

    @Before fun answers() = app.registerIdlingResource(NoCalls)
    @After fun stop() { dongle.choose(null); server.close() }

    private fun open() {
        app.runOnUiThread {
            dongle.choose(PairedDongle("vLinker MC", "00:00:00:00:00:01"))
            dongle.show(DongleState.Stopped(StopReason.CAR_OFF))
            model.loadCars()
            app.activity.setContent { val state by model.state.collectAsState(); YabrpTheme(true) { Pages(pages, state, model) } }
        }
        app.waitForIdle()
    }

    private fun picture(name: String) {
        app.waitForIdle()
        val view = app.activity.window.decorView
        app.runOnUiThread {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/pictures").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun touch(what: TouchInjectionScope.() -> Unit) { app.onRoot().performTouchInput(what); app.waitForIdle() }
    private val TouchInjectionScope.low get() = Offset(centerX, height * 0.85f)
    private val TouchInjectionScope.high get() = Offset(centerX, height * 0.3f)
    private fun theSwitch() = app.onNodeWithText("Read battery while charging")

    @Test
    fun `the row of the dongle opens its page, with the switch in sight`() {
        open()
        picture("60-vehicle")
        app.onNodeWithText(golf.name).assertIsDisplayed()
        app.onNodeWithText("Car off", useUnmergedTree = true).assertIsDisplayed()
        app.onNodeWithText("Dongle").performClick()
        theSwitch().assertIsDisplayed()
        picture("65-dongle")
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp-xhdpi", fontScale = 2f)
    fun `the numbers of the car and the page of the dongle with the largest text on a narrow phone`() {
        open()
        picture("60-vehicle-large")
        app.onNodeWithText("190 Wh/km").performScrollTo()
        picture("60-vehicle-large-numbers")
        val number = app.onNodeWithText("190 Wh/km").getUnclippedBoundsInRoot()
        assertTrue("on one line: $number", number.bottom - number.top < 60.dp)
        app.onNodeWithText("Dongle").performScrollTo().performClick()
        theSwitch().assertIsDisplayed()
        picture("65-dongle-large")
    }

    @Test
    fun `the page shows the choice wherever it was made, and only Remove with a yes ends it`() {
        open()
        app.onNodeWithText("Dongle").performClick()
        // As the first tap beside the old "Try now": it asks.
        app.onNodeWithText("Remove").performScrollTo().performClick()
        app.waitForIdle()
        assertEquals("vLinker MC", dongle.chosen)
        app.onNodeWithText("Remove vLinker MC from yabrp?").assertIsDisplayed()
        picture("66-dongle-remove")
        app.onNodeWithText("Keep").performClick()
        for (reason in StopReason.entries) {
            app.runOnUiThread { dongle.show(DongleState.Stopped(reason)) }
            app.waitForIdle()
            app.onNodeWithText("vLinker MC").assertIsDisplayed()
        }
        app.onNodeWithText("Remove").performScrollTo().performClick()
        app.onNodeWithText("Remove").performScrollTo().performClick()
        app.waitForIdle()
        assertEquals(null, dongle.chosen)
        app.onNodeWithText("Allow Bluetooth").assertIsDisplayed()
        // Chosen elsewhere while the page is open.
        app.runOnUiThread { dongle.choose(PairedDongle("OBDII", "00:00:00:00:00:02")) }
        app.onNodeWithText("OBDII").assertIsDisplayed()
    }

    /** The paired devices of the phone, as Android tells them. */
    private fun paired(vararg names: String) {
        val adapter = org.robolectric.Shadows.shadowOf(app.activity.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        org.robolectric.Shadows.shadowOf(app.activity.application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        adapter.setEnabled(true)
        adapter.setBondedDevices(names.mapIndexed { i, name -> org.robolectric.shadows.ShadowBluetoothDevice.newInstance("00:00:00:00:00:0$i").also { org.robolectric.Shadows.shadowOf(it).setName(name) } }.toSet())
    }

    private fun choose(suffix: String) {
        paired("Car audio", "vLinker MC-IOS", "Watch")
        open()
        app.runOnUiThread { dongle.choose(null) }
        app.onNodeWithText("None", useUnmergedTree = true).assertIsDisplayed()
        app.onNodeWithText("Dongle").performScrollTo().performClick()
        app.onNodeWithText("1234").performScrollTo().assertIsDisplayed()
        picture("67-dongle-none$suffix")
        app.onNodeWithText("Watch").assertDoesNotExist()
        app.onNodeWithText("Other devices").performScrollTo().performClick()
        app.onNodeWithText("vLinker MC-IOS").performScrollTo().assertIsDisplayed()
        // Paired in Android's settings, and back in yabrp.
        paired("Car audio", "Watch", "vLinker MC-Android")
        app.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        app.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        app.onNodeWithText("Tap your dongle").performScrollTo()
        picture("68-dongle-likely$suffix")
        app.onNodeWithText("vLinker MC-Android").performScrollTo().performClick()
        app.waitForIdle()
        assertEquals("vLinker MC-Android", dongle.chosen)
        theSwitch().performScrollTo().assertIsDisplayed()
        // Android forgets it. yabrp does not.
        paired("Car audio")
        app.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        app.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        app.onNodeWithText("Not paired any more").performScrollTo().assertIsDisplayed()
        assertEquals("vLinker MC-Android", dongle.chosen)
        picture("69-dongle-unpaired$suffix")
    }

    @Test fun `none paired, then one tap on the likely one, and a pairing that Android forgot`() = choose("")

    @Test
    @Config(qualifiers = "w360dp-h740dp-xhdpi", fontScale = 2f)
    fun `the way to a dongle with the largest text on a narrow phone`() = choose("-large")

    @Test
    fun `a tap chooses a car and goes back to its page`() {
        open()
        app.onNodeWithText(golf.name).performClick()
        picture("61-cars")
        app.onNodeWithText("Volvo").performScrollTo().performClick()
        app.onNodeWithText("EX30").performClick()
        app.onNodeWithText("Twin Motor").performClick()
        app.waitForIdle()
        assertEquals("volvo-ex30-twin-motor-2023", model.state.value.vehicle?.id)
        assertEquals(Page.VEHICLE, pages.top)
        app.onNodeWithText("Volvo EX30 Twin Motor 2023 to 2025").assertIsDisplayed()
        app.onNodeWithText("Dongle").assertIsDisplayed()
    }

    @Test
    fun `a new own car is on the page of the car after Save`() {
        open()
        app.onNodeWithText(golf.name).performClick()
        app.onNodeWithText("New own car").performScrollTo().performClick()
        app.onNodeWithText("Save").performScrollTo().performClick()
        app.waitForIdle()
        assertEquals(Page.VEHICLE, pages.top)
        app.onNodeWithText("Our Golf").assertIsDisplayed().performClick()
        app.onNodeWithText("Change Our Golf").assertIsDisplayed()
    }

    private fun neverChooses(swipe: TouchInjectionScope.() -> Unit) {
        open()
        app.onNodeWithText(golf.name).performClick()
        app.waitForIdle()
        repeat(8) { touch(swipe) }
        assertEquals(golf.id, model.state.value.vehicle?.id)
        assertEquals(Page.CARS, pages.top)
    }

    @Test fun `a fast swipe never chooses a car`() = neverChooses { swipe(low, high, 60) }

    @Test
    fun `a second swipe while the list still moves never chooses a car`() = neverChooses { swipe(low, high, 60); advanceEventTime(30); swipe(low, high, 60) }

    /** A phone that is busy can tell the app only where the finger came down and where it left. */
    @Test
    fun `a swipe without a step in between never chooses a car`() = neverChooses { down(low); advanceEventTime(120); updatePointerTo(0, high); up() }
}
