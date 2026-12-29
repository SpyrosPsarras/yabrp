package yabrp.android

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop

class YabrpClientTest {
    private fun failure(server: String, code: String = ""): ServerException =
        assertThrows(ServerException::class.java) { runBlocking { YabrpClient(server, code).status() } }

    @Test
    fun `sends the code and reads the status, also with fields of a newer server`() {
        TinyServer { 200 to """{"version":"0.1","sources":"dev","chargers":12,"new":true}""" }.use { server ->
            assertEquals(12, runBlocking { YabrpClient(server.url, "abc").status() }.chargers)
            assertEquals("GET /api/v1/status HTTP/1.1", server.asked.single().line)
            assertEquals("Bearer abc", server.asked.single().headers["authorization"])
        }
    }

    @Test
    fun `sends no login header without a code`() {
        TinyServer { 200 to "[]" }.use { server ->
            runBlocking { YabrpClient(server.url, "").vehicles() }
            assertFalse("authorization" in server.asked.single().headers)
        }
    }

    @Test
    fun `a failed plan is still a plan`() {
        TinyServer { 200 to """{"id":"p1","plan":{"status":"notfound","reason":"Too far"}}""" }.use { server ->
            val request = PlanRequest(listOf(Stop(59.91, 10.75, "Oslo"), Stop(63.43, 10.4, "Trondheim")), 80.0, "car")
            assertEquals(PlanStatus.NOTFOUND, runBlocking { YabrpClient(server.url, "").plan(request) }.plan.status)
            assertEquals("POST /api/v1/plans?why=start HTTP/1.1", server.asked.single().line)
            assertEquals(request, Json.decodeFromString<PlanRequest>(server.asked.single().body))
        }
    }

    @Test
    fun `texts travel as UTF-8`() {
        TinyServer { 200 to """[{"label":"Tromsø","lat":69.6,"lon":18.9}]""" }.use { server ->
            assertEquals("Tromsø", runBlocking { YabrpClient(server.url, "").search("Tromsø") }.single().label)
            assertTrue("Tromsø" in server.asked.single().body)
        }
    }

    @Test
    fun `says that the code is wrong, or missing, or that everybody has to wait`() {
        TinyServer { 401 to """{"code":"UNAUTHORIZED","message":"no"}""" }.use { server ->
            val e = failure(server.url, "wrong")
            assertEquals("UNAUTHORIZED", e.code)
            assertTrue(e.message!!, "not the access code" in e.message!! && "yabrp code" in e.message!!)
            assertTrue("needs its access code" in failure(server.url).message!!)
        }
        TinyServer { 429 to """{"code":"TOO_MANY_TRIES","message":"no"}""" }.use { server ->
            val e = failure(server.url, "wrong")
            assertEquals("TOO_MANY_TRIES", e.code)
            assertTrue(e.message!!, "right one works at once" in e.message!! && "yabrp code" in e.message!!)
        }
    }

    @Test
    fun `passes on the code of a failure`() {
        TinyServer { 503 to """{"code":"GOOGLE_GUARD_LIMIT","message":"The daily limit is used up"}""" }.use { server ->
            assertEquals("GOOGLE_GUARD_LIMIT", failure(server.url).code)
        }
    }

    @Test
    fun `says that nobody answers`() {
        val gone = TinyServer { 200 to "" }.also { it.close() }.url
        val e = failure(gone)
        assertEquals("UNREACHABLE", e.code)
        assertTrue(e.message!!, gone.removePrefix("http://") in e.message!!)
    }

    @Test
    fun `says that the address is not a yabrp server`() {
        for (answer in listOf(200 to "<html>Router login</html>", 404 to "nothing here", 500 to "")) {
            TinyServer { answer }.use { assertEquals("NOT_YABRP", failure(it.url).code) }
        }
    }

    @Test
    fun `never follows a redirect, so the code stays with this server`() {
        TinyServer { 200 to "{}" }.use { other ->
            TinyServer { 302 to other.url }.use { assertEquals("NOT_YABRP", failure(it.url, "abc").code) }
            assertTrue(other.asked.isEmpty())
        }
    }
}
