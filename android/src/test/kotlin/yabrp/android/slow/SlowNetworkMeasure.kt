package yabrp.android.slow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import yabrp.android.ServerException
import yabrp.android.YabrpClient
import yabrp.android.json
import yabrp.android.networkChanged
import yabrp.shared.api.ChargerSearch
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.Position
import yabrp.shared.api.ReplanRequest
import yabrp.shared.api.RoadRequest
import yabrp.shared.car.CarSettings
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.random.Random

private const val CAR = "vw-e-golf-2019"

private typealias Call = Pair<String, suspend (YabrpClient) -> Any?>

private fun call(name: String, block: suspend (YabrpClient) -> Any?): Call = name to block
private val OSLO = Stop(59.9111, 10.7528, "Oslo")
private val TRIPS = listOf(100 to Stop(60.78, 10.75, "North 100"), 500 to Stop(64.25, 11.4, "North 500"), 1000 to Stop(68.44, 17.43, "North 1000"))

/** Sizes of the map that loads before the first tile, in bytes with gzip, measured on tiles.openfreemap.org on 2026-12-28. */
private val STYLE = listOf("style" to 5_412, "tilejson" to 1_798, "sprite.json" to 3_479, "sprite.png" to 118_872, "font regular" to 42_599, "font bold" to 42_599, "font italic" to 42_599)

/**
 * Measures the real client against the real server with the made-up world, through [Line] on each network of the brief. Run it with
 * `touch build/slow-measure.on` and `gradle.sh :server:installDist :android:testDebugUnitTest --tests '*SlowNetworkMeasure*'`. It takes
 * about half an hour and writes build/slow-network.md.
 */
class SlowNetworkMeasure {
    private val root = File("..")
    private val out = StringBuilder()
    private fun say(line: String) {
        println(line)
        out.appendLine(line)
    }

    /** One measured call: how long until its first byte and until it was done, the bytes on the line, and how it ended. */
    private class Took(val firstMs: Double?, val ms: Double, val downB: Long, val upB: Long, val result: String)

    private fun Line.took(block: suspend () -> Any?): Took {
        val (down, up) = bytesDown to bytesUp
        val start = now()
        val result = runBlocking { runCatching { block() } }
        val end = now()
        val first = firstByteAfter(start)?.takeIf { it <= end }?.minus(start)
        val text = result.exceptionOrNull()?.let { (it as? ServerException)?.code ?: it.javaClass.simpleName } ?: "ok"
        return Took(first, end - start, bytesDown - down, bytesUp - up, text)
    }

    private fun s(ms: Double?) = ms?.let { "%.1f".format(it / 1000) } ?: "-"
    private fun kb(b: Long) = "%.1f".format(b / 1024.0)

    private fun row(net: String, what: String, runs: List<Took>) {
        val ms = runs.map { it.ms }.sorted()
        val first = runs.mapNotNull { it.firstMs }.sorted()
        say("| $net | $what | ${s(first.getOrNull(first.size / 2))} | ${s(ms[ms.size / 2])} | ${s(ms.last())} | ${kb(runs.map { it.downB }.sorted()[runs.size / 2])} | ${kb(runs.map { it.upB }.sorted()[runs.size / 2])} | ${runs.groupingBy { it.result }.eachCount().entries.joinToString { "${it.key} ${it.value}" }} |")
    }

    private var sampleUtc = System.currentTimeMillis() / 1000.0 - 6 * 3_600

    /** [n] samples along the road of [plan], every 5 seconds, each later than the ones before. */
    private fun samples(plan: PlanResponse, n: Int): List<LiveSample> {
        val line = decodePolyline(plan.plan.polyline)
        return List(n) { i ->
            sampleUtc += 5
            val at = line[(i * 2).coerceAtMost(line.lastIndex)]
            LiveSample(sampleUtc, 80.0 - i * 0.01, power = 18.5, speed = 92.0, lat = at.lat, lon = at.lon, isCharging = 0, source = "obd")
        }
    }

