package yabrp.android.obd

import yabrp.shared.api.LiveSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.obd.StopReason.AC_CHARGING
import yabrp.android.obd.StopReason.CAR_OFF
import yabrp.android.obd.StopReason.CAR_OFF_OR_CHARGING
import yabrp.android.obd.StopReason.FAST_CHARGING

/** The rules of design 11.7. [FakeDongle] counts every request that reaches the car. */
class DongleReaderTest {
    private val clock = FakeClock()
    private val dongle = FakeDongle(clock)
    private val states = mutableListOf<DongleState>()
    private val samples = mutableListOf<LiveSample>()
    private val holdOff = object : HoldOff {
        override var sinceUtcMs: Long? = null
    }
    private var moving: Boolean? = null
    private fun newReader() = DongleReader(dongle, clock, holdOff, { moving }, states::add, samples::add)
    private val reader = newReader()

    private val asked get() = dongle.requests.map { it.second }
    private val stopped get() = (states.last() as DongleState.Stopped).reason
    private fun stopAt(ms: Long) = clock.at(ms) { reader.stop() }
    private fun asked(from: Long, until: Long) = dongle.requests.count { it.first in from until until }

    // Rule 1

    @Test
    fun `nothing happens before yabrp opens, also when Android Auto connects`() {
        reader.carScreen(true)
        clock.sleep(3_600_000)
        assertEquals(0, dongle.opened)
    }

    @Test
    fun `opening while it reads starts nothing new`() {
        dongle.onRequest = { reader.open(); reader.retry() }
        stopAt(12_000)
        reader.open()
        assertEquals(1, dongle.opened)
        assertEquals(1, states.count { it == DongleState.Checking })
    }

    // Rule 2

    @Test
    fun `a car that is on gives a live battery within 10 seconds`() {
        stopAt(10_000)
        reader.open()
        assertEquals("7448", asked.first())
        assertEquals(73.4, samples.first().soc!!, 0.0)
        assertEquals(0.3, samples.first().power!!, 0.03)
        assertEquals(listOf(DongleState.Checking, DongleState.Reading), states.take(2))
    }

    @Test
    fun `low 12 V means the car is off, and nothing is sent to it`() {
        for (volts in listOf("12.2V", "12.7V", "12.8V")) {
            dongle.volts = volts
            reader.retry()
            assertEquals(CAR_OFF, stopped)
        }
        assertEquals("The car is off.", stopped.text)
        assertEquals(0, asked.size)
        assertFalse(dongle.isOpen)
    }

    @Test
    fun `a dongle that cannot measure 12 V sends nothing to the car`() {
        dongle.volts = "?"
        reader.open()
        assertEquals(StopReason.DONGLE_FAULT, stopped)
        assertEquals(0, asked.size)
    }

    @Test
    fun `a car that is not simply on gets one request`() {
        val answers = listOf(0, 2, 3, 4, 5, 6, 7, 0xFE).map { FakeDongle.mode(it) } +
            listOf(FakeDongle.SILENT, { "7ED 03 7F 22 31" }, { "CAN ERROR" }, { "7ED 04 62" })
        val reasons = listOf(CAR_OFF, CAR_OFF_OR_CHARGING, AC_CHARGING, AC_CHARGING, CAR_OFF_OR_CHARGING, FAST_CHARGING) + List(6) { CAR_OFF_OR_CHARGING }
        for ((i, answer) in answers.withIndex()) {
            dongle.car = answer
            reader.retry()
            assertEquals("answer $i", i + 1, asked.size)
            assertEquals("answer $i", reasons[i], stopped)
            assertFalse(dongle.isOpen)
        }
        assertEquals(setOf("7448"), asked.toSet())
        assertEquals(0, samples.size)
    }

    // Rule 3

    @Test
    fun `opening again waits 2 minutes after a car that was off, a tap does not`() {
        dongle.car = FakeDongle.mode(4)
        reader.open()
        repeat(3) { clock.sleep(20_000); reader.open() }
        assertEquals(1, asked.size)
        reader.retry()
        assertEquals(2, asked.size)
        clock.sleep(119_000)
        reader.open()
        assertEquals(2, asked.size)
        clock.sleep(2_000)
        reader.open()
        assertEquals(3, asked.size)
    }

