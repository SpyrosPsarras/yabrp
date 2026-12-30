package yabrp.server.chargers

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.nio.file.Path
import java.time.Instant
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.measureTime

class ChargerStoreTest {
    @TempDir
    lateinit var dir: Path

    private val store by lazy { ChargerStore(Database(dir.resolve("test.db")).apply { migrate() }) }

    // One degree of latitude is 111.2 km. At 60 degrees north, one degree of longitude is half of that.
    private val north = listOf(LatLon(60.0, 10.0), LatLon(61.0, 10.0))

    @Test
    fun `near returns every field that was stored`() {
        val charger = Charger(
            id = "nobil:NOR_99999",
            name = "Test station",
            position = LatLon(60.5, 10.0),
            network = "Test network",
            connectors = listOf(Connector(Plug.CCS2, 150.0, 4, listOf("NOTSTE1", "NOTSTE2")), Connector(Plug.TYPE2, 22.0, null)),
            source = "nobil",
            attribution = "NOBIL",
            updated = Instant.parse("2026-01-02T03:04:05Z"),
        )
        val bare = charger("osm:node/1", 60.6, 10.0).copy(network = null, updated = null)
        store.replace("NO", listOf(charger, bare))

        assertEquals(setOf(charger, bare), near(north, 100.0).toSet())
    }

    @Test
    fun `the distance is exact beside the line`() {
        store.replace("NO", listOf(charger("a", 60.5, 10.05))) // 0.05 degrees at 60.5 north is 2738 m.

        assertEquals(listOf(), ids(north, 2_700.0))
        assertEquals(listOf("a"), ids(north, 2_780.0))
    }

    @Test
    fun `the distance is exact past the end of the line`() {
        store.replace("NO", listOf(charger("a", 61.03, 10.0))) // 3336 m

        assertEquals(listOf(), ids(north, 3_300.0))
        assertEquals(listOf("a"), ids(north, 3_370.0))
    }

    @Test
    fun `a charger inside the box of a diagonal line but far from the line is left out`() {
        store.replace("NO", listOf(charger("corner", 60.05, 11.9), charger("middle", 60.5, 11.0)))

        assertEquals(listOf("middle"), ids(listOf(LatLon(60.0, 10.0), LatLon(61.0, 12.0)), 5_000.0))
    }

    @Test
    fun `a charger beside a bend is returned once`() {
        store.replace("NO", listOf(charger("a", 60.5, 10.01)))
        val bend = listOf(LatLon(60.0, 10.0), LatLon(60.5, 10.0), LatLon(60.5, 11.0))

        assertEquals(listOf("a"), ids(bend, 5_000.0))
    }

    @Test
    fun `a line of one point works`() {
        store.replace("NO", listOf(charger("a", 60.01, 10.0)))

        assertEquals(listOf("a"), ids(listOf(LatLon(60.0, 10.0)), 2_000.0))
    }

    @Test
    fun `a station without a known power is not offered`() {
        store.replace("NO", listOf(charger("a", 60.5, 10.0), charger("b", 60.5, 10.0).copy(connectors = listOf())))

        assertEquals(listOf("a"), ids(north, 1_000.0))
    }

    @Test
    fun `a new import replaces the country and leaves the others`() {
        store.replace("NO", listOf(charger("old", 60.5, 10.0), charger("kept", 60.6, 10.0)))
        store.replace("SE", listOf(charger("swedish", 60.7, 10.0)))

        store.replace("NO", listOf(charger("kept", 60.6, 10.0), charger("new", 60.8, 10.0)))

        assertEquals(setOf("kept", "new", "swedish"), ids(north, 1_000.0).toSet())
    }

    @Test
    fun `a station that both countries list belongs to the last import`() {
        store.replace("NO", listOf(charger("border", 60.5, 10.0)))

        store.replace("SE", listOf(charger("border", 60.5, 10.0)))

        assertEquals(listOf("border"), ids(north, 1_000.0))
    }

    @Test
    fun `an import that fails halfway keeps the old chargers`() {
        store.replace("NO", listOf(charger("old", 60.5, 10.0)))
        val broken = charger("broken", 60.5, 10.0).copy(connectors = listOf(Connector(Plug.CCS2, -1.0, 1)))

        assertFailsWith<Exception> { store.replace("NO", listOf(charger("new", 60.5, 10.0), broken)) }

        assertEquals(listOf("old"), ids(north, 1_000.0))
    }

