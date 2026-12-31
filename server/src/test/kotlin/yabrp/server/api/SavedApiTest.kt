package yabrp.server.api

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.module
import yabrp.server.plans.SavedKind
import yabrp.server.plans.SavedPlaces
import yabrp.shared.api.Saved
import yabrp.shared.api.SavedChange
import yabrp.shared.api.SavedItem
import yabrp.shared.api.SavedKnown
import yabrp.shared.api.SavedRefusal
import yabrp.shared.api.SavedRules
import yabrp.shared.api.SavedSync
import yabrp.shared.api.SavedSyncReply
import yabrp.shared.api.Status
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.sql.SQLException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Home, Work and saved trips of the page, on the server. */
class SavedApiTest {
    @TempDir
    lateinit var dir: Path
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }
    private var now = Instant.parse("2026-12-01T12:00:00Z")

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { module(database, mapOf("YABRP_SOURCES" to "fake"), clock = { now }) }
        test()
    }

    private suspend fun ApplicationTestBuilder.save(kind: String, body: String) = client.put("/api/v1/saved/$kind") { contentType(ContentType.Application.Json); setBody(body) }
    private suspend fun ApplicationTestBuilder.saved() = Json.decodeFromString<Saved>(client.get("/api/v1/saved").bodyAsText())
    private suspend fun ApplicationTestBuilder.status() = Json.decodeFromString<Status>(client.get("/api/v1/status").bodyAsText())
    private suspend fun ApplicationTestBuilder.sync(known: List<SavedKnown>, vararg changes: SavedChange) =
        Json.decodeFromString<SavedSyncReply>(client.post("/api/v1/saved/sync") { contentType(ContentType.Application.Json); setBody(Json.encodeToString(SavedSync(known, changes.toList()))) }.bodyAsText())
    private fun place(label: String) = Json.parseToJsonElement("""{"label":"$label","lat":60.0,"lon":10.0}""")
    private fun change(name: String, label: String?, base: String? = null) = SavedChange("places", name, label?.let { place(it) }, base)
    private fun SavedSyncReply.names() = entries.associate { it.name to it.value?.jsonObject?.get("label")?.toString()?.trim('"') }
    private fun SavedSyncReply.version(name: String) = entries.single { it.name == name }.version
    private suspend fun ApplicationTestBuilder.labels() = saved().places.associate { it.name to it.value.jsonObject["label"].toString().trim('"') }

    @Test
    fun `places and trips are kept by name, the newest first, and can be forgotten`() = server {
        assertEquals(HttpStatusCode.NoContent, save("places", """{"name":"Home","value":{"label":"Somewhere","lat":59.9,"lon":10.7}}""").status)
        assertEquals(HttpStatusCode.NoContent, save("places", """{"name":"Work","value":{"label":"Office","lat":60.1,"lon":10.8}}""").status)
        save("places", """{"name":"Home","value":{"label":"New home","lat":59.8,"lon":10.6}}""")
        val trip = """{"name":"A to B","value":[{"label":"A","lat":59.9,"lon":10.7},null,{"label":"B","lat":61.0,"lon":10.4,"wish":{"stay":30}}]}"""
        assertEquals(HttpStatusCode.NoContent, save("trips", trip).status)

        val all = saved()
        assertEquals(listOf("Home", "Work"), all.places.map { it.name })
        assertEquals("New home", all.places[0].value.jsonObject["label"].toString().trim('"'))
        assertEquals(listOf("A to B"), all.trips.map { it.name })
        assertEquals(3, all.trips[0].value.jsonArray.size)

        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/saved/places?name=Work").status)
        assertEquals(HttpStatusCode.NotFound, client.delete("/api/v1/saved/places?name=Work").status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/saved/trips?name=A%20to%20B").status)
        assertEquals(listOf("Home"), saved().places.map { it.name })
        assertTrue(saved().trips.isEmpty())
    }

    @Test
    fun `phones that join one after the other keep every Home, and a join that is repeated adds nothing`() = server {
        save("places", """{"name":"Home","value":{"label":"Page","lat":59.9,"lon":10.7}}""")
        val a = sync(emptyList(), change("Home", "A"))
        assertEquals(mapOf("Home" to "Page", "Home (phone)" to "A"), a.names())
        sync(emptyList(), change("Home", "B"))
        // A repeats its join, as after a lost answer.
        sync(emptyList(), change("Home", "A"))
        assertEquals(mapOf("Home" to "Page", "Home (phone)" to "A", "Home (phone 2)" to "B"), labels())
        assertEquals(status().savedHead, sync(listOf(SavedKnown("places", "Home", a.version("Home")))).head)
    }

    @Test
    fun `the version decides and no clock, a change to the version that the server has wins, and when both changed both stay`() = server {
        val first = sync(emptyList(), change("Home", "Home"), change("Lake", "Lake"))
        val home = first.version("Home")
        val lake = first.version("Lake")
        // The phone's clock and the server's do not matter: the server's goes back.
        now = now.minusSeconds(86_400)
        save("places", """{"name":"Home","value":{"label":"Page home","lat":59.9,"lon":10.7}}""")
        assertEquals("Page home", labels()["Home"])
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/saved/places?name=Lake").status)
        // The phone changed both on the versions that it knew.
        val reply = sync(emptyList(), change("Home", "Phone home", home), change("Lake", "Phone lake", lake))
        assertEquals(mapOf("Home" to "Page home", "Home (phone)" to "Phone home", "Lake" to "Phone lake"), labels())
        assertEquals(mapOf("Home" to "Page home", "Home (phone)" to "Phone home", "Lake" to "Phone lake"), reply.names())
        // On the version that the server has, the phone's change is kept, also a deletion.
        val kept = sync(listOf(SavedKnown("places", "Home", reply.version("Home"))), change("Lake", "Lake 2", reply.version("Lake")), change("Home (phone)", null, reply.version("Home (phone)")))
        assertEquals(mapOf("Home" to "Page home", "Lake" to "Lake 2"), labels())
        assertEquals(mapOf("Lake" to "Lake 2", "Home (phone)" to null), kept.names())
        // A deletion on an old version loses against the change.
        sync(emptyList(), change("Lake", null, lake))
        assertEquals("Lake 2", labels()["Lake"])
        // An entry that changed after the version of the phone comes to it, one that did not stays away.
        save("places", """{"name":"Lake","value":{"label":"Lake 3","lat":59.9,"lon":10.7}}""")
        val later = sync(listOf(SavedKnown("places", "Home", reply.version("Home")), SavedKnown("places", "Lake", kept.version("Lake"))))
        assertEquals(mapOf("Lake" to "Lake 3"), later.names())
        assertEquals(emptyList(), later.ask)
    }

    @Test
    fun `after a backup goes back the head is another, and the server asks for what it does not know`() {
        lateinit var known: List<SavedKnown>
        lateinit var head: String
        server {
            sync(emptyList(), change("Home", "Home"))
            database.copyTo(dir.resolve("backup.db"))
            sync(emptyList(), change("Work", "Office"))
            // The page changes more after the backup than before it, and the phone has all of it.
            save("places", """{"name":"Home","value":{"label":"Page home","lat":59.9,"lon":10.7}}""")
            known = sync(emptyList()).entries.map { SavedKnown(it.kind, it.name, it.version) }
            head = status().savedHead!!
        }
        val back = Database(dir.resolve("backup.db")).also { it.migrate() }
        testApplication {
            application { module(back, mapOf("YABRP_SOURCES" to "fake"), clock = { now }) }
            val status = Json.decodeFromString<Status>(client.get("/api/v1/status").bodyAsText())
            assertTrue(status.savedHead != head)
            val reply = Json.decodeFromString<SavedSyncReply>(client.post("/api/v1/saved/sync") { contentType(ContentType.Application.Json); setBody(Json.encodeToString(SavedSync(known))) }.bodyAsText())
            assertEquals(setOf("Home", "Work"), reply.ask.map { it.name }.toSet())
            assertEquals(emptyList(), reply.entries)
        }
    }

    @Test
    fun `a first join of 200 places is packed, and what the server refuses comes back by name`() = server {
        val many = (0 until SavedRules.MOST_LIVE + 1).map { change("Place $it", "Place number $it " + "x".repeat(500)) }
        val body = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(Json.encodeToString(SavedSync(changes = many)).toByteArray()) } }.toByteArray()
        assertTrue(Json.encodeToString(SavedSync(changes = many)).length > 100_000)
        val reply = Json.decodeFromString<SavedSyncReply>(client.post("/api/v1/saved/sync") { contentType(ContentType.Application.Json); header(HttpHeaders.ContentEncoding, "gzip"); setBody(body) }.bodyAsText())
        assertEquals(listOf(SavedRefusal("places", "Place 200", SavedRules.FULL)), reply.refused)
        assertEquals(SavedRules.MOST_LIVE, saved().places.size)
    }

    @Test
    fun `a wrong place or trip is refused`() = server {
        for ((kind, body) in listOf(
            "places" to """{"name":"Home","value":{"label":"No position"}}""",
            "places" to """{"name":"","value":{"label":"A","lat":1,"lon":2}}""",
            "trips" to """{"name":"One","value":[{"label":"A","lat":1,"lon":2}]}""",
            "trips" to """{"name":"Text","value":["A","B"]}""",
            "places" to """{"name":"Far","value":{"label":"A","lat":999,"lon":2}}""",
            "places" to """{"name":"Text","value":{"label":"A","lat":"NaN","lon":2}}""",
            "trips" to """{"name":"Far","value":[{"label":"A","lat":1,"lon":2},{"label":"B","lat":1,"lon":-181}]}""",
            "cars" to """{"name":"Car","value":{"label":"A","lat":1,"lon":2}}""",
        )) assertTrue(save(kind, body).status.value in 400..404, body)
        assertEquals(Saved(), saved())
    }

    @Test
    fun `the hourly forgetting goes on after a database error`() = runBlocking {
        // The first two rounds fail as a full disk would. Nothing else writes meanwhile: a second writer every few milliseconds could
        // wait longer than the busy timeout of 5 s on a slow machine.
        val places = SavedPlaces(database) { now.toEpochMilli() }
        places.put(SavedKind.PLACES, SavedItem("Home", Json.parseToJsonElement("""{"label":"Found","lat":59.9,"lon":10.7,"googleMs":0}""")))
        val rounds = AtomicInteger()
        val forgetting = launch(Dispatchers.IO) { places.keepForgetting(20.milliseconds) { if (rounds.incrementAndGet() <= 2) throw SQLException("database or disk is full") else places.forgetGoogle() } }
        val gone = withTimeoutOrNull(10.seconds) { while ("lat" in database.read { db -> db.createStatement().use { it.executeQuery("SELECT value FROM saved").use { row -> row.next(); row.getString(1) } } }) delay(20) }
        forgetting.cancelAndJoin()
        assertNotNull(gone, "the position is still there after ${rounds.get()} rounds")
        assertTrue(rounds.get() > 2)
    }

    @Test
    fun `a position from Google goes after 29 days, and its name stays`() = server {
        val given = now.toEpochMilli()
        save("places", """{"name":"Home","value":{"label":"Found","lat":59.9,"lon":10.7,"placeId":"g1","googleMs":$given}}""")
        save("trips", """{"name":"T","value":[{"label":"Mine","lat":59.9,"lon":10.7},{"label":"Found","lat":61.0,"lon":10.4,"googleMs":$given}]}""")
        now = now.plusSeconds(28 * 86_400L)
        assertTrue("lat" in saved().places[0].value.jsonObject)

        now = now.plusSeconds(2 * 86_400L)
        val home = saved().places[0].value.jsonObject
        assertFalse("lat" in home || "lon" in home || "placeId" in home)
        assertEquals("\"Found\"", home["label"].toString())
        val (mine, found) = saved().trips[0].value.jsonArray.map { it.jsonObject }
        assertTrue("lat" in mine)
        assertFalse("lat" in found)
        // Gone from the disk too, not only from the answer.
        val text = database.read { db -> db.createStatement().use { it.executeQuery("SELECT group_concat(value) FROM saved").use { row -> row.next(); row.getString(1) } } }
        assertFalse("61.0" in text || "g1" in text)
    }
}
