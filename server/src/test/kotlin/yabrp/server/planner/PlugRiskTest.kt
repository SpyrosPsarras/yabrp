package yabrp.server.planner

import kotlinx.coroutines.test.runTest
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** From the first real drive: one plug of 50 kW, and four of 150 kW half a kilometre further. The car takes 40 kW at both. */
class PlugRiskTest {
    private fun station(name: String, km: Double, kw: Double, plugs: Int?, eastKm: Double = 0.0) =
        Charger("test:$name", name, at(km, eastKm), null, listOf(Connector(Plug.CCS2, kw, plugs)), "test", "Test data", null)

    private suspend fun chosen(vararg chargers: Charger, start: Double = 90.0, km: Double = 200.0, wishes: Preferences = Preferences()): String {
        val plan = Planner(FakeRoutes(), FakeElevations(), FakeWeather(), FakeChargers(*chargers)).plan(PlanRequest(listOf(stop(0.0), stop(km, "End")), start, "car", preferences = wishes), eGolf())
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        return plan.stops.single { it.charger != null }.name
    }

    @Test
    fun `with about the same time the station with more plugs wins`() = runTest {
        assertEquals("Four", chosen(station("One", 100.0, 50.0, 1), station("Four", 100.5, 150.0, 4)))
        assertEquals("Four", chosen(station("Four", 99.5, 150.0, 4), station("One", 100.0, 50.0, 1)))
        // 400 m beside the road, that is about a minute.
        assertEquals("Four", chosen(station("One", 100.0, 50.0, 1), station("Four", 100.0, 150.0, 4, eastKm = 0.4)))
        assertEquals("Four", chosen(station("Unknown", 100.0, 50.0, null), station("Four", 100.2, 50.0, 4)))
    }

    @Test
    fun `one plug is still better than a long way, and than no charger`() = runTest {
        assertEquals("One", chosen(station("One", 100.0, 50.0, 1), station("Four", 100.0, 50.0, 4, eastKm = 4.5)))
        assertEquals("One", chosen(station("One", 100.0, 50.0, 1)))
    }

    @Test
    fun `the user can look at the time alone`() = runTest {
        // 400 m beside the road, that is about a minute.
        val chargers = arrayOf(station("One", 100.0, 50.0, 1), station("Four", 100.0, 150.0, 4, eastKm = 0.4))
        assertEquals("One", chosen(*chargers, wishes = Preferences(avoidSinglePlug = false)))
        assertEquals("Four", chosen(*chargers))
    }

    @Test
    fun `it counts more the emptier the car arrives`() {
        assertEquals(180.0, plugRisk(1), 0.1)
        assertEquals(1.0, lowArrival(1, 40.0))
        assertEquals(2.0, lowArrival(1, 10.0))
        assertEquals(1.0, lowArrival(2, 10.0))
        assertTrue(plugRisk(2) < 20 && plugRisk(4) < 1)
        assertEquals(plugRisk(2), plugRisk(null))
    }
}