    @Test
    fun `opening again also waits when the car went off, silent or on AC while it was read`() {
        for ((then, why) in listOf(FakeDongle.mode(0) to CAR_OFF, FakeDongle.mode(4) to StopReason.AC_CHARGING, { _: String -> null } to StopReason.CAR_OFF_OR_CHARGING)) {
            dongle.car = FakeDongle.PARKED_ON
            clock.at(clock.now() + 12_000) { dongle.car = then }
            reader.retry()
            assertEquals(why, stopped)
            val before = asked.size
            clock.sleep(110_000)
            reader.open()
            assertEquals("$why: yabrp opened again", before, asked.size)
            clock.sleep(15_000)
            reader.open()
            assertTrue("$why: after two minutes it asks", asked.size > before)
        }
    }

    @Test
    fun `with the switch on a charge starts no wait`() {
        reader.readWhileCharging = true
        clock.at(12_000) { dongle.car = FakeDongle.mode(4) }
        stopAt(130_000)
        reader.open()
        assertEquals(StopReason.USER, stopped)
        assertEquals(null, holdOff.sinceUtcMs)
    }

    @Test
    fun `the 2 minutes also count when Android closed the app in between`() {
        dongle.car = FakeDongle.SILENT
        reader.open()
        newReader().open()
        assertEquals(1, asked.size)
    }

    @Test
    fun `a dongle out of reach costs no 2 minutes`() {
        dongle.reachable = false
        reader.open()
        assertEquals(StopReason.UNREACHABLE, stopped)
        dongle.reachable = true
        stopAt(1_000)
        reader.open()
        assertEquals("7448", asked.first())
    }

    @Test
    fun `a check that found the car on does not hold off the next one`() {
        stopAt(8_000)
        reader.open()
        stopAt(20_000)
        reader.open()
        assertEquals(2, dongle.opened)
    }

    // Rule 4

    @Test
    fun `every round asks first if the car is on, and reads every 5 seconds`() {
        stopAt(31_000)
        reader.open()
        val rounds = dongle.requests.filter { it.second == "7448" }
        assertEquals(listOf(5_000L), rounds.zipWithNext { a, b -> b.first - a.first }.distinct())
        assertEquals(listOf("7448", "028C", "1E3B", "1E3D", "7448"), asked.drop(8).take(5))
    }

    @Test
    fun `it sends 52 requests in the first minute and 51 after that`() {
        stopAt(200_000)
        reader.open()
        val start = dongle.requests.first().first
        assertEquals(listOf(52, 51, 51), (0..2L).map { asked(start + it * 60_000, start + (it + 1) * 60_000) })
        assertEquals(1, asked.count { it == "74CB" })
    }

    @Test
    fun `it stops when the car is no longer simply on`() {
        for ((mode, reason) in listOf(0 to CAR_OFF, 2 to CAR_OFF_OR_CHARGING, 3 to AC_CHARGING, 4 to AC_CHARGING, 6 to FAST_CHARGING)) {
            dongle.car = FakeDongle.PARKED_ON
            clock.at(clock.now() + 12_000) { dongle.car = FakeDongle.mode(mode) }
            reader.retry()
            assertEquals(reason, stopped)
            assertEquals("7448", asked.last())
            assertFalse(dongle.isOpen)
        }
        assertTrue(samples.all { it.isCharging == 0 })
    }

    @Test
    fun `one lost answer is asked again, a second one stops`() {
        var count = 0
        dongle.onRequest = { did -> if (did == "1E3B") dongle.car = if (count++ == 1) FakeDongle.SILENT else FakeDongle.PARKED_ON }
        stopAt(14_000)
        reader.open()
        assertEquals(StopReason.USER, stopped)
        assertEquals(listOf("1E3B", "1E3B"), asked.drop(10).take(2))
        assertTrue(samples.all { it.voltage == 325.0 })

        dongle.requests.clear()
        dongle.onRequest = { did -> if (did == "1E3B") dongle.car = FakeDongle.SILENT }
        dongle.car = FakeDongle.PARKED_ON
        reader.retry()
        assertEquals(CAR_OFF_OR_CHARGING, stopped)
        assertEquals(listOf("7448", "028C", "1E3B", "1E3B"), asked)
    }

    @Test
    fun `it stops and lets go when the link drops`() {
        clock.at(12_000) { dongle.close() }
        reader.open()
        assertEquals(StopReason.LINK_LOST, stopped)
        assertTrue(dongle.requests.last().first <= 12_000)
    }

