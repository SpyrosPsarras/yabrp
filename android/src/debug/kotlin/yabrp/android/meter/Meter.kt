package yabrp.android.meter

import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.net.Uri
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.maplibre.android.LibraryLoaderProvider
import yabrp.android.MapFrames
import yabrp.android.drive.LiveService
import org.maplibre.android.MapLibre
import org.maplibre.android.ModuleProvider
import org.maplibre.android.ModuleProviderImpl
import org.maplibre.android.http.HttpRequest
import org.maplibre.android.module.http.HttpRequestImpl
import org.maplibre.android.module.http.HttpRequestUtil
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Debug builds only, for docs/measuring.md. Counts what MapLibre downloads, by kind, and writes a snapshot of the app's own counters
 * when the harness asks: `am broadcast -a yabrp.METER --es label <name> -p <package>`. It does nothing between two snapshots,
 * except one line in memory for each request of the map.
 */
object Meter {
    private class Request(val startMs: Long, val endMs: Long, val kind: String, val host: String, val upBytes: Long, val downBytes: Long, val code: Int, val zoom: Int)

    private val requests = mutableListOf<Request>()

    /** MapLibre's HTTP classes need a running MapLibre, so the counter goes in before its first request. */
    fun install() {
        val modules = ModuleProviderImpl()
        var counting = false
        MapLibre.setModuleProvider(object : ModuleProvider {
            override fun createHttpRequest(): HttpRequest {
                if (!counting) {
                    counting = true
                    // The client of MapLibre, with its own settings, with counting sockets and a counter after the gzip of OkHttp.
                    val default = HttpRequestImpl::class.java.getDeclaredMethod("getOrCreateDefaultClient").apply { isAccessible = true }.invoke(null) as OkHttpClient
                    HttpRequestUtil.setOkHttpClient(default.newBuilder().socketFactory(CountingSockets).addNetworkInterceptor(::count).build())
                }
                return modules.createHttpRequest()
            }

            override fun createLibraryLoaderProvider(): LibraryLoaderProvider = modules.createLibraryLoaderProvider()
        })
    }

    /** Every byte of the map on its sockets, with TLS and headers, and when the socket was busy: gaps of more than 1 s start a new burst. */
    private var socketUp = 0L
    private var socketDown = 0L
    private val bursts = mutableListOf<LongArray>()

    @Synchronized fun io(up: Int, down: Int) {
        socketUp += up
        socketDown += down
        val now = System.currentTimeMillis()
        val last = bursts.lastOrNull()
        if (last != null && now - last[1] <= 1_000) {
            last[1] = now
            last[2] += up.toLong()
            last[3] += down.toLong()
        } else {
            bursts += longArrayOf(now, now, up.toLong(), down.toLong())
        }
    }

    private fun count(chain: Interceptor.Chain): okhttp3.Response {
        val start = System.currentTimeMillis()
        val request = chain.request()
        val up = (request.body?.contentLength() ?: 0).coerceAtLeast(0)
        val response = chain.proceed(request)
        val body = response.body ?: return response.also { keep(Request(start, System.currentTimeMillis(), kind(request.url.encodedPath), request.url.host, up, 0, response.code, zoom(request.url.encodedPath))) }
        var down = 0L
        var kept = false
        val counted = object : ForwardingSource(body.source()) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val read = super.read(sink, byteCount)
                if (read > 0) down += read
                if (read == -1L) done()
                return read
            }

            override fun close() {
                done()
                super.close()
            }

