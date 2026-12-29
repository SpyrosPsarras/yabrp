package yabrp.server.devsources

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import yabrp.server.planner.LatLon
import yabrp.server.planner.Route
import yabrp.server.planner.RouteLeg
import yabrp.server.planner.RouteStep
import yabrp.server.planner.roads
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
    fun `the card gets what is on the sign`() {
        val exit = read("""{"name":"","ref":"E 6","destinations":"180: Hurdal, Eidsvoll Verk","exits":"49","maneuver":{"type":"off ramp","modifier":"slight right"}}""")!!
        assertEquals(listOf("180", "Hurdal", "49", null), listOf(exit.road, exit.toward, exit.exitNumber, exit.street))
        val street = read("""{"name":"Main Street","maneuver":{"type":"turn","modifier":"left"}}""")!!
        assertEquals(listOf(null, "Main Street", null), listOf(street.road, street.street, street.toward))
        // In from the south, out to the west: three quarters around, and the road behind it counts.
        fun json(text: String) = Json.parseToJsonElement(text).jsonObject
        val round = turn(
            json("""{"name":"Ring","ref":"162","maneuver":{"type":"roundabout","modifier":"right","exit":3,"bearing_before":0,"bearing_after":40}}"""),
            json("""{"name":"","ref":"E 18; Ring 1","maneuver":{"type":"exit roundabout","modifier":"right","exit":3,"bearing_before":200,"bearing_after":270}}"""),
        )!!
        assertEquals(listOf("E 18", -90, 3), listOf(round.road, round.angle, round.exit))
    }

    @Test
    fun `the road numbers begin where the road does`() {
        val (a, b, c) = listOf(LatLon(60.0, 10.0), LatLon(60.01, 10.0), LatLon(60.03, 10.0))
        fun route(vararg numbers: String?) = Route(listOf(a, b, c), listOf(RouteLeg(1.0, 1.0, 1.0, listOf(RouteStep(1.0, 1.0, listOf(a, b), road = numbers[0]), RouteStep(1.0, 1.0, listOf(b, c), road = numbers[1])))))
        assertEquals(listOf(0 to "E 6", 1111 to "24"), roads(route("E 6", "24")).map { it.lineM.toInt() to it.number })
        assertEquals(listOf(0 to "E 6"), roads(route("E 6", "E 6")).map { it.lineM.toInt() to it.number })
        assertEquals(emptyList(), roads(route(null, null)))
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