    /** The place [km] along the road, and one [eastKm] beside it. */
    private fun along(plan: PlanResponse, km: Double, eastKm: Double = 0.0): LatLon {
        val line = decodePolyline(plan.plan.polyline)
        var sum = 0.0
        val at = line.zipWithNext().firstOrNull { (a, b) -> sum += distanceM(a, b); sum >= km * 1000 }?.second ?: line.last()
        return LatLon(at.lat, at.lon + eastKm / 111.2 / kotlin.math.cos(Math.toRadians(at.lat)))
    }

    private fun corridor(plan: PlanResponse, km: Double): String {
        val line = decodePolyline(plan.plan.polyline)
        var sum = 0.0
        var last = -1_000.0
        return encodePolyline(line.zipWithNext().mapNotNull { (a, b) -> sum += distanceM(a, b); b.takeIf { sum <= km * 1000 && sum - last >= 200 }?.also { last = sum } })
    }

    @Test
    fun measure() = measured { world -> run(world) }

    /** Only the changes of network. */
    @Test
    fun changesOfNetwork() = measured { world -> plans(YabrpClient("http://127.0.0.1:${world.port}", "")).let { switches(world, it.getValue(1000), it.getValue(500)) } }

    private fun measured(what: (FakeWorld) -> Unit) {
        assumeTrue("touch build/slow-measure.on to run it", File(root, "build/slow-measure.on").exists())
        val dist = File(root, "server/build/install/server")
        check(File(dist, "bin/server").exists()) { "Build the server first: :server:installDist" }
        val data = Files.createTempDirectory("yabrp-slow").toFile()
        try {
            FakeWorld(dist, data).use { world ->
                try {
                    what(world)
                } catch (e: Throwable) {
                    say("FAILED: $e\n```\n${world.logTail()}\n```")
                    throw e
                } finally {
                    File(root, "build/slow-network.md").writeText(out.toString())
                }
            }
        } finally {
            data.deleteRecursively()
        }
    }

    /** The first plan in a country waits for its chargers. */
    private fun plans(direct: YabrpClient) = TRIPS.associate { (km, to) ->
            var reply = runBlocking { direct.planOf(PlanRequest(listOf(OSLO, to), 90.0, CAR)) }
            repeat(30) {
                if (reply.plan.status == PlanStatus.OK) return@repeat
                Thread.sleep(((reply.retryAfterS ?: 2) * 1000L).coerceAtMost(10_000))
                reply = runBlocking { direct.planOf(PlanRequest(listOf(OSLO, to), 90.0, CAR)) }
            }
            check(reply.plan.status == PlanStatus.OK) { "$km km: ${reply.plan.status} ${reply.plan.reason}" }
            km to reply
        }

    private fun run(world: FakeWorld) {
        val plans = plans(YabrpClient("http://127.0.0.1:${world.port}", ""))
        val plan500 = plans.getValue(500)
        say("## Plans of the made-up world\n")
        say("| Trip | Road km | Charge stops | Bytes of the answer (JSON as the server sends it) |\n|---|---|---|---|")
        for ((km, reply) in plans) say("| $km km | ${"%.0f".format(reply.plan.totals!!.distanceM / 1000)} | ${reply.plan.stops.count { it.charger != null }} | ${json.encodeToString(reply).length} |")

        val here = along(plan500, 50.0)
        val off = along(plan500, 50.0, eastKm = 2.0)
        val calls: List<Call> = listOf(
            call("open: status") { c -> c.status() },
            call("open: car list") { c -> c.vehicles() },
            call("open: car settings") { c -> c.carSettings(CAR, CarSettings()) },
            call("search") { c -> c.search("Oslo") },
        ) + TRIPS.map { (km, to) -> call("plan $km km") { c -> c.planOf(PlanRequest(listOf(OSLO, to), 90.0, CAR)) } } + listOf(
            call("alternative (without a charger)") { c -> c.replanOf(plan500.id, ReplanRequest(here.lat, here.lon, 70.0, distanceM = 50_000.0, without = setOfNotNull(plan500.plan.stops.firstNotNullOfOrNull { it.charger?.id })), "CHARGER") },
            call("new plan after a missed turn") { c -> c.replanOf(plan500.id, ReplanRequest(off.lat, off.lon, 70.0, distanceM = 50_000.0), "OFF_ROAD") },
            call("chargers along 100 km") { c -> c.chargers(ChargerSearch(CAR, corridor(plan500, 100.0), withinM = 3_000.0, minKw = 40.0)) },
            call("live, 6 samples") { c -> c.liveOf(plan500.id, samples(plan500, 6)) },
            call("live, 200 samples") { c -> c.liveOf(plan500.id, samples(plan500, 200)) },
            call("roads ahead") { c -> c.road(RoadRequest(listOf(Position(here.lat, here.lon), Position(plan500.plan.stops[1].lat, plan500.plan.stops[1].lon)), others = true)) },
        )

        say("\n## Each call on each network\n\nSeconds, median of 3 runs, and the slowest. KB on the line, both ways, with HTTP headers.\n")
        say("| Network | Call | First byte s | Done s | Slowest s | Down KB | Up KB | Result |\n|---|---|---|---|---|---|---|---|")
        for (net in Nets.all) {
            val runs = calls.map { mutableListOf<Took>() }
            for (seed in 1..3L) Line(world.port, net, seed).use { line ->
                val client = YabrpClient(line.url, "")
                calls.forEachIndexed { i, (_, call) -> runs[i] += line.took { call(client) } }
            }
            calls.forEachIndexed { i, (name, _) -> row(net.name, name, runs[i]) }
        }

        sized(plans.getValue(100))
        together(world, plan500, plans.getValue(1000))
        gaps(world, plan500)
        switches(world, plans.getValue(1000), plan500)
        map(world)
    }