            fun done() {
                if (kept) return
                kept = true
                keep(Request(start, System.currentTimeMillis(), kind(request.url.encodedPath), request.url.host, up, down, response.code, zoom(request.url.encodedPath)))
            }
        }
        return response.newBuilder().body(counted.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
    }

    /** The kinds of docs/measuring.md. The bytes are those of the body on the wire, before OkHttp unpacks gzip. */
    fun kind(path: String) = when {
        "/fonts/" in path -> "glyphs"
        "/sprites/" in path || "sprite" in path -> "sprites"
        "/styles/" in path -> "style"
        Regex("/\\d+/\\d+/\\d+\\.pbf$").containsMatchIn(path) -> "tiles"
        path.endsWith("/planet") || path.endsWith(".json") -> "tilejson"
        else -> "other"
    }

    /** The zoom of a tile, -1 for anything else. */
    fun zoom(path: String) = Regex("/(\\d+)/\\d+/\\d+\\.pbf$").find(path)?.groupValues?.get(1)?.toInt() ?: -1

    @Synchronized private fun keep(request: Request) {
        requests += request
    }

    /** Writes files/meter/<label>.json and forgets the requests in it. */
    @Synchronized fun snapshot(context: Context, label: String) {
        val uid = Process.myUid()
        val threads = File("/proc/self/task").listFiles().orEmpty().mapNotNull { task ->
            // Field 2 is the name in brackets. utime and stime are fields 14 and 15, in clock ticks of 10 ms.
            val stat = runCatching { File(task, "stat").readText() }.getOrNull() ?: return@mapNotNull null
            val name = stat.substringAfter('(').substringBeforeLast(')')
            val rest = stat.substringAfterLast(") ").split(' ')
            "{\"tid\":${task.name},\"name\":${quote(name)},\"utime\":${rest[11]},\"stime\":${rest[12]}}"
        }
        val gc = Debug.getRuntimeStats().entries.joinToString(",") { "${quote(it.key)}:${quote(it.value.orEmpty())}" }
        val lines = requests.joinToString(",") { "[${it.startMs},${it.endMs},${quote(it.kind)},${quote(it.host)},${it.upBytes},${it.downBytes},${it.code},${it.zoom}]" }
        val text = "{\"label\":${quote(label)},\"elapsedMs\":${SystemClock.elapsedRealtime()},\"utcMs\":${System.currentTimeMillis()},\"pid\":${Process.myPid()}," +
            "\"processStartMs\":${Process.getStartElapsedRealtime()},\"cpuMs\":${Process.getElapsedCpuTime()}," +
            "\"uidRx\":${TrafficStats.getUidRxBytes(uid)},\"uidTx\":${TrafficStats.getUidTxBytes(uid)},\"uidRxPackets\":${TrafficStats.getUidRxPackets(uid)},\"uidTxPackets\":${TrafficStats.getUidTxPackets(uid)}," +
            "\"mapSocketUp\":$socketUp,\"mapSocketDown\":$socketDown,\"mapBursts\":[${bursts.joinToString(",") { it.joinToString(",", "[", "]") }}]," +
            "\"notificationPosts\":${LiveService.posts},\"mapFrames\":{\"phone\":${MapFrames.phone},\"car\":${MapFrames.car}},\"gc\":{$gc},\"threads\":[${threads.joinToString(",")}],\"map\":[$lines]}"
        requests.clear()
        bursts.clear()
        File(context.filesDir, "meter").apply { mkdirs() }.resolve("$label.json").writeText(text)
    }

    private fun quote(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

/** Plain sockets that count what goes through them. TLS runs on top of them. OkHttp asks for an unconnected one and connects it. */
private object CountingSockets : SocketFactory() {
    override fun createSocket(): Socket = CountingSocket()
    override fun createSocket(host: String, port: Int) = CountingSocket().apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) = CountingSocket().apply { bind(InetSocketAddress(local, localPort)); connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: InetAddress, port: Int) = CountingSocket().apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) = CountingSocket().apply { bind(InetSocketAddress(local, localPort)); connect(InetSocketAddress(host, port)) }
}

private class CountingSocket : Socket() {
    private fun rawInput(): InputStream = super.getInputStream()
    private fun rawOutput(): OutputStream = super.getOutputStream()

    private val input by lazy {
        object : FilterInputStream(rawInput()) {
            override fun read(): Int = super.read().also { if (it >= 0) Meter.io(0, 1) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) Meter.io(0, it) }
        }
    }
    private val output by lazy {
        object : FilterOutputStream(rawOutput()) {
            override fun write(b: Int) { out.write(b); Meter.io(1, 0) }
            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); Meter.io(len, 0) }
        }
    }

    override fun getInputStream(): InputStream = input
    override fun getOutputStream(): OutputStream = output
}

/** Starts with the process, before the app. */
class MeterStart : ContentProvider() {
    override fun onCreate(): Boolean {
        // The unit tests have no map.
        if (android.os.Build.FINGERPRINT != "robolectric") Meter.install()
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

class MeterReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val label = intent.getStringExtra("label")?.filter { it.isLetterOrDigit() || it in "-_" }?.takeIf { it.isNotEmpty() } ?: "snapshot"
        Meter.snapshot(context, label)
        resultCode = 1
    }
}
