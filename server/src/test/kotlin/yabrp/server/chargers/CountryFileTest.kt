package yabrp.server.chargers

import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CountryFileTest {
    private val nobil = sources.single { it.name == "nobil" }
    private val full = Charger(
        "nobil:NOR_1", "Test station", LatLon(59.5, 10.5), "Test owner",
        listOf(Connector(Plug.CCS2, 150.0, 2), Connector(Plug.OTHER, 3.6, null)),
        "nobil", nobil.credit, Instant.parse("2026-01-02T03:04:05Z"),
    )
    private val bare = full.copy(id = "nobil:NOR_2", network = null, connectors = listOf(), attribution = "Other credit", updated = null)

    @Test
    fun `every field survives the file`() {
        assertEquals(listOf(full, bare), read(write(full, bare)).toChargers())
    }

    @Test
    fun `a plug without a known power is in a list of its own, so an older server does not take the guess for the truth`() {
        val station = full.copy(connectors = full.connectors.take(1) + Connector(Plug.CCS2, 50.0, 4, powerKnown = false))
        val file = read(write(station))
        assertEquals(1, file.chargers.single().connectors.size)
        assertEquals(listOf(station), file.toChargers())
    }

    @Test
    fun `the file carries its source, licence and credit`() {
        val file = read(write(full))

        assertEquals(listOf("nobil", "CC BY 4.0", "https://creativecommons.org/licenses/by/4.0/"), listOf(file.source, file.licence, file.licenceUrl))
        assertEquals("NOBIL by Enova, CC BY 4.0, https://nobil.no", file.credit)
    }

    @Test
    fun `the same chargers in another order give the same file`() {
        assertContentEquals(write(full, bare), write(bare, full))
    }

    @Test
    fun `names with contact details are not kept`() {
        for (text in listOf("Ring 99 88 77 66", "+47 99887766", "kari@example.org", "tel. 08-123 456 78")) {
            assertNull(cleanText(text), text)
            val charger = read(write(full.copy(name = text, network = text))).chargers.single()
            assertEquals("Charging station", charger.name)
            assertNull(charger.network)
        }
        assertEquals("Test owner", read(write(full.copy(name = "a@example.org"))).chargers.single().name)
    }

    @Test
    fun `normal names stay and are tidied`() {
        for (text in listOf("Storgata 12, 0155 Oslo", "E6 Lillehammer 350 kW", "Kiwi 505", "www.example.org", "Ærø & Ålesund")) assertEquals(text, cleanText(text))
        assertEquals("a b", cleanText(" a\n\t\u202Eb "))
        assertEquals(100, cleanText("x".repeat(5_000))!!.length)
    }

    @Test
    fun `a file with an impossible value is refused`() {
        val good = unzip(write(full))
        read(zip(good)) // The unchanged text is fine, so each change below is the reason.
        val changes = listOf(
            "\"format\":1" to "\"format\":2",
            "\"country\":\"NO\"" to "\"country\":\"SE\"",
            "\"lat\":59.5" to "\"lat\":95.0",
            "\"lon\":10.5" to "\"lon\":1e999",
            "\"kw\":150.0" to "\"kw\":-1.0",
            "\"kw\":150.0" to "\"kw\":9000.0",
            "\"count\":2" to "\"count\":0",
            "nobil:NOR_1" to "osm:node/1",
            "nobil:NOR_1" to "nobil:<script>",
            "Test station" to "x".repeat(600),
            "Test station" to "a\\u0000b",
            "2026-01-02T03:04:05Z" to "yesterday",
        )
        for ((from, to) in changes) {
            check(from in good)
            assertFailsWith<Exception>("$from -> $to") { read(zip(good.replace(from, to))).toChargers() }
        }
    }

    @Test
    fun `the same station twice is refused`() {
        assertFailsWith<IllegalStateException> { read(write(full, full)) }
    }

    @Test
    fun `a file without a usable charger is refused`() {
        assertFailsWith<IllegalStateException> { read(write(bare)) }
    }

    @Test
    fun `a file that unpacks to far more than a country is refused`() {
        assertFailsWith<IllegalStateException> { read(zip(" ".repeat(40_000_000))) }
    }

    @Test
    fun `a plug type and a field of a later version do no harm`() {
        val later = unzip(write(full)).replace("\"CCS2\"", "\"MCS\"").replace("\"country\"", "\"later\":[1],\"country\"")

        assertEquals(Plug.OTHER, read(zip(later)).toChargers().single().connectors.first().plug)
    }

    private fun write(vararg chargers: Charger) = writeCountryFile("NO", nobil, chargers.toList())

    private fun read(bytes: ByteArray) = readCountryFile(bytes, "NO")

    private fun unzip(bytes: ByteArray) = GZIPInputStream(bytes.inputStream()).readBytes().decodeToString()

    private fun zip(text: String) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
}
