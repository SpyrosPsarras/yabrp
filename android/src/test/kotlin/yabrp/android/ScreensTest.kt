package yabrp.android

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.IdlingResource
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.android.drive.DemoKind
import yabrp.android.drive.DriveState
import yabrp.android.drive.LOCATION_ASK
import yabrp.android.drive.atCharger
import yabrp.android.drive.driving
import yabrp.android.drive.roadPlan
import yabrp.shared.api.PlanResponse
import yabrp.shared.plan.Amenity
import yabrp.shared.plan.BatteryPoint
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.ChargeStops
import yabrp.shared.plan.NearbyCharger
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.plan.PlanFerry
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.PlanTotals
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.sin

private fun charger(name: String, network: String, kw: Double) = PlanCharger(name, name, network, VehiclePlug.CCS2, kw, "© OpenStreetMap contributors, ODbL 1.0")
private val NORTH = listOf(
    PlanStop(StopKind.ORIGIN, "Oslo", 59.91, 10.74, 0.0, 0.0, null, 90.0),
    PlanStop(StopKind.CHARGER, "Stange", 60.63, 11.27, 105_000.0, 68.0, 35.0, 75.0, 21.0, charger = charger("Stange", "Mer", 150.0).copy(near = listOf(Amenity("food", 40), Amenity("toilets", 120), Amenity("shop", 260), Amenity("playground", 380)))),
    PlanStop(StopKind.CHARGER, "Åkrestrømmen", 61.69, 11.21, 139_000.0, 109.0, 13.0, 75.0, 33.0, charger = charger("Åkrestrømmen", "Kople", 75.0)),
    PlanStop(StopKind.CHARGER, "Kvikne", 62.57, 10.32, 123_000.0, 104.0, 15.0, 60.0, 24.0, charger = charger("Kvikne", "Recharge", 50.0)),
    PlanStop(StopKind.DESTINATION, "Trondheim", 63.43, 10.39, 122_000.0, 101.0, 12.0, null),
)

/** A made-up winding road through the stops. */
private fun road(stops: List<PlanStop>) = stops.zipWithNext().flatMap { (a, b) ->
    (0..40).map { i -> val part = i / 40.0; (a.lat + (b.lat - a.lat) * part) to (a.lon + (b.lon - a.lon) * part + 0.12 * sin(part * Math.PI * 3) * sin(part * Math.PI)) }
}

fun encode(points: List<Pair<Double, Double>>) = buildString {
    fun add(value: Int) {
        var left = if (value < 0) (value shl 1).inv() else value shl 1
        while (left >= 0x20) { append(((left and 0x1f or 0x20) + 63).toChar()); left = left shr 5 }
        append((left + 63).toChar())
    }
    var lat = 0
    var lon = 0
    points.forEach { (y, x) ->
        val a = Math.round(y * 1e5).toInt()
        val b = Math.round(x * 1e5).toInt()
        add(a - lat); add(b - lon)
        lat = a; lon = b
    }
}

private fun battery(stops: List<PlanStop>): List<BatteryPoint> {
    var passed = 0.0
    return stops.flatMap { stop -> passed += stop.distanceM; listOfNotNull(stop.arrivalPercent, stop.departurePercent).map { BatteryPoint(passed, it) } }
}

private val GOOD = Plan(
    PlanStatus.OK, stops = NORTH, totals = PlanTotals(489_000.0, 382.0, 78.0, 475.0), polyline = encode(road(NORTH)), battery = battery(NORTH), weatherIncluded = true, sources = listOf("Made-up test data"),
    alternatives = listOf(PlanAlternative(NORTH.filter { it.name != "Kvikne" }, PlanTotals(490_000.0, 390.0, 95.0, 495.0))),
)
/** A long stay at a made-up shopping centre in Hamar, with chargers a short walk away. */
private val NEAR_FAST = charger("Mall fast", "Mer", 135.0).copy(plugs = 2)
private val NEAR_SLOW = PlanCharger("Mall slow", "Mall parking", null, VehiclePlug.TYPE2, 11.0, "Test", plugs = 8)
private val NEAR = listOf(NearbyCharger(NEAR_SLOW, 270), NearbyCharger(NEAR_FAST, 350), NearbyCharger(charger("Mall far", "Ionity", 150.0), 600))
private val STAY_STOPS = listOf(
    NORTH.first(),
    PlanStop(StopKind.STOP, "Hamar", 60.79, 11.08, 125_000.0, 80.0, 28.0, 100.0, chargeMinutes = 21.0, waitMinutes = 55.4, charger = NEAR_FAST, walkM = 350, stayMinutes = 65.0, chargersNear = NEAR),
    NORTH.last().copy(distanceM = 364_000.0, driveMinutes = 290.0, arrivalPercent = 14.0),
)
private val STAY = GOOD.copy(stops = STAY_STOPS, totals = PlanTotals(489_000.0, 370.0, 21.0, 446.4), polyline = encode(road(STAY_STOPS)), battery = battery(STAY_STOPS), alternatives = emptyList())
/** A made-up hotel for the night with a slow charger, up to the 80% of the settings. */
private val LIMIT = STAY.copy(stops = STAY_STOPS.mapIndexed { i, it ->
    if (i == 1) it.copy(
        arrivalPercent = 13.0, departurePercent = 80.0, chargeMinutes = 186.0, waitMinutes = 418.0, stayMinutes = 600.0, walkM = 139,
        charger = NEAR_SLOW.copy(powerKw = 7.2), chargersNear = listOf(NearbyCharger(NEAR_SLOW.copy(powerKw = 7.2), 139)), stayHint = yabrp.shared.plan.StayHint(100.0, 1, 14.0),
    ) else it
})
private val HINT = STAY.copy(stops = STAY_STOPS.mapIndexed { i, it -> if (i == 1) it.copy(charger = null, walkM = null, stayMinutes = null, chargeMinutes = 0.0, waitMinutes = 0.0, departurePercent = 28.0) else it })

/** A place to eat beside the first charger, and the trip after a tap on it. */
private val FOOD = Amenity("food", 120, "Exampletown Kafé", 60.631, 11.271)
private val EAT = GOOD.copy(stops = NORTH.mapIndexed { i, it -> if (i == 1) it.copy(charger = it.charger!!.copy(near = listOf(FOOD, Amenity("toilets", 120)))) else it })
/** Made-up chargers around Hamar, the nearest first as the server would not sort them. */
private val NEAR_HAMAR = listOf(2 to 900.0, 1 to 120.0, 3 to 2400.0).map { (n, m) ->
    val name = listOf("Hamar Torg", "Hamar Lund", "Hamar Nord")[n - 1]
    // Torg stands beside Lund, so it is a dot.
    val north = listOf(0.0079, 0.0081, 0.0216)[n - 1]
    yabrp.shared.api.FoundCharger(PlanCharger("near:$n", name, "Testnett".takeIf { n != 3 }, VehiclePlug.CCS2, 50.0 * n, "Made up", plugs = 2 * n), 60.79 + north, 11.07, 0.0, m)
}

private val EATEN = GOOD.copy(stops = NORTH.mapIndexed { i, it -> if (i == 1) it.copy(kind = StopKind.STOP, name = "Exampletown Kafé", walkM = 120, stayMinutes = 45.0, waitMinutes = 24.0) else it })

/** The best way takes a made-up ferry. One goes around the fjord, and one has another charger in place of one of its three. */
private val WAYS = GOOD.copy(
    stops = NORTH.mapIndexed { i, it -> if (i == 2) it.copy(ferries = listOf(PlanFerry("Northport–Southport", 25.0, 15.0, 9_000.0, 60_000.0, 50.0, 60.0, 61.0, 11.35, 61.1, 11.1))) else it },
    alternatives = listOf(
        PlanAlternative(
            NORTH.map { it.copy(ferries = emptyList()) }.mapIndexed { i, it -> if (i == 2) it.copy(name = "Eastvale", lat = 61.55, lon = 12.6, charger = charger("Eastvale", "Exampletown Energy", 200.0)) else it },
            PlanTotals(540_000.0, 425.0, 80.0, 520.0), "Without ferry", estimated = false,
            polyline = encode(road(NORTH.mapIndexed { i, it -> if (i == 2) it.copy(lat = 61.55, lon = 12.6) else it })),
        ),
        PlanAlternative(
            NORTH.mapIndexed { i, it -> if (i == 3) it.copy(name = "Lakeside", lat = 62.3, lon = 9.6, charger = charger("Lakeside", "Exampletown Energy", 100.0)) else it }, PlanTotals(495_000.0, 392.0, 85.0, 502.0),
        ),
    ),
)

private val BAD = GOOD.copy(status = PlanStatus.INVALID, reason = "No charger within range between km 244 and 489", alternatives = emptyList(),
    stops = NORTH.take(3) + NORTH.last().copy(distanceM = 245_000.0, driveMinutes = 205.0, arrivalPercent = -20.0, validStep = false))

/** A screen is ready when no call to the server is on its way. */
object NoCalls : IdlingResource {
    override val isIdleNow get() = Calls.none
}