    @Test
    fun `it stops when Android Auto disconnects, but only if it was there at the start`() {
        reader.carScreen(true)
        clock.at(12_000) { reader.carScreen(false) }
        reader.open()
        assertEquals(StopReason.CAR_SCREEN, stopped)

        clock.at(clock.now() + 6_000) { reader.carScreen(true) }
        clock.at(clock.now() + 8_000) { reader.carScreen(false) }
        stopAt(clock.now() + 20_000)
        reader.open()
        assertEquals(StopReason.USER, stopped)
    }

    @Test
    fun `Stop ends it at once and lets go of the dongle`() {
        stopAt(12_345)
        reader.open()
        assertEquals(StopReason.USER, stopped)
        assertFalse(dongle.isOpen)
        assertTrue(dongle.requests.last().first <= 12_345)
    }

    @Test
    fun `another device on the dongle stops it without a second request`() {
        for (text in listOf("STOPPED", "13.1V", "SEARCHING...NO DATA", "7ED 04 62 02 8C B4")) {
            dongle.requests.clear()
            dongle.overrides["221E3B"] = text
            reader.retry()
            assertEquals(text, StopReason.OTHER_DEVICE, stopped)
            assertEquals(1, asked.count { it == "1E3B" })
            assertEquals("1E3B", asked.last())
        }
    }

    @Test
    fun `a dongle that hangs is left alone`() {
        dongle.overrides["221E3B"] = ""
        reader.open()
        assertEquals(StopReason.DONGLE_FAULT, stopped)
        assertEquals("1E3B", asked.last())
        assertEquals(1, asked.count { it == "1E3B" })
    }

    // Rule 5

    private fun gapsAfter(ms: Long) = dongle.requests.filter { it.second == "7448" && it.first > ms }.zipWithNext { a, b -> b.first - a.first }.distinct()

    @Test
    fun `an unchanged battery slows it down after 10 minutes and never stops it`() {
        stopAt(3 * 3_600_000)
        reader.open()
        assertEquals(StopReason.USER, stopped)
        assertEquals(1, gapsAfter(660_000).size)
        assertEquals(60_000L, gapsAfter(660_000).single())
        assertEquals(7 * 60, asked(3_600_000, 7_200_000))
    }

    @Test
    fun `a changed battery makes it fast again`() {
        clock.at(1_000_000) { dongle.car = { if (it == "028C") "7ED 04 62 02 8C B3" else FakeDongle.PARKED_ON(it) } }
        stopAt(1_200_000)
        reader.open()
        assertEquals(listOf(5_000L), gapsAfter(1_070_000))
    }

    @Test
    fun `during a trip only GPS tells if the car stands still`() {
        moving = true
        clock.at(1_000_000) { moving = false }
        // The heater empties the battery a little while the car waits.
        clock.at(1_500_000) { dongle.car = { if (it == "028C") "7ED 04 62 02 8C B3" else FakeDongle.PARKED_ON(it) } }
        clock.at(2_000_010) { moving = true }
        stopAt(2_100_000)
        reader.open()
        assertEquals(listOf(5_000L), dongle.requests.filter { it.second == "7448" && it.first < 1_600_000 }.zipWithNext { a, b -> b.first - a.first }.distinct())
        assertTrue(asked(1_700_000, 2_000_000) <= 6 * 7)
        val back = dongle.requests.first { it.first > 2_000_010 }.first
        assertTrue("$back", back < 2_001_000)
        assertEquals(listOf(5_000L), gapsAfter(back))
    }

    // Rule 6

    @Test
    fun `at most 9 requests in 10 seconds reach a car that was just switched off`() {
        val keepsAnswering: (String) -> String? = { if (it == "7448") null else FakeDongle.PARKED_ON(it) }
        var lost = false
        val losesHalf: (String) -> String? = { lost = !lost; if (it == "7448" || lost) null else FakeDongle.PARKED_ON(it) }
        var most = 0
        for (off in listOf(FakeDongle.SILENT, FakeDongle.mode(0), FakeDongle.mode(4), keepsAnswering, losesHalf)) {
            for (last in 1..70) {
                dongle.requests.clear()
                dongle.car = FakeDongle.PARKED_ON
                lost = false
                var offAt = 0L
                dongle.onRequest = { if (asked.size == last + 1) { dongle.car = off; offAt = clock.now() } }
                reader.retry()
                assertTrue("$stopped", stopped in listOf(CAR_OFF, AC_CHARGING, CAR_OFF_OR_CHARGING))
                val after = asked.size - last
                assertTrue("$after requests after request $last", after <= 9)
                assertTrue(dongle.requests.last().first - offAt <= 10_000)
                most = maxOf(most, after)
            }
        }
        assertEquals(9, most)
    }

