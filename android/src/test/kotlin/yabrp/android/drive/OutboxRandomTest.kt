package yabrp.android.drive

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.android.json
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * Random events on the outbox: samples, answers that are good, refused, lost, 404, 413 or cancelled, the end of the app at any moment, No and
 * Yes to the location, a full disk, a server that goes back to a version without gzip. Each sample is either confirmed by the server, in its order, or still in the file, and none has a position
 * after a No. A refusal of the server (400) counts as its answer, but not while the outbox believes in gzip.
 */
class OutboxRandomTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val new = """{"planId":"p1","ended":[],"droppedSamples":0,"profileVersion":0,"nextS":%d}"""
    private val old = """{"planId":"p1","status":null,"ended":[],"droppedSamples":0,"profileVersion":0}"""

    @Test
    fun `no sample is lost or out of order, and none keeps a position after a No`() {
        val probe = folder.newFile().apply { setWritable(false) }
        assumeFalse("root writes anyway", probe.canWrite())
        for (seed in 1..40) drive(seed)
    }

    private fun placeless(one: Pair<String?, LiveSample>) = one.second.let {
        if (it.lat == null && it.lon == null) one else if (it.soc == null) null else one.first to it.copy(lat = null, lon = null)
    }

    private fun lines(file: File) = if (!file.exists()) emptyList() else file.readLines().map { it.substringBefore('\t').ifEmpty { null } to json.decodeFromString<LiveSample>(it.substringAfter('\t')) }

    private fun drive(seed: Int) {
        val random = Random(seed)
        val file = folder.newFolder("s$seed").resolve("outbox")
        val blocker = File("$file.new")
        // Not confirmed yet, in their order.
        val expected = mutableListOf<Pair<String?, LiveSample>>()
        val wrong = mutableListOf<String>()
        // The server holds the next call until the test lets it go.
        val hold = AtomicReference<Pair<CountDownLatch, CountDownLatch>?>()
        val older = AtomicBoolean()
        // What the outbox believes. It sends a refused call once more when it believed in gzip, also when the body was too small for it.
        val gzip = AtomicBoolean()
        val server = TinyServer { asked ->
            val live = "/live " in asked.line
            val samples = if (live) json.decodeFromString<LiveRequest>(asked.body).samples else json.decodeFromString<List<LiveSample>>(asked.body)
            val planId = asked.line.substringAfter("/plans/", "").substringBefore('/').ifEmpty { null }
            fun confirm() = synchronized(expected) {
                val head = expected.take(samples.size)
                if (head.map { it.second } != samples || live && head.any { it.first != planId }) wrong += "seed $seed: got ${samples.map { it.utc }} for $planId, expected ${head.map { it.first to it.second.utc }}"
                else repeat(samples.size) { expected.removeAt(0) }
            }
            val packed = asked.headers["content-encoding"] == "gzip"
            val ok = if (live && older.get()) 200 to old else if (live) 200 to new.format(random.nextInt(0, 120)) else 200 to """{"accepted":1,"dropped":0}"""
            fun good() = ok.also { confirm(); if (live) gzip.set(!older.get()) }
            fun refused() = (400 to """{"code":"BAD_REQUEST","message":"x"}""").also { if (!live || !gzip.getAndSet(false)) confirm() }
            hold.getAndSet(null)?.let { (holding, release) ->
                holding.countDown()
                release.await(10, TimeUnit.SECONDS)
                return@TinyServer 200 to new.format(0)
            }
            val r = random.nextDouble()
            when {
                older.get() && packed -> refused()
                r < 0.55 -> good()
                r < 0.62 -> refused()
                r < 0.72 -> 404 to """{"code":"NOT_FOUND","message":"x"}"""
                r < 0.85 -> 503 to """{"code":"UNAVAILABLE","message":"x"}"""
                samples.size > 1 -> 413 to """{"code":"BAD_REQUEST","message":"too large"}"""
                else -> good()
            }
        }
        server.use {
            val client = YabrpClient(server.url, "")
            var outbox = Outbox(file)
            var yes = true
            var full = false
            var count = 0
            var now = 0.0
            var plan: String? = "p1"
            fun sample() {
                count++
                val place = yes && random.nextDouble() < 0.7
                val soc = if (!place || random.nextDouble() < 0.3) (count % 100).toDouble() else null
                val sample = LiveSample(1_000.0 + count, soc, lat = if (place) (600_000_000 + count) / 1e7 else null, lon = if (place) (100_000_000 + count) / 1e7 else null)
                if (random.nextDouble() < 0.05) plan = listOf("p1", "p2", null).random(random)
                synchronized(expected) { expected += plan to sample }
                outbox.add(plan, sample)
            }
            fun verify(step: Int) {
                assertEquals(emptyList<String>(), synchronized(expected) { wrong.toList() })
                if (full) {
                    if (!yes) assertEquals("seed $seed step $step", emptyList<LiveSample>(), lines(file).map { it.second }.filter { it.lat != null })
                    return
                }
                assertEquals("seed $seed step $step", synchronized(expected) { expected.toList() }, lines(file))
            }
            fun no() {
                yes = false
                outbox.forgetPositions()
                synchronized(expected) {
                    val kept = expected.mapNotNull(::placeless)
                    expected.clear()
                    expected += kept
                }
            }
            repeat(200) { step ->
                now += random.nextInt(0, 30)
                val r = random.nextDouble()
                when {
                    r < 0.45 -> sample()
                    r < 0.70 -> runBlocking { outbox.send(client, 0, now, force = random.nextBoolean()) }
                    r < 0.76 && synchronized(expected) { expected.isNotEmpty() } -> {
                        // A call on its way, then the end of the drive.
                        val holding = CountDownLatch(1)
                        val release = CountDownLatch(1)
                        hold.set(holding to release)
                        runBlocking {
                            val send = launch { outbox.send(client, 0, now, force = true) }
                            yield()
                            check(holding.await(10, TimeUnit.SECONDS))
                            // The app can end now too: the file has the call on its way.
                            verify(step)
                            if (random.nextBoolean()) sample()
                            if (random.nextBoolean()) no()
                            verify(step)
                            send.cancelAndJoin()
                        }
                        release.countDown()
                    }
                    r < 0.82 && !full -> { outbox = Outbox(file); gzip.set(false) }
                    r < 0.87 -> no()
                    r < 0.90 -> yes = true
                    r < 0.95 -> {
                        full = !full
                        if (full) {
                            blocker.mkdir()
                            blocker.resolve("x").writeText("")
                            file.setWritable(false)
                        } else {
                            blocker.deleteRecursively()
                            file.setWritable(true)
                            // The next change writes everything again.
                            sample()
                        }
                    }
                    r < 0.98 -> older.set(!older.get())
                }
                verify(step)
            }
        }
    }
}
