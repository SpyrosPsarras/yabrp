package yabrp.android.slow

import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

/** Where Norway ends to the east, roughly. Enough for the server to load the right made-up file. */
private fun country(lat: Double, lon: Double) = when {
    lon >= 24 -> "FI"
    lon > (if (lat < 63) 12.0 else 12.2 + (lat - 63) * 1.2) && lat < 68.5 -> "SE"
    else -> "NO"
}

/**
 * A yabrp server of server/build/install with the made-up world of YABRP_SOURCES=fake, and a data server on localhost with made-up
 * fast chargers every 0.2° north and 0.3° east in Norway, Sweden and Finland. Nothing leaves this machine.
 */
class FakeWorld(dist: File, private val data: File) : AutoCloseable {
    private val files: Map<String, ByteArray>
    private val list: ByteArray

    init {
        val grid = (0 until 63).flatMap { i -> (0 until 89).map { j -> 57.5 + i * 0.2 to 4.5 + j * 0.3 } }
        files = grid.groupBy { (lat, lon) -> country(lat, lon) }.mapValues { (land, places) ->
            val file = buildJsonObject {
                put("format", 1); put("country", land); put("source", "test"); put("licence", "Made up"); put("licenceUrl", "https://example.org")
                put("credit", "Made up for the tests"); put("changes", "Made up")
                putJsonArray("chargers") {
                    places.forEachIndexed { n, (lat, lon) ->
                        addJsonObject {
                            put("id", "test:$land-$n"); put("name", "Charger $land $n"); put("lat", lat); put("lon", lon); put("network", "Test network")
                            putJsonArray("connectors") { addJsonObject { put("plug", "CCS2"); put("kw", 150.0); put("count", 4) } }
                        }
                    }
                }
            }
            ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(file.toString().toByteArray()) } }.toByteArray()
        }
        list = buildJsonObject {
            put("format", 1)
            put("files", buildJsonArray {
                files.forEach { (land, bytes) ->
                    addJsonObject {
                        put("kind", "chargers"); put("country", land); put("source", "test"); put("licence", "Made up"); put("licenceUrl", "https://example.org")
                        put("credit", "Made up for the tests"); put("changes", "Made up"); put("asOf", "2026-01-01T00:00:00Z")
                        put("count", grid.count { (lat, lon) -> country(lat, lon) == land }); put("size", bytes.size)
                        put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
                    }
                }
            })
        }.toString().toByteArray()
    }

    private val shared = Backend { asked ->
        val path = asked.line.split(' ')[1]
        val land = path.substringAfter("/v1/chargers/", "").substringBefore(".json.gz")
        when {
            path == "/v1/files.json" -> Reply(200, list)
            files.containsKey(land) -> Reply(200, files.getValue(land), "application/gzip")
            else -> Reply(404, "{}")
        }
    }

    val port = ServerSocket(0).use { it.localPort }
    private val log = File(data, "server.log")
    private val process = ProcessBuilder(File(dist, "bin/server").path).apply {
        environment() += mapOf(
            "YABRP_DATA_DIR" to data.path, "YABRP_SOURCES" to "fake", "YABRP_PORT" to "$port", "YABRP_DATA_URL" to shared.url,
            "YABRP_CHARGER_SOURCE" to "shared", "YABRP_FREE_PLUGS" to "off", "JAVA_OPTS" to "-Xmx768m",
        )
        redirectErrorStream(true)
        redirectOutput(log)
    }.start()

    init {
        val healthy = (0 until 240).any {
            check(process.isAlive) { "The server stopped: ${log.readText().takeLast(2_000)}" }
            runCatching { (URL("http://127.0.0.1:$port/healthz").openConnection() as HttpURLConnection).responseCode == 200 }.getOrDefault(false).also { if (!it) Thread.sleep(500) }
        }
        check(healthy) { "The server did not start: ${log.readText().takeLast(2_000)}" }
    }

    fun logTail() = log.readText().takeLast(3_000)

    override fun close() {
        process.destroy()
        process.waitFor()
        shared.close()
    }
}
