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
import yabrp.android.drive.DemoDrive
import yabrp.android.drive.DemoKind
import yabrp.android.drive.LiveDrive
import yabrp.android.drive.roadPlan
import yabrp.shared.api.ShownReply
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarFacts
import yabrp.shared.car.CarSettings
import yabrp.shared.car.CarValues
import yabrp.shared.car.Learned
import yabrp.shared.car.Lesson
import java.time.ZoneOffset

class CarNumbersTest {
    private val facts = CarFacts(190.0, 32.0, 35.8)
    private val golf = VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019", facts)
    private var onServer = CarSettings()
    private var answers = true
    private val server = TinyServer { asked ->
        when {
            !answers -> 500 to "x"
            "/settings" in asked.line -> 200 to Json.encodeToString(onServer.newer(Json.decodeFromString<CarSettings>(asked.body)).also { onServer = it })
            "/status" in asked.line -> 200 to """{"version":"1","sources":"dev","chargers":10,"chargerAgeS":60}"""
            else -> 200 to Json.encodeToString(listOf(golf))
        }
    }
    private val saved = mutableMapOf("server" to server.url, "token" to "", "vehicle" to Json.encodeToString(golf))
    private val store = object : Store {
        override fun get(name: String) = saved[name]
        override fun set(name: String, value: String?) { if (value == null) saved -= name else saved[name] = value }
    }
    private var clock = 1_000_000L
    private fun model() = Model(store, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), { MapKey.NONE }, { null }, { listOf(it) }, { clock })
    private fun Model.waitFor(what: (AppState) -> Boolean) = runBlocking { withTimeout(10_000) { state.first(what) } }
    private fun waitServer(what: (CarSettings) -> Boolean) { repeat(200) { if (!what(onServer)) Thread.sleep(20) }; assertTrue("$onServer", what(onServer)) }

    @After fun stop() = server.close()

    @Test
    fun `the user may type what a Volkswagen shows, or Wh`() {
        assertEquals(155.0, whPerKm("15,5")!!, 1e-9)
        assertEquals(155.0, whPerKm(" 15.5")!!, 1e-9)
        assertEquals(155.0, whPerKm("155")!!, 1e-9)
        for (bad in listOf("", "x", "3", "900")) assertNull(bad, whPerKm(bad))
        assertEquals("15.5 kWh/100 km", consumption(155.0))
        assertEquals("19 kWh/100 km", consumption(190.0))
    }

    @Test
    fun `the page says where the number comes from`() {
        assertTrue("5%" in learnedText(null, facts))
        val learned = Learned(201.0, 0.08, 243.4, 3, 0, 0)
        assertEquals("Learned from 243 km in 3 drives, since 1 January. The profile says 19 kWh/100 km.", learnedText(learned, facts, ZoneOffset.UTC))
        assertTrue("only the consumption" in batteryText(CarSettings(learned = learned)))
        assertTrue("dongle" in batteryText(CarSettings(learned = learned.copy(usableKwh = 28.0))))
        assertTrue("Set by you" in batteryText(CarSettings(usableKwh = 28.0)))
    }

    @Test
    fun `a change survives a restart, reaches the server, and makes the plan old`() {
        val model = model()
        model.changeCar { copy(automatic = false, referenceWhPerKm = 210.0) }
        model.changeCar { battery(28.0, facts, changedMs) }
        assertEquals(CarValues(210.0, 28.0), model.state.value.car.values())
        assertEquals(CarValues(210.0, 28.0), model.state.value.trip.car)
        waitServer { it.values() == CarValues(210.0, 28.0) }
        assertEquals(CarValues(210.0, 28.0), model().state.value.car.values())
    }

    @Test
    fun `the newer numbers of the web page win, and without a server the own ones stay`() {
        onServer = CarSettings(automatic = false, referenceWhPerKm = 222.0, changedMs = clock + 5)
        val model = model().apply { refresh() }
        model.waitFor { it.car.values().referenceWhPerKm == 222.0 }
        answers = false
        clock += 10_000
        model.changeCar { copy(referenceWhPerKm = 200.0) }
        Thread.sleep(200)
        assertEquals(200.0, model.state.value.car.values().referenceWhPerKm!!, 0.0)
    }

    @Test
    fun `the number of the display starts the learning, or is the manual number`() {
        val model = model()
        val shown = ShownReply(250.0, 25.0, 160.0, true, 228.0, "x")
        model.useShown(shown, 800.0)
        assertEquals(228.0, model.state.value.car.values().referenceWhPerKm!!, 0.0)
        assertTrue("what your car showed" in learnedText(model.state.value.car.learned, facts))
        model.changeCar { copy(automatic = false) }
        model.useShown(shown.copy(adviceWhPerKm = 175.0), null)
        assertEquals(175.0, model.state.value.car.values().referenceWhPerKm!!, 0.0)
    }

    /** Drives the plan with a car that needs 25% more, and gives what the drive taught. */
    private fun drive(demo: Boolean = false, weather: Boolean = true, toKm: Double = 95.0): List<Triple<Lesson, Double, Double>> {
        val taught = mutableListOf<Triple<Lesson, Double, Double>>()
        val plan = roadPlan().run { copy(plan = plan.copy(weatherIncluded = weather, referenceWhPerKm = 190.0)) }
        val live = LiveDrive(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), { YabrpClient("http://127.0.0.1:1", "") }, { "x" }, {}, onLesson = { lesson, reference, battery -> taught += Triple(lesson, reference, battery) })
        live.start(plan, demo)
        val car = DemoDrive(plan.plan, DemoKind.MORE_USE, 1_000.0)
        while ((live.state.value.status?.distanceM ?: 0.0) < toKm * 1000) live.add(car.next() ?: break)
        live.stop()
        return taught
    }

    @Test
    fun `a real drive teaches the car, a demo never does`() {
        val (lesson, reference, battery) = drive().single()
        assertEquals(190.0, reference, 0.0)
        assertEquals(32.0, battery, 1e-9)
        assertEquals(1.25, lesson.factor, 0.08)
        val model = model()
        model.learn(lesson, reference, battery)
        val now = model.state.value.car
        assertTrue("$now", now.values().referenceWhPerKm!! in 195.0..199.6)
        assertEquals(1, now.learned!!.drives)
        assertEquals(emptyList<Any>(), drive(demo = true))
        assertEquals("no forecast, so it could have been the wind", emptyList<Any>(), drive(weather = false))
    }

    @Test
    fun `a manual number does not move`() {
        val (lesson, reference, battery) = drive().single()
        val model = model()
        model.changeCar { copy(automatic = false, referenceWhPerKm = 180.0) }
        model.learn(lesson, reference, battery)
        assertEquals(180.0, model.state.value.car.values().referenceWhPerKm!!, 0.0)
        assertFalse(model.state.value.car.automatic)
    }
}