    /** The plans of real roads are larger than those of the made-up world: 187 KB in the median, 274 KB at most (version 8). */
    private fun sized(plan: PlanResponse) {
        val text = json.encodeToString(plan)
        val bodies = listOf(187, 274).associateWith { kb -> (text + " ".repeat((kb * 1024 - text.length).coerceAtLeast(0))).toByteArray() }
        say("\n## A plan of real size, without gzip\n\nThe answer of the made-up 100 km plan, filled with spaces to the size of real plans. Seconds, median of 3 and slowest.\n")
        say("| Network | Plan | First byte s | Done s | Slowest s | Down KB | Up KB | Result |\n|---|---|---|---|---|---|---|---|")
        Backend { asked -> Reply(200, bodies.getValue(if ("big" in asked.body) 274 else 187)) }.use { backend ->
            for (net in Nets.all) for (kb in bodies.keys) {
                val runs = (1..3L).map { seed -> Line(backend.port, net, seed).use { line -> line.took { YabrpClient(line.url, "").planOf(PlanRequest(listOf(OSLO, Stop(60.0, 10.0, if (kb == 274) "big" else "median")), 90.0, CAR)) } } }
                row(net.name, "$kb KB", runs)
            }
        }
    }

    /** What one call costs another on the same line. */
    private fun together(world: FakeWorld, plan500: PlanResponse, plan1000: PlanResponse) {
        say("\n## Calls that share the line\n\nSeconds until the new plan (500 km, a missed turn) is in, median of 3.\n")
        say("| Network | Beside the new plan | New plan s | Slowest s | Down KB | Up KB | Result |\n|---|---|---|---|---|---|---|")
        val off = along(plan500, 50.0, eastKm = 2.0)
        val replan: suspend (YabrpClient) -> Any? = { c -> c.replanOf(plan500.id, ReplanRequest(off.lat, off.lon, 70.0, distanceM = 50_000.0), "OFF_ROAD") }
        val tiles = tileServer()
        tiles.use {
            for (net in listOf(Nets.N2, Nets.N3)) {
                val cases: List<Pair<String, (Line, YabrpClient) -> Unit>> = listOf(
                    "nothing" to { _, _ -> },
                    "200 samples sent at the same time" to { _, c -> Thread { runCatching { runBlocking { c.liveOf(plan500.id, samples(plan500, 200)) } } }.start() },
                    "a 1,000 km plan asked 2 s before, then dropped (the app cancels it)" to { _, c ->
                        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { runCatching { c.planOf(PlanRequest(listOf(OSLO, TRIPS.last().second), 90.0, CAR)) } }
                        Thread.sleep(2_000)
                        job.cancel()
                    },
                    "12 map tiles of 75 KB on 1 connection" to { line, _ -> fetchTiles(line.to(tiles.port), 12, 1, wait = false) },
                    "12 map tiles of 75 KB on 6 connections" to { line, _ -> fetchTiles(line.to(tiles.port), 12, 6, wait = false) },
                )
                for ((name, beside) in cases) {
                    val runs = (1..3L).map { seed ->
                        Line(world.port, net, seed).use { line ->
                            val client = YabrpClient(line.url, "")
                            beside(line, client)
                            line.took { replan(client) }.also { Thread.sleep(500) }
                        }
                    }
                    val ms = runs.map { it.ms }.sorted()
                    say("| ${net.name} | $name | ${s(ms[1])} | ${s(ms.last())} | ${kb(runs.map { it.downB }.sorted()[1])} | ${kb(runs.map { it.upB }.sorted()[1])} | ${runs.joinToString { it.result }} |")
                }
            }
        }
    }

