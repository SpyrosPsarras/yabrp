package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.MainThread
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.android.json
import yabrp.shared.api.LiveSample
import yabrp.shared.api.ReplanRequest
import yabrp.shared.plan.skippedAgain
import yabrp.shared.plan.skippedNote

/** The driver skipped a charger, and the server found no plan without it. He hears why it is back, on the phone and in the car. */
class SkippedSaysWhyTest {
    private var note: String? = skippedNote("Charger A")
    private var count = 0
    private val server = TinyServer { asked ->
        if ("/replan" !in asked.line) 503 to """{"code":"SOURCE_UNAVAILABLE","message":"x"}"""
        else json.decodeFromString<ReplanRequest>(asked.body).let { from ->
            200 to json.encodeToString(roadPlan(chargerKm = 20, endKm = 100, start = from.batteryPercent, fromKm = kmOf(from.lat)).run { copy(id = "back${++count}", plan = plan.copy(note = note)) })
        }
    }
    private val main = MainThread()
    private var utc = 1_000.0
    private val told = mutableListOf<String>()
    private val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(server.url, "") }, { "e-golf" }, {}, onTaken = { told += it }) { utc }
    private val state get() = drive.state.value

    @After fun close() = server.close()

    private fun go(km: Double, soc: Double, kmh: Double = 90.0, east: Double = 0.0, stepS: Int = 20) {
        utc += stepS
        drive.add(at(km, east).let { LiveSample(utc, soc, speed = kmh, lat = it.lat, lon = it.lon) })
        main.idle()
        drive.tick(utc)
    }

    private fun skips() {
        drive.start(roadPlan(chargerKm = 40, endKm = 120, start = 30.0))
        for (i in 1..40) go(i * 0.5, 30 - 0.469 * i * 0.5)
        drive.goOn(1)
        main.idle()
    }

    /** Off the road until yabrp has taken a new one by itself. */
    private fun newRoad() {
        val old = state.plan!!.id
        for (i in 1..8) go(20.0, 20.0, kmh = 50.0, east = i * 0.4)
        for (i in 1..10) if (state.plan?.id == old) go(20.0, 20.0, kmh = 0.0, east = 3.2, stepS = 80)
        assertTrue("a new road", state.plan!!.id != old)
    }

    @Test
    fun `a new road back to it says why, once`() {
        skips()
        newRoad()
        val why = "You need Charger A. You skipped it, but no plan works without it."
        assertEquals(why, state.message)
        assertEquals("and the voice says it", listOf(why), told.toList())
        drive.clearMessage()
        newRoad()
        assertNull("he knows it", state.message)
        assertEquals(1, told.size)
    }

    @Test
    fun `a new road with another note says nothing`() {
        note = "Without weather, because the weather service did not answer"
        skips()
        newRoad()
        assertNull(state.message)
        assertEquals(emptyList<String>(), told.toList())
    }

    @Test
    fun `the question of the car says why, after what it does`() {
        skips()
        for (i in 1..12) if (state.offer == null) go(20 + i * 0.5, 20.6 - 0.469 * i * 0.5)
        val text = questionText(state)
        assertTrue(text, text.endsWith("You skipped Charger A, but no plan works without it") && !text.startsWith("You skipped"))
    }

    @Test
    fun `the name comes out of the note, whatever else is in it`() {
        val plan = roadPlan().plan
        assertEquals("St. Olav, Exampletown", plan.copy(note = "The start is a guess. " + skippedNote("St. Olav, Exampletown") + ". No weather").skippedAgain)
        assertNull(plan.copy(note = "No weather").skippedAgain)
        assertNull(plan.copy(note = null).skippedAgain)
    }
}
