package yabrp.server.api

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir
import yabrp.server.chargers.ChargerStore
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.google.externalSources
import yabrp.server.module
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import yabrp.shared.api.LiveReply
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.Position
import yabrp.shared.api.ReplanRequest
import yabrp.shared.api.RoadRequest
import yabrp.shared.api.SearchRequest
import yabrp.shared.car.CarSettings
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Correction
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val CODE = "made-up-code-for-tests"
private const val CAR = "vw-e-golf-2019"
private const val HOST = "yabrp.example.net"
private const val DALVIK = "Dalvik/2.1.0 (Linux; U; Android 15; Pixel 8 Build/AP4A.250105.002)"
private const val CHROME = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36"

/** An idle connection stays open so long in the phone's pool (OkHttp, which is behind Android's HttpURLConnection). */
private const val KEEP_ALIVE_S = 300.0

/** Requests closer together than this wake the radio once. */
private const val BURST_S = 10.0

private val appJson = Json { ignoreUnknownKeys = true }

/**
 * The bytes on the wire between the phone or the browser and the server, with every header, on the made-up world of YABRP_SOURCES=fake.
 * The phone's side follows what the app does: the headers of Android's HttpURLConnection, a GPS fix and a round of the dongle every
 * 5 seconds, and the samples sent as Outbox.kt sends them. TLS is not in it: each new connection is one handshake more.
 * The table is in build/traffic.md. The test fails when a case costs more than its budget.
 */
class TrafficTest {
    @TempDir
    lateinit var dir: Path

    private val start = Instant.parse("2026-12-28T08:00:00Z")
    private var now = start
    private val random = Random(1)
    private val rows = mutableListOf<String>()
    private val notes = mutableListOf<String>()

    private fun seconds() = (now.toEpochMilli() - start.toEpochMilli()) / 1000.0

    private fun later(s: Double) {
        now = now.plusMillis((s * 1000).toLong())
    }

    @Test
    fun `what each step of the app and the page costs on the wire`() = serve { port ->
        val phone = Wire(port, ::seconds) { body -> appHeaders(body) }

        measure("Open the app", phone) {
            phone.call("GET", "/api/v1/status")
            phone.call("PUT", "/api/v1/vehicles/$CAR/settings", appJson.encodeToString(CarSettings(changedMs = now.toEpochMilli())))
        }
        later(20.0)
        measure("Search", phone) { phone.call("POST", "/api/v1/destinations/search", appJson.encodeToString(SearchRequest("Lillehammer"))) }
        later(20.0)
        measure("Road before the plan, 500 km", phone) {
            phone.call("POST", "/api/v1/road", appJson.encodeToString(RoadRequest(listOf(Position(59.9111, 10.7528), Position(64.4, 10.75)), others = true)))
        }
        val plans = listOf(100 to 60.8, 500 to 64.4, 1000 to 68.9).associate { (km, lat) ->
            later(20.0)
            var plan: PlanResponse? = null
            measure("Plan, $km km", phone) { plan = plan(phone, lat) }
            km to plan!!
        }
        val middle = plans.getValue(500)
        val alternative = middle.plan.alternatives.firstOrNull()
        later(20.0)
        if (alternative == null) notes += "The plan of 500 km has no alternative." else measure("Use an alternative", phone) {
            val stops = alternative.stops.map { Stop(it.lat, it.lon, it.name, chargeHere = it.charger != null && it != alternative.stops.first() && it != alternative.stops.last()) }
            phone.call("POST", "/api/v1/plans", appJson.encodeToString(PlanRequest(stops, alternative.stops.first().departurePercent ?: 90.0, CAR)))
        }

        // The second hour, when as many samples wait at its start as at its end.
        val drive = Drive(phone, middle)
        later(60.0)
        drive.run(3600.0)
        measure("Live drive, 1 hour", phone) { drive.run(3600.0) }
        measure("Replan while driving", phone) { drive.replan() }

        val charging = plan(phone, 64.4)
        val charger = charging.plan.stops.first { it.charger != null }
        val standing = Drive(phone, charging).apply { stand(LatLon(charger.lat, charger.lon), 3600.0) }
        measure("At a charger, 1 hour", phone) { standing.stand(LatLon(charger.lat, charger.lon), 3600.0) }

        // An app of version 0.1.0 with this server.
        val old = plan(phone, 64.4)
        later(60.0)
        val oldDrive = Drive(phone, old, newApp = false).apply { run(3600.0) }
        measure("Old app: live drive, 1 hour", phone) { oldDrive.run(3600.0) }

        // A new process has a new connection. The trip starts again, with the profile of the plan.
        later(60.0)
        val again = Wire(port, ::seconds) { body -> appHeaders(body) }
        measure("Restart of the app with a trip", again) {
            again.call("GET", "/api/v1/status")
            again.call("PUT", "/api/v1/vehicles/$CAR/settings", appJson.encodeToString(CarSettings(changedMs = now.toEpochMilli())))
            Drive(again, middle, drive.metres).run(30.0)
        }

        val browser = Browser(Wire(port, ::seconds) { emptyList() })
        measure("Web page, first load", browser.wire) { browser.load() }
        later(60.0)
        measure("Web page, second load", browser.wire) { browser.load() }

        plans.forEach { (km, plan) -> sizes("$km km", plan) }
        write()

        // A little room over what this version needs. Make a budget smaller when a change saves more, never larger without a reason.
        budget("Plan, 500 km", bytes = 76_000, requests = 1)
        budget("Live drive, 1 hour", bytes = 42_000, requests = 2)
        budget("At a charger, 1 hour", bytes = 21_500, requests = 2)
        budget("Web page, second load", bytes = 4_300, requests = 5)
    }

