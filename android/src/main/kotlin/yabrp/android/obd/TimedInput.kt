package yabrp.android.obd

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Reads a stream with a timeout, which a Bluetooth socket does not have. Its thread ends when the stream closes. */
class TimedInput(input: InputStream) {
    // An empty array marks the end.
    private val received = LinkedBlockingQueue<ByteArray>()

    init {
        thread(name = "dongle-read", isDaemon = true) {
            val buffer = ByteArray(1024)
            try {
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) received.put(buffer.copyOf(count))
                }
            } catch (_: IOException) {
                // The link is gone or closed.
            }
            received.put(ByteArray(0))
        }
    }

    fun read(timeoutMs: Long): ByteArray? {
        val part = received.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
        if (part.isNotEmpty()) return part
        received.put(part)
        throw IOException("the link is gone")
    }
}
