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
import yabrp.shared.api.PlanResponse
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanTotals

class TestApp : App() {
    override fun newStore() = object : Store {
        private val saved = mutableMapOf<String, String?>()
        override fun get(name: String) = saved[name]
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
    private fun show(plan: Plan?) { flow<AppState>(car.model).value = AppState(connected = true, plan = plan?.let { PlanResponse("p1", it) }) }
    private fun good(stops: Int = 1) = Plan(PlanStatus.OK, stops = listOf(TRIP[0]) + List(stops) { TRIP[1] } + TRIP[3].copy(validStep = true),
        totals = PlanTotals(330_000.0, 270.0, 27.6, 302.0))

    private fun rows(template: Template): List<Row> {
        val list = (if (template is MapWithContentTemplate) template.contentTemplate else template) as ListTemplate
        return (list.singleList as ItemList).items.map { it as Row }
    }

    @Test
    fun `without a plan the car says where to make one`() {
        show(null)
        assertTrue("phone" in (PlanScreen(car, map).onGetTemplate() as MessageTemplate).message.toString())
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
    fun `missing values of the turn feed do no harm`() {
        carStep(StepInfo.builder().setManeuver(Maneuver.UNKNOWN).build())
        estimate(null, null, "x")
        estimate(-5, -5)
    }

    @Test
    fun `navigation without a key is refused with a reason`() {
        show(good())
        Guidance.start(car.applicationContext as App, car.model.state.value.plan!!, null)
        assertFalse(Guidance.state.value.running)
        assertTrue("Google key" in Guidance.state.value.message!!)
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
