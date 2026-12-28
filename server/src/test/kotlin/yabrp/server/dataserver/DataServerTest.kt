package yabrp.server.dataserver

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.io.TempDir
import yabrp.server.chargers.CHARGER_FILES
import yabrp.server.chargers.ChargerStore
import yabrp.server.chargers.NobilImporter
import yabrp.server.chargers.importCountry
import yabrp.server.chargers.readCountryFile
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.files.FileList
import yabrp.server.files.FileStore
import yabrp.server.files.sha256
import yabrp.server.planner.LatLon
import yabrp.server.plugs.PLUG_FILES
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readBytes
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private const val KEY = "nobil-secret-key"

/** The NOBIL replies are made up, in the format of its API documentation of 2026-08-16. */
class DataServerTest {
    @TempDir
    lateinit var dir: Path

    private var reply = dump(1, 2, 3, 4)
    private var status = HttpStatusCode.OK
    private var replies = 0
    private val nobil = HttpClient(MockEngine { replies++; respond(reply, status) })
    private val env = mapOf("YABRP_NOBIL_KEY" to KEY)
    private val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    private val files by lazy { FileStore(dir.resolve("shared"), listOf(CHARGER_FILES), setOf("NO", "SE")) }

    @Test
    fun `an import is served with its licence, time and checksum`() = served {
        val list = Json.decodeFromString<FileList>(client.get("/v1/files.json").bodyAsText())
        val file = client.get("/v1/chargers/NO.json.gz").bodyAsBytes()

        val entry = list.files.single { it.country == "NO" }
        assertEquals(1, list.format)
        assertEquals(listOf("nobil", "CC BY 4.0", "NOBIL by Enova, CC BY 4.0, https://nobil.no"), listOf(entry.source, entry.licence, entry.credit))
        assertEquals(listOf("chargers", now.toString()), listOf(entry.kind, entry.asOf))
        assertEquals(listOf(4, file.size), listOf(entry.count, entry.size))
        assertEquals(sha256(file), entry.sha256)
        assertEquals(4, readCountryFile(file, "NO").chargers.size)
    }

    @Test
    fun `an old map says its own time, and is asked for only once a day`() = runBlocking {
        var asked = 0
        val osm = HttpClient(MockEngine {
            asked++
            respond("""{"osm3s":{"timestamp_osm_base":"${now.minus(Duration.ofDays(5))}"},"elements":[{"type":"node","id":1,"lat":49.6,"lon":6.1,"tags":{"amenity":"charging_station","socket:type2":"2","socket:type2:output":"22 kW"}}]}""")
        })
        val files = FileStore(dir.resolve("osm"), listOf(CHARGER_FILES))
        val keeper = chargerKeeper(emptyMap(), osm, files, dir)
        repeat(2) { keeper.makeDue(setOf("LU"), now.plusSeconds(it * 3600L)) }

        assertEquals(now.minus(Duration.ofDays(5)).toString(), files.all.single().entry.asOf)
        assertEquals(1, asked)
    }

    @Test
    fun `free plugs of a country come as one file that is never on the disk`() = runBlocking {
        val files = FileStore(dir.resolve("live"), listOf(CHARGER_FILES, PLUG_FILES))
        val stations = """{"features":[{"geometry":{"coordinates":[24.9,60.2]},"properties":{"id":"abc","name":"Testi","evses":[{"id":"FI*TST*E1","connectors":[{"powerType":"DC","standard":"IEC_62196_T2_COMBO","maxElectricPower":300000}]}]}}]}"""
        val statuses = """{"modifiedAt":"${now.minusSeconds(60)}","statuses":[{"evseId":"FI*TST*E1","lastUpdatedAt":"${now.minusSeconds(600)}","status":"AVAILABLE"},{"evseId":"FI*TST*E9","lastUpdatedAt":"$now","status":"AVAILABLE"}]}"""
        val client = HttpClient(MockEngine { respond(if ("statuses" in it.url.toString()) statuses else stations) })
        val plugs = plugKeeper(emptyMap(), client, files, null)
        // Without the chargers of a country there is nothing to say.
        assertEquals(emptySet(), plugCountries(files, setOf("FI", "SE"), null, open = true))
        chargerKeeper(emptyMap(), client, files, dir).makeDue(setOf("FI"), now)
        assertEquals(setOf("FI"), plugCountries(files, setOf("FI", "SE"), null, open = true))
        // A yabrp server asks the open feeds itself, so without the setting nobody loads them here.
        assertEquals(emptySet(), plugCountries(files, setOf("FI", "SE"), null, open = false))
        plugs.makeDue(setOf("FI"), now)

        val file = files.find("plugs", "FI")!!
        assertEquals(listOf(now.minusSeconds(60).toString(), "1", "CC BY 4.0"), file.entry.run { listOf(asOf, "$count", licence) })
        assertEquals(setOf("FITSTE1"), yabrp.server.plugs.readPlugs(file.bytes, "FI").plugs.keys)
        assertEquals(listOf("chargers"), dir.resolve("live").toFile().list()!!.toList())
        assertEquals(emptyList(), plugs.due(setOf("FI"), now.plusSeconds(200)))
        assertEquals(listOf("FI"), plugs.due(setOf("FI"), now.plusSeconds(300)))
    }