    @Test
    fun `a bad connection does not add more than one request to a round`() {
        var n = 0
        dongle.car = { if (++n % 6 == 0) null else FakeDongle.PARKED_ON(it) }
        clock.at(600_000) { reader.stop() }
        reader.open()
        val starts = dongle.requests.filter { it.second == "7448" }.map { it.first / 5_000 }
        assertTrue(dongle.requests.groupBy { it.first / 5_000 }.values.all { it.size <= 9 })
        assertTrue(starts.isNotEmpty())
    }

    // Rule 7: a DC charge, after a tap

    private val charging: (String) -> String? = { if (it == "1E3D") "7ED 05 62 1E 3D 09 8C" else FakeDongle.mode(6)(it) }
    private fun charges(from: Long = 0, until: Long = Long.MAX_VALUE) =
        dongle.requests.filter { it.second == "7448" && it.first in from until until }.zipWithNext { a, b -> b.first - a.first }.distinct()

    @Test
    fun `a fast charge without a tap gets no further request`() {
        clock.at(12_000) { dongle.car = charging }
        reader.open()
        assertEquals(FAST_CHARGING, stopped)
        assertEquals("7448", asked.last())
        val before = asked.size
        clock.sleep(600_000)
        reader.open()
        assertEquals(before + 1, asked.size)
        assertEquals(FAST_CHARGING, stopped)
        assertFalse(dongle.isOpen)
        assertTrue(samples.all { it.isCharging == 0 })
    }

    @Test
    fun `after a tap it reads the charge once in 30 seconds, each round asking the state first`() {
        dongle.car = charging
        reader.open()
        assertEquals(listOf("7448"), asked)
        val tapAt = clock.now()
        stopAt(tapAt + 125_000)
        reader.readCharge()
        assertEquals(StopReason.USER, stopped)
        assertEquals(listOf(30_000L), charges(tapAt))
        assertEquals(listOf("7448", "028C", "1E3B", "1E3D", "1E0E", "1E0F", "7448"), asked.drop(1).take(7))
        assertEquals(5, samples.size)
        for (sample in samples) {
            assertEquals(listOf(1, 1), listOf(sample.isCharging, sample.isDcfc))
            assertEquals(-32.5, sample.power!!, 0.01)
            assertEquals(73.4, sample.soc!!, 0.0)
            assertEquals(20.0, sample.battTemp!!, 0.0)
            assertTrue(sample.utc!! > 0)
        }
        assertEquals(null, holdOff.sinceUtcMs)
    }

    @Test
    fun `after the charge it reads as before without a tap, and the next charge needs a new one`() {
        dongle.car = charging
        clock.at(65_000) { dongle.car = FakeDongle.PARKED_ON }
        clock.at(200_000) { dongle.car = charging }
        reader.readCharge()
        assertEquals(FAST_CHARGING, stopped)
        assertEquals(listOf(30_000L), charges(until = 65_000))
        assertEquals(listOf(5_000L), charges(70_000, 200_000))
        assertEquals(listOf(1, 0), samples.map { it.isCharging }.distinct())
        assertTrue(dongle.requests.last().first in 200_000..206_000)
    }

    @Test
    fun `a charge that ends with the car off, on AC or silent stops within the limits`() {
        var lost = false
        val losesHalf: (String) -> String? = { lost = !lost; if (it == "7448" || lost) null else FakeDongle.PARKED_ON(it) }
        for (off in listOf(FakeDongle.SILENT, FakeDongle.mode(0), FakeDongle.mode(3), FakeDongle.mode(4), losesHalf)) {
            for (last in 1..14) {
                dongle.requests.clear()
                dongle.car = charging
                lost = false
                var offAt = 0L
                dongle.onRequest = { if (asked.size == last + 1) { dongle.car = off; offAt = clock.now() } }
                reader.readCharge()
                assertTrue("$stopped", stopped in listOf(CAR_OFF, AC_CHARGING, CAR_OFF_OR_CHARGING))
                val after = asked.size - last
                assertTrue("$after requests after request $last", after <= 9)
                assertTrue(dongle.requests.last().first - offAt <= 40_000)
                assertFalse(dongle.isOpen)
            }
        }
    }

