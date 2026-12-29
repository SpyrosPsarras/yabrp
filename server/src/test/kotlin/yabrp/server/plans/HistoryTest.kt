package yabrp.server.plans

import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.vehicles.catalogue
import yabrp.shared.api.LiveSample
import yabrp.shared.api.LiveStatus
import yabrp.shared.plan.Correction
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoryTest {
    @TempDir
    lateinit var dir: Path
    private var now = Instant.parse("2026-12-26T12:00:00Z")
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }
    private val history by lazy { History(database, { now }) }
    private val t0 = now.epochSecond.toDouble()

    private fun count(table: String) = database.read { db -> db.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM $table").use { row -> row.next(); row.getInt(1) } } }

    private fun status(utc: Double, metres: Double, percent: Double, expected: Double) =
        LiveStatus(utc, percent, true, 0, expected, metres, false, correction = Correction.NONE, stops = emptyList(), why = null, notices = emptyList(), replan = false)

    @Test
    fun `it keeps a sample a minute, each new battery point, and no position`() {
        val samples = (0 until 60).map { LiveSample(t0 + it * 5, soc = 80 - it * 0.05, power = 15.0, lat = 60.0, lon = 10.0) }
        history.add(samples)
        assertEquals(5, count("sample"), "five minutes")
        history.add(listOf(LiveSample(t0 + 250, soc = 70.0)))
        assertEquals(6, count("sample"), "a new battery point")
        history.add(listOf(LiveSample(t0 + 100, soc = 50.0), LiveSample(t0 + 400, isCharging = 1)))
        assertEquals(6, count("sample"), "older than the last one, or without battery and power")
        val columns = database.read { db -> db.createStatement().use { it.executeQuery("SELECT * FROM sample").use { row -> (1..row.metaData.columnCount).map { row.metaData.getColumnName(it) } } } }
        assertFalse(columns.any { it in setOf("lat", "lon") }, "$columns")
    }

    @Test
    fun `samples are kept 30 days`() {
        history.add(listOf(LiveSample(t0, soc = 50.0)))
        now = now.plusSeconds(31L * 86_400)
        history.add(listOf(LiveSample(now.epochSecond.toDouble(), soc = 60.0)))
        assertEquals(1, count("sample"))
    }

    @Test
    fun `a charge comes back when the car stops charging`() {
        val charging = (0..10).map { LiveSample(t0 + it * 60, soc = 20.0 + it, power = -38.0, isCharging = 1, isDcfc = 1) }
        assertEquals(emptyList(), history.add(charging))
        val charge = history.add(listOf(LiveSample(t0 + 700, soc = 31.0, isCharging = 0)))
        assertEquals(11, charge.size)
        assertTrue(charge.all { it.charging && it.dcfc == true && it.power == -38.0 })
        assertEquals(t0, charge.first().utc)
    }

    @Test
    fun `a drive goes on through a replan, with what each plan expected`() {
        history.point("a", null, "Oslo", "Lillehammer", status(t0, 0.0, 90.0, 90.0))
        history.point("a", null, "Oslo", "Lillehammer", status(t0 + 30, 200.0, 90.0, 90.0))
        history.point("a", null, "Oslo", "Lillehammer", status(t0 + 60, 10_000.0, 85.0, 86.0))
        history.point("b", "a", "Your position", "Hamar", status(t0 + 90, 50.0, 84.0, 84.0))
        history.point("b", "a", "Your position", "Hamar", status(t0 + 700, 20_050.0, 75.0, 77.0))

        val drive = history.drives().single()
        assertEquals("a", drive.id)
        assertEquals("Oslo" to "Hamar", drive.from to drive.to)
        assertEquals(30_050.0, drive.metres)
        assertEquals(90.0 to 75.0, drive.startPercent to drive.endPercent)
        assertEquals(77.0, drive.endExpectedPercent)
        val points = history.drive("a")!!.points
        assertEquals(listOf(0.0, 10_000.0, 10_050.0, 30_050.0), points.map { it.metres }, "the point after 200 m says nothing new")
        assertEquals(listOf(90.0, 86.0, 84.0, 77.0), points.map { it.expectedPercent })
    }

    @Test
    fun `forgetting a drive takes its samples too, and drives are kept a year`() {
        history.add(listOf(LiveSample(t0 - 600, soc = 95.0), LiveSample(t0 + 30, soc = 90.0)))
        history.point("a", null, "Oslo", "Hamar", status(t0, 0.0, 90.0, 90.0))
        history.point("a", null, "Oslo", "Hamar", status(t0 + 60, 5_000.0, 88.0, 88.0))
        assertTrue(history.forget("a"))
        assertFalse(history.forget("a"))
        assertNull(history.drive("a"))
        assertEquals(1, count("sample"), "the sample before the drive stays")
        assertEquals(0, count("drive_point"))

        history.point("old", null, "Oslo", "Hamar", status(t0, 0.0, 90.0, 90.0))
        now = now.plusSeconds(366L * 86_400)
        history.point("new", null, "Oslo", "Hamar", status(now.epochSecond.toDouble(), 0.0, 90.0, 90.0))
        assertEquals(listOf("new"), history.drives().map { it.id })
        history.forgetAll()
        assertEquals(0, count("drive") + count("sample"))
    }

    @Test
    fun `forgetting a drive takes its last minutes too, when they were no point of their own`() {
        history.add(listOf(LiveSample(t0, soc = 90.0), LiveSample(t0 + 60, soc = 90.0), LiveSample(t0 + 900, soc = 90.0)))
        history.point("a", null, "Home", "End", status(t0, 0.0, 90.0, 90.0))
        history.point("a", null, "Home", "End", status(t0 + 60, 200.0, 90.0, 90.0))
        assertEquals(1, count("drive_point"))
        assertTrue(history.forget("a"))
        assertEquals(1, count("sample"), "only the one after the drive")
    }
}

class ChargeLessonsTest {
    private val golf = catalogue.first { it.id == "vw-e-golf-2019" }

    /** About what a real charge gave: 3.18 kWh in the first 5 minutes from 17%, at a 50 kW charger. */
    private fun charge(minutes: Int = 5, kwh: Double = 3.18, dcfc: Int = 1, temperature: Double? = 25.0) = (0..minutes * 2).map {
        Kept(it * 30.0, 17.0 + kwh / 32.0 * 100 * it / (minutes * 2), -kwh / (minutes / 60.0), null, true, dcfc == 1, temperature)
    }

    @Test
    fun `the real charge is close to the curve, a little faster, so one charge does not move it`() {
        val seen = assertNotNull(chargeSeen(charge(), golf))
        assertTrue(seen in 1.0..1.08, "$seen")
        val once = yabrp.shared.car.CarSettings().learnCharge(seen, 1)
        assertNull(once.values().chargeFactor)
    }

    @Test
    fun `a slow charge counts, but AC, a cold battery and a short charge do not`() {
        assertEquals(0.5, chargeSeen(charge(kwh = 1.59), golf)!!, 0.03)
        assertNull(chargeSeen(charge(dcfc = 0), golf))
        assertNull(chargeSeen(charge(temperature = 5.0), golf))
        assertNull(chargeSeen(charge(minutes = 4), golf))
        assertNotNull(chargeSeen(charge(temperature = null), golf))
    }
}