    @Test
    fun `an unchanged file is not sent again`() = served {
        for (path in listOf("/v1/files.json", "/v1/chargers/NO.json.gz")) {
            val etag = assertNotNull(client.get(path).headers["ETag"])
            for (known in listOf(etag, "W/$etag", "\"old\", $etag")) {
                val again = client.get(path) { header("If-None-Match", known) }
                assertEquals(HttpStatusCode.NotModified, again.status)
                assertEquals(0, again.bodyAsBytes().size)
            }
            assertEquals(HttpStatusCode.OK, client.get(path) { header("If-None-Match", "\"old\"") }.status)
        }
    }

    @Test
    fun `nothing but the list and the country files can be asked for`() {
        dir.resolve("shared/chargers").createDirectories().resolve("secret.json.gz").writeText("x")
        served {
            for (path in listOf("GR.json.gz", "XX.json.gz", "no.json.gz", "NO", "secret.json.gz", "..%2Fyabrp.db", "")) {
                assertEquals(HttpStatusCode.NotFound, client.get("/v1/chargers/$path").status, path)
            }
            assertEquals(HttpStatusCode.NotFound, client.get("/v2/chargers/NO.json.gz").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/metrics").status)
            assertEquals(HttpStatusCode.MethodNotAllowed, client.post("/v1/files.json").status)
            assertEquals(HttpStatusCode.OK, client.get("/healthz").status)
        }
    }

    @Test
    fun `one address cannot ask without end`() = served {
        val answers = List(61) { client.get("/v1/files.json").status }

        assertEquals(List(60) { HttpStatusCode.OK } + HttpStatusCode.TooManyRequests, answers)
        assertEquals(HttpStatusCode.OK, client.get("/healthz").status)
    }

    @Test
    fun `behind a proxy the limit counts the address that the proxy saw`() = served(behindProxy = true) {
        suspend fun ask(address: String) = client.get("/v1/files.json") { header("X-Forwarded-For", address) }.status
        // The first part is what the visitor claims. Only the last part comes from the proxy.
        repeat(60) { ask("10.0.0.$it, 203.0.113.7") }

        assertEquals(HttpStatusCode.TooManyRequests, ask("10.9.9.9, 203.0.113.7"))
        assertEquals(HttpStatusCode.OK, ask("203.0.113.8"))
        repeat(60) { ask("2001:db8:1:2::$it") }
        assertEquals(HttpStatusCode.TooManyRequests, ask("2001:db8:1:2:ffff::1"))
        assertEquals(HttpStatusCode.OK, ask("2001:db8:1:3::1"))
    }

    @Test
    fun `all visitors together cannot take more than the line allows`() = served(behindProxy = true, kilobytesPerMinute = 30) {
        val answers = List(4) { visitor -> client.get("/v1/chargers/NO.json.gz") { header("X-Forwarded-For", "203.0.113.$visitor") }.status }

        assertEquals(List(3) { HttpStatusCode.OK } + HttpStatusCode.TooManyRequests, answers)
    }

    @Test
    fun `a yabrp server without a key gets the same chargers as with its own NOBIL key`() = served {
        val database = Database(dir.resolve("yabrp.db")).apply { migrate() }
        val store = ChargerStore(database)

        val line = importCountry("NO", mapOf("YABRP_DATA_URL" to "http://localhost"), client, dir.resolve("household"), store)

        assertEquals("NO: 4 stations, 4 with a known plug and power", line)
        val own = NobilImporter(nobil, KEY).chargers("NO")
        assertEquals(own.toSet(), store.near(listOf(LatLon(59.5, 10.5)), 1_000.0).toSet())
    }

    @Test
    fun `a failed import keeps the last good file, also after a restart`() {
        import(now)
        val good = files.find("chargers", "NO")!!.etag
        val later = now + Duration.ofDays(2)

        status = HttpStatusCode.Forbidden
        import(later)
        status = HttpStatusCode.OK
        for (bad in listOf("", """{"error":"Invalid key"}""", dump(), dump(1), dump(1, 2, 3, 4).dropLast(9))) {
            reply = bad
            import(later)
        }

        assertEquals(good, files.find("chargers", "NO")!!.etag)
        val restarted = FileStore(dir.resolve("shared"), listOf(CHARGER_FILES), setOf("NO", "SE"))
        assertEquals(good, restarted.find("chargers", "NO")!!.etag)
        assertEquals(files.all.map { it.entry }, restarted.all.map { it.entry })
        assertEquals(now.toString(), restarted.all.first().entry.asOf)
    }

    @Test
    fun `an import runs once a day and renews the time when nothing changed`() {
        import(now)
        assertEquals(2, replies) // Norway and Sweden
        import(now + Duration.ofHours(23))
        assertEquals(2, replies)
        val etag = files.find("chargers", "NO")!!.etag

        import(now + Duration.ofHours(24))

        assertEquals(4, replies)
        assertEquals(etag, files.find("chargers", "NO")!!.etag)
        assertEquals((now + Duration.ofHours(24)).toString(), files.all.first().entry.asOf)
    }

    @Test
    fun `a country that is no longer named is no longer served`() {
        import(now)

        assertNull(FileStore(dir.resolve("shared"), listOf(CHARGER_FILES), setOf("SE")).find("chargers", "NO"))
    }

    @Test
    fun `contact details, comments and the key are nowhere`() {
        val output = ByteArrayOutputStream()
        val normal = System.out
        System.setOut(PrintStream(output, true))
        try {
            import(now)
            // Errors that quote the reply or the key.
            for ((code, text) in listOf(
                HttpStatusCode.Unauthorized to "wrong key $KEY",
                HttpStatusCode.OK to dump(1, 2, 3, 4).replace("\"attr\"", "broken \"attr\""),
                HttpStatusCode.OK to """{"chargerstations":["Kari Nordmann $KEY"]}""",
            )) {
                status = code
                reply = text
                import(now + Duration.ofDays(2))
            }
        } finally {
            System.setOut(normal)
        }
        val metrics = Metrics().text(files)
        val file = Json.encodeToString(readCountryFile(files.find("chargers", "NO")!!.bytes, "NO"))
        val disk = dir.walk().joinToString { it.readBytes().toString(Charsets.ISO_8859_1) }

        assertContains(output.toString(), "chargers NO: import failed")
        for (secret in listOf(KEY, "Kari", "Nordmann", "99887766", "kari@example.org", "Behind the house", "Ask in the shop")) {
            for (place in listOf(output.toString(), metrics, file, files.list().decodeToString(), disk)) assertFalse(secret in place, secret)
        }
    }

    @Test
    fun `the metrics count answers and show the age of the data`() {
        import(now)
        val metrics = Metrics()
        testApplication {
            application { dataServer(files, metrics = metrics) }
            client.get("/v1/chargers/NO.json.gz")
            client.get("/v1/chargers/XX.json.gz")
        }

        val text = metrics.text(files)
        assertContains(text, "yabrp_data_requests_total{status=\"200\"} 1\n")
        assertContains(text, "yabrp_data_requests_total{status=\"404\"} 1\n")
        assertContains(text, "yabrp_data_sent_bytes_total ${files.find("chargers", "NO")!!.bytes.size}\n")
        assertContains(text, "yabrp_data_count{kind=\"chargers\",country=\"NO\",source=\"nobil\"} 4\n")
        assertContains(text, "yabrp_data_age_seconds{kind=\"chargers\",country=\"NO\",source=\"nobil\"} ")
    }

    private fun served(behindProxy: Boolean = false, kilobytesPerMinute: Int = 100_000, block: suspend ApplicationTestBuilder.() -> Unit) {
        import(now)
        testApplication {
            application { dataServer(files, behindProxy, kilobytesPerMinute = kilobytesPerMinute) }
            block()
        }
    }

    private fun import(at: Instant) = runBlocking { chargerKeeper(env, nobil, files, dir).makeDue(setOf("NO", "SE"), at) }

    private fun dump(vararg ids: Int) = """{"Provider":"NOBIL.no","apiver":"3","chargerstations":[${ids.joinToString { station(it) }}]}"""

    private fun station(id: Int) = """{"csmd":{"id":$id,"name":"Test station $id","Active":true,"Street":"Test street",
        "Description_of_location":"Behind the house","Owned_by":"Test owner","Position":"(59.5,10.5)","User_comment":"Ask in the shop",
        "Contact_info":"Kari Nordmann 99887766 kari@example.org","Created_by_Forename":"Kari","Updated":"2026-04-15 12:19:20",
        "Updated_by_Surname":"Nordmann","International_id":"NOR_0000$id"},
        "attr":{"st":{"2":{"attrtypeid":"2","attrvalid":"1","trans":"Public","attrval":"Kari"}},
        "conn":{"1":{"4":{"attrtypeid":"4","attrvalid":"39","trans":"CCS"},"5":{"attrtypeid":"5","attrvalid":"24","trans":"150 kW DC"}}}}}"""
}
