package yabrp.android.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.util.UUID

/** Bluetooth Classic, serial port profile. [device] throws [DongleUnavailable] when the phone cannot connect. */
@SuppressLint("MissingPermission") // device() checks it
class BluetoothSerialLink(private val device: () -> BluetoothDevice) : DongleLink {
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var closed = true
    private var input: TimedInput? = null

    override fun open() {
        closed = false
        try {
            val device = device()
            try {
                connect(device.createRfcommSocketToServiceRecord(SERIAL_PORT))
            } catch (_: IOException) {
                // Some simple dongles refuse the encrypted kind.
                connect(device.createInsecureRfcommSocketToServiceRecord(SERIAL_PORT))
            }
        } catch (_: SecurityException) {
            throw DongleUnavailable(StopReason.NO_PERMISSION)
        }
    }

    private fun connect(socket: BluetoothSocket) {
        this.socket = socket
        try {
            if (closed) throw IOException("closed")
            socket.connect()
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        input = TimedInput(socket.inputStream)
    }

    override fun write(bytes: ByteArray) {
        val socket = socket ?: throw IOException("not connected")
        socket.outputStream.write(bytes)
    }

    override fun read(timeoutMs: Long): ByteArray? = (input ?: throw IOException("not connected")).read(timeoutMs)

    override fun close() {
        closed = true
        try {
            socket?.close()
        } catch (_: IOException) {
            // Already gone.
        }
    }

    private companion object {
        val SERIAL_PORT: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
