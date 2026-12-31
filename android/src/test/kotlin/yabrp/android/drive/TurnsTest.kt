package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Turn

class TurnsTest {
    /** 2224 m to the north, with a turn after 1112 m. */
    private val plan = Plan(
        PlanStatus.OK, polyline = encodePolyline(listOf(LatLon(60.0, 10.0), LatLon(60.01, 10.0), LatLon(60.02, 10.0))),
        turns = listOf(Turn(0.0, "Drive", "depart"), Turn(1112.0, "Turn left onto E6", "turn", "left"), Turn(2224.0, "Arrive at Hamar", "arrive")),
    )

    /** 20 m a second. */
    private fun drive(guide: TurnGuide, seconds: IntRange) = seconds.map { guide.at(LatLon(60.0 + it * 20 / 111_195.0, 10.0), it.toDouble()) }

    @Test
    fun `each turn is said twice, early and just before`() {
        val steps = drive(TurnGuide(plan), 0..111)

        assertEquals(
            listOf("In 600 metres, turn left onto E6", "Turn left onto E6", "In 600 metres, arrive at Hamar", "Arrive at Hamar"),
            steps.mapNotNull { it.second },
        )
    }

    @Test
    fun `two turns close together are said in one sentence, and nothing cuts it off`() {
        val close = plan.copy(turns = listOf(Turn(1112.0, "Turn left", "turn", "left"), Turn(1200.0, "Turn right", "turn", "right"), Turn(2224.0, "Arrive at Hamar", "arrive")))

        assertEquals(
            listOf("In 600 metres, turn left", "Turn left. Then turn right", "Turn right"),
            drive(TurnGuide(close), 0..70).mapNotNull { it.second },
        )
    }

    @Test
    fun `the distance counts down to the next turn`() {
        val (next, _) = drive(TurnGuide(plan), 0..30).last()

        assertEquals("Turn left onto E6", next.turn?.text)
        assertEquals(512.0, next.metres, 2.0)
    }

    @Test
    fun `the card at the destination goes when the car stands there, and not before`() {
        val end = NextTurn(Turn(0.0, "Arrive", "arrive"), 5.0)
        assertTrue(end.isOver(DriveState(arrived = true, speedKmh = 0.0)))
        assertTrue(end.isOver(DriveState(arrived = true)))
        assertFalse("it still rolls", end.isOver(DriveState(arrived = true, speedKmh = 8.0)))
        assertFalse("a red light before the end", end.copy(metres = 150.0).isOver(DriveState(arrived = true, speedKmh = 0.0)))
        assertFalse("a turn is left", NextTurn(Turn(0.0, "Turn left", "turn", "left"), 5.0).isOver(DriveState(arrived = true, speedKmh = 0.0)))
        assertFalse("a stop on the way", end.isOver(DriveState(speedKmh = 0.0)))
    }

    @Test
    fun `beside the road there is no turn`() {
        val (next, words) = TurnGuide(plan).at(LatLon(60.005, 10.01), 0.0)

        assertNull(next.turn)
        assertNull(words)
    }

    @Test
    fun `no turn behind the charger before the car was there`() {
        // From the first real drive: a roundabout, 280 m to the charger, back over the same road, and 150 m after the roundabout the next turn.
        fun p(north: Double, east: Double) = LatLon(60 + north / 111_195, 10 + east / 55_597)
        val line = listOf(p(0.0, 0.0), p(1_000.0, 0.0), p(1_000.0, 280.0), p(1_000.0, 0.0), p(1_150.0, 0.0), p(1_150.0, 3_000.0))
        val turns = listOf(
            Turn(0.0, "Drive north", "depart"), Turn(1_000.0, "At the roundabout, take the first exit", "roundabout"), Turn(1_280.0, "Arrive at Charger", "arrive"),
            Turn(1_280.0, "Drive west", "depart"), Turn(1_560.0, "At the roundabout, take the second exit", "roundabout"), Turn(1_710.0, "Turn right", "turn"), Turn(4_710.0, "Arrive at End", "arrive"),
        )
        val stops = roadPlan().plan.stops.zip(listOf(line[0], line[2], line.last())) { stop, at -> stop.copy(lat = at.lat, lon = at.lon) }
        val plan = Plan(PlanStatus.OK, stops = stops, polyline = encodePolyline(line), turns = turns)
        val guide = TurnGuide(plan)
        val said = mutableListOf<String>()
        var utc = 0.0
        fun at(north: Double, east: Double, stop: Int?) = guide.at(p(north, east), 10.0.let { utc += it; utc }, stop).let { (next, words) -> words?.let(said::add); next }
        for (m in 0..1_000 step 50) at(m.toDouble(), 0.0, 1)
        for (m in 0..280 step 20) {
            val next = at(1_000.0, m.toDouble(), 1)
            assertEquals("$m m after the roundabout", "arrive", next.turn!!.type)
            assertEquals(280.0 - m, next.metres, 3.0)
            assertNull(next.then)
        }
        assertTrue("$said", said.none { "second exit" in it || "right" in it || "west" in it })
        // The car was there, so now the way out counts.
        assertEquals("At the roundabout, take the second exit", at(1_000.0, 200.0, null).turn!!.text)
    }
}
