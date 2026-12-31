package yabrp.shared.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals

/** A join writes over nothing: review S1 of version 10. */
class SavedRulesTest {
    private val book = mutableMapOf<Pair<String, String>, SavedEntry>()
    private var next = 0

    private fun value(label: String, kind: String = "places"): JsonElement =
        Json.parseToJsonElement(if (kind == "places") """{"label":"$label","lat":60.0,"lon":10.0}""" else """[{"label":"$label","lat":60.0,"lon":10.0},null]""")

    private fun sync(vararg changes: SavedChange): SavedRules.Merged =
        SavedRules.merge(book, SavedSync(changes = changes.toList()), { "v${next++}" }, "") { null }.also { merged -> merged.changed.forEach { book[it.kind to it.name] = it } }

    /** A phone that joins for the first time: it knows no version. */
    private fun join(vararg changes: Pair<String, String>, kind: String = "places") =
        sync(*changes.map { (name, label) -> SavedChange(kind, name, value(label, kind)) }.toTypedArray()).refused.map { it.name }

    private fun labels(kind: String = "places") = book.values.filter { it.kind == kind && it.value != null }.associate { it.name to it.value.toString().substringAfter("\"label\":\"").substringBefore('"') }

    @Test
    fun `phones that join one after the other keep every Home, and a second join adds nothing`() {
        for (kind in listOf("places", "trips")) {
            join("Home" to "Page", kind = kind)
            join("Home" to "A", kind = kind)
            join("Home" to "B", kind = kind)
            join("Home" to "C", kind = kind)
            val all = mapOf("Home" to "Page", "Home (phone)" to "A", "Home (phone 2)" to "B", "Home (phone 3)" to "C")
            assertEquals(all, labels(kind))
            // A join that is repeated, for example after its answer got lost, and a phone that has another's value already.
            join("Home" to "B", kind = kind)
            join("Home" to "A", "Home (phone 2)" to "B", kind = kind)
            assertEquals(all, labels(kind))
        }
    }

    @Test
    fun `two long names with the same beginning stay two`() {
        val a = "A".repeat(52) + " one 1"
        val b = "A".repeat(52) + " two 2"
        join(a to "Page a", b to "Page b")
        join(a to "Phone a", b to "Phone b")
        assertEquals(setOf("Page a", "Page b", "Phone a", "Phone b"), labels().values.toSet())
        assertEquals(true, labels().keys.all { it.length <= 60 })
    }

    @Test
    fun `names that differ in capitals or spaces are different entries`() {
        join("Home" to "Page", "home" to "Lower", "Home " to "Space")
        assertEquals(mapOf("Home" to "Page", "home" to "Lower", "Home " to "Space"), labels())
    }

    @Test
    fun `a full store refuses the rename by name, and writes over nothing`() {
        repeat(SavedRules.MOST_LIVE) { join("Place $it" to "Page $it") }
        assertEquals(listOf("Place 1"), join("Place 1" to "Phone"))
        assertEquals("Page 1", labels()["Place 1"])
        assertEquals(SavedRules.MOST_LIVE, labels().size)
    }

    @Test
    fun `a deletion loses against a change, and the change comes once`() {
        join("Gym" to "Page")
        val version = book.getValue("places" to "Gym").version
        sync(SavedChange("places", "Gym", null, version))
        join("Gym" to "Phone")
        join("Gym" to "Phone")
        assertEquals(mapOf("Gym" to "Phone"), labels())
        // A deletion on a version that is not the last one keeps the entry.
        sync(SavedChange("places", "Gym", null, version))
        assertEquals(mapOf("Gym" to "Phone"), labels())
    }

    @Test
    fun `a copy that the phone saves under its own name moves there, and is not twice`() {
        join("Home" to "Page")
        join("Home" to "A")
        val home = book.getValue("places" to "Home").version
        // The phone has taken the page's Home and its own copy, and now saves A as Home again.
        sync(SavedChange("places", "Home", value("A"), home))
        assertEquals(mapOf("Home" to "A"), labels())
        // "Home (phone)" of a phone is of the family of Home: no "Home (phone) (phone)".
        join("Home (phone)" to "B")
        join("Home (phone)" to "C")
        assertEquals(mapOf("Home" to "A", "Home (phone)" to "B", "Home (phone 2)" to "C"), labels())
    }

    @Test
    fun `a place from Google without its position after 29 days is the same place, and does not double`() {
        val found = Json.parseToJsonElement("""{"label":"Found","lat":60.0,"lon":10.0,"placeId":"g1","googleMs":5}""")
        val stripped = Json.parseToJsonElement("""{"label":"Found","googleMs":5}""")
        for ((kind, server, phone) in listOf(Triple("places", found, stripped), Triple("places", stripped, found), Triple("trips", JsonArray(listOf(found)), JsonArray(listOf(stripped))))) {
            book.clear()
            sync(SavedChange(kind, "Found", server))
            // A phone with the other copy, whose version the server does not know, as after a backup.
            sync(SavedChange(kind, "Found", phone, "unknown"))
            sync(SavedChange(kind, "Other name", phone))
            assertEquals(listOf("Found", "Other name"), book.values.filter { it.value != null }.map { it.name }.sorted(), kind)
        }
        // Another place from Google is another value.
        book.clear()
        sync(SavedChange("places", "Found", found))
        sync(SavedChange("places", "Found", Json.parseToJsonElement("""{"label":"Found","googleMs":6}"""), "unknown"))
        assertEquals(true, "places" to "Found (phone)" in book)
    }
}
