package yabrp.server.api

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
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
import yabrp.shared.api.SavedSync
import yabrp.shared.api.SavedSyncReply
import yabrp.shared.api.Status
import java.nio.file.Path
import java.time.Instant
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
    private suspend fun ApplicationTestBuilder.sync(since: Long, join: Boolean, vararg changes: SavedChange) =
        Json.decodeFromString<SavedSyncReply>(client.post("/api/v1/saved/sync") { contentType(ContentType.Application.Json); setBody(Json.encodeToString(SavedSync(since, join, changes.toList()))) }.bodyAsText())
    private fun place(label: String, lat: Double = 60.0) = Json.parseToJsonElement("""{"label":"$label","lat":$lat,"lon":10.0}""")
    private fun phone(name: String, label: String?, at: Instant, kind: String = "places") = SavedChange(kind, name, label?.let { place(it) }, at.toEpochMilli())
    private fun SavedSyncReply.names() = changes.associate { it.name to it.value?.jsonObject?.get("label")?.toString()?.trim('"') }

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
    fun `the first join of a phone keeps everything of both sides`() = server {
        val empty = status()
        assertEquals(0, empty.savedStamp)
        save("places", """{"name":"Home","value":{"label":"Page home","lat":59.9,"lon":10.7}}""")
        save("places", """{"name":"Gym","value":{"label":"Gym","lat":60.0,"lon":10.0}}""")
        client.delete("/api/v1/saved/places?name=Gym")
        val before = now.minusSeconds(3600)
        val reply = sync(0, true, phone("Home", "Phone home", before), phone("Work", "Office", before), phone("Gym", "Gym of the phone", before))
        assertEquals(mapOf("Home" to "Page home", "Home (phone)" to "Phone home", "Work" to "Office", "Gym" to "Gym of the phone"), reply.names())
        assertEquals(listOf("Gym", "Work", "Home (phone)", "Home"), saved().places.map { it.name })
        assertEquals(empty.savedStore, reply.store)
        assertEquals(status().savedStamp, reply.stamp)
        // The same again changes nothing.
        assertEquals(reply.stamp, sync(reply.stamp, true, phone("Work", "Office", before)).stamp)
    }

    @Test
    fun `changes on both sides while the phone was offline, the newest of each wins, and a deletion does not come back`() = server {
        val start = now
        val joined = sync(0, true, phone("Home", "Home", start), phone("Work", "Office", start), phone("Lake", "Lake", start))
        // Offline: the phone moves Home at 13:00 and Work at 13:30. The page moves Work at 13:10 and deletes Lake at 13:20.
        now = start.plusSeconds(600)
        save("places", """{"name":"Work","value":{"label":"New office of the page","lat":60.2,"lon":10.0}}""")
        now = start.plusSeconds(1200)
        client.delete("/api/v1/saved/places?name=Lake")
        now = start.plusSeconds(3600)
        val reply = sync(joined.stamp, false, phone("Home", "New home", start.plusSeconds(60)), phone("Work", "Office of the phone", start.plusSeconds(1800)), phone("Lake", "Lake again", start.plusSeconds(300)))
        assertEquals(mapOf("Home" to "New home", "Work" to "Office of the phone", "Lake" to null), reply.names())
        assertEquals(listOf("Work", "Home"), saved().places.map { it.name })

        // The phone deletes Home. The page does not see it again, and an older copy does not bring it back.
        val gone = sync(reply.stamp, false, phone("Home", null, now))
        assertEquals(mapOf("Home" to null), gone.names())
        assertEquals(listOf("Work"), saved().places.map { it.name })
        sync(gone.stamp, false, phone("Home", "Old home", start))
        assertEquals(listOf("Work"), saved().places.map { it.name })
        // Nothing new: nothing comes.
        assertEquals(emptyList(), sync(status().savedStamp, false).changes)
    }

    @Test
    fun `another database is another store, so a phone joins it anew`() {
        var first = ""
        server { first = status().savedStore!! }
        val other = Database(dir.resolve("other.db")).also { it.migrate() }
        testApplication {
            application { module(other, mapOf("YABRP_SOURCES" to "fake"), clock = { now }) }
            val status = Json.decodeFromString<Status>(client.get("/api/v1/status").bodyAsText())
            assertTrue(status.savedStore != null && status.savedStore != first, "${status.savedStore} and $first")
            assertEquals(0, status.savedStamp)
        }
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
        // The table comes only later, so the first rounds fail.
        val late = Database(dir.resolve("late.db"))
        val places = SavedPlaces(late) { now.toEpochMilli() }
        val forgetting = launch(Dispatchers.IO) { places.keepForgetting(20.milliseconds) }
        delay(200)
        late.migrate()
        places.put(SavedKind.PLACES, SavedItem("Home", Json.parseToJsonElement("""{"label":"Found","lat":59.9,"lon":10.7,"googleMs":0}""")))
        val gone = withTimeoutOrNull(10.seconds) { while ("lat" in late.read { db -> db.createStatement().use { it.executeQuery("SELECT value FROM saved").use { row -> row.next(); row.getString(1) } } }) delay(20) }
        forgetting.cancel()
        assertNotNull(gone, "the position is still there")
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
