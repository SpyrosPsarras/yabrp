package yabrp.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.VehicleSummary
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanTotals

class ModelTest {
    private val saved = mutableMapOf<String, String>()
    private val store = object : Store {
        override fun get(name: String) = saved[name]
        override fun set(name: String, value: String?) { if (value == null) saved -= name else saved[name] = value }
    }
    private var position: Pair<Double, Double>? = 59.91 to 10.75
    private var status = """{"version":"1","sources":"dev","chargers":10,"chargerAgeS":60}"""
    private var plan = Plan(PlanStatus.OK, stops = TRIP, alternatives = listOf(PlanAlternative(TRIP.take(2) + TRIP.last(), PlanTotals(1.0, 1.0, 1.0, 1.0))))
    private var found = """[{"label":"Trondheim, Norway","lat":63.43,"lon":10.4,"placeId":"t1"}]"""
    private var clock = 1_000L
    private var links = { url: String -> listOf(url) }

    private val server = TinyServer { asked ->
        when {
            asked.headers["authorization"] != "Bearer good" -> 401 to """{"code":"UNAUTHORIZED","message":"x"}"""
            "/status" in asked.line -> 200 to status
            "/vehicles" in asked.line -> 200 to """[{"id":"e-golf","name":"e-Golf"}]"""
            "/search" in asked.line -> 200 to found
            else -> 200 to Json.encodeToString(PlanResponse("p1", plan))
        }
    }

    private fun model() = Model(store, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        { if (it == null) MapKey.NONE else MapKey.READY }, { position }, { links(it) }, { clock })

    @After
    fun stop() = server.close()

    private fun Model.waitFor(what: (AppState) -> Boolean = { it.busy == null }) = runBlocking { withTimeout(10_000) { state.first(what) } }

    private fun connected() = model().apply {
        connect(server.url, "good")
        waitFor()
        chooseCar(state.value.vehicles.single())
    }

    private fun ready() = connected().apply {
        openSearch(1)
        search("trondheim")
        // The app does all this on the main thread. Here the search ends on its own thread, so wait for its end too.
        pick(waitFor { it.results != null && it.busy == null }.results!!.single())
    }

    private fun request() = Json.decodeFromString<PlanRequest>(server.asked.last { "/plans" in it.line }.body)

    @Test
    fun `first run asks for the server, then the car, then the trip`() {
        val model = model()
        assertEquals(Screen.SETUP, model.state.value.screen)
        model.connect(server.url, " good ")
        assertEquals(Screen.CAR, model.waitFor().screen)
        model.chooseCar(VehicleSummary("e-golf", "e-Golf"))
        assertEquals(Screen.FORM, model.state.value.screen)
        assertEquals("a restart skips the first run", Screen.FORM, model().state.value.screen)
        assertEquals("e-Golf", model().state.value.vehicle!!.name)
    }