    private fun tileServer(): Backend {
        val bytes = Random(7).nextBytes(90 * 1024)
        // Tiles of 60, 75 and 90 KB: /tile/<KB>/<n>.
        return Backend { asked -> Reply(200, bytes.copyOf((asked.line.split('/').getOrNull(2)?.toIntOrNull() ?: 75) * 1024), "application/x-protobuf") }
    }

    /** Fetches [n] tiles of [kb] KB with [parallel] connections at once, like the map does. The time until the last one, in ms. */
    private fun fetchTiles(url: String, n: Int, parallel: Int, wait: Boolean = true, kb: Int = 75): Double {
        val pool = Executors.newFixedThreadPool(parallel)
        val start = System.nanoTime()
        val jobs = (1..n).map { i -> pool.submit<Int> { (URL("$url/tile/$kb/$i").openConnection() as HttpURLConnection).run { readTimeout = 600_000; inputStream.use { it.readBytes().size } } } }
        pool.shutdown()
        if (!wait) return 0.0
        jobs.forEach { it.get() }
        return (System.nanoTime() - start) / 1e6
    }

    /** N4: the line goes silent. */
    private fun gaps(world: FakeWorld, plan500: PlanResponse) {
        say("\n## N4: gaps without any signal, on N2\n\nThe gap starts 0.1 s after the call. Seconds until the call ended, and how. UNREACHABLE is what the app shows as no connection.\n")
        say("| Call | Gap s | Ended after s | Result | Requests the server got |\n|---|---|---|---|---|")
        val off = along(plan500, 50.0, eastKm = 2.0)
        val cases: List<Call> = listOf(
            call("search") { c -> c.search("Oslo") },
            call("live, 6 samples") { c -> c.liveOf(plan500.id, samples(plan500, 6)) },
            call("new plan after a missed turn") { c -> c.replanOf(plan500.id, ReplanRequest(off.lat, off.lon, 70.0, distanceM = 50_000.0), "OFF_ROAD") },
        )
        for ((name, call) in cases) for (gapS in listOf(20, 60, 120)) Line(world.port, Nets.N2, 1).use { line ->
            val client = YabrpClient(line.url, "")
            runBlocking { client.status() }
            line.requests.clear()
            line.gap(line.now() + 100, gapS * 1000.0)
            val took = line.took { call(client) }
            say("| $name | $gapS | ${s(took.ms)} | ${took.result} | ${line.requests.size} |")
        }
        // A new connection in a gap: the SYN gets no answer.
        Line(world.port, Nets.N2, 1).use { line ->
            line.gap(0.0, 30_000.0)
            val took = line.took { YabrpClient(line.url, "").status() }
            // The JDK asks a GET twice after a reset, so this is two connect timeouts.
            say("| status, asked 0 s into a gap, new connection | 30 | ${s(took.ms)} | ${took.result} | ${line.requests.size} |")
        }
    }

