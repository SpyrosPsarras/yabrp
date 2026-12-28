package yabrp.android.obd

import yabrp.shared.api.LiveSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingTest {
    private val noHoldOff get() = object : HoldOff {
        override var sinceUtcMs: Long? = null
    }

    private class Run(val samples: List<LiveSample>, val end: DongleState)

    private fun run(link: DongleLink, clock: Clock, extent: Extent): Run {
        val samples = mutableListOf<LiveSample>()
        val states = mutableListOf<DongleState>()
        DongleReader(link, clock, noHoldOff, onState = states::add, onSample = samples::add).retry(extent)
        return Run(samples, states.last())
    }

    private fun record(extent: Extent, change: (FakeClock, FakeDongle) -> Unit = { _, _ -> }): Pair<Run, String> {
        val clock = FakeClock()
        val dongle = FakeDongle(clock)
        change(clock, dongle)
        val recording = Recording(clock)
        return run(recording.around(dongle), clock, extent) to recording.text()
    }

    @Test
    fun `a recording is short text that a person can read`() {
        val text = record(Extent.VOLTAGE).second
        assertEquals("# yabrp dongle recording 1", text.lines().first())
        assertTrue(text, "0 > ATZ\\r\n" in text)
        assertTrue(text, Regex("\\d+ < 13\\.1V\\\\r\\\\r>").containsMatchIn(text))
    }

    @Test
    fun `a replay gives the same samples and the same end`() {
        val (live, text) = record(Extent.ROUND)
        val replay = ReplayDongle(text, FakeClock())
        val again = run(replay, FakeClock(), Extent.ROUND)
        assertEquals(live.samples.map { it.copy(utc = null) }, again.samples.map { it.copy(utc = null) })
        assertEquals(live.end, again.end)
        assertTrue(replay.finished)
    }

    @Test
    fun `a replay of a drive ends like the drive`() {
        val (live, text) = record(Extent.READ) { clock, dongle -> clock.at(30_000) { dongle.car = FakeDongle.mode(0) } }
        val clock = FakeClock()
        val again = run(ReplayDongle(text, clock), clock, Extent.READ)
        assertEquals(live.samples.map { it.copy(utc = null) }, again.samples.map { it.copy(utc = null) })
        assertEquals(live.end, again.end)
    }

    @Test
    fun `a dropped link is in the recording`() {
        val (live, text) = record(Extent.READ) { clock, dongle ->
            dongle.onRequest = { if (dongle.requests.size == 11) dongle.close() }
        }
        assertEquals(StopReason.LINK_LOST, (live.end as DongleState.Stopped).reason)
        assertTrue(text, text.trimEnd().endsWith("!"))
        val clock = FakeClock()
        assertEquals(live.end, run(ReplayDongle(text, clock), clock, Extent.READ).end)
    }

    @Test
    fun `text from another device between two rounds can be replayed`() {
        val (live, text) = record(Extent.READ) { clock, dongle ->
            clock.at(8_000) { dongle.say("12.9V\r\r>") }
            clock.at(12_000) { dongle.car = FakeDongle.SILENT }
        }
        val clock = FakeClock()
        val again = run(ReplayDongle(text, clock), clock, Extent.READ)
        assertEquals(live.samples.size, again.samples.size)
        assertEquals(live.end, again.end)
    }

    @Test
    fun `the text to copy has the values and is a recording itself`() {
        val clock = FakeClock()
        val recording = Recording(clock)
        val live = run(recording.around(FakeDongle(clock)), clock, Extent.ROUND)
        val text = report(live.end, live.samples.single(), 8, recording)
        for (part in listOf("Test finished.", "13.1 V, state 1", "Requests to the car: 8", "Battery: 73.4 % (72.0 x 51 / 46 - 6.4)", "Power: 0.3 kW", "Odometer: 100000 km")) {
            assertTrue("$part in $text", part in text)
        }
        assertEquals(live.end, run(ReplayDongle(text, FakeClock()), FakeClock(), Extent.ROUND).end)
    }

    @Test
    fun `a new connection starts a new recording`() {
        val clock = FakeClock()
        val recording = Recording(clock)
        val link = recording.around(FakeDongle(clock))
        run(link, clock, Extent.ROUND)
        run(link, clock, Extent.VOLTAGE)
        assertEquals(1, Regex("> ATZ").findAll(recording.text()).count())
        assertTrue("227448" !in recording.text())
    }

    @Test
    fun `a report without values says what stopped it`() {
        val text = report(DongleState.Stopped(StopReason.CAR_OFF_OR_CHARGING, "12.3 V"), null, 0, Recording(FakeClock()))
        assertTrue(text, "Car off or charging. No live battery." in text && "12.3 V" in text)
    }

    @Test
    fun `the car's known answer from 2026-11-15`() {
        val clock = FakeClock()
        val replay = ReplayDongle(javaClass.getResource("/obd/battery-2026-11-15.txt")!!.readText(), clock)
        val elm = Elm(replay, clock)
        elm.setUp()
        assertEquals(13.1, elm.volts()!!, 0.0)
        val battery = Value.BATTERY.decode((elm.request("22028C") as Reply.Data).bytes)!!
        assertEquals(73.4, dashboardPercent(battery), 0.0)
        assertTrue(replay.finished)
    }
}