    @Test
    fun `a wrong token or address keeps the setup open and saves nothing`() {
        val model = model()
        model.connect(server.url, "bad")
        assertTrue("token" in model.waitFor().error!!)
        model.connect("http://example.com", "good")
        assertTrue("https" in model.waitFor().error!!)
        assertEquals(Screen.SETUP, model.state.value.screen)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a car that this server does not have is not kept`() {
        saved["vehicle"] = """{"id":"gone","name":"Old"}"""
        val model = model()
        model.connect(server.url, "good")
        assertNull(model.waitFor().vehicle)
    }

    @Test
    fun `the map key comes with the status`() {
        status = """{"version":"1","sources":"google","chargers":10,"androidKey":"k"}"""
        assertEquals(MapKey.READY, connected().state.value.mapKey)
        server.close()
        assertEquals("the next start has it without the server", MapKey.READY, model().state.value.mapKey)
    }

    @Test
    fun `a picked place carries the typed text, not the text of the search service`() {
        val model = ready()
        assertEquals(Place("Trondheim", 63.43, 10.4, "t1"), model.state.value.stops[1])
        assertEquals(Screen.FORM, model.state.value.screen)
    }

    @Test
    fun `an added stop goes before the destination, and away again without a place`() {
        val model = connected()
        model.addStop()
        assertEquals(Screen.SEARCH, model.state.value.screen)
        assertEquals(1, model.state.value.searchFor)
        assertEquals(3, model.state.value.stops.size)
        assertTrue(model.back())
        assertEquals(2, model.state.value.stops.size)
    }

    @Test
    fun `plans from the current position and keeps the plan for the next start`() {
        val model = ready()
        model.setBattery(64)
        model.plan()
        assertEquals(Screen.PLAN, model.waitFor().screen)
        assertEquals(64.0, request().startBatteryPercent, 0.0)
        assertEquals(59.91, request().stops[0].lat, 0.0)
        assertEquals("Trondheim", request().stops[1].label)
        assertEquals("p1", model().state.value.plan!!.id)
    }

    @Test
    fun `an old plan is deleted, because its route line may not be kept`() {
        val model = ready()
        model.plan()
        model.waitFor()
        clock += 30 * 86_400_000L
        assertNull(model().state.value.plan)
        assertFalse("plan" in saved)
    }

    @Test
    fun `without a position the plan does not start and says why`() {
        position = null
        val model = ready()
        model.plan()
        assertTrue("where you are" in model.waitFor().error!!)
        assertEquals(Screen.FORM, model.state.value.screen)
        assertTrue(server.asked.none { "/plans" in it.line })
    }

    @Test
    fun `a failed plan opens too, but the last good plan stays saved`() {
        val model = ready()
        model.plan()
        model.waitFor()
        plan = Plan(PlanStatus.NOTFOUND, reason = "Too far")
        model.back()
        model.plan()
        assertEquals("Too far", model.waitFor().plan!!.plan.reason)
        assertEquals(PlanStatus.OK, model().state.value.plan!!.plan.status)
    }

    @Test
    fun `a server that is down leaves the form as it was`() {
        val model = ready()
        server.close()
        model.plan()
        assertTrue("reach" in model.waitFor().error!!)
        assertEquals("Trondheim", model.state.value.stops[1]!!.label)
    }

    @Test
    fun `an alternative becomes a checked plan through its own chargers`() {
        val model = ready()
        model.plan()
        model.waitFor()
        model.useAlternative(0)
        model.waitFor()
        assertEquals(listOf(false, true, false), request().stops.map { it.chargeHere })
        assertEquals("the form keeps only the user's places", 2, model.state.value.stops.size)
    }

    @Test
    fun `an alternative that fails leaves the good plan on the screen`() {
        val model = ready()
        model.plan()
        model.waitFor()
        plan = Plan(PlanStatus.ERROR, code = "SOURCE_UNAVAILABLE")
        model.useAlternative(0)
        assertTrue("did not answer" in model.waitFor().error!!)
        assertEquals(PlanStatus.OK, model.state.value.plan!!.plan.status)
    }

    @Test
    fun `cancel stops waiting`() {
        val model = ready()
        model.plan()
        model.cancel()
        assertNull(model.state.value.busy)
        Thread.sleep(200)
        assertEquals(Screen.FORM, model.state.value.screen)
    }

    @Test
    fun `a shared place becomes the destination`() {
        val model = connected()
        links = { listOf(it, "https://www.google.com/maps/place/Nidaros+Cathedral/data=!3d63.4269!4d10.3969") }
        model.share("Nidaros Cathedral\nhttps://maps.app.goo.gl/x")
        assertEquals(listOf(HERE, Place("Nidaros Cathedral", 63.4269, 10.3969)), model.waitFor().stops)
        assertNull(model.state.value.error)
    }

    @Test
    fun `a shared address without a position is searched and marked for a check`() {
        val model = connected()
        model.share("https://maps.google.com/?q=Trondheim+Torg")
        assertEquals(Place("Trondheim Torg", 63.43, 10.4, "t1"), model.waitFor().stops[1])
        assertTrue("Trondheim Torg" in model.state.value.notice!!)
    }

    @Test
    fun `shared directions fill every stop and name what is missing`() {
        val model = connected()
        found = "[]"
        model.share("https://www.google.com/maps/dir/59.91,10.75/Nowhere+Hut/63.43,10.4")
        val state = model.waitFor()
        assertEquals(2, state.stops.size)
        assertTrue(state.notice!!, "2 of 3" in state.notice && "Nowhere Hut" in state.notice)
    }

    @Test
    fun `a share that cannot be read says so and offers the search`() {
        val model = connected()
        model.share("Nidaros Cathedral")
        assertEquals(Screen.SEARCH, model.waitFor().screen)
        assertEquals("Nidaros Cathedral", model.state.value.searchText)
        assertTrue(model.state.value.notice!!.isNotBlank())
        model.share("https://www.google.com/maps/placelists/list/abc")
        assertTrue("list" in model.waitFor().error!!)
    }

    @Test
    fun `a share before the first run waits for it`() {
        val model = model()
        model.share("https://www.google.com/maps/place/Nidaros+Cathedral/data=!3d63.4269!4d10.3969")
        assertEquals(Screen.SETUP, model.state.value.screen)
        model.connect(server.url, "good")
        model.waitFor()
        model.chooseCar(model.state.value.vehicles.single())
        assertEquals("Nidaros Cathedral", model.waitFor { it.stops[1] != null }.stops[1]!!.label)
    }

    @Test
    fun `the app is dark until the user chooses, and remembers the choice`() {
        assertEquals(Look.DARK, model().state.value.look)
        model().setLook(Look.DEVICE)
        assertEquals(Look.DEVICE, model().state.value.look)
        saved["look"] = "from a newer app"
        assertEquals(Look.DARK, model().state.value.look)
    }

    @Test
    fun `back leaves the app only from the form`() {
        val model = ready()
        assertFalse(model.back())
        model.plan()
        model.waitFor()
        assertTrue(model.back())
        assertEquals(Screen.FORM, model.state.value.screen)
    }
}