    /** N5: the phone changes its network in the middle of an answer. */
    private fun switches(world: FakeWorld, plan1000: PlanResponse, plan500: PlanResponse) {
        say("\n## N5: a change of network in the middle of an answer (1,000 km plan)\n")
        say("| Change | Ended after s | Result | Requests the server got | Down KB |\n|---|---|---|---|---|")
        val request = PlanRequest(listOf(OSLO, TRIPS.last().second), 90.0, CAR)
        val cases: List<Triple<String, Net, (Line) -> Unit>> = listOf(
            Triple("N3 to N1 after 5 s, same connection", Nets.N3) { it.net = Nets.N1 },
            Triple("N1 to N3 after 1 s, same connection", Nets.N1) { it.net = Nets.N3 },
            Triple("N2, after 3 s the connection is gone without a word, a new network works", Nets.N2) { it.move(Nets.N2) },
            Triple("N2, after 3 s the connection is gone without a word, and Android says so (networkChanged)", Nets.N2) { it.move(Nets.N2); networkChanged("other network") },
            Triple("N2, after 3 s the connection is reset", Nets.N2) { it.reset() },
        )
        for ((name, net, change) in cases) Line(world.port, net, 1).use { line ->
            val client = YabrpClient(line.url, "")
            runBlocking { client.status() }
            line.requests.clear()
            val wait = if (name.startsWith("N3")) 5_000L else if (name.startsWith("N1")) 1_000L else 3_000L
            Thread { Thread.sleep(wait); change(line) }.start()
            networkChanged("first network")
            val took = line.took { client.planOf(request) }
            networkChanged(null)
            say("| $name | ${s(took.ms)} | ${took.result} | ${line.requests.size} | ${kb(took.downB)} |")
        }
        Line(world.port, Nets.N2, 1).use { line ->
            val client = YabrpClient(line.url, "")
            runBlocking { client.status() }
            line.requests.clear()
            Thread { Thread.sleep(300); line.move(Nets.N2) }.start()
            val took = line.took { client.live(plan500.id, LiveRequest(samples(plan500, 200))) }
            say("| live with 200 samples, after 0.3 s the connection is gone without a word | ${s(took.ms)} | ${took.result} | ${line.requests.size} | ${kb(took.downB)} |")
        }
    }

    /** The map: what loads before the first picture, and the tiles around the car. Over HTTPS: one round trip more for TLS. */
    private fun map(world: FakeWorld) {
        say("\n## The map on its own\n\nThe light style comes from the network. yabrp's road, car and turn arrow are added when the style has loaded. Seconds, median of 3.\n")
        say("| Network | Style (5.4 KB) s | Style, sprites and fonts s | 6 tiles s | 12 tiles s | 16 tiles s | 12 tiles on 1 connection s |\n|---|---|---|---|---|---|---|")
        val sizes = STYLE.toMap()
        Backend { asked -> Reply(200, ByteArray(sizes[asked.line.split(' ')[1].trim('/')] ?: (75 * 1024))) }.use { styles ->
            tileServer().use { tiles ->
                for (net in listOf(Nets.N0, Nets.N1, Nets.N2, Nets.N3)) {
                    val runs = (1..3L).map { seed ->
                        fun fresh(block: (String, String) -> Double) = Line(styles.port, net, seed).use { line -> block(line.url, line.to(tiles.port)) }
                        listOf(
                            fresh { s, _ -> fetch(s, listOf("style")) },
                            fresh { s, _ -> fetch(s, listOf("style")) + fetch(s, STYLE.drop(1).map { it.first }, parallel = 6) },
                            fresh { _, t -> fetchTiles(t, 6, 6) },
                            fresh { _, t -> fetchTiles(t, 12, 6) },
                            fresh { _, t -> fetchTiles(t, 16, 6) },
                            fresh { _, t -> fetchTiles(t, 12, 1) },
                        )
                    }
                    say("| ${net.name} | ${(0 until 6).joinToString(" | ") { i -> s(runs.map { it[i] }.sorted()[1]) }} |")
                }
            }
        }
    }

    private fun fetch(url: String, names: List<String>, parallel: Int = 1): Double {
        val pool = Executors.newFixedThreadPool(parallel)
        val start = System.nanoTime()
        names.map { name -> pool.submit<Int> { (URL("$url/$name").openConnection() as HttpURLConnection).run { readTimeout = 600_000; inputStream.use { it.readBytes().size } } } }.forEach { it.get() }
        pool.shutdown()
        return (System.nanoTime() - start) / 1e6
    }
}
