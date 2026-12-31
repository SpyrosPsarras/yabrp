package yabrp.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

/** Asks for gzip and unpacks it, as Android's connection does when the app sets no Accept-Encoding. */
private class LikeAndroid(private val real: HttpURLConnection) : HttpURLConnection(real.url) {
    init { real.setRequestProperty("Accept-Encoding", "gzip") }

    private fun unpacked(stream: InputStream?) = if (stream != null && real.contentEncoding == "gzip") GZIPInputStream(stream) else stream
    override fun connect() = real.connect()
    override fun disconnect() = real.disconnect()
    override fun usingProxy() = real.usingProxy()
    override fun setInstanceFollowRedirects(on: Boolean) { real.instanceFollowRedirects = on }
    override fun setConnectTimeout(ms: Int) { real.connectTimeout = ms }
    /** Nobody waits for 3 minutes in a test. The server here never answers in time, however slow the machine is. */
    override fun setReadTimeout(ms: Int) { real.readTimeout = if (impatient) 300 else ms }
    override fun setRequestProperty(key: String, value: String) = real.setRequestProperty(key, value)
    override fun setRequestMethod(method: String) { real.requestMethod = method }
    override fun setDoOutput(on: Boolean) { real.doOutput = on }
    override fun getOutputStream(): OutputStream = real.outputStream
    override fun getResponseCode() = real.responseCode
    override fun getInputStream() = unpacked(real.inputStream)
    override fun getErrorStream() = unpacked(real.errorStream)

    companion object { var impatient = false }
}

/** The server sends its answers in gzip. What can go wrong on the way has to stay an error that the app knows. */
class GzipTest {
    private val hold = CountDownLatch(1)
    private var act: (OutputStream, ByteArray) -> Unit = { out, body -> out.write(body) }
    private var status = 200
    private var text = List(300) { """{"id":"car-$it","name":"Test car $it"}""" }.joinToString(",", "[", "]")
    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val heads = mutableListOf<String>()
    private val worker = thread(isDaemon = true) {
        while (!socket.isClosed) runCatching {
            socket.accept().use { client ->
                val head = client.getInputStream().bufferedReader().run { generateSequence { readLine()?.ifEmpty { null } }.toList() }
                heads += head.joinToString("\n")
                val body = ByteArrayOutputStream().also { GZIPOutputStream(it).use { gzip -> gzip.write(text.toByteArray()) } }.toByteArray()
                client.getOutputStream().apply {
                    write("HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    act(this, body)
                    flush()
                }
            }
        }
    }
    private val client = YabrpClient("http://127.0.0.1:${socket.localPort}", "")

    @Before
    fun android() {
        network = Calls
        connect = { url: URL -> LikeAndroid(url.openConnection() as HttpURLConnection) }
        LikeAndroid.impatient = false
        networkChanged("one")
    }

    @After
    fun java() {
        hold.countDown()
        socket.close()
        worker.join()
        connect = { it.openConnection() as HttpURLConnection }
        networkChanged(null)
    }

    private fun error() = runBlocking {
        try {
            client.vehicles()
            null
        } catch (e: ServerException) {
            e
        }
    }

    /** The first half of the answer, so the app is in the middle of unpacking it. */
    private fun OutputStream.half(body: ByteArray) { write(body, 0, body.size / 2); flush() }

    @Test
    fun `a packed answer and a packed error are read`() {
        assertEquals(300, runBlocking { client.vehicles() }.size)
        assertTrue(heads.single(), "Accept-Encoding: gzip" in heads.single())
        status = 503
        text = """{"code":"UNAVAILABLE","message":"${"x".repeat(2_000)}"}"""
        assertEquals("UNAVAILABLE", error()!!.code)
    }

    @Test
    fun `an answer that is cut off in the middle is no answer`() {
        act = { out, body -> out.half(body) }
        assertEquals("UNREACHABLE", error()!!.code)
    }

    @Test
    fun `an answer that stops in the middle ends with the read timeout`() {
        LikeAndroid.impatient = true
        act = { out, body -> out.half(body); hold.await() }
        val error = error()!!
        assertEquals("UNREACHABLE", error.code)
        assertTrue(error.message!!, error.message!!.startsWith("Slow network."))
    }

    @Test
    fun `a new network ends a call in the middle of its answer`() {
        act = { out, body ->
            out.half(body)
            networkChanged("another one")
            hold.await()
        }
        assertEquals(NETWORK_CHANGED, error()!!.code)
    }

    @Test
    fun `a new network is the reason also when the call has failed before anybody waits for it`() {
        // The whole call runs before the app begins to wait for its end.
        network = Dispatchers.Unconfined
        act = { out, body ->
            out.half(body)
            networkChanged("another one")
        }
        assertEquals(NETWORK_CHANGED, error()!!.code)
    }

    @Test
    fun `a call that breaks inside Java because of the new network does not end the app`() {
        network = Dispatchers.Unconfined
        connect = { url: URL ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() = Unit
                override fun getResponseCode(): Int { networkChanged("another one"); throw NullPointerException("this.http is null") }
            }
        }
        assertEquals(NETWORK_CHANGED, error()!!.code)
    }

    @Test
    fun `an answer that came before the new network counts`() {
        network = Dispatchers.Unconfined
        connect = { url: URL ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() = Unit
                override fun getResponseCode() = 200
                override fun getInputStream(): InputStream = text.byteInputStream().also { networkChanged("another one") }
            }
        }
        assertEquals(300, runBlocking { client.vehicles() }.size)
    }
}
