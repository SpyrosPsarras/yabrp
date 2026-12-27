package yabrp.android.drive

import org.junit.Assert.assertEquals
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
    fun `beside the road there is no turn`() {
        val (next, words) = TurnGuide(plan).at(LatLon(60.005, 10.01), 0.0)

        assertNull(next.turn)
        assertNull(words)
    }
}
