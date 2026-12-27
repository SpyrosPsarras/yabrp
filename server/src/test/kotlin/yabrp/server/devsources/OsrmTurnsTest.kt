package yabrp.server.devsources

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import yabrp.server.planner.LatLon
import yabrp.server.planner.Route
import yabrp.server.planner.RouteLeg
import yabrp.server.planner.RouteStep
import yabrp.server.planner.turns
import yabrp.shared.plan.Turn
import yabrp.shared.plan.TurnLane
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OsrmTurnsTest {
    private fun read(json: String) = turn(Json.parseToJsonElement(json).jsonObject)

    @Test
    fun `steps become sentences`() {
        assertEquals("At the roundabout, take the 2nd exit onto 162", read("""{"name":"Main Street","ref":"162; Ring 1","maneuver":{"type":"roundabout","modifier":"right","exit":2}}""")?.text)
        assertEquals("Take the exit on the right toward Hamar and Lillehammer", read("""{"name":"","destinations":"E 6: Hamar, Lillehammer, Trondheim","maneuver":{"type":"off ramp","modifier":"slight right"}}""")?.text)
        assertEquals("Turn left", read("""{"name":"","maneuver":{"type":"turn","modifier":"left"}}""")?.text)
        assertNull(read("""{"name":"Main Street","maneuver":{"type":"new name","modifier":"straight"}}"""))
        assertNull(read("""{"name":"Main Street","maneuver":{"type":"exit roundabout","modifier":"right","exit":2}}"""))
        assertNull(read("""{"name":"Main Street"}"""))
    }

    @Test
    fun `lanes tell which one is good`() {
        val lanes = read("""{"name":"A","maneuver":{"type":"turn","modifier":"right"},"intersections":[{"lanes":[{"valid":false,"indications":["straight"]},{"valid":true,"indications":["right"]}]}]}""")!!.lanes

        assertEquals(listOf(TurnLane(listOf("straight"), false), TurnLane(listOf("right"), true)), lanes)
    }

    @Test
    fun `turns get their place on the line, and each leg ends with an arrival`() {
        val (a, b, c) = listOf(LatLon(60.0, 10.0), LatLon(60.01, 10.0), LatLon(60.03, 10.0))
        val left = Turn(0.0, "Turn left", "turn", "left")
        fun leg(vararg steps: RouteStep) = RouteLeg(1.0, 1.0, 1.0, steps.toList())

        val turns = turns(Route(listOf(a, b, c), listOf(leg(RouteStep(1.0, 1.0, listOf(a, b))), leg(RouteStep(1.0, 1.0, listOf(b, c), turn = left)))), listOf("Charger", "Town"))

        assertEquals(listOf("Arrive at Charger", "Turn left", "Arrive at Town"), turns.map { it.text })
        assertEquals(listOf(1111, 1111, 3335), turns.map { it.lineM.toInt() })
    }
}