    private fun budget(name: String, bytes: Long, requests: Int) {
        val got = results.getValue(name)
        assertTrue(got.up + got.down <= bytes, "$name: ${got.up + got.down} bytes, the budget is $bytes")
        assertTrue(got.requests <= requests, "$name: ${got.requests} requests, the budget is $requests")
    }

    private fun plan(phone: Wire, lat: Double): PlanResponse {
        val request = PlanRequest(listOf(Stop(59.9111, 10.7528, "Oslo"), Stop(lat, 10.75, "Destination")), 90.0, CAR)
        return phone.call("POST", "/api/v1/plans", appJson.encodeToString(request)).read<PlanResponse>().also { assertEquals(PlanStatus.OK, it.plan.status, it.plan.reason) }
    }

    /** The phone during a trip. It keeps the samples and sends them as the app does. [newApp] sends as the app of this version, otherwise as version 0.1.0 did: every 30 seconds, in calls of 200, with the whole status back. */
    private inner class Drive(private val phone: Wire, private val plan: PlanResponse, var metres: Double = 0.0, private val newApp: Boolean = true) {
        private val line = decodePolyline(plan.plan.polyline)
        private val along = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
        private val waiting = mutableListOf<LiveSample>()
        private var version = 0
        private var sinceFlush = 0.0
        private var dueAt: Double? = null
        private var odometer = 41_234.0

        private fun at(m: Double): LatLon {
            val i = along.indexOfFirst { it >= m }.let { if (it <= 0) 1 else it }.coerceAtMost(line.lastIndex)
            val share = ((m - along[i - 1]) / (along[i] - along[i - 1]).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
            return LatLon(line[i - 1].lat + (line[i].lat - line[i - 1].lat) * share, line[i - 1].lon + (line[i].lon - line[i - 1].lon) * share)
        }

        private fun planned(m: Double) = plan.plan.battery.firstOrNull { it.distanceM >= m }?.percent ?: plan.plan.battery.last().percent

        private fun utc() = now.toEpochMilli() / 1000.0 + random.nextInt(1000) / 1000.0

        /** As Gps.kt makes it: a speed in float, and the position of Android. */
        private fun fix(place: LatLon, kmh: Float) = LiveSample(utc(), speed = kmh.toDouble(), lat = place.lat + random.nextDouble(-2e-5, 2e-5), lon = place.lon + random.nextDouble(-4e-5, 4e-5), source = "obd")

        /** As EGolf.kt makes it from the bytes of the car, with the slow values once a minute. */
        private fun round(slow: Boolean): LiveSample {
            val raw = Math.round((planned(metres) + 6.4) * 46 / 51 * 2.5) / 2.5
            val soc = Math.round((raw * 51 / 46 - 6.4) * 10) / 10.0
            val voltage = random.nextInt(1360, 1600) / 4.0
            val current = random.nextInt(80, 240) / 4.0
            val temperatures = listOf(random.nextInt(800, 1100) / 64.0, random.nextInt(700, 1000) / 64.0)
            return LiveSample(
                utc(), soc, socRaw = raw, power = voltage * current / 1000, voltage = voltage, current = current, isCharging = 0, isDcfc = 0,
                odometer = if (slow) odometer + metres / 1000 else null, battTemp = if (slow) temperatures.average() else null, source = "obd",
            )
        }

        fun run(seconds: Double) {
            var t = 0.0
            while (t < seconds) {
                later(5.0)
                t += 5
                metres += 25 * 5
                waiting += round(t % 60 == 0.0)
                waiting += fix(at(metres), 88f + random.nextFloat() * 4)
                tick(5.0)
            }
        }

        fun stand(place: LatLon, seconds: Double) {
            var t = 0.0
            while (t < seconds) {
                later(5.0)
                t += 5
                waiting += fix(place, 0f)
                tick(5.0)
            }
        }

        private fun tick(passed: Double) {
            sinceFlush += passed
            if (sinceFlush >= 30) flush()
        }

        /** As Outbox.send. */
        fun flush(force: Boolean = false) {
            sinceFlush = 0.0
            if (newApp && !force && seconds() < (dueAt ?: 0.0)) return
            while (waiting.isNotEmpty()) {
                val new = newApp && dueAt != null
                val batch = waiting.take(if (new) LiveRequest.MAX_SAMPLES else LiveRequest.OLD_MAX_SAMPLES)
                val sent = if (newApp) batch.map { it.short() } else batch
                val body = appJson.encodeToString(if (newApp) LiveRequest(sent, version, status = false) else LiveRequest(sent, version))
                val reply = phone.call("POST", "/api/v1/plans/${plan.id}/live", body, gzip = new).read<LiveReply>()
                waiting.subList(0, batch.size).clear()
                if (reply.profile != null) version = reply.profileVersion
                dueAt = reply.nextS?.let { seconds() + it }
            }
        }

        fun replan() {
            if (newApp) flush(force = true)
            val here = at(metres)
            val request = ReplanRequest(here.lat, here.lon, planned(metres) - 1.3, Correction(1.04, 0.97, 0.41), version, metres, aheadM = 640.0)
            phone.call("POST", "/api/v1/plans/${plan.id}/replan", appJson.encodeToString(request)).read<PlanResponse>().also { assertEquals(PlanStatus.OK, it.plan.status, it.plan.reason) }
        }
    }

    /** A browser with its cache: it asks again only for what is not fresh, and then with what it knows of the old answer. */
    private inner class Browser(val wire: Wire) {
        private inner class Kept(val etag: String?, val modified: String?, val freshUntil: Double, val body: ByteArray)

        private val cache = mutableMapOf<String, Kept>()

        fun load() {
            val page = get("/").decodeToString()
            val files = Regex("(?:href|src)=\"((?:style\\.css|app\\.js)[^\"]*)\"").findAll(page).map { "/" + it.groupValues[1] }.toList()
            assertEquals(2, files.size, page)
            (files + listOf("/api/v1/status", "/api/v1/vehicles/catalogue", "/api/v1/vehicles/$CAR/settings", "/api/v1/telemetry/latest")).forEach { get(it) }
        }

        private fun get(path: String): ByteArray {
            val old = cache[path]
            if (old != null && old.freshUntil > seconds()) return old.body
            val reply = wire.call("GET", path, extra = browserHeaders(path) + listOfNotNull(old?.etag?.let { "If-None-Match: $it" }, old?.modified?.let { "If-Modified-Since: $it" }))
            if (reply.status == 304) return old!!.body
            val control = reply.headers["cache-control"].orEmpty()
            if ("no-store" in control) {
                cache.remove(path)
                return reply.body
            }
            val maxAge = Regex("max-age=(\\d+)").find(control)?.groupValues?.get(1)?.toDouble()
            // Without Cache-Control a browser keeps it for a tenth of its age (RFC 9111 4.2.2).
            val heuristic = reply.headers["last-modified"]?.takeIf { control.isEmpty() }?.let { 0.1 * (now.epochSecond - ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()) }
            cache[path] = Kept(reply.headers["etag"], reply.headers["last-modified"], seconds() + (if ("no-cache" in control) 0.0 else maxAge ?: heuristic ?: 0.0), reply.body)
            return reply.body
        }
    }

    private class Totals(val up: Long, val down: Long, val requests: Int, val connections: Int)

    private fun measure(name: String, wire: Wire, block: () -> Unit) {
        val before = Totals(wire.up, wire.down, wire.times.size, wire.connections)
        val from = seconds()
        val startNs = System.nanoTime()
        block()
        val ms = (System.nanoTime() - startNs) / 1_000_000
        val times = wire.times.drop(before.requests)
        val hours = (seconds() - from) / 3600
        val bursts = times.zipWithNext().count { (a, b) -> b - a > BURST_S } + (if (times.isEmpty()) 0 else 1)
        val gaps = times.zipWithNext { a, b -> b - a }.filter { it > BURST_S }
        val up = wire.up - before.up
        val down = wire.down - before.down
        val perHour = if (hours >= 0.5) "${(times.size / hours).toInt()} / ${(bursts / hours).toInt()}" else ""
        val gap = gaps.takeIf { hours >= 0.5 && it.isNotEmpty() }?.let { "${it.min().toInt()} to ${it.max().toInt()} s" }.orEmpty()
        rows += "| $name | ${"%,d".format(up)} | ${"%,d".format(down)} | ${"%,d".format(up + down)} | ${times.size} | $bursts | ${wire.connections - before.connections} | $perHour | $gap | $ms |"
        results[name] = Totals(up, down, times.size, wire.connections - before.connections)
    }

    private val results = mutableMapOf<String, Totals>()

    /** What each part of a plan costs, as JSON and gzipped, and how long gzip takes. */
    private fun sizes(name: String, plan: PlanResponse) {
        val all = Json { encodeDefaults = true }.encodeToJsonElement(PlanResponse.serializer(), plan).jsonObject
        val text = all.toString().toByteArray()
        val parts = (all["plan"] as JsonObject).entries.sortedByDescending { it.value.toString().length }.take(6)
            .joinToString { "${it.key} ${it.value.toString().length / 1000} KB" }
        val zipped = gzip(text)
        val nsZip = timed { gzip(text) }
        val nsUnzip = timed { GZIPInputStream(zipped.inputStream()).readBytes() }
        val lean = appJson.encodeToString(plan).toByteArray()
        val alone = gzip(appJson.encodeToString(plan.copy(plan = plan.plan.copy(alternatives = emptyList()))).toByteArray())
        notes += "Plan of $name: ${text.size / 1000} KB JSON, ${zipped.size / 1000} KB gzipped, ${lean.size / 1000} KB without defaults (${gzip(lean).size / 1000} KB gzipped), " +
            "alternatives ${gzip(lean).size - alone.size} B of it gzipped. gzip ${nsZip / 1000} µs, gunzip ${nsUnzip / 1000} µs on this machine. Largest parts: $parts."
    }

    private fun gzip(bytes: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    private fun timed(block: () -> Unit): Long {
        repeat(20) { block() }
        val start = System.nanoTime()
        repeat(50) { block() }
        return (System.nanoTime() - start) / 50
    }

    private fun write() {
        val text = (
            listOf(
                "| Case | Up B | Down B | Total B | Requests | Bursts | New connections | Requests / bursts per hour | Gaps between bursts | Time ms |",
                "|---|---:|---:|---:|---:|---:|---:|---|---|---:|",
            ) + rows + listOf("") + notes.map { "- $it" }
            ).joinToString("\n")
        println(text)
        Files.createDirectories(Path.of("build"))
        Files.writeString(Path.of("build/traffic.md"), text + "\n")
    }

    private fun serve(test: (Int) -> Unit) {
        val database = Database(dir.resolve("yabrp.db")).also { it.migrate() }
        val connectors = listOf(Connector(Plug.CCS2, 150.0, 4))
        val chargers = (0 until 50).flatMap { north -> (0 until 20).map { east -> LatLon(59.5 + north * 0.2, 8.0 + east * 0.3) } }
            .mapIndexed { i, place -> Charger("test:$i", "Charger $i", place, "Test network", connectors, "test", "Made up for the tests", null) }
        ChargerStore(database).replace("NO", chargers)
        val env = mapOf("YABRP_SOURCES" to "fake", "YABRP_TOKEN" to CODE)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { module(database, env, externalSources(database, env), clock = { now }) }.start()
        try {
            test(runBlocking { server.engine.resolvedConnectors().first().port })
        } finally {
            server.stop(0, 1000)
        }
    }

    private fun appHeaders(body: Boolean) = listOfNotNull(
        "Accept: application/json", "Authorization: Bearer $CODE", if (body) "Content-Type: application/json" else null,
        "User-Agent: $DALVIK", "Host: $HOST", "Connection: Keep-Alive", "Accept-Encoding: gzip",
    )

    /** What Chrome sends over HTTP/1.1. Over HTTP/2 the headers are smaller. */
    private fun browserHeaders(address: String): List<String> {
        val path = address.substringBefore('?')
        val (accept, dest, mode) = when {
            path == "/" -> Triple("text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7", "document", "navigate")
            path.endsWith(".css") -> Triple("text/css,*/*;q=0.1", "style", "no-cors")
            path.endsWith(".js") -> Triple("*/*", "script", "no-cors")
            else -> Triple("*/*", "empty", "cors")
        }
        return listOfNotNull(
            "Host: $HOST", "Connection: keep-alive", "sec-ch-ua-platform: \"Linux\"", "sec-ch-ua: \"Google Chrome\";v=\"143\", \"Chromium\";v=\"143\", \"Not A(Brand\";v=\"24\"",
            "sec-ch-ua-mobile: ?0", "User-Agent: $CHROME", "Accept: $accept", if (path.startsWith("/api")) "Authorization: Bearer $CODE" else null,
            "Sec-Fetch-Site: ${if (dest == "document") "none" else "same-origin"}", "Sec-Fetch-Mode: $mode", "Sec-Fetch-Dest: $dest",
            if (dest == "document") null else "Referer: https://$HOST/", "Accept-Encoding: gzip, deflate, br, zstd", "Accept-Language: en-GB,en;q=0.9",
        )
    }
}

/** As Outbox.kt sends a sample. */
private fun LiveSample.short(): LiveSample {
    fun Double.digits7() = Math.round(this * 1e7) / 1e7
    return copy(speed = speed?.toFloat()?.toString()?.toDouble(), power = power?.digits7(), lat = lat?.digits7(), lon = lon?.digits7())
}

private class Reply(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    inline fun <reified T> read(): T = appJson.decodeFromString(body.decodeToString())
}

/** One HTTP/1.1 client with one connection that stays open while it is used, as a phone has it. Counts every byte both ways. */
private class Wire(private val port: Int, private val clock: () -> Double, private val headers: (Boolean) -> List<String>) {
    var up = 0L
    var down = 0L
    var connections = 0
    val times = mutableListOf<Double>()
    private var socket: Socket? = null
    private lateinit var input: InputStream
    private lateinit var output: OutputStream
    private var usedAt = 0.0

    private inner class Counting(stream: InputStream) : FilterInputStream(stream) {
        override fun read(): Int = super.read().also { if (it >= 0) down++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) down += it }
    }

    fun call(method: String, path: String, text: String? = null, extra: List<String> = emptyList(), gzip: Boolean = false): Reply {
        val plain = text?.toByteArray()
        val zipped = gzip && plain != null && plain.size >= 1_000
        val body = if (zipped) ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(plain) } }.toByteArray() else plain
        val time = clock()
        if (socket == null || time - usedAt > KEEP_ALIVE_S) open()
        usedAt = time
        times += time
        val head = buildString {
            append("$method $path HTTP/1.1\r\n")
            (headers(body != null) + extra + listOfNotNull(if (zipped) "Content-Encoding: gzip" else null)).forEach { append(it).append("\r\n") }
            if (body != null) append("Content-Length: ${body.size}\r\n")
            append("\r\n")
        }.toByteArray()
        output.write(head)
        body?.let(output::write)
        output.flush()
        up += head.size + (body?.size ?: 0)
        return read(method)
    }

    private fun open() {
        socket?.close()
        socket = Socket("127.0.0.1", port).also {
            input = Counting(it.getInputStream()).buffered()
            output = it.getOutputStream()
        }
        connections++
    }

    private fun line(): String {
        val text = StringBuilder()
        while (true) {
            val b = input.read()
            check(b >= 0) { "The server closed the connection" }
            if (b == '\n'.code) return text.toString().trimEnd('\r')
            text.append(b.toChar())
        }
    }

    private fun read(method: String): Reply {
        val status = line().split(" ")[1].toInt()
        val headers = generateSequence { line().takeIf { it.isNotEmpty() } }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val raw = when {
            method == "HEAD" || status == 204 || status == 304 -> ByteArray(0)
            headers["transfer-encoding"] == "chunked" -> chunked()
            else -> input.readNBytes(headers.getValue("content-length").toInt())
        }
        if (headers["connection"].equals("close", ignoreCase = true)) socket = null.also { socket?.close() }
        return Reply(status, headers, if (headers["content-encoding"] == "gzip") GZIPInputStream(raw.inputStream()).readBytes() else raw)
    }

    private fun chunked(): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = line().substringBefore(';').trim().toInt(16)
            if (size == 0) {
                while (line().isNotEmpty()) Unit
                return out.toByteArray()
            }
            out.write(input.readNBytes(size))
            line()
        }
    }
}
