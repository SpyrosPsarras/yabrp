package yabrp.android.obd

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Debug builds only. An ELM327 in an e-Golf whose values come from a file, so that the real [DongleReader] reads them on an emulator
 * (tools/walks). The switch is the file itself: `files/fake-dongle.txt` of the app, there when the app starts. Its last line is the car
 * now, and it is read again for each request, so a walk changes the car by writing the file:
 *
 * `volts=13.4 mode=6 soc=45 voltage=360 current=-105 tmax=25 tmin=24 odometer=12345 capacity=104.7`
 *
 * volts is the 12 V at the plug, mode as [Value.MODE], soc the % of the dashboard, current in A, positive out of the battery. A car value
 * that is missing is refused by the car. Without mode the car is silent.
 */
class FileDongle(private val file: File) : DongleLink {
    private val out = StringBuilder()
    private val lock = Object()
    @Volatile private var open = false
    private var echo = true

    override fun open() {
        if (!file.exists()) throw DongleUnavailable(StopReason.NO_DONGLE)
        synchronized(lock) { out.clear() }
        echo = true
        open = true
    }

    override fun close() {
        open = false
        synchronized(lock) { lock.notifyAll() }
    }

    override fun write(bytes: ByteArray) {
        if (!open) throw IOException("closed")
        val command = bytes.decodeToString().trim()
        val answer = answer(command)
        synchronized(lock) {
            if (echo) out.append(command).append('\r')
            out.append(answer).append("\r\r>")
            lock.notifyAll()
        }
        if (command == "ATE0") echo = false
    }

    override fun read(timeoutMs: Long): ByteArray? {
        val end = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (open && out.isEmpty()) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) return null
                lock.wait(left)
            }
            if (!open) throw IOException("closed")
            return out.toString().toByteArray().also { out.clear() }
        }
    }

    private fun car(): Map<String, Double> = try {
        file.readLines().lastOrNull { it.isNotBlank() }.orEmpty().split(' ').mapNotNull { pair ->
            pair.split('=').takeIf { it.size == 2 }?.let { (key, value) -> value.toDoubleOrNull()?.let { key to it } }
        }.toMap()
    } catch (_: IOException) {
        emptyMap()
    }

    private fun answer(command: String): String {
        if (command.startsWith("AT")) return when {
            command == "ATZ" -> "\r\rELM327 v2.2"
            command == "ATRV" -> String.format(Locale.ROOT, "%.1fV", car()["volts"] ?: 12.4)
            else -> "OK"
        }
        val car = car()
        val did = command.removePrefix("22")
        if (car["mode"] == null) return "NO DATA"
        val bytes = Companion.bytes(did, car) ?: return "7ED 03 7F 22 31"
        val data = listOf(0x62, did.substring(0, 2).toInt(16), did.substring(2).toInt(16)) + bytes
        return "7ED %02X ".format(data.size) + data.joinToString(" ") { "%02X".format(it) }
    }

    companion object {
        const val NAME = "Fake dongle (file)"

        /** The bytes after the identifier that [Value.decode] turns back into the value of the file. Null when the file has none. */
        fun bytes(did: String, car: Map<String, Double>): List<Int>? {
            fun word(n: Int) = listOf((n shr 8) and 0xFF, n and 0xFF)
            return when (did) {
                Value.MODE.did -> car["mode"]?.let { listOf(it.toInt()) }
                // The inverse of dashboardPercent.
                Value.BATTERY.did -> car["soc"]?.let { listOf(((it + 6.4) * 46 / 51 * 2.5).roundToInt().coerceIn(0, 255)) }
                Value.VOLTAGE.did -> car["voltage"]?.let { word((it * 4).roundToInt()) }
                Value.CURRENT.did -> car["current"]?.let { word(2044 - (it * 4).roundToInt()) }
                Value.TEMPERATURE_MAX.did -> car["tmax"]?.let { word((it * 64).roundToInt() and 0xFFFF) }
                Value.TEMPERATURE_MIN.did -> car["tmin"]?.let { word((it * 64).roundToInt() and 0xFFFF) }
                Value.ODOMETER.did -> car["odometer"]?.toInt()?.let { listOf(0, (it shr 16) and 0xFF, (it shr 8) and 0xFF, it and 0xFF) }
                Value.CAPACITY.did -> car["capacity"]?.let { word((it * 100).roundToInt()) }
                else -> null
            }
        }
    }
}

/** Turns the fake dongle on before the app starts, when its file is there. */
class FileDongleStart : ContentProvider() {
    override fun onCreate(): Boolean {
        val file = File(context!!.filesDir, "fake-dongle.txt")
        if (file.exists()) Dongle.fake = FakeDongleLink(FileDongle.NAME, FileDongle(file))
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
