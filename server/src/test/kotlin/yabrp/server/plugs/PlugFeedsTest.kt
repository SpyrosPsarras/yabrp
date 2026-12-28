package yabrp.server.plugs

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import yabrp.server.chargers.FinlandImporter
import yabrp.server.chargers.LithuaniaImporter
import yabrp.server.chargers.gzip
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** All plugs are made up, in the formats of 28 December 2026. */
class PlugFeedsTest {
    private val now = Instant.parse("2026-12-28T10:00:00Z")
    private var asked = 0

    private fun client(body: String, modified: String? = null) = HttpClient(MockEngine {
        asked++
        respond(body, headers = if (modified == null) headersOf() else headersOf("Last-Modified", modified))
    })

    private fun states(snapshot: Snapshot) = snapshot.plugs.mapValues { (_, plugs) -> plugs.map { it.state } }

    @Test
    fun `the Netherlands`() = runBlocking {
        fun evse(id: String, status: String, plug: String, since: String) = """{"evse_id":"$id","status":"$status","last_updated":"$since","connectors":[{"standard":"$plug","power_type":"DC","max_electric_power":150000}]}"""
        val json = """[{"id":"a","evses":[${evse("NL*ABC*E1*1", "AVAILABLE", "IEC_62196_T2_COMBO", "2026-12-28T09:30:00Z")},${evse("NL*ABC*E1*2", "CHARGING", "CHADEMO", "2026-12-28T09:50:00Z")},
            ${evse("NL*ABC*E1*3", "OUTOFORDER", "IEC_62196_T2_COMBO", "2026-12-20T09:50:00Z")},${evse("NL*ABC*E1*4", "UNKNOWN", "IEC_62196_T2_COMBO", "2026-12-28T09:50:00Z")},${evse("NL*ABC*E1*5", "AVAILABLE", "IEC_62196_T2", "2026-12-28T09:50:00Z")}]}]"""
        val client = HttpClient(MockEngine { respond(gzip(json), headers = headersOf("Last-Modified", "Mon, 28 Dec 2026 09:58:00 GMT")) })

        val snapshot = netherlands.read(client, now)

        assertEquals(Instant.parse("2026-12-28T09:58:00Z"), snapshot.at)
        // The slow plug and the one that nobody knows are left out.
        assertEquals(mapOf("NLABCE11" to listOf(PlugState.FREE), "NLABCE12" to listOf(PlugState.BUSY), "NLABCE13" to listOf(PlugState.BROKEN)), states(snapshot))
        assertEquals(Instant.parse("2026-12-28T09:30:00Z"), snapshot.plugs.getValue("NLABCE11").single().since)
    }

    @Test
    fun `France, with a point in two files`() = runBlocking {
        val csv = """
            id_pdc_itinerance,etat_pdc,occupation_pdc,horodatage,etat_prise_type_2
            FRTSTE1,en_service,occupe,2026-12-28 08:00:00+00:00,
            FRTSTE1,en_service,libre,2026-12-28 10:30:00+01:00,
            FRTSTE2,hors_service,inconnu,2026-12-28 09:00:00+00:00,
            FRTSTE3,en_service,reserve,2026-12-28 09:00:00+00:00,
            FRTSTE4,en_service,inconnu,2026-12-28 09:00:00+00:00,
            FRTSTE5,en_service,libre,nonsense,
        """.trimIndent()
        val snapshot = france.read(client(csv), now)
        assertEquals(mapOf("FRTSTE1" to listOf(PlugState.FREE), "FRTSTE2" to listOf(PlugState.BROKEN), "FRTSTE3" to listOf(PlugState.BUSY)), states(snapshot))
        // The file does not say when it was made.
        assertEquals(now, snapshot.at)
    }