    @Test
    fun `an import without a usable charger keeps the old chargers`() {
        store.replace("NO", listOf(charger("old", 60.5, 10.0)))

        assertFailsWith<IllegalArgumentException> { store.replace("NO", listOf()) }
        assertFailsWith<IllegalArgumentException> {
            store.replace("NO", listOf(charger("new", 60.5, 10.0).copy(connectors = listOf())))
        }

        assertEquals(listOf("old"), ids(north, 1_000.0))
    }

    @Test
    fun `the store knows which countries it has`() {
        assertEquals(emptySet(), runBlocking { store.countries() }.keys)
        store.replace("NO", listOf(charger("1", 60.0, 10.0)))

        assertEquals(setOf("NO"), runBlocking { store.countries() }.keys)
    }

    @Test
    fun `a 500 km line over 50,000 chargers answers in under 300 ms`() {
        val random = Random(1)
        store.replace(
            "NO",
            List(50_000) { charger("$it", 58.0 + random.nextDouble() * 6, 5.0 + random.nextDouble() * 7) },
        )
        // 25,000 points, 20 m apart, with bends, like a detailed route line.
        val line = List(25_000) { LatLon(59.0 + it * 4.5 / 25_000, 9.0 + 0.2 * sin(it / 500.0)) }

        // Ten, because on a busy build machine a few in a row can be slow.
        val times = List(10) { measureTime { assertTrue(near(line, 5_000.0).size > 100) } }

        println("near: ${near(line, 5_000.0).size} of 50,000 chargers along 500 km, 25,000 points: $times")
        assertTrue(times.min().inWholeMilliseconds < 300, "$times")
    }

    @Test
    fun `a search goes on while someone else writes`() {
        store.replace("NO", listOf(charger("a", 60.5, 10.0)))

        val took = Database(dir.resolve("test.db")).transaction { measureTime { assertEquals(listOf("a"), ids(north, 1_000.0)) } }

        assertTrue(took.inWholeMilliseconds < 2_000, "$took")
    }

    @Test
    fun `a search stops soon after nobody waits for it`() = runBlocking {
        store.replace("NO", List(20_000) { charger("$it", 60.0, 10.0 + it * 1e-8) })
        // Every station is in the box around the line but 2.1 km away, so it is compared with the whole line, which would take many seconds.
        val line = List(200_000) { LatLon(60.0135 + it % 2 * 1e-5, 10.027) }
        val search = launch { store.near(line, 2_000.0) }
        delay(300)
        assertTrue(search.isActive)

        val took = measureTime { search.cancelAndJoin() }

        assertTrue(took.inWholeMilliseconds < 1_000, "$took")
    }

    @Test
    fun `the age is that of the oldest country, by the time of its source`() {
        val (old, new) = Instant.parse("2026-01-02T03:04:05Z") to Instant.parse("2026-12-01T00:00:00Z")
        store.replace("NO", listOf(charger("1", 60.0, 10.0)), old)
        store.replace("DE", listOf(charger("2", 50.0, 10.0)), new)

        assertEquals(2 to old, runBlocking { store.summary() })
        // The refresh goes by the last check, or it would ask an old source at every start.
        assertTrue(runBlocking { store.countries() }.values.all { it > Instant.now().minusSeconds(60) })
    }

    private fun near(line: List<LatLon>, distanceM: Double) = runBlocking { store.near(line, distanceM) }

    private fun ids(line: List<LatLon>, distanceM: Double) = near(line, distanceM).map { it.id }

    private fun charger(id: String, lat: Double, lon: Double) = Charger(
        id, "Station $id", LatLon(lat, lon), null, listOf(Connector(Plug.CCS2, 150.0, 2)), "osm", "credit", null,
    )

    @Test
    fun `a plug without a known power comes back as one, and does not count as a station for plans`() {
        val unknown = charger("unknown", 60.5, 10.0).copy(connectors = listOf(Connector(Plug.CCS2, 50.0, 4, powerKnown = false)))
        assertFailsWith<IllegalArgumentException> { store.replace("NO", listOf(unknown)) }
        store.replace("NO", listOf(unknown, charger("known", 60.5, 10.0)))

        assertEquals(unknown.connectors, runBlocking { store.near(north, 1_000.0) }.single { it.id == "unknown" }.connectors)
        assertEquals(1, runBlocking { store.summary() }.first)
    }
}
