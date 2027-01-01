package yabrp.android.drive

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.android.json
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.StopVisit
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
    fun `a server that goes back to an old version loses no sample`() {
        var back = false
        TinyServer { asked ->
            if (!back) 200 to new else if (asked.headers["content-encoding"] == "gzip") 400 to """{"code":"BAD_REQUEST","message":"x"}""" else 200 to old
        }.use { server ->
            val file = folder.root.resolve("outbox")
            val outbox = Outbox(file)
            val client = YabrpClient(server.url, "")
            outbox.fill(3)
            runBlocking { outbox.send(client, 0, now = 0.0) }
            back = true
            outbox.fill(450)
            runBlocking { outbox.send(client, 0, now = 1_800.0) }
            assertEquals(listOf(3, 450, 200, 200, 50), server.sizes())
            assertEquals(listOf(false, true, false, false, false), server.zipped())
            assertEquals((0 until 450).map { 1_000.0 + it }, server.asked.drop(2).flatMap { json.decodeFromString<LiveRequest>(it.body).samples }.map { it.utc })
            assertEquals("", file.readText())
        }
    }

    @Test
    fun `samples that a server refuses without gzip too are not sent for ever`() {
        var refuses = false
        TinyServer { if (refuses) 400 to """{"code":"BAD_REQUEST","message":"x"}""" else 200 to new }.use { server ->
            val outbox = Outbox()
            val client = YabrpClient(server.url, "")
            outbox.fill(3)
            runBlocking { outbox.send(client, 0, now = 0.0) }
            refuses = true
            outbox.fill(50)
            runBlocking { outbox.send(client, 0, now = 1_800.0) }
            assertEquals(listOf(3, 50, 50), server.sizes())
            assertEquals(listOf(false, true, false), server.zipped())
        }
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

    private fun samples(file: File) = file.readLines().map { json.decodeFromString<LiveSample>(it.substringAfter('\t')) }

    @Test
    fun `a cancelled send keeps its samples in their order, without the positions taken back meanwhile`() {
        val received = CountDownLatch(1)
        val answer = CountDownLatch(1)
        TinyServer {
            if (received.count > 0) {
                received.countDown()
                answer.await(10, TimeUnit.SECONDS)
            }
            200 to new
        }.use { server ->
            val file = folder.root.resolve("outbox")
            val outbox = Outbox(file)
            val client = YabrpClient(server.url, "")
            outbox.fill(3)
            try {
                runBlocking {
                    val send = launch { outbox.send(client, 0, now = 0.0) }
                    yield()
                    assertTrue(received.await(10, TimeUnit.SECONDS))
                    outbox.forgetPositions()
                    // The end of the drive.
                    send.cancelAndJoin()
                }
            } finally {
                answer.countDown()
            }
            assertEquals(listOf(1_000.0, 1_001.0, 1_002.0), samples(file).map { it.utc })
            assertTrue(samples(file).all { it.lat == null && it.soc == 80.0 })
            runBlocking { outbox.send(client, 0, now = 0.0) }
            assertEquals(listOf(1_000.0, 1_001.0, 1_002.0), json.decodeFromString<LiveRequest>(server.asked.last().body).samples.map { it.utc })
            assertFalse("lat" in server.asked.last().body)
            assertEquals("", file.readText())
        }
    }

    @Test
    fun `a write that fails keeps no position after a No, and the next one writes all again`() {
        val file = folder.root.resolve("outbox")
        val outbox = Outbox(file)
        outbox.fill(2)
        // A full disk: nothing can be written beside the file or into it.
        val full = File("$file.new").apply { mkdir(); resolve("x").writeText("") }
        file.setWritable(false)
        assumeFalse("root writes anyway", file.canWrite())
        outbox.forgetPositions()
        assertFalse(file.exists() && "lat" in file.readText())
        outbox.add("p1", LiveSample(1_010.0, 70.0))
        full.deleteRecursively()
        file.setWritable(true)
        outbox.add("p1", LiveSample(1_011.0, 69.0))
        assertEquals(listOf(1_000.0, 1_001.0, 1_010.0, 1_011.0), samples(file).map { it.utc })
        assertTrue(samples(file).all { it.lat == null })
    }

    @Test
    fun `a forgotten trip goes as telemetry in calls of 200, and a call that is too large is split and never lost`() {
        var negotiated = false
        val limit = 100_000
        TinyServer { asked ->
            when {
                !negotiated -> { negotiated = true; 200 to new }
                (asked.headers["content-length"]?.toInt() ?: 0) > limit -> 413 to """{"code":"BAD_REQUEST","message":"too large"}"""
                "/telemetry " in asked.line -> 200 to """{"accepted":1,"dropped":0}"""
                else -> 404 to """{"code":"NOT_FOUND","message":"forgotten"}"""
            }
        }.use { server ->
            val file = folder.root.resolve("outbox")
            val outbox = Outbox(file)
            val client = YabrpClient(server.url, "")
            outbox.add("p1", LiveSample(1_000.0, 70.0))
            runBlocking { outbox.send(client, 0, now = 1_000.0) }
            repeat(1_000) { i ->
                if (i % 2 == 0) outbox.add("p1", LiveSample(1_005.0 + i * 2.5, soc = 60.0, socRaw = 59.3, power = 15.8125, voltage = 340.0, current = 46.5, isCharging = 0, isDcfc = 0, odometer = 20_000.0, soh = 92.5, battTemp = 25.0, source = "obd"))
                else outbox.add("p1", LiveSample(1_005.0 + i * 2.5, speed = 87.3, lat = 60.1234567, lon = 10.1234567, source = "obd"))
            }
            runBlocking { outbox.send(client, 0, now = 3_000.0, force = true) }
            val telemetry = server.asked.filter { "/telemetry " in it.line }.map { json.decodeFromString<List<LiveSample>>(it.body) }
            assertTrue(telemetry.map { it.size }.toString(), telemetry.all { it.size <= 200 })
            assertEquals(List(1_000) { 1_005.0 + it * 2.5 }, telemetry.flatten().map { it.utc })
            assertEquals("", file.readText())
        }
    }

    @Test
    fun `a call that is too large goes again in halves`() = TinyServer { asked ->
        if (json.decodeFromString<LiveRequest>(asked.body).samples.size > 300) 413 to """{"code":"BAD_REQUEST","message":"too large"}""" else 200 to new
    }.use { server ->
        val outbox = Outbox()
        val client = YabrpClient(server.url, "")
        outbox.fill(1)
        runBlocking { outbox.send(client, 0, now = 0.0) }
        outbox.fill(1_000)
        runBlocking { outbox.send(client, 0, now = 0.0, force = true) }
        assertEquals(listOf(1, 1_000, 500, 250, 250, 250, 250), server.sizes())
        assertEquals(List(1_000) { 1_000.0 + it }, server.asked.takeLast(4).flatMap { json.decodeFromString<LiveRequest>(it.body).samples }.map { it.utc })
    }

    @Test
    fun `a forced send waits for the one on its way, then sends the rest`() {
        val received = CountDownLatch(1)
        val answer = CountDownLatch(1)
        TinyServer {
            if (received.count > 0) {
                received.countDown()
                answer.await(10, TimeUnit.SECONDS)
            }
            200 to new
        }.use { server ->
            val outbox = Outbox()
            val client = YabrpClient(server.url, "")
            outbox.fill(1)
            try {
                runBlocking {
                    launch { outbox.send(client, 0, now = 0.0) }
                    yield()
                    assertTrue(received.await(10, TimeUnit.SECONDS))
                    outbox.add("p1", LiveSample(2_000.0, 70.0))
                    // Before a new plan.
                    val forced = async { outbox.send(client, 0, now = 1.0, force = true); server.asked.size }
                    yield()
                    assertFalse("it waits", forced.isCompleted)
                    answer.countDown()
                    assertEquals(2, forced.await())
                }
            } finally {
                answer.countDown()
            }
            assertEquals(listOf(2_000.0), json.decodeFromString<LiveRequest>(server.asked.last().body).samples.map { it.utc })
        }
    }

    /** From a walk: the car passed its charger with the sample that came during a call, and the server opened the stop again. */
    @Test
    fun `a sample that comes during a call goes with what the phone knows by then`() {
        val outbox = Outbox()
        var known = StopVisit.OPEN
        TinyServer { asked ->
            // During the first call the next position comes, and with it the car is past the charger.
            if (known == StopVisit.OPEN) {
                known = StopVisit.SKIPPED
                outbox.fill(1)
            }
            200 to new
        }.use { server ->
            outbox.fill(1)
            runBlocking { outbox.send(YabrpClient(server.url, ""), 0, now = 0.0, force = true, visits = { mapOf(1 to known) }) }
            assertEquals(listOf(StopVisit.OPEN, StopVisit.SKIPPED), server.asked.map { json.decodeFromString<LiveRequest>(it.body).visits[1] })
        }
    }
}