    @Test
    fun `a tap on AC reads nothing`() {
        for (mode in listOf(3, 4)) {
            dongle.requests.clear()
            dongle.car = FakeDongle.mode(mode)
            reader.readCharge()
            assertEquals(AC_CHARGING, stopped)
            assertEquals(listOf("7448"), asked)
        }
        assertEquals(0, samples.size)
    }

    // Rule 7: read while charging, the switch for a car without an active alarm

    private fun chargingIn(mode: Int): (String) -> String? = { if (it == "1E3D") "7ED 05 62 1E 3D 09 8C" else FakeDongle.mode(mode)(it) }

    @Test
    fun `with the switch on, opening during a DC charge reads once in 30 seconds without a tap`() {
        reader.readWhileCharging = true
        dongle.car = charging
        stopAt(125_000)
        reader.open()
        assertEquals(StopReason.USER, stopped)
        assertEquals(listOf(30_000L), charges())
        assertEquals(listOf("7448", "028C", "1E3B", "1E3D", "1E0E", "1E0F", "7448"), asked.take(7))
        assertEquals(5, samples.size)
        assertTrue(samples.all { it.isCharging == 1 && it.isDcfc == 1 })
    }

    @Test
    fun `with the switch on, an AC charge is read once in 60 seconds, as a charge that is not DC`() {
        reader.readWhileCharging = true
        for (mode in listOf(3, 4)) {
            dongle.requests.clear()
            samples.clear()
            dongle.car = chargingIn(mode)
            stopAt(clock.now() + 245_000)
            reader.open()
            assertEquals(StopReason.USER, stopped)
            assertEquals(listOf(60_000L), charges())
            assertEquals(5, samples.size)
            for (sample in samples) {
                assertEquals(listOf(1, 0), listOf(sample.isCharging, sample.isDcfc))
                assertEquals(-32.5, sample.power!!, 0.01)
                assertEquals(73.4, sample.soc!!, 0.0)
            }
        }
    }

    @Test
    fun `with the switch on, a charge that ends stops at once`() {
        reader.readWhileCharging = true
        for (mode in listOf(3, 4, 6)) {
            dongle.requests.clear()
            dongle.car = chargingIn(mode)
            val endAt = clock.now() + 70_000
            clock.at(endAt) { dongle.car = FakeDongle.mode(0) }
            reader.retry()
            assertEquals(CAR_OFF, stopped)
            assertEquals("7448", asked.last())
            assertEquals(1, dongle.requests.count { it.first >= endAt })
            assertFalse(dongle.isOpen)
        }
    }

    @Test
    fun `with the switch on, nothing starts by itself, and the other states stop as before`() {
        reader.readWhileCharging = true
        reader.carScreen(true)
        clock.sleep(3_600_000)
        assertEquals(0, dongle.opened)
        dongle.volts = "12.6V"
        reader.retry()
        assertEquals(CAR_OFF, stopped)
        assertEquals(0, asked.size)
        dongle.volts = "13.1V"
        val answers = listOf(0, 2, 5, 7, 0xFE).map { FakeDongle.mode(it) } + listOf(FakeDongle.SILENT)
        val reasons = listOf(CAR_OFF) + List(5) { CAR_OFF_OR_CHARGING }
        for ((i, answer) in answers.withIndex()) {
            dongle.car = answer
            reader.retry()
            assertEquals("answer $i", i + 1, asked.size)
            assertEquals("answer $i", reasons[i], stopped)
        }
        // The 2 minutes after a stop stay.
        reader.open()
        assertEquals(6, asked.size)
    }

