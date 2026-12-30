package yabrp.server.api

import io.ktor.client.request.delete
import io.ktor.client.request.get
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
import yabrp.shared.api.SavedItem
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