/** Goes through the app like a user, against a small server on this machine. Every step leaves a picture in build/pictures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = TestApp::class, qualifiers = "w390dp-h844dp-xhdpi")
class ScreensTest {
    /** The real map needs its native library, which is not on a build machine. So these tests use the sketch. */
    @get:Rule(order = 0) val sketch = yabrp.android.SketchMap()
    @get:Rule(order = 1) val app = createAndroidComposeRule<MainActivity>()
    private var plan = GOOD
    private var name = "390"
    private var chargers = NEAR_HAMAR
    private var code = 200
    private var cameras = ""
    private var api = 14
    private var wayRoad: String? = null
    private val server = TinyServer { asked ->
        when {
            code != 200 -> code to """{"code":"UNAUTHORIZED","message":"x"}"""
            "/status" in asked.line -> 200 to """{"version":"0.1","sources":"dev","chargers":2445,"chargerAgeS":9000,"api":$api$cameras}"""
            "/vehicles" in asked.line -> 200 to """[{"id":"vw-e-golf-2019","name":"Volkswagen e-Golf 2019"}]"""
            "/search" in asked.line && "hama" in asked.body -> 200 to """[{"label":"Hamar, Innlandet, Norway","lat":60.79,"lon":11.07}]"""
            "/search" in asked.line && "oslo" in asked.body -> 200 to """[{"label":"Oslo, Norway","lat":59.91,"lon":10.74}]"""
            "/search" in asked.line && "farv" in asked.body -> 200 to """[{"label":"Farville, Nowhere","lat":60.54,"lon":18.99}]"""
            "/search" in asked.line -> 200 to """[{"label":"Trondheim, Trøndelag, Norway","lat":63.43,"lon":10.4},{"label":"Trondheim S, Norway","lat":63.44,"lon":10.4}]"""
            "/road" in asked.line && wayRoad != null -> 200 to wayRoad!!
            "/chargers" in asked.line -> 200 to Json.encodeToString(chargers)
            else -> 200 to Json.encodeToString(PlanResponse("p${plan.hashCode()}", plan))
        }
    }
    private val model get() = app.activity.model

    @Before fun answers() = app.registerIdlingResource(NoCalls)
    @After fun stop() = server.close()

    /** Goes on frame by frame, so a slow machine sees as many of them as a fast one. */
    private fun comes(what: () -> Boolean): Boolean {
        repeat(600) {
            app.waitForIdle()
            if (what()) return true
            app.mainClock.advanceTimeByFrame()
            yabrp.android.drive.wait(0.016)
        }
        return false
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

    private fun text(text: String): SemanticsNodeInteraction {
        if (!comes { app.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }) {
            picture("99-stuck")
            throw AssertionError("No \"$text\" on ${model.state.value.copy(plan = null)}")
        }
        return app.onAllNodesWithText(text)[0]
    }
    /** Scrolls there first where the page scrolls. With large text more of it is below the edge. */
    private fun tap(text: String) = text(text).also { runCatching { it.performScrollTo() } }.performClick()
    private fun button(label: String) = app.onNodeWithContentDescription(label)
    private fun search(word: String, result: String) {
        app.onNode(hasSetTextAction()).performTextInput(word)
        app.onNode(hasSetTextAction()).performImeAction()
        text(result)
    }

    private fun toPlan(look: Look, location: Boolean = true) {
        app.runOnUiThread { model.setLook(look) }
        picture("01-setup")
        app.onAllNodesWithText("Server address")[0].performTextInput(server.url)
        tap("Connect")
        text(LOCATION_ASK).assertIsDisplayed()
        text(if (location) "Allow" else "No").performClick()
        text("Volkswagen e-Golf").assertIsDisplayed()
        picture("02-car")
        text("Volkswagen e-Golf").performClick()
        app.runOnUiThread { model.setBattery(90) }
        text("Where to?").assertIsDisplayed()
        picture("03-home")
        text("Where to?").performClick()
        picture("04-search")
        search("trondheim", "Trondheim S")
        picture("05-results")
        text("Trondheim S").performClick()
        text("Current position").performClick()
        search("oslo", "Norway")
        text("Oslo").performClick()
        picture("06-trip")
        text("Plan").assertIsEnabled().performClick()
        text("Start drive")
        picture("07-plan-low")
    }

    private fun walk(look: Look) {
        toPlan(look)
        text("Start drive").assertIsEnabled()
        // In sight without a pull.
        button("Share").assertIsDisplayed().performClick()
        text("See in Google Maps").assertIsDisplayed()
        text("Send").assertIsDisplayed()
        app.runOnUiThread { (org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.activity.ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        app.waitForIdle()
        button("Height of the panel").performClick()
        picture("08-plan-middle")
        // With large text the low and the middle height are the same.
        while (button("Height of the panel").fetchSemanticsNode().config[SemanticsProperties.StateDescription] != "high") button("Height of the panel").performClick()
        picture("09-plan-high")
        button("Next plan").performClick()
        text("~8 h 15 min").assertIsDisplayed()
        picture("10-alternative")
        assertTrue("Start drive would drive another plan", app.onAllNodesWithText("Start drive").fetchSemanticsNodes().isEmpty())
        text("Check and use this plan").assertIsDisplayed()
        button("Previous plan").performClick()
        text("7 h 55 min").assertIsDisplayed()
        tap("Alternatives")
        text("~ Estimate").performScrollTo()
        picture("11b-alternatives")
        button("Back to the plan").performClick()
        text("150 kW").performScrollTo().assertIsDisplayed()
        text("Made-up test data").performScrollTo()
        picture("11-plan-end")
        tap("Mer")
        // Late in the evening the times have a weekday, and with large text that moves the rest down.
        text("From the start").performScrollTo().assertIsDisplayed()
        // Icons with metres, each one whole on one line also with large text on a narrow phone. A screen reader hears the kind too.
        for ((kind, metres) in listOf("Food" to "40 m", "Toilets" to "120 m", "Shop" to "260 m", "Playground" to "380 m")) {
            button(kind).performScrollTo().assertIsDisplayed()
            val shown = app.onAllNodesWithText(metres, useUnmergedTree = true)[0].fetchSemanticsNode()
            val layout = ArrayList<androidx.compose.ui.text.TextLayoutResult>().apply { shown.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(this) }
            assertEquals("$metres on one line", 1, layout.single().lineCount)
        }
        picture("12-stop")
        tap("Avoid")
        text("Plan again").assertIsDisplayed()
        picture("13-stop-changed")
        assertEquals(setOf("Mer"), model.state.value.preferences.avoidedNetworks)
        tap("Own target")
        tap("Stay for")
        text("Charging is in this time.").performScrollTo()
        picture("13b-stop-wishes")
        assertEquals(StopWish(chargeTo = 75, stay = 45), model.state.value.stops[1]!!.wish)
        button("Close this stop").performClick()
        button("Plan options").performClick()
        tap("Fewer").assertIsSelected()
        picture("14-options")
        assertEquals(ChargeStops.FEWER, model.state.value.preferences.chargeStops)
        tap("Power, limits and time per stop")
        picture("15-charging")
        button("Back").performClick()
        tap("Charging networks")
        text("Kople").assertIsDisplayed()
        picture("16-networks")
        button("Close").performClick()
        button("Settings").performClick()
        picture("17-settings")
        tap("Vehicle")
        picture("18-vehicle")
        button("Back").performClick()
        tap("Appearance")
        picture("19-appearance")
        button("Back").performClick()
        tap("About and data")
        picture("20-about")
        button("Close").performClick()
        plan = BAD
        tap("Plan again")
        text("This plan does not work").assertIsDisplayed()
        picture("21-failed")
        val asked = Json.decodeFromString<PlanRequest>(server.asked.last { "/plans" in it.line }.body)
        assertEquals(setOf("Mer"), asked.preferences.avoidedNetworks)
        assertEquals(listOf(null, 75.0, null), asked.stops.map { it.chargeToPercent })
        assertTrue(asked.stops[1].chargeHere)
        button("Back to the trip").performClick()
        tap("Add stop")
        search("hamar", "Innlandet, Norway · 100 km")
        tap("Hamar")
        assertEquals(listOf("Oslo", "Stange", "Hamar", "Trondheim S"), model.state.value.stops.map { it!!.label })
        picture("22-extra-stop")
        button("More for the start").performClick()
        picture("23-start-menu")
        button("Close").performClick()
        server.close()
        tap("Plan")
        assertTrue(comes { model.state.value.error != null })
        picture("24-server-down")
    }

    @Test fun `the whole way, dark`() { name = "390-dark"; walk(Look.DARK) }

    @Test fun `the whole way, light`() { name = "390-light"; walk(Look.LIGHT) }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun `the whole way on a small phone, dark`() { name = "360-dark"; walk(Look.DARK) }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 1.5f)
    fun `the whole way on a small phone with large text, light`() { name = "360-large-light"; walk(Look.LIGHT) }

    @Test @Config(qualifiers = "w844dp-h390dp-land-xhdpi")
    fun `a wide screen has the panel at the left`() {
        name = "wide-dark"
        toPlan(Look.DARK)
        text("150 kW").performScrollTo().assertIsDisplayed()
        picture("08-plan-stops")
    }

    /** Each text under the battery slider stays on one line, whole and beside the others, for a typed value, the car and an estimate. */
    private fun batteryRow() {
        app.runOnUiThread { model.setLook(Look.DARK) }
        app.onAllNodesWithText("Server address")[0].performTextInput(server.url)
        tap("Connect")
        tap("Allow")
        tap("Volkswagen e-Golf")
        val old = System.currentTimeMillis() - 6 * 60_000
        val cases = listOf(
            { model.setBattery(72); model.carBattery(CarBattery(16.0, live = false, atMs = old)) },
            { model.useCarBattery(); model.carBattery(CarBattery(64.0, live = true, atMs = old)) },
            { model.setBattery(40) },
        )
        cases.forEachIndexed { i, case ->
            app.runOnUiThread(case)
            app.waitForIdle()
            picture("60-battery-$i")
            val texts = app.onAllNodes(hasAnyAncestor(hasTestTag("start battery")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
            assertEquals("a word and a chip", if (i == 1) 1 else 2, texts.size)
            texts.forEach { node ->
                val layouts = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
                val layout = layouts.single()
                val words = layout.layoutInput.text.text
                assertEquals("\"$words\" on one line", 1, layout.lineCount)
                assertFalse("\"$words\" is cut", layout.isLineEllipsized(0))
                assertTrue("\"$words\" is wider than its place", layout.size.width <= node.boundsInRoot.width + 1)
            }
            val boxes = texts.map { it.boundsInRoot }
            boxes.forEachIndexed { n, a -> boxes.drop(n + 1).forEach { b -> assertFalse("texts lie over each other", a.overlaps(b)) } }
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun `the battery row on a narrow phone`() { name = "320"; batteryRow() }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `the battery row on a narrow phone with the largest text`() { name = "320-largest"; batteryRow() }

    @Test
    fun `a finger on the list opens the sheet first`() {
        name = "swipe"
        toPlan(Look.DARK)
        text("7 h 55 min").performTouchInput { swipeUp(startY = centerY, endY = centerY - 900f) }
        app.waitForIdle()
        text("150 kW").assertIsDisplayed()
    }

    private fun ferry(look: Look) {
        plan = FERRY
        toPlan(look)
        picture("26-ferry-map")
        while (button("Height of the panel").fetchSemanticsNode().config[SemanticsProperties.StateDescription] != "high") button("Height of the panel").performClick()
        picture("27-ferry")
        text("Moss–Horten").assertIsDisplayed()
        text("stays the same on board").assertIsDisplayed()
        button("Next plan").performClick()
        text("Without ferry").assertIsDisplayed()
        picture("28-without-ferry")
        tap("Use this plan")
        assertTrue(comes { server.asked.count { "/plans" in it.line } == 2 })
        assertTrue(Json.decodeFromString<PlanRequest>(server.asked.last { "/plans" in it.line }.body).preferences.avoidFerries)
        assertTrue(comes { model.state.value.busy == null })
        button("Plan options").performClick()
        tap("Avoid ferries")
        assertTrue(model.state.value.preferences.avoidFerries)
        picture("29-ferry-options")
    }

    /** Each text stays whole on one line. */
    private fun oneLine(text: String) {
        val shown = app.onAllNodesWithText(text, useUnmergedTree = true)[0].fetchSemanticsNode()
        val layout = ArrayList<TextLayoutResult>().apply { shown.config[SemanticsActions.GetTextLayoutResult].action!!(this) }.single()
        assertEquals("$text on one line", 1, layout.lineCount)
        assertFalse("$text is cut", layout.isLineEllipsized(0))
    }

    /** All of the text is there, and no word is broken in two. */
    private fun whole(text: String) {
        val shown = app.onAllNodesWithText(text, useUnmergedTree = true)[0].performScrollTo().fetchSemanticsNode()
        val layout = ArrayList<TextLayoutResult>().apply { shown.config[SemanticsActions.GetTextLayoutResult].action!!(this) }.single()
        assertEquals("$text is cut", text.length, layout.getLineEnd(layout.lineCount - 1))
        for (line in 0 until layout.lineCount) assertTrue("$text is wider than its chip", layout.getLineRight(line) <= shown.size.width + 1)
        assertTrue("$text is higher than its chip", layout.getLineBottom(layout.lineCount - 1) <= shown.size.height + 1)
        for (line in 1 until layout.lineCount) assertEquals("$text breaks inside a word", ' ', text[layout.getLineStart(line) - 1])
        assertEquals("$text is inside the screen", shown.size.width.toFloat(), shown.boundsInRoot.width, 1f)
    }

    private fun stay(look: Look) {
        toPlan(look)
        button("Back to the trip").performClick()
        tap("Add stop")
        search("hamar", "Innlandet, Norway · 100 km")
        tap("Hamar")
        plan = STAY
        tap("Plan")
        text("Start drive")
        while (button("Height of the panel").fetchSemanticsNode().config[SemanticsProperties.StateDescription] != "high") button("Height of the panel").performClick()
        text("350 m").performScrollTo().assertIsDisplayed()
        for (each in listOf("135 kW", "350 m", "28% to 100%", "stay 1 h 5 min", "28% to 100%")) oneLine(each)
        button("Walk").assertIsDisplayed()
        picture("40-stay-card")
        tap("Hamar")
        text("Charge while you stay").performScrollTo()
        picture("41-stay-choice")
        text("Mall parking").performScrollTo()
        oneLine("270 m")
        picture("41b-stay-chargers")
        tap("No")
        assertEquals(ChargeNear(), model.state.value.stops[1]!!.wish.chargeNear)
        plan = HINT
        tap("Plan again")
        assertTrue(comes { server.asked.count { "/plans" in it.line } == 3 })
        assertEquals(ChargeNear(), Json.decodeFromString<PlanRequest>(server.asked.last { "/plans" in it.line }.body).stops[1].chargeNear)
        // Who said no is not asked again, and can still change it on the page of the stop.
        assertTrue(app.onAllNodesWithContentDescription("3 chargers near. Choose a stay").fetchSemanticsNodes().isEmpty())
        tap("Hamar")
        tap("When it helps")
        assertEquals(StopWish(), model.state.value.stops[1]!!.wish)
        app.runOnUiThread { model.back() }
        button("3 chargers near. Choose a stay").performScrollTo().assertIsDisplayed()
        picture("42-stay-hint")
        button("3 chargers near. Choose a stay").performClick()
        tap("Mall parking")
        assertEquals(StopWish(stay = 45, chargeNear = ChargeNear(NEAR_SLOW.id, VehiclePlug.TYPE2)), model.state.value.stops[1]!!.wish)
        text("Mall parking").performScrollTo()
        picture("43-stay-chosen")
    }

    /** A long stay whose charge ends at the limit, more charge that saves a stop, and a stop with no charger near. */
    private fun limit() {
        toPlan(if (name.contains("light")) Look.LIGHT else Look.DARK)
        model.prefer { copy(maxChargePercent = 80.0) }
        button("Back to the trip").performClick()
        tap("Add stop")
        search("hamar", "Innlandet, Norway · 100 km")
        tap("Hamar")
        plan = LIMIT
        tap("Plan")
        text("Start drive")
        open()
        while (button("Height of the panel").fetchSemanticsNode().config[SemanticsProperties.StateDescription] != "high") button("Height of the panel").performClick()
        text("100% here saves a stop").performScrollTo()
        for (each in listOf("13% to 80%", "your limit", "7 kW", "139 m", "stay 10 h")) oneLine(each)
        picture("90-limit")
        whole("100% here saves a stop")
        tap("Hamar")
        text("Charge to").performScrollTo()
        picture("91-charge-to")
        plan = LIMIT.copy(stops = LIMIT.stops.mapIndexed { i, it -> if (i == 1) it.copy(charger = null, walkM = null, chargersNear = emptyList(), stayHint = null) else it })
        tap("100% here saves a stop")
        assertTrue(comes { server.asked.count { "/plans" in it.line } == 3 })
        val asked = Json.decodeFromString<PlanRequest>(server.asked.last { "/plans" in it.line }.body).stops[1]
        assertEquals("for this stop, and not for all", 100.0 to null, asked.chargeToPercent to asked.stayCharge)
        assertEquals(80.0, model.state.value.wishes.maxChargePercent, 0.0)
        text("No charger near").performScrollTo()
        picture("92-none-near")
        whole("No charger near")
        tap("No charger near")
        app.waitForIdle()
        app.runOnUiThread { model.back(); model.back() }
        app.waitForIdle()
        // The menu of a stop before the plan has the same choices.
        button("More for stop 1").performClick()
        tap("Always")
        text("How long?").performScrollTo()
        picture("93-menu")
        for (percent in listOf("80%", "90%", "100%")) whole(percent)
        assertEquals(yabrp.shared.plan.StayCharge.ALWAYS, model.state.value.stops[1]!!.wish.stayCharge)
        app.runOnUiThread { model.openNear(Place("Hamar", 60.79, 11.08), after = 1) }
        assertEquals("a charger of the list comes after the stop", Screen.CHARGERS to 1, model.state.value.run { screen to finder?.after })
    }

    /** Yesterday's trip had a stop with a night in Hamar and a time to arrive. A new one from the first screen has none of it. */
    private fun newTrip() {
        toPlan(Look.DARK)
        val (oslo, trondheim) = model.state.value.stops.let { it.first()!! to it.last()!! }
        val old = listOf(oslo, Place("Hamar", 60.79, 11.07, wish = StopWish(stay = 600)), trondheim)
        app.runOnUiThread { model.savePlace("Home", Place("Exampletown", 60.1, 10.2)); model.planTrip(old) }
        assertTrue(comes { model.state.value.run { busy == null && plan != null && stops == old } })
        fun home() {
            app.runOnUiThread { while (model.state.value.screen != Screen.HOME) model.back() }
            app.waitForIdle()
        }
        home()
        text("via Hamar").performScrollTo().assertIsDisplayed()
        picture("96-home-old-trip")
        text("Where to?").performClick()
        app.runOnUiThread { model.back() }
        app.waitForIdle()
        assertEquals("Back leaves it, on the first screen", Screen.HOME to old, model.state.value.run { screen to stops })
        text("Where to?").performClick()
        search("trondheim", "Trondheim S")
        text("Trondheim S").performClick()
        app.waitForIdle()
        assertEquals("only from here to there", listOf("Current position", "Trondheim S"), model.state.value.stops.map { it?.label })
        picture("97-new-trip")
        home()
        // Both are there, the newest first, and one tap brings the old one back with its stop and its night.
        text("Current position to Trondheim S").performScrollTo().assertIsDisplayed()
        text("via Hamar").performScrollTo().assertIsDisplayed()
        picture("98-home-both")
        // Its row scrolls to the side, so with the largest text a test cannot scroll up to it.
        text("Home").performSemanticsAction(SemanticsActions.OnClick)
        app.waitForIdle()
        assertEquals("a chip begins one too", listOf("Current position", "Exampletown"), model.state.value.stops.map { it?.label })
        home()
        text("via Hamar").performScrollTo().performClick()
        app.waitForIdle()
        assertEquals(old, model.state.value.stops)
    }

    @Test fun `a trip from the first screen has nothing of the trip before`() { name = "390-dark"; newTrip() }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `a trip from the first screen with the largest text`() { name = "360-largest"; newTrip() }

    /** The chips of the start and of a place on the map. */
    private fun chips() {
        toPlan(Look.DARK)
        button("Back to the trip").performClick()
        button("More for the start").performClick()
        for (percent in listOf("80%", "90%", "100%")) whole(percent)
        picture("94-start-chips")
        app.runOnUiThread { app.activity.onBackPressedDispatcher.onBackPressed(); model.openSpot(60.79, 11.08) }
        app.waitForIdle()
        for (name in listOf("Home", "Work", "Bookmark")) whole(name)
        picture("95-spot-chips")
    }

    @Test fun `the chips are whole`() { name = "390-dark"; chips() }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `the chips are whole with the largest text`() { name = "360-largest"; chips() }

    @Test fun `a charge up to the limit during a long stay, dark`() { name = "390-dark"; limit() }

    @Test fun `a charge up to the limit during a long stay, by day`() { name = "390-light"; limit() }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `a charge up to the limit during a long stay, with the largest text`() { name = "360-largest"; limit() }

    @Test fun `a stay with chargers near, light`() { name = "390-light"; stay(Look.LIGHT) }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `a stay with chargers near, with the largest text, dark`() { name = "360-largest-dark"; stay(Look.DARK) }

    @Test fun `a trip with a ferry, dark`() { name = "390-dark"; ferry(Look.DARK) }

    @Test fun `a trip with a ferry, light`() { name = "390-light"; ferry(Look.LIGHT) }

    private fun until(what: (DriveState) -> Boolean) {
        val live = app.activity.driving.live.state
        repeat(3_000) { if (!what(live.value)) yabrp.android.drive.wait(0.25) }
        assertTrue("${live.value.copy(plan = null)}", what(live.value))
    }

    private fun drive(look: Look) {
        plan = roadPlan(chargerKm = 150, endKm = 200, others = listOf(110)).plan.copy(totals = PlanTotals(200_000.0, 134.0, 30.0, 169.0))
        toPlan(look)
        val mine = model.state.value.plan!!
        tap("Demo")
        text("Start demo").assertIsDisplayed()
        text("+25% use").performClick()
        text("100x").performClick()
        text("Start demo").performClick()
        // What the server answers during the drive.
        plan = roadPlan(chargerKm = 90, endKm = 140, start = 60.0).plan.copy(totals = PlanTotals(140_000.0, 93.0, 30.0, 128.0))
        until { (it.status?.distanceM ?: 0.0) > 5_000 }
        button("Keep north at the top").assertIsDisplayed()
        fun staysOn() = app.activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        assertTrue("the screen stays on", staysOn())
        picture("25-drive")
        fun sketches(view: android.view.View): List<RouteSketch> = if (view is RouteSketch) listOf(view) else (view as? android.view.ViewGroup)?.let { group -> (0 until group.childCount).flatMap { sketches(group.getChildAt(it)) } }.orEmpty()
        assertTrue("The map does not know where the car is", sketches(app.activity.window.decorView).single().car != null)
        until { it.offer != null }
        text("Accept").assertIsDisplayed()
        picture("30-question")
        text("Ignore").performClick()
        picture("31-ignored")
        app.onAllNodesWithText("Accept").fetchSemanticsNodes().let { assertTrue("$it", it.isEmpty()) }
        while (button("Height of the panel").fetchSemanticsNode().config[SemanticsProperties.StateDescription] != "high") button("Height of the panel").performClick()
        picture("32-drive-high")
        tap("Plan again from here")
        until { it.plan?.plan?.stops?.get(1)?.distanceM == 90_000.0 }
        text("OK").performClick()
        until { it.atCharger }
        // The demo is silent here, like a real car, so nobody knows whether it charges.
        text("Arrived").assertIsDisplayed()
        // The driver reads the dashboard: the battery row with one lower and one higher is reachable, also with large text.
        app.runOnUiThread { app.activity.driving.live.run { type(state.value.status!!.batteryPercent.roundToInt()) } }
        button("Battery one higher").performScrollTo().assertIsDisplayed()
        picture("33-arrived-battery")
        app.runOnUiThread { app.activity.driving.live.type(95) }
        text("Charging").assertIsDisplayed()
        picture("33-charging")
        app.runOnUiThread { app.activity.driving.end() }
        app.waitForIdle()
        text("Start drive").assertIsDisplayed()
        assertFalse("and not without a drive", staysOn())
        assertEquals("the plan of the user is back after a demo that made another one", mine, model.state.value.plan)
    }

    @Test
    fun `no to the location still plans, and the settings change it`() {
        name = "390-dark"
        toPlan(Look.DARK, location = false)
        assertEquals(false, model.state.value.location)
        text("Start drive").performClick()
        text(LOCATION_ASK).assertIsDisplayed()
        picture("50-location")
        text("No").performClick()
        assertFalse(app.activity.driving.live.state.value.running)
        button("Settings").performClick()
        tap("Allow")
        assertEquals(true, model.state.value.location)
        picture("51-location-settings")
    }

    /** The place search opens with the keyboard. Its first two places are above it in landscape, and so are two results. */
    private fun placesAboveTheKeyboard() {
        toPlan(Look.DARK)
        button("Back to the trip").performClick()
        app.runOnUiThread { model.openSearch(1) }
        app.waitForIdle()
        app.activity.keyboard(202)
        app.waitForIdle()
        fun above(text: String) = app.onAllNodesWithText(text)[0].assertIsDisplayed().getUnclippedBoundsInRoot().let { assertTrue("$text $it", it.top.value >= 24 && it.bottom.value <= 360 - 202) }
        above("Current position")
        above(model.state.value.recent.first().label)
        picture("81-places")
        search("trondheim", "Trondheim S")
        above("Trondheim")
        above("Trondheim S")
        picture("82-results")
        app.activity.keyboard(0)
        button("Close the search").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `two places are above the keyboard in landscape`() { name = "keyboard-800x360"; placesAboveTheKeyboard() }

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi", fontScale = 2f)
    fun `two places are above the keyboard in landscape with the largest text`() { name = "keyboard-800x360-largest"; placesAboveTheKeyboard() }

    /** Excluded chargers: empty, a place, its chargers, one left out, and the ban on a list of chargers. */
    private fun excluded(look: Look) {
        toPlan(look)
        button("Settings").performClick()
        tap("Charging")
        tap("Excluded chargers")
        text("No plan leaves out a charger yet.").assertIsDisplayed()
        picture("84-excluded-empty")
        app.onNode(hasSetTextAction()).performTextInput("hamar")
        tap("Search")
        assertTrue(comes { model.state.value.excludeFind?.places != null })
        tap("Hamar")
        // The chargers of the place over the map, each a pin or a dot.
        assertTrue(comes { model.state.value.finder?.found != null })
        assertEquals("Chargers near Hamar", model.state.value.finder!!.title)
        picture("85-excluded-chargers")
        button("Never use Hamar Torg").performClick()
        assertEquals(setOf("near:1"), model.state.value.excluded.keys)
        app.waitForIdle()
        fun sketch(view: android.view.View): RouteSketch? = view as? RouteSketch ?: (view as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { sketch(g.getChildAt(it)) } }
        val drawn = sketch(app.activity.window.decorView)!!.scene.pins.filter { it.list != null }
        assertEquals("the excluded charger is red on the map", finderPins(model.state.value, driving = false).filter { it.list != null }.map { it.name to it.failed }, drawn.map { it.name to it.failed })
        assertTrue(drawn.single { it.name == "Hamar Torg" }.failed)
        tap("Hamar Lund")
        assertEquals("near:2", model.state.value.finder!!.chosen)
        picture("86-excluded-one")
        button("Close the list").performClick()
        // Back at Excluded chargers.
        assertTrue(comes { app.onAllNodesWithText("Testnett, Hamar Torg").fetchSemanticsNodes().isNotEmpty() })
        picture("87-excluded-back")
        button("Close").performClick()
        open()
        tap("Chargers on the way")
        assertTrue(comes { model.state.value.finder?.found != null })
        button("Never use Hamar Lund").performClick()
        assertEquals(setOf("near:1", "near:2"), model.state.value.excluded.keys)
        picture("88-chargers-never")
        button("Use Hamar Lund again").performClick()
        assertEquals(setOf("near:1"), model.state.value.excluded.keys)
    }

    @Test fun `excluded chargers, dark`() { name = "390-dark"; excluded(Look.DARK) }

    @Test fun `excluded chargers, light`() { name = "390-light"; excluded(Look.LIGHT) }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2f)
    fun `excluded chargers with the largest text`() { name = "360-largest"; excluded(Look.DARK) }

    /** Many chargers along the road: the list opens at half height with the pins in sight, and a pin brings its card without moving the sheet. */
    private fun manyChargers(look: Look) {
        chargers = (1..30).map { n -> yabrp.shared.api.FoundCharger(PlanCharger("many:$n", "Charger $n", "Testnett", VehiclePlug.CCS2, 50.0 + n * 10, "Made up", plugs = 2), 60.0 + n * 0.03, 11.0, n * 3_000.0, 200.0) }
        toPlan(look)
        open()
        tap("Chargers on the way")
        assertTrue(comes { model.state.value.finder?.shown?.size == 30 })
        val screen = app.onRoot().fetchSemanticsNode().size.height
        fun handle() = button("Height of the panel").fetchSemanticsNode()
        fun mapInSight() = assertTrue("the sheet starts at ${handle().boundsInRoot.top} of $screen", handle().boundsInRoot.top >= screen * 0.35f)
        assertEquals("middle", handle().config[SemanticsProperties.StateDescription])
        mapInSight()
        picture("89-many-chargers")
        // A pin far down the list brings its card, and the sheet stays.
        app.runOnUiThread { model.chooseFound("many:25") }
        assertTrue(comes { app.onAllNodesWithText("Charger 25").fetchSemanticsNodes().any { it.boundsInRoot.top > 0 } })
        assertEquals("middle", handle().config[SemanticsProperties.StateDescription])
        mapInSight()
        picture("90-many-chargers-pin")
        // Each fact on one line, also with the largest letters.
        for (fact in listOf("2 plugs", "after 75")) {
            val node = app.onAllNodesWithText(fact, substring = true, useUnmergedTree = true).fetchSemanticsNodes().first()
            val layout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>().apply { node.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(this) }.single()
            assertEquals("\"$fact\" on one line", 1, layout.lineCount)
        }
        // A pull takes it up, and lower than half at low.
        button("Height of the panel").performClick()
        assertEquals("high", handle().config[SemanticsProperties.StateDescription])
        button("Height of the panel").performClick()
        assertEquals("low", handle().config[SemanticsProperties.StateDescription])
        assertTrue("low is lower than half: ${handle().boundsInRoot.top} of $screen", handle().boundsInRoot.top >= screen * 0.6f)
        picture("91-many-chargers-low")
    }

    @Test fun `many chargers leave the map in sight`() { name = "390-dark"; manyChargers(Look.DARK) }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2f)
    fun `many chargers leave the map in sight with the largest text`() { name = "360-largest"; manyChargers(Look.DARK) }

    @Test
    fun `a station with one plug can be like any other`() {
        name = "390-dark"
        toPlan(Look.DARK)
        button("Settings").performClick()
        tap("Charging")
        text("Stations with one plug").performScrollTo().assertIsDisplayed()
        tap("Allow")
        assertFalse(model.state.value.wishes.avoidSinglePlug)
        picture("52-one-plug")
        tap("Avoid")
        assertTrue(model.state.value.wishes.avoidSinglePlug)
    }

    /** A tap on a card shows its way and the page stays. Back leaves the plan as it was, and Use takes the way. */
    private fun ways() {
        plan = WAYS
        wayRoad = Json.encodeToString(yabrp.shared.api.RoadReply(encode(road(WAYS.alternatives[1].stops)), 495_000.0, 392.0))
        toPlan(if (name.contains("light")) Look.LIGHT else Look.DARK)
        open()
        // In landscape the row of buttons is below the edge, and a test cannot scroll both ways.
        if (name.startsWith("land")) app.runOnUiThread { model.openAlternatives() } else tap("Alternatives")
        fun card(text: String) = app.onNode(androidx.compose.ui.test.hasText(text, substring = true) and androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected))
        picture("85-ways")
        card("Best plan").assertIsSelected()
        card("Without ferry").performScrollTo().performClick()
        app.waitForIdle()
        assertEquals("the page stays", Screen.ALTERNATIVES, model.state.value.screen)
        card("Without ferry").assertIsSelected()
        picture("86-way-around")
        assertTrue("what is different, and not the two chargers that are the same", app.onAllNodesWithText("Eastvale", substring = true).fetchSemanticsNodes().isNotEmpty() && app.onAllNodesWithText("Stange", substring = true).fetchSemanticsNodes().isEmpty())
        tap("All stops")
        assertTrue(app.onAllNodesWithText("Stange", substring = true).fetchSemanticsNodes().isNotEmpty())
        picture("87-all-stops")
        // The map can choose a card too.
        app.runOnUiThread { model.showPlan(2) }
        app.waitForIdle()
        card("~8 h 22 min").assertIsSelected().assertIsDisplayed()
        // With the largest text the card is higher than half a sheet.
        if (name.contains("largest")) app.onNodeWithContentDescription("Use this way").performScrollTo()
        val use = app.onNodeWithContentDescription("Use this way").fetchSemanticsNode()
        assertEquals("all of its button is in sight", use.size.height.toFloat(), use.boundsInRoot.height, 1f)
        picture("88-estimate")
        // Its road follows after a moment. The numbers stay estimates, and nobody asks twice.
        fun asks() = server.asked.count { "/road" in it.line && Json.decodeFromString<yabrp.shared.api.RoadRequest>(it.body).places.size == 5 }
        assertTrue(comes { model.state.value.alternative?.polyline != null })
        card("~8 h 22 min").assertIsSelected()
        picture("89-estimate-road")
        app.runOnUiThread { model.showPlan(0) }
        app.waitForIdle()
        app.runOnUiThread { model.showPlan(2) }
        app.mainClock.advanceTimeBy(2_000)
        app.waitForIdle()
        assertEquals("one call for one card", 1, asks())
        app.runOnUiThread { model.back() }
        app.waitForIdle()
        assertEquals("Back leaves the plan as it was", Screen.PLAN to 0, model.state.value.run { screen to shown })
        app.runOnUiThread { model.openAlternatives(); model.showPlan(1) }
        app.waitForIdle()
        plan = WAYS.copy(stops = WAYS.alternatives[0].stops, totals = WAYS.alternatives[0].totals, alternatives = emptyList())
        tap("Use")
        text("Start drive")
        assertEquals(Screen.PLAN to "Eastvale", model.state.value.run { screen to shownStops[2].name })
    }

    @Test fun `the other ways, dark`() { name = "390-dark"; ways() }

    @Test fun `the other ways, by day`() { name = "390-light"; ways() }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `the other ways with the largest text`() { name = "360-largest"; ways() }

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `the other ways in landscape`() { name = "land-800x360"; ways() }

    /** Eat here, the weather of a month, the speed cameras and the stations with one plug. */
    private fun newest(look: Look) {
        plan = EAT
        cameras = ""","speedCameras":true"""
        toPlan(look)
        open()
        tap("Mer")
        picture("70-charger")
        text("Eat here").performScrollTo()
        picture("71-eat-here")
        plan = EATEN
        tap("Eat here")
        assertEquals("Exampletown Kafé", model.state.value.stops[1]!!.label)
        // One tap plans the trip with it.
        text("Start drive")
        picture("73-eat-planned")
        open()
        picture("74-eat-high")
        tap("Exampletown Kafé")
        picture("75-eat-stop")
        button("Close this stop").performClick()
        button("Settings").performClick()
        tap("Routing")
        tap("Month")
        assertTrue(model.state.value.wishes.month in 1..12)
        picture("76-month")
        text("Speed cameras").performScrollTo()
        tap("On")
        assertTrue(model.state.value.speedCameras)
        picture("77-cameras")
        button("Close").performClick()
        plan = EATEN.copy(weatherToTry = true)
        tap("Plan again")
        assertTrue(comes { model.state.value.plan?.plan?.weatherToTry == true })
        text("Use the forecast").assertIsDisplayed()
        assertTrue("which month", app.onAllNodesWithText(java.time.LocalDate.now().month.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) + " weather").fetchSemanticsNodes().isNotEmpty())
        picture("79-month-plan")
        open()
        picture("80-month-plan-high")

        // Arrive by: the menu of the destination, the plan with the time to leave, and too late.
        button("Back to the trip").performClick()
        model.tripWeather(null, null)
        val by = System.currentTimeMillis() + 5 * 3_600_000L
        model.setArriveBy(by)
        app.waitForIdle()
        assertEquals("the list of the trip shows that it is set", "Changed", button("More for the destination").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        button("More for the destination").performClick()
        text("Arrive by").assertIsDisplayed()
        picture("81-arrive-by")
        button("Close").performClick()
        val total = (EATEN.totals!!.totalMinutes * 60_000).toLong()
        plan = EATEN.copy(arriveBy = kotlin.time.Instant.fromEpochMilliseconds(by), leaveAt = kotlin.time.Instant.fromEpochMilliseconds(by - total))
        tap("Plan")
        assertTrue(comes { model.state.value.plan?.plan?.leaveAt != null })
        assertEquals(by - total, model.state.value.planStart)
        assertTrue(app.onAllNodesWithText("Leave ", substring = true).fetchSemanticsNodes().isNotEmpty())
        picture("82-arrive-plan")
        button("Back to the trip").performClick()
        model.setArriveBy(System.currentTimeMillis() + 10 * 60_000L)
        plan = EATEN.copy(arriveBy = kotlin.time.Instant.fromEpochMilliseconds(System.currentTimeMillis() + 10 * 60_000L), leaveAt = kotlin.time.Instant.fromEpochMilliseconds(System.currentTimeMillis()), lateMinutes = 25.0)
        tap("Plan")
        assertTrue(comes { model.state.value.plan?.plan?.lateMinutes != null })
        text("Leave now · 25 min late").assertIsDisplayed()
        picture("83-arrive-late")
    }

    /** Pulls the sheet all the way up. In landscape there is a panel, which is open. */
    private fun open() {
        fun stand() = app.onAllNodesWithContentDescription("Height of the panel").fetchSemanticsNodes().firstOrNull()?.config?.get(SemanticsProperties.StateDescription)
        while (stand().let { it != null && it != "high" }) button("Height of the panel").performClick()
    }

    @Test
    fun `a server without speed cameras offers no switch for them`() {
        name = "390-dark"
        toPlan(Look.DARK)
        button("Settings").performClick()
        tap("Routing")
        text("Off on your server").performScrollTo().assertIsDisplayed()
        assertTrue(app.onAllNodesWithText("On").fetchSemanticsNodes().isEmpty())
        picture("78-cameras-off")
    }

    @Test fun `the newest pages, dark`() { name = "390-dark"; newest(Look.DARK) }

    @Test fun `the newest pages, light`() { name = "390-light"; newest(Look.LIGHT) }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `the newest pages with the largest text`() { name = "360-largest"; newest(Look.DARK) }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `the newest pages in landscape`() { name = "land-640x360"; newest(Look.DARK) }

    @Test fun `a drive, dark`() { name = "390-dark"; drive(Look.DARK) }

    @Test fun `a drive, light`() { name = "390-light"; drive(Look.LIGHT) }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 1.5f)
    fun `a drive on a small phone with large text`() { name = "360-large-light"; drive(Look.LIGHT) }

    @Test @Config(qualifiers = "w360dp-h800dp-xhdpi", fontScale = 2.0f)
    fun `a drive with the largest text`() { name = "360-largest-dark"; drive(Look.DARK) }

    @Test @Config(qualifiers = "w400dp-h889dp-xhdpi")
    fun `a new trip during a drive stays apart from it`() {
        name = "tall-dark"
        val live = app.activity.driving.live
        org.robolectric.Shadows.shadowOf(app.activity.application).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.POST_NOTIFICATIONS)
        plan = roadPlan(chargerKm = 150, endKm = 200).plan
        toPlan(Look.DARK)
        app.runOnUiThread { app.activity.driving.demo(model.state.value.plan!!, DemoKind.NORMAL, 20) }
        until { (it.status?.distanceM ?: 0.0) > 2_000 }
        assertTrue("the drive itself needs no strip", app.onAllNodesWithText("Demo drive to End").fetchSemanticsNodes().isEmpty())
        app.runOnUiThread { model.back() }
        text("Demo drive to End").assertIsDisplayed()
        text("Back to the drive").assertIsDisplayed()
        picture("40-its-own-plan")
        app.runOnUiThread { model.back() }
        text("Demo drive to End").assertIsDisplayed()

        plan = roadPlan(chargerKm = 120, endKm = 180).plan.run { copy(totals = PlanTotals(180_000.0, 120.0, 30.0, 155.0), stops = stops.dropLast(1) + stops.last().copy(name = "Trondheim")) }
        text("Plan").performClick()
        text("End the drive to End and start this one").assertIsDisplayed()
        text("Demo").assertIsDisplayed()
        assertTrue("the old drive is not a part of this plan", app.onAllNodesWithText("Back to the drive").fetchSemanticsNodes().isEmpty())
        picture("41-another-trip")
        val new = model.state.value.plan!!
        button("Settings").performClick()
        text("Demo drive to End").assertIsDisplayed()
        picture("42-settings")
        button("Close").performClick()

        val old = live.state.value.plan!!
        plan = roadPlan(chargerKm = 140, endKm = 190).plan
        // The clock of the test runs faster than the answer comes.
        app.runOnUiThread { app.activity.driving.paused.value = true; live.replan() }
        until { it.plan != null && it.plan != old }
        assertEquals("a replan of the drive leaves the new trip alone", new, model.state.value.plan)
        text("End").performClick()
        app.waitForIdle()
        assertFalse(live.state.value.running)
        assertEquals("the end of the drive does not bring the old trip back", new, model.state.value.plan)
        text("Start drive").assertIsDisplayed()

        app.runOnUiThread { app.activity.driving.demo(old, DemoKind.NORMAL, 20) }
        app.waitForIdle()
        app.runOnUiThread { model.back() }
        text("End the drive to End and start this one").performClick()
        until { it.running && !it.demo && it.plan == new }
        assertEquals(Screen.NAVIGATION, model.state.value.screen)
        app.runOnUiThread { app.activity.driving.end() }
    }

    /** A real drive, not a demo: a car that moves at 80 km/h on the road of the plan. */
    private fun moves(km: Double, kmh: Double = 80.0) = app.runOnUiThread {
        val live = app.activity.driving.live
        yabrp.android.drive.at(km).let { live.add(yabrp.shared.api.LiveSample(1_000.0 + km * 45, 88.0, speed = kmh, lat = it.lat, lon = it.lon)) }
    }.also { app.waitForIdle() }

    @Test
    @Config(qualifiers = "w360dp-h740dp-xhdpi")
    fun `near a place where the driver stays, the card has the place, the power and the walk`() {
        org.robolectric.Shadows.shadowOf(app.activity.application).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.POST_NOTIFICATIONS)
        plan = yabrp.android.drive.nearPlan().plan.copy(totals = PlanTotals(180_000.0, 120.0, 30.0, 190.0))
        toPlan(Look.DARK)
        app.runOnUiThread { app.activity.driving.begin(model.state.value.plan!!, app.activity) }
        for (i in 0..8) moves(97.5 + i * 0.25)
        app.waitForIdle()
        picture("54-charge-near-a-place")
        app.onNodeWithContentDescription("Charge here. Mall, Town", substring = true).assertIsDisplayed()
        text("Mall").assertIsDisplayed()
        text("350 m").assertIsDisplayed()
    }

    /** A drive that stands, with Trondheim and Oslo as the last places of the user. */
    private fun parkedDrive(look: Look = Look.DARK) {
        org.robolectric.Shadows.shadowOf(app.activity.application).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.POST_NOTIFICATIONS)
        plan = roadPlan().plan.copy(totals = PlanTotals(180_000.0, 120.0, 30.0, 155.0))
        toPlan(look)
        app.runOnUiThread { app.activity.driving.begin(model.state.value.plan!!, app.activity) }
        for (i in 1..5) moves(i * 0.5)
        moves(2.6, kmh = 0.0)
    }

    /** A far stop, added by mistake while the car stands. The question has to say so without a pull, with both answers in sight. */
    private fun addsFarville(look: Look = Look.DARK) {
        parkedDrive(look)
        plan = yabrp.android.drive.farPlan().plan
        button("Height of the panel").performClick()
        tap("Add stop")
        app.onNode(hasSetTextAction()).performTextInput("farville")
        tap("Farville")
        assertTrue(comes { app.activity.driving.live.state.value.offer != null })
        repeat(30) { app.mainClock.advanceTimeByFrame() }
        picture("62-question")
    }

    private fun questionInSight() {
        for (line in listOf("+ Farville", "Accept", "Ignore")) text(line).assertIsDisplayed()
        val longer = app.onNodeWithText("longer", substring = true).assertIsDisplayed()
        val stops = text("11 more charge stops").assertIsDisplayed()
        val accept = text("Accept").getUnclippedBoundsInRoot()
        for (line in listOf(longer, stops)) assertTrue("above the buttons, not below them", line.getUnclippedBoundsInRoot().bottom <= accept.top)
    }

    @Test @Config(qualifiers = "w411dp-h914dp-xhdpi")
    fun `the question after Add stop`() { name = "port-411x914-dark"; addsFarville(); questionInSight() }

    @Test @Config(qualifiers = "w411dp-h914dp-xhdpi")
    fun `the question after Add stop by day`() { name = "port-411x914-light"; addsFarville(Look.LIGHT); questionInSight() }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2f)
    fun `the question after Add stop with the largest letters`() { name = "port-360x640-largest-light"; addsFarville(Look.LIGHT); questionInSight() }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `the question after Add stop in landscape`() { name = "land-640x360-dark"; addsFarville(); questionInSight() }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi", fontScale = 2f)
    fun `the question after Add stop in landscape with the largest letters`() { name = "land-640x360-largest-dark"; addsFarville(); questionInSight() }

    /** Undo is in sight without a pull, and the old plan is back at once, without a call. Later the stop goes out in the list. */
    private fun takesFarvilleOut(look: Look = Look.DARK) {
        addsFarville(look)
        val live = app.activity.driving.live
        val old = live.state.value.plan!!.id
        text("Accept").performClick()
        app.waitForIdle()
        assertEquals(plan, live.state.value.plan!!.plan)
        repeat(30) { app.mainClock.advanceTimeByFrame() }
        picture("63-undo")
        text("+ Farville").assertIsDisplayed()
        val calls = server.asked.count { "/replan" in it.line }
        text("Undo").assertIsDisplayed().performClick()
        app.waitForIdle()
        assertEquals(old, live.state.value.plan!!.id)
        assertEquals(calls, server.asked.count { "/replan" in it.line })
        assertFalse(shown("Undo"))

        app.runOnUiThread { live.goTo(yabrp.shared.plan.Stop(60.54, 18.99, "Farville, Nowhere")) }
        assertTrue(comes { live.state.value.offer != null })
        text("Accept").performClick()
        app.waitForIdle()
        button("Height of the panel").performClick()
        tap("Farville")
        text("Take it out of the trip").performScrollTo()
        picture("64-take-out")
        plan = roadPlan().plan.copy(totals = PlanTotals(180_000.0, 120.0, 30.0, 155.0))
        tap("Take it out of the trip")
        assertTrue(comes { live.state.value.offer != null })
        assertTrue(server.asked.last { "/replan" in it.line }.body, "\"leaveOut\":7" in server.asked.last { "/replan" in it.line }.body)
        assertEquals("a question, in the drive", Screen.NAVIGATION, model.state.value.screen)
        repeat(30) { app.mainClock.advanceTimeByFrame() }
        picture("65-taken-out")
    }

    @Test @Config(qualifiers = "w411dp-h914dp-xhdpi")
    fun `an added stop goes away again`() { name = "port-411x914-dark"; takesFarvilleOut() }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2f)
    fun `an added stop goes away again with the largest letters`() { name = "port-360x640-largest-light"; takesFarvilleOut(Look.LIGHT) }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `an added stop goes away again in landscape`() { name = "land-640x360-dark"; takesFarvilleOut() }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi", fontScale = 2f)
    fun `an added stop goes away again in landscape with the largest letters`() { name = "land-640x360-largest-dark"; takesFarvilleOut() }

    private fun searches() = server.asked.count { "/search" in it.line }
    private fun shown(text: String) = app.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `while typing the list has only what fits, and the results come by themselves`() {
        name = "add-stop"
        parkedDrive()
        tap("Add stop")
        assertFalse("the car is there already", shown("Current position"))
        val before = searches()
        app.onNode(hasSetTextAction()).performTextInput("ha")
        app.waitForIdle()
        assertFalse("a last place that does not fit", shown("Trondheim S") || shown("Oslo"))
        repeat(200) { app.mainClock.advanceTimeByFrame() }
        assertEquals("two letters are too few", before, searches())
        app.onNode(hasSetTextAction()).performTextInput("m")
        app.onNode(hasSetTextAction()).performTextInput("a")
        text("Hamar")
        assertEquals("one call, after the last letter", before + 1, searches())
        picture("60-typed")
        // The Search key and the same text again ask nothing.
        app.onNode(hasSetTextAction()).performImeAction()
        app.onNode(hasSetTextAction()).performTextInput("r")
        app.waitForIdle()
        assertFalse("what was found for another text", shown("Hamar"))
        text("Hamar")
        app.onNode(hasSetTextAction()).performTextReplacement("hama")
        text("Hamar")
        assertEquals(before + 2, searches())
    }

    @Test
    fun `a search from another app during a drive begins a trip, and nothing goes into the drive`() {
        name = "add-stop"
        parkedDrive()
        val drive = app.activity.driving.live.state.value.plan
        app.runOnUiThread { model.ask("hamar") }
        tap("Hamar")
        app.waitForIdle()
        assertEquals(listOf("Current position", "Hamar"), model.state.value.stops.map { it?.label })
        assertEquals(Screen.FORM, model.state.value.screen)
        assertEquals("no question for the drive", 0, server.asked.count { "/replan" in it.line })
        app.activity.driving.live.state.value.let { assertTrue(it.plan === drive && !it.seeking && it.offer == null) }
    }

    @Test
    fun `an answer moves no row, because it comes below the places of the user`() {
        name = "add-stop"
        parkedDrive()
        tap("Add stop")
        app.onNode(hasSetTextAction()).performTextInput("tro")
        app.waitForIdle()
        val row = text("Trondheim S").getUnclippedBoundsInRoot()
        assertTrue("it says what it is", shown("Last place"))
        // Trondheim S is the last place itself, so it does not come twice.
        text("Trondheim")
        assertEquals(row, text("Trondheim S").getUnclippedBoundsInRoot())
        assertEquals(1, app.onAllNodesWithText("Trondheim S").fetchSemanticsNodes().size)
        picture("61-last-place-and-results")
    }

    @Test
    fun `while the car moves there is only the drive`() {
        name = "390-dark"
        org.robolectric.Shadows.shadowOf(app.activity.application).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.POST_NOTIFICATIONS)
        plan = roadPlan().plan.copy(totals = PlanTotals(180_000.0, 120.0, 30.0, 155.0))
        toPlan(Look.DARK)
        app.runOnUiThread { app.activity.driving.begin(model.state.value.plan!!, app.activity) }
        for (i in 1..5) moves(i * 0.5)
        assertEquals("the plan was open when the car began to move", Screen.NAVIGATION, model.state.value.screen)
        assertTrue("nobody tapped, so nothing needs a reason", app.onAllNodesWithText("Locked while driving").fetchSemanticsNodes().isEmpty())
        app.runOnUiThread { app.activity.onBackPressedDispatcher.onBackPressed() }
        app.waitForIdle()
        assertEquals("Back leaves the drive while the car moves", Screen.NAVIGATION, model.state.value.screen)
        text("Locked while driving").assertIsDisplayed()

        // Another way to another screen, and a share from another app.
        app.runOnUiThread { model.openForm() }
        app.waitForIdle()
        assertEquals(Screen.NAVIGATION, model.state.value.screen)
        val share = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, "Hamar")
        app.runOnUiThread { org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(app.activity, "readShare", org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.content.Intent::class.java, share)) }
        app.waitForIdle()
        assertEquals(Screen.NAVIGATION, model.state.value.screen)
        text("The shared place: when parked").performScrollTo().assertIsDisplayed()
        picture("47-only-the-drive")
        moves(3.0, kmh = 0.0)
        assertEquals("it stands, so the share opens", Screen.SEARCH, model.state.value.screen)
        assertEquals("Hamar", model.state.value.searchText)

        app.runOnUiThread { model.openNavigation() }
        for (i in 7..9) moves(i * 0.5)
        app.runOnUiThread { app.activity.onBackPressedDispatcher.onBackPressed() }
        text("Passenger").performScrollTo().performClick()
        app.runOnUiThread { app.activity.onBackPressedDispatcher.onBackPressed() }
        app.waitForIdle()
        assertEquals("the passenger may", Screen.PLAN, model.state.value.screen)

        app.runOnUiThread { model.openNavigation(); app.activity.driving.chargeQuestion.value = yabrp.android.drive.ChargeQuestion("Charger A, Hamar", 21.4, 80.0) }
        text("Charged at Charger A?").performScrollTo().assertIsDisplayed()
        button("Charged one percent less").performScrollTo().performClick()
        picture("48-did-you-charge")
        text("Yes, to 79%").performScrollTo().performClick()
        app.waitForIdle()
        assertEquals(79.0, app.activity.driving.live.state.value.status!!.batteryPercent, 0.6)
        app.runOnUiThread { app.activity.driving.chargeQuestion.value = yabrp.android.drive.ChargeQuestion("Charger A, Hamar", 21.4, 80.0) }
        text("I did not charge").performScrollTo().performClick()
        app.waitForIdle()
        assertEquals("nothing changes", 79.0, app.activity.driving.live.state.value.status!!.batteryPercent, 0.6)
        app.runOnUiThread { app.activity.driving.end() }
    }

    @Test
    fun `another charger during the drive is one tap and a question`() {
        name = "390-dark"
        plan = roadPlan(chargerKm = 150, endKm = 200, others = listOf(110)).plan.run { copy(totals = PlanTotals(200_000.0, 134.0, 30.0, 169.0), alternatives = alternatives.map { it.copy(totals = PlanTotals(200_000.0, 134.0, 35.0, 174.0)) }) }
        toPlan(Look.DARK)
        app.runOnUiThread { app.activity.driving.demo(model.state.value.plan!!, DemoKind.NORMAL, 20) }
        until { (it.status?.distanceM ?: 0.0) > 3_000 }
        plan = roadPlan(chargerKm = 107, endKm = 197).plan.copy(totals = PlanTotals(197_000.0, 132.0, 35.0, 172.0))
        app.runOnUiThread { app.activity.driving.paused.value = true }
        while (button("Height of the panel").fetchSemanticsNode().config[SemanticsProperties.StateDescription] != "high") button("Height of the panel").performClick()
        text("Charge somewhere else").performScrollTo()
        picture("43-other-way")
        text("Net, Charger at 110").performClick()
        until { it.offer != null }
        val asked = Json.decodeFromString<yabrp.shared.api.ReplanRequest>(server.asked.last { "/replan" in it.line }.body)
        assertEquals("Charger at 110", asked.via!!.label)
        assertTrue(asked.via!!.chargeHere)
        text("Accept").assertIsDisplayed()
        picture("44-other-way-question")
        app.runOnUiThread { app.activity.driving.end() }
    }

    @Test
    fun `slower and still faster is one tap, for this trip only`() {
        name = "390-dark"
        plan = GOOD.copy(slower = yabrp.shared.plan.SpeedTip(120, 11.0, 464.0, 8))
        toPlan(Look.DARK)
        while (button("Height of the panel").fetchSemanticsNode().config[SemanticsProperties.StateDescription] != "high") button("Height of the panel").performClick()
        text("Max 120 km/h, 11 min faster").assertIsDisplayed()
        picture("49-speed-tip")
        plan = GOOD
        text("Max 120 km/h, 11 min faster").performClick()
        text("This trip with at most 120 km/h").assertIsDisplayed()
        fun asked() = Json.decodeFromString<PlanRequest>(server.asked.last { "/plans" in it.line }.body).preferences.maxSpeedKmh
        assertEquals(120.0, asked())
        assertEquals("the setting stays", null, model.state.value.preferences.maxSpeedKmh)
        assertEquals("another destination has no limit", null, model.state.value.copy(stops = listOf(HERE, Place("Bergen", 60.39, 5.32))).wishes.maxSpeedKmh)
        text("This trip with at most 120 km/h").performClick()
        app.waitForIdle()
        assertTrue(comes { model.state.value.busy == null && model.state.value.tripKmh == null })
        assertEquals(null, asked())
    }

    @Test
    fun `one button for three views, a sign without internet, and wishes for the next stop`() {
        name = "390-dark"
        plan = roadPlan(chargerKm = 150, endKm = 200).plan.copy(totals = PlanTotals(200_000.0, 134.0, 30.0, 169.0))
        toPlan(Look.DARK)
        app.runOnUiThread { app.activity.driving.demo(model.state.value.plan!!, DemoKind.NORMAL, 20) }
        until { (it.status?.distanceM ?: 0.0) > 3_000 }
        app.runOnUiThread { app.activity.driving.paused.value = true; app.activity.driving.offline.value = true }
        text("Offline").assertIsDisplayed()
        button("Keep north at the top").performClick()
        assertTrue(model.state.value.northUp)
        picture("50-north-up-offline")
        button("Show the way that is left").performClick()
        button("Follow the car").performClick()
        assertFalse(model.state.value.northUp)

        app.runOnUiThread { model.openStop(1, app.activity.driving.live.state.value.plan) }
        tap("Own target")
        plan = roadPlan(chargerKm = 147, endKm = 197).plan.copy(totals = PlanTotals(197_000.0, 132.0, 35.0, 172.0))
        text("Plan the rest with this").performScrollTo()
        picture("51-wishes-in-the-drive")
        text("Plan the rest with this").performClick()
        until { it.offer != null }
        val asked = Json.decodeFromString<yabrp.shared.api.ReplanRequest>(server.asked.last { "/replan" in it.line }.body).via!!
        assertEquals("Charger A", asked.label)
        assertEquals(80.0, asked.chargeToPercent)
        app.runOnUiThread { app.activity.driving.end() }
    }

    /** During a drive. The plan says what the user wanted at the stop, so the page does not look as if yabrp had forgotten it. */
    @Test
    fun `the page of the next stop shows its wishes, and As planned takes one back`() {
        name = "390-dark"
        val asks = yabrp.shared.plan.StopAsks(chargeToPercent = 100.0, stayMinutes = 65.0)
        fun trip(asks: yabrp.shared.plan.StopAsks?) = yabrp.android.drive.nearPlan().plan.run { copy(totals = PlanTotals(180_000.0, 120.0, 30.0, 190.0), stops = stops.mapIndexed { i, it -> if (i == 1) it.copy(wishes = asks) else it }) }
        plan = trip(asks)
        toPlan(Look.DARK)
        app.runOnUiThread { app.activity.driving.demo(model.state.value.plan!!, DemoKind.NORMAL, 20) }
        until { (it.status?.distanceM ?: 0.0) > 3_000 }
        app.runOnUiThread { app.activity.driving.paused.value = true }
        button("Keep north at the top").assertExists()
        app.runOnUiThread { model.openStop(1, app.activity.driving.live.state.value.plan) }
        text("How long?").performScrollTo()
        app.onNodeWithText("Plan the rest with this").assertDoesNotExist()
        val stay = app.onNode(androidx.compose.ui.test.hasText("Stay for") and androidx.compose.ui.test.isSelected())
        stay.assertExists("the stay counts")
        app.onNode(androidx.compose.ui.test.hasText("100%") and androidx.compose.ui.test.isSelected()).assertExists("and the target")
        picture("53-wishes-that-count")
        app.onAllNodesWithText("As planned")[0].performScrollTo().performClick()
        text("Plan the rest with this").performScrollTo().performClick()
        until { server.asked.any { one -> "/replan" in one.line && "allWishes" in one.body } }
        val asked = Json.decodeFromString<yabrp.shared.api.ReplanRequest>(server.asked.last { "/replan" in it.line && "allWishes" in it.body }.body)
        assertTrue(asked.allWishes)
        assertEquals(asks.copy(stayMinutes = null), StopWish(asked.via!!.minArrivalPercent?.toInt(), asked.via!!.chargeToPercent?.toInt(), null, asked.via!!.stayMinutes?.toInt(), asked.via!!.chargeNear, asked.via!!.stayCharge).asks())
        app.runOnUiThread { app.activity.driving.end() }
    }

    @Test
    fun `a changed access code asks on the page where the user is`() {
        name = "390-dark"
        toPlan(Look.DARK)
        code = 401
        app.runOnUiThread { model.plan() }
        text("Your server has a new access code").performScrollTo().assertIsDisplayed()
        picture("52-new-code")
        code = 200
        app.onAllNodesWithText("Access code")[0].performTextInput("abcd-efgh-jkmn")
        text("Use this code").performScrollTo().performClick()
        assertTrue(comes { !model.state.value.codeRefused })
        assertEquals("abcd-efgh-jkmn", model.code)
    }

    @Test
    fun `the drives of this phone`() {
        name = "390-dark"
        toPlan(Look.DARK)
        val points = (0..40).map { yabrp.android.drive.DrivePoint(1_798_000_000_000 + it * 180_000L, it * 4_000.0, if (it < 25) 90 - it * 3.0 else 80 - (it - 25) * 2.5, 85.0) }
        val record = yabrp.android.drive.DriveRecord(
            points.first().ms, points.last().ms, "Oslo, Norway", "Lillehammer, Norway", 160_000.0, 90.0, 42.0,
            listOf(yabrp.android.drive.ChargeRecord("Mer Stange", 18.0, 80.0, points[24].ms, points[25].ms)), 32.0, true, points,
        )
        app.runOnUiThread { model.keepDrive(record); model.keepDrive(record.copy(startMs = record.startMs + 90_000_000, endMs = record.endMs + 90_000_000, from = "Lillehammer", to = "Oslo", charges = emptyList(), endPercent = 20.0, live = false)) }
        button("Settings").performClick()
        tap("Your drives")
        text("320 km").assertIsDisplayed()
        picture("45-drives")
        text("Oslo to Lillehammer").performClick()
        text("Mer Stange").performScrollTo()
        picture("46-one-drive")
        tap("Forget this drive")
        text("160 km").assertIsDisplayed()
        assertEquals(1, model.state.value.drives.size)
    }

    @Test
    fun `a guess says why there are no turns, and is no road on the map`() {
        name = "390-dark"
        plan = roadPlan(chargerKm = 150, endKm = 200).plan.copy(totals = PlanTotals(200_000.0, 134.0, 30.0, 169.0), estimated = true)
        toPlan(Look.DARK)
        app.runOnUiThread { app.activity.driving.demo(model.state.value.plan!!, DemoKind.NORMAL, 20) }
        until { (it.status?.distanceM ?: 0.0) > 3_000 }
        app.runOnUiThread { app.activity.driving.paused.value = true }
        text("No turns yet").assertIsDisplayed()
        button("The road service did not answer, so the road is a guess. yabrp asks again.").assertIsDisplayed()
        picture("53-guess")
        app.runOnUiThread { app.activity.driving.end() }
    }

    @Test
    fun `on a ferry`() {
        name = "390-dark"
        plan = roadPlan(ferry = 40..60).plan.copy(totals = PlanTotals(180_000.0, 120.0, 30.0, 155.0))
        toPlan(Look.DARK)
        app.runOnUiThread { app.activity.driving.demo(model.state.value.plan!!, DemoKind.NORMAL, 100) }
        until { (it.status?.distanceM ?: 0.0) > 45_000 }
        text("Ferry").assertIsDisplayed()
        text("stays the same on board").assertIsDisplayed()
        assertTrue(app.activity.driving.live.state.value.notice == null)
        picture("34-on-board")
        app.runOnUiThread { app.activity.driving.end() }
    }
}