    @Test
    fun `with the switch on, a charge that ends with the car off, silent or lost stops within the limits`() {
        reader.readWhileCharging = true
        var lost = false
        val losesHalf: (String) -> String? = { lost = !lost; if (it == "7448" || lost) null else FakeDongle.PARKED_ON(it) }
        for (mode in listOf(3, 6)) {
            for (off in listOf(FakeDongle.SILENT, FakeDongle.mode(0), losesHalf)) {
                for (last in 1..14) {
                    dongle.requests.clear()
                    dongle.car = chargingIn(mode)
                    lost = false
                    var offAt = 0L
                    dongle.onRequest = { if (asked.size == last + 1) { dongle.car = off; offAt = clock.now() } }
                    reader.retry()
                    assertTrue("$stopped", stopped in listOf(CAR_OFF, CAR_OFF_OR_CHARGING))
                    val after = asked.size - last
                    assertTrue("$after requests after request $last", after <= 9)
                    assertTrue(dongle.requests.last().first - offAt <= if (mode == 6) 40_000 else 70_000)
                    assertFalse(dongle.isOpen)
                }
            }
        }
    }

    @Test
    fun `turning the switch off during a charge stops at once`() {
        for ((mode, reason) in listOf(3 to AC_CHARGING, 4 to AC_CHARGING, 6 to FAST_CHARGING)) {
            reader.readWhileCharging = true
            dongle.car = chargingIn(mode)
            val offAt = clock.now() + 75_000
            clock.at(offAt) { reader.readWhileCharging = false }
            reader.retry()
            assertEquals(reason, stopped)
            assertTrue(dongle.requests.last().first <= offAt)
            assertFalse(dongle.isOpen)
        }
    }

    @Test
    fun `turning the switch off keeps a DC charge that the driver allowed with a tap`() {
        reader.readWhileCharging = true
        dongle.car = charging
        clock.at(75_000) { reader.readWhileCharging = false }
        stopAt(125_000)
        reader.readCharge()
        assertEquals(StopReason.USER, stopped)
        assertTrue(dongle.requests.last().first > 75_000)
    }

    // Rule 8

    @Test
    fun `a jump of the battery is dropped until a second reading agrees`() {
        val levels = ArrayDeque(listOf("B4", "8C", "B4", "B4", "8C", "8C"))
        dongle.car = { if (it == "028C") "7ED 04 62 02 8C ${levels.removeFirstOrNull() ?: "8C"}" else FakeDongle.PARKED_ON(it) }
        stopAt(29_000)
        reader.open()
        assertEquals(listOf(73.4, null, null, 73.4, null, 55.7), samples.map { it.soc })
        assertTrue(samples.all { it.power != null })
    }

    @Test
    fun `an answer that cannot be used costs its value and no extra request`() {
        dongle.overrides["22028C"] = "7ED 04 62 02 8C FE"
        dongle.overrides["221E0E"] = "7ED 03 7F 22 31"
        dongle.overrides["2274CB"] = "7ED 10 5F 62 74 CB 28 E7 00"
        reader.retry(Extent.ROUND)
        val sample = samples.single()
        assertNull(sample.soc)
        assertNull(sample.soh)
        assertEquals(19.0, sample.battTemp!!, 0.0)
        assertEquals(8, asked.size)
    }

    // A demo drive

    @Test
    fun `while it is blocked nothing connects, and a running read ends`() {
        clock.at(12_000) { reader.blocked = true }
        reader.open()
        assertEquals(StopReason.USER, stopped)
        reader.open()
        reader.retry()
        assertEquals(1, dongle.opened)
        reader.blocked = false
        reader.retry(Extent.VOLTAGE)
        assertEquals(2, dongle.opened)
    }

    // The test screen

    @Test
    fun `each step of the test screen sends what it says`() {
        reader.retry(Extent.VOLTAGE)
        assertEquals(0, asked.size)
        reader.retry(Extent.CHECK)
        assertEquals(listOf("7448"), asked)
        assertEquals(1, reader.requests)
        assertEquals(DongleState.Stopped(StopReason.FINISHED, "13.1 V, state 1"), states.last())
        reader.retry(Extent.ROUND)
        assertEquals(listOf("7448", "028C", "1E3B", "1E3D", "1E0E", "1E0F", "02BD", "74CB"), asked.drop(1))
        assertEquals(1, samples.size)
        assertFalse(dongle.isOpen)
    }

    @Test
    fun `a sample carries no position`() {
        reader.retry(Extent.ROUND)
        assertEquals(listOf(null, null, null), samples.single().run { listOf(lat, lon, speed) })
    }

    @Test
    fun `every reason has a text`() {
        for (reason in StopReason.entries) assertTrue(reason.name, reason.text.isNotBlank())
    }
}
