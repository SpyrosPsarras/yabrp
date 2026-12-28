package yabrp.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.shared.api.CarNumbers
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarFacts
import yabrp.shared.plan.VehiclePlug

class OwnCarTest {
    private val numbers = CarNumbers("Volkswagen e-Golf 2019", 32.0, 35.8, 190.0, 1615.0, 7.2, 40.0, setOf(VehiclePlug.TYPE2, VehiclePlug.CCS2))
    private val golf = VehicleSummary("vw-e-golf-2019", numbers.name, CarFacts(190.0, 32.0, 35.8), numbers)
    private val mine = VehicleSummary("own-1", "Our Golf", CarFacts(210.0, 32.0, 35.8), numbers.copy(name = "Our Golf", referenceWhPerKm = 210.0), own = true)
    private var list = listOf(golf)
    private val server = TinyServer { asked ->
        when {
            asked.line.startsWith("POST /api/v1/vehicles ") -> 200 to Json.encodeToString(mine.also { list = listOf(it, golf) })
            asked.line.startsWith("DELETE /api/v1/vehicles/own-1 ") -> 204 to "".also { list = listOf(golf) }
            "/settings" in asked.line -> 200 to asked.body
            else -> 200 to Json.encodeToString(list)
        }
    }
    private val saved = mutableMapOf("server" to server.url, "token" to "", "vehicle" to Json.encodeToString(golf))
    private val store = object : Store {
        override fun get(name: String) = saved[name]
        override fun set(name: String, value: String?) { if (value == null) saved -= name else saved[name] = value }
    }
    private val main = MainThread()
    private fun model() = Model(store, CoroutineScope(SupervisorJob() + main), { MapKey.NONE }, { null }, { listOf(it) }, { 1_000_000L })

    @After fun stop() = server.close()

    @Test
    fun `the page reads what was typed, and a field without a number stops it`() {
        val typed = ownNumbers(" Our Golf ", listOf("32", "35,8", "21", "1615", "40", "7.2"), setOf(VehiclePlug.CCS2), "vw-e-golf-2019")
        assertEquals(CarNumbers("Our Golf", 32.0, 35.8, 210.0, 1615.0, 7.2, 40.0, setOf(VehiclePlug.CCS2), "vw-e-golf-2019"), typed)
        assertEquals(550.0, ownNumbers("Van", listOf("32", "35", "55", "1615", "40", "7"), setOf(VehiclePlug.CCS2), null)!!.referenceWhPerKm, 0.0)
        assertNull(ownNumbers("Van", listOf("32", "", "21", "1615", "40", "7"), setOf(VehiclePlug.CCS2), null))
    }

    @Test
    fun `a new own car is chosen, and when it is deleted no car is chosen`() {
        val model = model()
        var closed = 0
        model.saveCar(null, mine.numbers!!, { closed++ })
        main.idle()
        assertEquals("own-1", model.state.value.vehicle?.id)
        assertEquals(listOf("own-1", golf.id), model.state.value.vehicles.map { it.id })
        assertTrue(server.asked.any { it.line.startsWith("POST /api/v1/vehicles ") && "Our Golf" in it.body })
        assertEquals("own-1", model().state.value.vehicle?.id)

        model.deleteCar("own-1") { closed++ }
        main.idle()
        assertEquals(null, model.state.value.error)
        assertNull(model.state.value.vehicle)
        assertEquals(listOf(golf.id), model.state.value.vehicles.map { it.id })
        assertNull(saved["vehicle"])
        assertEquals(2, closed)
    }
}
