package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The stations are made up, in the formats of 2026-12. */
class OfficialRegistersTest {
    private val asked = mutableListOf<String>()

    private fun client(vararg replies: Pair<String, ByteArray>) = HttpClient(MockEngine { request ->
        asked += request.url.toString()
        val body = replies.find { it.first in request.url.toString() }?.second
        if (body == null) respond("", HttpStatusCode.NotFound) else respond(body)
    })

    @Test
    fun `the CSV reader knows quotes, separators and lines inside a field`() {
        val rows = csv("a;\"b;\"\"c\"\"\";\r\n\"two\nlines\";x\n".reader(), ';').toList()

        assertEquals(listOf(listOf("a", "b;\"c\"", ""), listOf("two\nlines", "x")), rows)
    }

    @Test
    fun `the poles of one operator at one place are one German station`() {
        val list = """
            Ladesäulenregister Bundesnetzagentur;;;;;;;;;;;
            Hinweis: ;;;;;;;;;;;;;;
            Ladeeinrichtungs-ID;Betreiber;Anzeigename (Karte);Status;Nennleistung Ladeeinrichtung [kW];Straße;Hausnummer;Ort;Breitengrad;Längengrad;Standortbezeichnung;Steckertypen1;Nennleistung Stecker1;Steckertypen2;Nennleistung Stecker2
            12;Test Deutschland GmbH & Co. KG;;In Betrieb;300;Am Ring;1;Kassel;50,5;8,25;Rasthof Nord;DC Fahrzeugkupplung Typ Combo 2 (CCS);300;"DC Fahrzeugkupplung Typ Combo 2 (CCS); DC CHAdeMO";"300; 50"
            11;Test Deutschland GmbH & Co. KG;;In Betrieb;22;Am Ring;1;Kassel;50,5;8,25;Rasthof Nord;AC Typ 2 Steckdose;22;AC Typ 2 Fahrzeugkupplung;43
            13;Andere mobility+ AG und Co.KG;;In Betrieb;22;Am Ring;1;Kassel;50,5;8,25;013037S01;AC Schuko;3,7;;
            14;Test GmbH;Test;In Wartung;22;Am Ring;2;Kassel;50,6;8,25;;AC Typ 2 Steckdose;22;;
        """.trimIndent()
        val page = """<a href="https://data.bundesnetzagentur.de/x/Ladesaeulenregister_BNetzA_2026-12-08.csv">CSV</a>
            <a href="https://data.bundesnetzagentur.de/x/Ladesaeulenregister_BNetzA_2026-12-08.xlsx">Excel</a>"""
        val importer = BundesnetzagenturImporter(client("start.html" to page.toByteArray(), "2026-12-08.csv" to "\uFEFF$list".toByteArray()))

        val (test, other) = runBlocking { importer.chargers("DE") }.also { assertEquals(2, it.size) }
        assertEquals("bnetza:11", test.id)
        assertEquals("Rasthof Nord, Kassel", test.name)
        assertEquals("Test", test.network)
        assertEquals(LatLon(50.5, 8.25), test.position)
        // A plug never gives more than its pole.
        assertEquals(
            setOf(Connector(Plug.CCS2, 300.0, 2), Connector(Plug.CHADEMO, 50.0, 1), Connector(Plug.TYPE2, 22.0, 2)),
            test.connectors.toSet(),
        )
        assertEquals("Andere mobility+", other.network)
        // Nobody knows a place by a number.
        assertEquals("Am Ring 1, Kassel", other.name)
        assertEquals(listOf(Connector(Plug.OTHER, 3.7, 1)), other.connectors)
    }

    @Test
    fun `a page without the German list is an error`() {
        assertFailsWith<IllegalStateException> { runBlocking { BundesnetzagenturImporter(client("start.html" to "moved".toByteArray())).chargers("DE") } }
    }

