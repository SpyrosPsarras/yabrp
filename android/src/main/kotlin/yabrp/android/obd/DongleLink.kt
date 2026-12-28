package yabrp.android.obd

import java.io.Closeable

/** The bytes to and from the dongle. Every call can throw an IOException when the link is gone or closed. */
interface DongleLink : Closeable {
    fun open()

    fun write(bytes: ByteArray)

    /** The next bytes, or null when none came within [timeoutMs]. */
    fun read(timeoutMs: Long): ByteArray?
}

interface Clock {
    /** Never jumps, also when the phone's time changes. */
    fun now(): Long

    fun utcMs(): Long

    fun sleep(ms: Long)
}
