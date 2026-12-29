package yabrp.android.drive

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.android.json
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample

class OutboxTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** A server of version 0.1.0 has no nextS, and sends the status. */
    private val old = """{"planId":"p1","status":null,"ended":[],"droppedSamples":0,"profileVersion":0}"""
    private val new = """{"planId":"p1","ended":[],"droppedSamples":0,"profileVersion":0,"nextS":1800}"""

    private fun TinyServer.sizes() = asked.map { json.decodeFromString<LiveRequest>(it.body).samples.size }
    private fun TinyServer.zipped() = asked.map { it.headers["content-encoding"] == "gzip" }

    private fun Outbox.fill(count: Int, planId: String = "p1") = repeat(count) { add(planId, LiveSample(1_000.0 + it, 80.0, lat = 60.123456789, lon = 10.987654321)) }

    @Test
    fun `an old server gets the samples at every call, in calls of 200, without gzip`() = TinyServer { 200 to old }.use { server ->
        val outbox = Outbox()
        outbox.fill(450)
        runBlocking { outbox.send(YabrpClient(server.url, ""), 0, now = 0.0) }
        outbox.fill(1)
        runBlocking { outbox.send(YabrpClient(server.url, ""), 0, now = 30.0) }
        assertEquals(listOf(200, 200, 50, 1), server.sizes())
        assertEquals(listOf(false, false, false, false), server.zipped())
        // It works out the status itself.
        assertTrue(server.asked.all { !json.decodeFromString<LiveRequest>(it.body).status })
    }

    @Test
    fun `a new server gets them when it wants them, in gzip and in calls of 1,000`() = TinyServer { 200 to new }.use { server ->
        val outbox = Outbox()
        val client = YabrpClient(server.url, "")
        outbox.fill(3)
        runBlocking { outbox.send(client, 0, now = 0.0) }
        outbox.fill(1_200)
        runBlocking {
            assertNull(outbox.send(client, 0, now = 30.0))
            assertNull(outbox.send(client, 0, now = 1_799.0))
            outbox.send(client, 0, now = 1_800.0)
        }
        assertEquals(listOf(3, 1_000, 200), server.sizes())
        assertEquals(listOf(false, true, true), server.zipped())
    }

    @Test
    fun `before a replan, at the end and for another plan it does not wait`() = TinyServer { 200 to new }.use { server ->
        val outbox = Outbox()
        val client = YabrpClient(server.url, "")
        outbox.fill(3)
        runBlocking { outbox.send(client, 0, now = 0.0) }
        outbox.fill(2)
        runBlocking { outbox.send(client, 0, now = 60.0, force = true) }
        outbox.fill(4, planId = "p2")
        runBlocking { outbox.send(client, 0, now = 90.0) }
        assertEquals(listOf(3, 2, 4), server.sizes())
        assertTrue("/plans/p2/live" in server.asked.last().line)
    }

    @Test
    fun `a server that knows neither the trip nor telemetry is asked once, and the samples wait`() = TinyServer { 404 to """{"code":"NOT_FOUND","message":"x"}""" }.use { server ->
        val outbox = Outbox()
        outbox.fill(3)
        runBlocking { outbox.send(YabrpClient(server.url, ""), 0, now = 0.0, force = true) }
        assertEquals(listOf("live", "telemetry"), server.asked.map { it.line.substringBefore(" HTTP").substringAfterLast("/") })
    }

    @Test
    fun `the samples wait through a restart of the app`() = TinyServer { 200 to new }.use { server ->
        val file = folder.root.resolve("outbox")
        Outbox(file).fill(3)
        Outbox(file).add("p1", LiveSample(1_003.0, speed = 90.36f.toDouble()))
        val again = Outbox(file)
        runBlocking { again.send(YabrpClient(server.url, ""), 0, now = 0.0) }
        assertEquals(listOf(4), server.sizes())
        assertEquals(90.36, json.decodeFromString<LiveRequest>(server.asked.single().body).samples.last().speed!!, 0.0)
        // In fewer digits: 1 cm, and the speed as the float that it is.
        assertEquals(LiveSample(1_000.0, 80.0, lat = 60.1234568, lon = 10.9876543), json.decodeFromString<LiveRequest>(server.asked.single().body).samples.first())
        assertEquals("", file.readText())
    }
}