    @Test
    fun `Finland, chargers and their plugs`() = runBlocking {
        val statuses = """{"modifiedAt":"2026-12-28T09:59:00.5Z","statuses":[{"evseId":"FI*TST*E1","lastUpdatedAt":"2026-12-28T09:00:00.000Z","status":"AVAILABLE"},{"evseId":"FI*TST*E2","lastUpdatedAt":"2026-12-28T09:00:00.000Z","status":"BLOCKED"}]}"""
        // It always answers zipped, and wants to know which program asks.
        val zipped = HttpClient(MockEngine {
            assertEquals(listOf("yabrp", "gzip"), listOf(it.headers["Digitraffic-User"], it.headers["Accept-Encoding"]))
            respond(gzip(statuses), headers = headersOf("Content-Encoding", "gzip"))
        })
        val snapshot = finland.read(zipped, now)
        assertEquals(mapOf("FITSTE1" to listOf(PlugState.FREE), "FITSTE2" to listOf(PlugState.BUSY)), states(snapshot))
        assertEquals(Instant.parse("2026-12-28T09:59:00.5Z"), snapshot.at)

        val stations = """{"features":[{"geometry":{"coordinates":[24.9,60.2]},"properties":{"id":"abc-1","name":"Testi","operator":{"details":{"name":"Testi Oy"}},"address":{"street":"Tie 1","city":"Helsinki"},
            "evses":[{"id":"FI*TST*E1","connectors":[{"powerType":"DC","standard":"IEC_62196_T2_COMBO","maxElectricPower":300000}]},{"id":"FI*TST*E2","connectors":[{"powerType":"AC_3_PHASE","standard":"IEC_62196_T2","maxElectricPower":22000}]}]}}]}"""
        val charger = FinlandImporter(client(stations)).chargers("FI").single()
        assertEquals("fintraffic:abc-1", charger.id)
        assertEquals(LatLon(60.2, 24.9), charger.position)
        // Only fast plugs keep their ID. Nobody plans a trip by a free slow one.
        assertEquals(setOf(Connector(Plug.CCS2, 300.0, 1, listOf("FITSTE1")), Connector(Plug.TYPE2, 22.0, 1)), charger.connectors.toSet())
    }

    @Test
    fun `Lithuania, chargers and their plugs in one file`() = runBlocking {
        val json = """{"timestamp":"2026-12-28T09:59:00Z","data":[{"id":258,"publish":true,"name":"L3","address":"Laisvės pr. 3","city":"Vilnius","country":"LTU","coordinates":{"latitude":"54.67","longitude":"25.22"},"operator":{"name":"Test, UAB"},
            "evses":[{"evse_id":"TST-P-A","status":"CHARGING","last_updated":"2026-12-28T11:30:00","connectors":[{"standard":"IEC_62196_T2_COMBO","power_type":"DC","max_electric_power":180000}]}]}]}"""
        val snapshot = lithuania.read(client(json), now)
        assertEquals(mapOf("TSTPA" to listOf(PlugState.BUSY)), states(snapshot))
        // The times of the plugs have no zone and are Lithuanian.
        assertEquals(Instant.parse("2026-12-28T09:30:00Z"), snapshot.plugs.getValue("TSTPA").single().since)
        val charger = LithuaniaImporter(client(json)).chargers("LT").single()
        assertEquals(listOf("vialietuva:258", listOf(Connector(Plug.CCS2, 180.0, 1, listOf("TSTPA")))), listOf(charger.id, charger.connectors))
    }

    @Test
    fun `what cannot be true counts as unknown`() {
        fun plug(state: PlugState, hours: Long) = PlugStatus(state, now.minus(Duration.ofHours(hours)))
        // Nobody charges at a fast charger for a day, and a plug that says free since two months has stopped talking.
        assertEquals(PlugState.BUSY, plug(PlugState.BUSY, 2).believable(now))
        assertNull(plug(PlugState.BUSY, 25).believable(now))
        assertEquals(PlugState.FREE, plug(PlugState.FREE, 24 * 20).believable(now))
        assertNull(plug(PlugState.FREE, 24 * 60).believable(now))
        assertEquals(PlugState.BROKEN, plug(PlugState.BROKEN, 24 * 60).believable(now))
    }

    private fun charger(vararg ids: String, source: String = "ndw", id: String = "ndw:1") =
        Charger(id, "Test", LatLon(52.0, 5.0), null, listOf(Connector(Plug.CCS2, 150.0, ids.size, ids.toList())), source, "credit", null)

    /** Asks a made-up feed. */
    private inner class Feed(override val every: Duration = Duration.ofMinutes(5), val answer: suspend () -> Snapshot) : PolledFeed {
        override val sources = setOf("ndw")
        override val countries = setOf("NL")
        override suspend fun read(client: HttpClient, now: Instant) = answer().also { asked++ }
    }

