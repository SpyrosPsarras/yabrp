package yabrp.android.slow

import yabrp.android.Asked
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** What a [Backend] answers. */
class Reply(val status: Int, val body: ByteArray, val type: String = "application/json") {
    constructor(status: Int, text: String) : this(status, text.toByteArray())
}

/** Like TinyServer, but each connection has its own thread and stays open for the next request, as with a real server. */
class Backend(private val answer: (Asked) -> Reply) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port = socket.localPort
    val url = "http://127.0.0.1:$port"
    val asked = CopyOnWriteArrayList<Asked>()
    private val open = CopyOnWriteArrayList<Socket>()

    private val worker = thread(isDaemon = true) {
        while (!socket.isClosed) {
            val client = try { socket.accept() } catch (_: IOException) { break }
            open += client
            thread(isDaemon = true) { runCatching { client.use(::serve) } }
        }
    }

    private fun serve(client: Socket) {
        val input = client.getInputStream()
        while (true) {
            val first = line(input) ?: return
            if (first.isEmpty()) continue
            val headers = generateSequence { line(input)?.ifEmpty { null } }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
            DataInputStream(input).readFully(body)
            val request = Asked(first, headers, String(body))
            asked += request
            val reply = answer(request)
            val head = "HTTP/1.1 ${reply.status} X\r\nContent-Type: ${reply.type}\r\nContent-Length: ${reply.body.size}\r\n\r\n"
            client.getOutputStream().apply { write(head.toByteArray() + reply.body); flush() }
        }
    }

    private fun line(input: InputStream): String? {
        val text = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (text.isEmpty()) null else text.toString()
            if (c == '\n'.code) return text.toString()
            if (c != '\r'.code) text.append(c.toChar())
        }
    }

    override fun close() {
        socket.close()
        open.forEach { runCatching { it.close() } }
        worker.join()
    }
}
