package yabrp.android

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

data class Asked(val line: String, val headers: Map<String, String>, val body: String)

/** A real HTTP server on localhost. [answer] gives the status and the body. For a redirect the body is the target. */
class TinyServer(private val answer: (Asked) -> Pair<Int, String>) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val asked = CopyOnWriteArrayList<Asked>()
    val url = "http://127.0.0.1:${socket.localPort}"

    init {
        network = Calls
    }

    private val worker = thread(isDaemon = true) {
        while (!socket.isClosed) runCatching {
            socket.accept().use { client ->
                val input = client.getInputStream()
                fun line() = buildString {
                    while (true) {
                        val c = input.read()
                        if (c < 0 || c == '\n'.code) break
                        if (c != '\r'.code) append(c.toChar())
                    }
                }
                val first = line()
                val headers = generateSequence { line().ifEmpty { null } }
                    .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
                java.io.DataInputStream(input).readFully(body)
                // A body in gzip is here as its text, and the header tells.
                val request = Asked(first, headers, if (headers["content-encoding"] == "gzip") GZIPInputStream(body.inputStream()).readBytes().decodeToString() else String(body))
                asked += request
                val (status, text) = answer(request)
                val bytes = text.toByteArray()
                val location = if (status in 300..399) "Location: $text\r\n" else ""
                val head = "HTTP/1.1 $status X\r\n${location}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                client.getOutputStream().write(head.toByteArray() + bytes)
            }
        }
    }

    /** An accept that still waits takes one more caller after the close, so wait for its end. */
    override fun close() {
        socket.close()
        worker.join()
    }
}