    private val nobody = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })

    @Test
    fun `a charger says how many plugs are free and how old that is, and one call serves the whole country`() = runBlocking {
        var clock = now
        val feed = Feed { Snapshot(clock.minusSeconds(60), mapOf("A1" to listOf(PlugStatus(PlugState.FREE, now)), "A2" to listOf(PlugStatus(PlugState.BUSY, now)), "A3" to listOf(PlugStatus(PlugState.BROKEN, now)))) }
        val plugs = FreePlugs(listOf(feed), nobody, CoroutineScope(Dispatchers.Default)) { clock }

        val (one, two, other) = plugs.now(listOf(charger("A1", "A2", "A3", "A4"), charger("B1"), charger("A1", source = "osm", id = "osm:1")))

        assertEquals(yabrp.shared.plan.PlugsNow(free = 1, known = 3, broken = 1, atMs = now.minusSeconds(60).toEpochMilli()), one.connectors.single().now)
        assertNull(two.connectors.single().now)
        assertNull(other.connectors.single().now)
        repeat(5) { plugs.now(listOf(charger("A1"))) }
        assertEquals(1, asked)
        clock = now.plusSeconds(301)
        plugs.now(listOf(charger("A1")))
        assertEquals(2, asked)
    }

    @Test
    fun `a slow feed does not hold up a plan, and an old value goes away`() = runBlocking {
        var clock = now
        var slow = CompletableDeferred(Unit)
        val feed = Feed { slow.await(); Snapshot(clock, mapOf("A1" to listOf(PlugStatus(PlugState.FREE, now)))) }
        val plugs = FreePlugs(listOf(feed), nobody, CoroutineScope(Dispatchers.Default), 30.milliseconds) { clock }
        suspend fun seen() = plugs.now(listOf(charger("A1"))).single().connectors.single().now
        assertEquals(1, seen()?.free)
        slow = CompletableDeferred()
        clock = now.plus(Duration.ofMinutes(20))
        assertEquals(now.toEpochMilli(), seen()?.atMs)
        clock = now.plus(Duration.ofMinutes(31))
        assertNull(seen())
    }

    @Test
    fun `the country file for a data server gives back the same plugs`() {
        val snapshot = Snapshot(now, mapOf("A1" to listOf(PlugStatus(PlugState.FREE, now.minusSeconds(120))), "A2" to listOf(PlugStatus(PlugState.BROKEN, now.minusSeconds(3600)))))
        val bytes = writePlugs("NL", "ndw", snapshot, setOf("A1", "A2"))
        assertEquals(snapshot, readPlugs(bytes, "NL"))
        assertEquals(2, PLUG_FILES.about(bytes, "NL").count)
        // Only what the charger file of the country has.
        assertEquals(setOf("A1"), readPlugs(writePlugs("NL", "ndw", snapshot, setOf("A1")), "NL").plugs.keys)
        assertFailsWith<IllegalStateException> { readPlugs(bytes, "FR") }
        assertFailsWith<IllegalStateException> { readPlugs(bytes.copyOf(30), "NL") }
    }

    @Test
    fun `a station keeps its own time through the file and through a yabrp server`() = runBlocking {
        val broke = now.minusSeconds(3 * 3600)
        val free = listOf(PlugStatus(PlugState.FREE, now.minusSeconds(4 * 3600)))
        val snapshot = Snapshot(now, mapOf("NOR_1" to free, "NOR_2" to free, "SWE_3" to free), byStation = true, stationTimes = mapOf("NOR_1" to broke, "NOR_2" to now, "SWE_3" to broke))
        val bytes = writePlugs("NO", "nobil", snapshot, setOf("NOR_1", "NOR_2"))
        assertEquals(listOf(broke, now), readPlugs(bytes, "NO").run { listOf(stationAt("NOR_1"), stationAt("NOR_2")) })
        assertTrue("SWE_3" !in java.util.zip.GZIPInputStream(bytes.inputStream()).readBytes().decodeToString())

        val list = yabrp.server.files.FileEntry("plugs", "NO", "nobil", "a", "a", "a", "a", now.toString(), 2, bytes.size, yabrp.server.files.sha256(bytes))
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("files.json")) respond(kotlinx.serialization.json.Json.encodeToString(yabrp.server.files.FileList(1, listOf(list)))) else respond(bytes)
        })
        val shared = SharedPlugs(yabrp.server.files.SharedFiles(http, "http://data"), setOf("NO"))
        val job = launch { shared.run { setOf("NO") } }
        while (shared.snapshot() == null) kotlinx.coroutines.delay(5)
        job.cancel()
        assertEquals(listOf(broke, now), shared.snapshot()!!.run { listOf(stationAt("NOR_1"), stationAt("NOR_2")) })
    }
}