    @Test
    fun `a Dutch location keeps its working public plugs`() {
        fun plug(standard: String, type: String, rest: String) = """{"standard":"$standard","power_type":"$type","max_voltage":230,"max_amperage":16,"max_electric_power":$rest}"""
        fun location(id: String, country: String, publish: Boolean, evses: String) =
            """{"id":"$id","name":"NL-123456","address":"Plein 1","city":"Utrecht","country":"$country","publish":$publish,"operator":{"name":"Test"},"coordinates":{"latitude":"52.1","longitude":"5.1"},"evses":[$evses],"extra":[1]}"""
        val evses = listOf(
            """{"evse_id":"NL*TST*E1","status":"AVAILABLE","connectors":[${plug("IEC_62196_T2_COMBO", "DC", "300000")},${plug("CHADEMO", "DC", "null")}]}""",
            """{"status":"CHARGING","connectors":[${plug("IEC_62196_T2", "AC_3_PHASE", "null")}]}""",
            """{"status":"REMOVED","connectors":[${plug("IEC_62196_T2", "AC_3_PHASE", "22000")}]}""",
        ).joinToString()
        val json = "[${location("a*1", "NLD", true, evses)},${location("b", "BEL", true, evses)},${location("c", "NLD", false, evses)}]"

        val station = runBlocking { NdwImporter(client("ocpi" to gzip(json))).chargers("NL") }.single()
        assertEquals("ndw:a_1", station.id)
        assertEquals("Plein 1, Utrecht", station.name)
        assertEquals(LatLon(52.1, 5.1), station.position)
        // Three phases of 230 V and 16 A. Volts and amperes of a DC plug say little about its power.
        assertEquals(setOf(Connector(Plug.CCS2, 300.0, 1, listOf("NLTSTE1")), Connector(Plug.TYPE2, 11.04, 1)), station.connectors.toSet())
    }

    @Test
    fun `the French points of a station come together, each once`() {
        val list = """
            nom_operateur,nom_enseigne,id_station_itinerance,nom_station,adresse_station,id_pdc_itinerance,puissance_nominale,prise_type_2,prise_type_combo_ccs,prise_type_chademo,condition_acces,station_deux_roues,date_maj,consolidated_longitude,consolidated_latitude
            Op,Marque,FRTSTP1,"Aire, nord",1 Rue X,FRTSTE1,150,true,TRUE,false,Accès libre,false,2026-12-01,2.5,48.5
            Op,Marque,FRTSTP1,"Aire, nord",1 Rue X,FRTSTE1,150,true,TRUE,false,Accès libre,false,2026-12-01,2.5,48.5
            Op,Marque,FRTSTP1,"Aire, nord",1 Rue X,FRTSTE2,150,false,true,false,Accès libre,false,2026-12-02,2.5,48.5
            Op,Marque,Non concerné,Privé,,,22,true,false,false,Accès libre,false,2026-12-02,2.5,48.5
            Op,Marque,FRTSTP3,Réservé,,FRTSTE3,22,true,false,false,Accès réservé,false,2026-12-02,2.5,48.5
        """.trimIndent()

        val station = runBlocking { IrveImporter(client("data.gouv.fr" to list.toByteArray())).chargers("FR") }.single()
        assertEquals("irve:FRTSTP1", station.id)
        assertEquals("Aire, nord", station.name)
        assertEquals(LatLon(48.5, 2.5), station.position)
        assertEquals(setOf(Connector(Plug.CCS2, 150.0, 2, listOf("FRTSTE1", "FRTSTE2")), Connector(Plug.TYPE2, 43.0, 1)), station.connectors.toSet())
    }

    @Test
    fun `a company name becomes the brand on the sign`() {
        val names = mapOf(
            "Fastned Deutschland GmbH & Co. KG" to "Fastned", "EnBW mobility+ AG und Co.KG" to "EnBW mobility+", "Tesla Germany GmbH" to "Tesla",
            "IONITY GMBH" to "IONITY", "Stadtwerke Bochum GmbH" to "Stadtwerke Bochum", "Circle K Deutschland" to "Circle K", "BP Europa SE" to "BP Europa",
            "NEW" to "NEW", "Deutschland" to "Deutschland", "Vattenfall InCharge" to "Vattenfall InCharge",
        )
        assertEquals(names.values.toList(), names.keys.map(::brand))
    }

    @Test
    fun `without keys the registers come first and OpenStreetMap has the rest`() {
        fun source(country: String, vararg env: Pair<String, String>) = bestSource(country, mapOf(*env)).name

        assertEquals(listOf("bnetza", "ndw", "irve", "fintraffic", "vialietuva", "osm", "osm"), listOf("DE", "NL", "FR", "FI", "LT", "NO", "DK").map { source(it) })
        assertEquals("nobil", source("NO", "YABRP_NOBIL_KEY" to "a"))
        assertEquals("bnetza", source("DE", "YABRP_OCM_KEY" to "a"))
        assertEquals("ocm", source("DK", "YABRP_OCM_KEY" to "a"))
    }

}

internal fun gzip(text: String) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
