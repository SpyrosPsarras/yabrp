package yabrp.android

import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.car.app.HandshakeInfo
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.testing.TestCarContext
import androidx.car.app.versioning.CarAppApiLevels
import com.google.android.libraries.mapsplatform.turnbyturn.model.Maneuver
import com.google.android.libraries.mapsplatform.turnbyturn.model.NavInfo
import com.google.android.libraries.mapsplatform.turnbyturn.model.NavState
import com.google.android.libraries.mapsplatform.turnbyturn.model.StepInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import yabrp.android.drive.DriveScreen
import yabrp.android.drive.driving
import yabrp.shared.api.FoundCharger
import yabrp.shared.api.Status
import yabrp.android.drive.LOCATION_ASK
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.VehicleSummary
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanTotals

class TestApp : App() {
    override fun newStore() = object : Store {
        private val saved = mutableMapOf<String, String?>()
        override fun get(name: String) = saved[name].also { MainOnly.look() }
        override fun set(name: String, value: String?) { saved[name] = value }
    }
}

/** The Car App Library checks its own limits when it builds a template. No Google map and no real car here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TestApp::class)
class CarScreenTest {
    private lateinit var car: TestCarContext
    private lateinit var map: CarMap

    @Before
    fun setUp() {
        car = TestCarContext.createCarContext(RuntimeEnvironment.getApplication())
        car.updateHandshakeInfo(HandshakeInfo("test", CarAppApiLevels.LEVEL_7))
        map = CarMap(car)
    }

    @After
    fun tearDown() = drive(Drive())

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(owner: Any) = owner.javaClass.getDeclaredField("mutable").apply { isAccessible = true }.get(owner) as MutableStateFlow<T>
    private fun drive(state: Drive) { flow<Drive>(Guidance).value = state }
    private fun show(plan: Plan?) { flow<AppState>(car.model).value = AppState(connected = true, plan = plan?.let { PlanResponse("p1", it) }).let { it.copy(planned = it.trip) } }
    private fun good(stops: Int = 1) = Plan(PlanStatus.OK, stops = listOf(TRIP[0]) + List(stops) { TRIP[1] } + TRIP[3].copy(validStep = true),
        totals = PlanTotals(330_000.0, 270.0, 27.6, 302.0))

    private fun rows(template: Template): List<Row> {
        val list = (if (template is MapWithContentTemplate) template.contentTemplate else template) as ListTemplate
        return (list.singleList as ItemList).items.map { it as Row }
    }

    private val golf = VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019")
    private fun state(state: AppState) { flow<AppState>(car.model).value = state }
    private fun titles(template: Template) = rows(template).map { it.title.toString() }

    @Test
    fun `before the set-up the car sends a parked driver to the phone`() {
        for (state in listOf(AppState(), AppState(connected = true))) {
            state(state)
            val text = (HomeScreen(car, map).onGetTemplate() as MessageTemplate).message.toString()
            assertTrue(text, "phone" in text && LOOK_LATER in text)
        }
    }

    @Test
    fun `without a plan the car has places to go to`() {
        state(AppState(connected = true, vehicle = golf))
        assertEquals("never an empty list", listOf("Chargers nearby", "Battery 80%", "Add Home and Work"), titles(HomeScreen(car, map).onGetTemplate()))
        val home = Place("Storgata 1, Hamar", 60.79, 11.07)
        val recent = (1..9).map { Place("Town $it", 60.0 + it, 10.0) }
        state(AppState(connected = true, vehicle = golf, places = mapOf("Cabin" to home, "Work" to home, "Home" to home), recent = recent, plan = PlanResponse("p1", good())))
        val rows = titles(HomeScreen(car, map).onGetTemplate())
        assertEquals(listOf("Hamar to Dombås", "Home", "Work", "Chargers nearby"), rows.take(4).map { it.replace(Regex("^.* to Dombås"), "Hamar to Dombås") })
        assertEquals("More places and trips", rows.last())
        assertTrue("${rows.size}", rows.size <= 6)
        // A new trip without a plan: the one before is still the first row, and a tap brings it back.
        val old = listOf(Place("Oslo", 59.9, 10.7), Place("Dombås", 62.07, 9.12))
        state(AppState(connected = true, vehicle = golf, stops = listOf(HERE, home), before = OldTrip(old, plan = PlanResponse("p1", good()))))
        val first = rows(HomeScreen(car, map).onGetTemplate()).first()
        assertTrue("${first.title}", first.title.toString().endsWith("to Dombås"))
        first.onClickDelegate!!.sendClick(object : androidx.car.app.OnDoneCallback {})
        assertEquals(old to "p1", car.model.state.value.run { stops to plan?.id })
    }

    @Test
    fun `a plan on its way, a failure and an old plan each say what to do`() {
        fun message() = PlanScreen(car, map).onGetTemplate() as MessageTemplate
        val asked = AppState(connected = true, vehicle = golf, stops = listOf(Place("Oslo", 59.9, 10.7), Place("Home", 60.79, 11.07)), plan = PlanResponse("p1", good()))
        state(asked.copy(error = "Cannot reach your server"))
        assertEquals("not the old plan as if it were the answer", "Cannot reach your server", message().message.toString())
        assertEquals(listOf("Try again", "Back"), message().actions.map { it.title.toString() })
        state(asked.copy(stops = listOf(HERE, Place("Home", 60.79, 11.07)), error = "yabrp does not know where you are"))
        assertTrue("first the yes of the user", LOCATION_ASK in message().message.toString() && LOOK_LATER in message().message.toString())
        assertEquals(listOf("No", "Allow"), message().actions.map { it.title.toString() })
        state(asked.copy(stops = listOf(HERE, Place("Home", 60.79, 11.07)), error = "yabrp does not know where you are", location = true))
        assertEquals(listOf("Ask on the phone"), message().actions.map { it.title.toString() })
        assertTrue("then the permission", "location" in message().message.toString())
        state(asked.copy(plan = null))
        assertTrue(message().actions.isNotEmpty())
        // The phone changed the trip, so Start drive would drive the wrong one.
        state(asked)
        val template = PlanScreen(car, map).onGetTemplate() as MapWithContentTemplate
        assertEquals("The trip changed", titles(template).first())
        assertEquals("Plan again", template.actionStrip!!.actions.single().title.toString())
        // A server that is away does no harm to a plan that is there.
        state(asked.copy(planned = asked.trip, error = "Cannot reach your server"))
        assertEquals("Start with 80%", titles(PlanScreen(car, map).onGetTemplate()).first())
    }

    @Test
    fun `a long plan shows at once the road, a first charger, the seconds and Cancel`() {
        val asked = AppState(connected = true, vehicle = golf, stops = listOf(HERE, Place("Dombås, Norway", 62.07, 9.12)), busy = "Planning your trip", status = Status("1", "dev", 10, 60))
        state(asked)
        val screen = PlanScreen(car, map)
        val first = screen.onGetTemplate()
        assertEquals(listOf("Planning", "1  Charge", "B  Dombås"), titles(first))
        assertEquals("0 s", rows(first)[0].texts[0].toString())
        assertEquals("Cancel", (first as MapWithContentTemplate).actionStrip!!.actions.single().title.toString())
        val line = listOf(59.91 to 10.75, 62.07 to 9.12)
        state(asked.copy(waitHint = "Loading the chargers of Norway, almost done.", early = Early(line, 330_000.0, 270.0, FoundCharger(CHARGER.copy(powerKw = 150.0), 60.79, 11.07, 120_000.0, 30.0))))
        val known = screen.onGetTemplate()
        assertEquals("the same titles, so the car takes it as a refresh and counts no step", titles(first), titles(known))
        assertEquals(listOf("~ Charger A", "120 km · 150 kW"), rows(known)[1].texts.map { it.toString() })
        assertEquals("4 h 30 min + charging · 330 km", rows(known)[2].texts[0].toString())
        assertEquals("Loading the chargers of Norway, almost done.", rows(known)[0].texts[1].toString())
        state(asked.copy(early = Early(line, 30_000.0, 20.0, noCharge = true)))
        assertEquals("~ None", rows(screen.onGetTemplate())[1].texts[0].toString())
        state(asked.copy(status = Status("1", "google", 10, 60)))
        assertEquals("a road from Google costs money", listOf("Planning", "B  Dombås"), titles(screen.onGetTemplate()))
    }

    @Test
    fun `a drive that waits for its answer is the first place in the car`() {
        state(AppState(connected = true, vehicle = golf))
        car.driving.keptTo.value = "Dombås, Norway"
        try {
            assertEquals("Go on to Dombås", titles(HomeScreen(car, map).onGetTemplate()).first())
        } finally {
            car.driving.keptTo.value = null
        }
    }

    @Test
    fun `the battery changes with taps`() {
        state(AppState(connected = true, vehicle = golf, battery = 80))
        val rows = (BatteryScreen(car).onGetTemplate() as ListTemplate).singleList!!.items.map { it as Row }
        assertEquals(listOf("Battery when you leave", "5% more", "5% less", "1% more", "1% less"), rows.map { it.title.toString() })
        rows[1].onClickDelegate!!.sendClick(object : androidx.car.app.OnDoneCallback {})
        assertEquals(85, car.model.state.value.battery)
    }

    @Test
    fun `the plan view lists battery and stops beside the map`() {
        show(good())
        val template = PlanScreen(car, map).onGetTemplate()
        assertTrue(template is MapWithContentTemplate)
        val rows = rows(template)
        assertEquals(listOf("Start with 80%", "1  Charger A", "B  Dombås"), rows.map { it.title.toString() })
        assertEquals("Arrive 21%, leave 71%", rows[1].texts[0].toString())
    }

    @Test
    fun `an older car shows the list without a map`() {
        car.updateHandshakeInfo(HandshakeInfo("test", CarAppApiLevels.LEVEL_6))
        show(good())
        assertEquals(3, rows(PlanScreen(car, map).onGetTemplate()).size)
    }

    @Test
    fun `a long plan stays inside the limit of the car and goes on`() {
        show(good(stops = 20))
        val first = rows(PlanScreen(car, map).onGetTemplate())
        assertTrue("${first.size}", first.size <= 6)
        assertTrue(first.last().title.toString(), "more stops" in first.last().title.toString())
        assertTrue(rows(PlanScreen(car, map, first = 5).onGetTemplate()).first().title.toString().startsWith("5  "))
    }

    @Test
    fun `a plan that fails says why`() {
        show(good().copy(status = PlanStatus.INVALID, reason = "No charger between km 210 and 340"))
        assertEquals("No charger between km 210 and 340", rows(PlanScreen(car, map).onGetTemplate()).first().texts[0].toString())
    }

    private fun turn(state: Int = NavState.ENROUTE): NavInfo {
        val icon = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val step = StepInfo(Maneuver.TURN_RIGHT, "E6", "E6", "Turn right onto E6", null, 0, null, null, null, null, null, icon, null)
        return NavInfo.builder().setNavState(state).setCurrentStep(step).setRemainingSteps(emptyArray()).setRouteChanged(false)
            .setDistanceToCurrentStepMeters(300).setTimeToCurrentStepSeconds(30).setDistanceToNextDestinationMeters(60_000).setTimeToNextDestinationSeconds(2100).build()
    }

    @Test
    fun `guidance shows the turn, the next charger and the battery`() {
        drive(Drive(running = true, stops = TRIP, turn = turn()))
        val template = DriveScreen(car, map).onGetTemplate() as NavigationTemplate
        assertEquals("Turn right onto E6", (template.navigationInfo as RoutingInfo).currentStep!!.cue.toString())
        assertEquals("Charger A, arrive 21%, charge to 71%. Battery about 51%", template.destinationTravelEstimate!!.tripText.toString())
    }

    @Test
    fun `guidance shows waiting, rerouting and arrival`() {
        fun info() = (DriveScreen(car, map).onGetTemplate() as NavigationTemplate).navigationInfo
        drive(Drive(running = true, stops = TRIP, message = "Finding the route"))
        assertEquals("Finding the route", (info() as MessageInfo).title.toString())
        drive(Drive(running = true, stops = TRIP, turn = turn(NavState.REROUTING)))
        assertTrue((info() as RoutingInfo).isLoading)
        drive(Drive(running = true, stops = TRIP, turn = turn(), arrived = true))
        assertEquals("Charge to 71%, about 28 min", (info() as MessageInfo).title.toString())
    }

    @Test
    fun `every turn and lane has a shape that the display of the car knows`() {
        val sides = listOf(null, "straight", "slight left", "left", "sharp left", "slight right", "right", "sharp right", "uturn")
        for (type in listOf("depart", "arrive", "turn", "end of road", "continue", "fork", "merge", "on ramp", "off ramp", "roundabout", "rotary", "something new")) for (side in sides) for (exit in listOf(null, 0, 3)) {
            val turn = yabrp.shared.plan.Turn(0.0, "Turn", type, side, exit, listOf(yabrp.shared.plan.TurnLane(listOf("left", "straight"), true), yabrp.shared.plan.TurnLane(emptyList(), false), yabrp.shared.plan.TurnLane(listOf("none"), false)))
            val step = carStep(turn)
            assertTrue("$type $side $exit", step.maneuver!!.type != androidx.car.app.navigation.model.Maneuver.TYPE_UNKNOWN)
            assertTrue(step.lanes.flatMap { it.directions }.none { it.shape == androidx.car.app.navigation.model.LaneDirection.SHAPE_UNKNOWN })
        }
        assertEquals(androidx.car.app.navigation.model.Maneuver.TYPE_FORK_LEFT, carManeuver(yabrp.shared.plan.Turn(0.0, "", "fork", "slight left")))
    }

    @Test
    fun `missing values of the turn feed do no harm`() {
        carStep(StepInfo.builder().setManeuver(Maneuver.UNKNOWN).build())
        estimate(null, null, "x")
        estimate(-5, -5)
    }

    @Test
    fun `Google's guidance stays off, also when the server sends an Android key`() {
        show(good())
        state(car.model.state.value.copy(mapKey = MapKey.READY, map = MapKind.GOOGLE))
        assertFalse(googleGuides(MapKey.READY))
        Guidance.start(car.applicationContext as App, car.model.state.value.plan!!, null)
        assertEquals("nothing reached Google", Drive(), Guidance.state.value)
        val template = PlanScreen(car, map).onGetTemplate() as MapWithContentTemplate
        assertEquals("Start drive", template.actionStrip!!.actions.single().title.toString())
        assertEquals("a drive needs a map that shows the car", MapKind.OSM, driveMap(car.model.state.value, drives = true))
        assertEquals(MapKind.GOOGLE, driveMap(car.model.state.value, drives = false))
    }

    @Test
    fun `the app holds no key and asks for no unwanted permission`() {
        val app = RuntimeEnvironment.getApplication()
        val meta = app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA).metaData
        assertTrue(meta.keySet().none { "API_KEY" in it })
        val asked = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions!!.map { it.substringAfterLast('.') }
        for (name in listOf("ACCESS_BACKGROUND_LOCATION", "RECEIVE_BOOT_COMPLETED", "BLUETOOTH_SCAN")) assertFalse(name, name in asked)
        assertTrue("ACCESS_FINE_LOCATION" in asked)
    }
}
