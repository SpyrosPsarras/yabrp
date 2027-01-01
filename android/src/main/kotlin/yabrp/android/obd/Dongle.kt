package yabrp.android.obd

import yabrp.shared.api.LiveSample
import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import androidx.car.app.connection.CarConnection
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.thread

/** A dongle of a debug build that answers without a car. */
class FakeDongleLink(val name: String, val link: DongleLink)

/** A device that is paired in Android's settings. The address stays inside the app, so it is not in [toString]. */
class PairedDongle(val name: String, internal val address: String) {
    override fun toString() = name

    /** By its name. The IOS side of a vLinker is Low Energy, which yabrp cannot read. */
    val likely get() = LIKELY.any { name.contains(it, ignoreCase = true) } && !name.contains("ios", ignoreCase = true)

    private companion object { val LIKELY = listOf("vlink", "obd", "elm", "vgate", "veepeak") }
}

/** The dongle for the app. There is one, because the dongle takes one connection. */
class Dongle private constructor(private val context: Context) {
    private val prefs = context.getSharedPreferences("dongle", Context.MODE_PRIVATE)
    private val recording = Recording(AndroidClock)
    private var ownSample: LiveSample? = null

    private val _state = MutableStateFlow<DongleState>(DongleState.Idle)
    val state: StateFlow<DongleState> = _state.asStateFlow()

    /** The latest sample. It stays after the reader stops, so look at its age. */
    private val _sample = MutableStateFlow<LiveSample?>(null)
    val sample: StateFlow<LiveSample?> = _sample.asStateFlow()

    /** See [DongleReader.readWhileCharging]. Kept over a restart. */
    private val _readWhileCharging = MutableStateFlow(prefs.getBoolean(WHILE_CHARGING, false))
    val readWhileCharging: StateFlow<Boolean> = _readWhileCharging.asStateFlow()

    /** After a tap on Read, while that reading lasts: "Always" turns [readWhileCharging] on. */
    private val _offersAlways = MutableStateFlow(false)
    val offersAlways: StateFlow<Boolean> = _offersAlways.asStateFlow()

    /** For tests of the screens: a sample as if the dongle read it. */
    @VisibleForTesting
    internal fun show(sample: LiveSample?) {
        _sample.value = sample
    }

    /** The same for what the reader says. */
    @VisibleForTesting
    internal fun show(state: DongleState) {
        _state.value = state
    }

    /** Says if the car moves, from GPS during a trip. Null without a trip. The dongle's thread calls it a few times a second. */
    @Volatile var movement: () -> Boolean? = { null }

    private val reader = DongleReader(
        link = recording.around(fake?.link ?: BluetoothSerialLink(::device)),
        clock = AndroidClock,
        holdOff = object : HoldOff {
            override var sinceUtcMs: Long?
                get() = prefs.getLong(HOLD_OFF, 0).takeIf { it != 0L }
                set(value) = prefs.edit(commit = true) { putLong(HOLD_OFF, value ?: 0) }
        },
        movement = { movement() },
        onState = {
            if (it == DongleState.Checking) ownSample = null
            if (it is DongleState.Stopped) _offersAlways.value = false
            _state.value = it
        },
        onSample = {
            ownSample = it
            _sample.value = it
        },
    )

    init {
        reader.readWhileCharging = _readWhileCharging.value
        CarConnection(context).type.observeForever { reader.carScreen(it != CarConnection.CONNECTION_TYPE_NOT_CONNECTED) }
    }

    /** Call it when yabrp comes to the front, on the phone or in the car. Without a chosen dongle it does nothing. */
    fun open() {
        if (chosen != null) thread(name = "dongle") { reader.open() }
    }

    /** Call it only for a tap. */
    fun retry(extent: Extent = Extent.READ) {
        thread(name = "dongle") { reader.retry(extent) }
    }

    /** Call it only for a tap on Read, during a DC charge. */
    fun readCharge() {
        _offersAlways.value = !_readWhileCharging.value
        thread(name = "dongle") { reader.readCharge() }
    }

    /** Call it only for a tap. Turned on while the car charges, it reads at once. */
    fun readWhileCharging(on: Boolean) {
        prefs.edit(commit = true) { putBoolean(WHILE_CHARGING, on) }
        _readWhileCharging.value = on
        _offersAlways.value = false
        reader.readWhileCharging = on
        val reason = (state.value as? DongleState.Stopped)?.reason
        if (on && (reason == StopReason.AC_CHARGING || reason == StopReason.FAST_CHARGING)) retry()
    }

    fun stop() = reader.stop()

    /** During a demo drive nothing may reach a real car. */
    var blocked by reader::blocked

    /**
     * The name of the dongle that the user chose, for every screen. Only [choose] changes it. Out of reach, without the permission, with
     * Bluetooth off or no longer paired in Android it stays.
     */
    private val _name = MutableStateFlow(fake?.name ?: prefs.getString(NAME, null))
    val name: StateFlow<String?> = _name.asStateFlow()
    val chosen: String? get() = name.value

    fun choose(dongle: PairedDongle?) {
        stop()
        // Written at once, so that it is there also when Android ends the app right after.
        prefs.edit(commit = true) {
            putString(NAME, dongle?.name)
            putString(ADDRESS, dongle?.address)
        }
        _name.value = fake?.name ?: dongle?.name
    }

    val mayConnect get() = PERMISSIONS.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    /** The paired devices, likely dongles first. Empty without permission or with Bluetooth off. */
    @SuppressLint("MissingPermission") // mayConnect checks it
    fun paired(): List<PairedDongle> {
        if (!mayConnect) return emptyList()
        return adapter?.bondedDevices.orEmpty().map { PairedDongle(it.name ?: "no name", it.address) }
            .sortedWith(compareBy({ !it.likely }, { it.name.lowercase() }))
    }

    val bluetoothOff get() = adapter?.isEnabled == false

    /** Android no longer has the chosen dongle among its paired devices. False while nobody can tell. */
    @get:SuppressLint("MissingPermission") // mayConnect checks it
    val unpaired: Boolean get() {
        val address = prefs.getString(ADDRESS, null) ?: return false
        return fake == null && mayConnect && adapter?.isEnabled == true && adapter?.bondedDevices.orEmpty().none { it.address == address }
    }

    /** Text to copy: the values of the last run, and all that was sent and received. */
    fun report(): String = report(_state.value, ownSample, reader.requests, recording)

    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    private fun device(): BluetoothDevice {
        if (!mayConnect) throw DongleUnavailable(StopReason.NO_PERMISSION)
        val adapter = adapter?.takeIf { it.isEnabled } ?: throw DongleUnavailable(StopReason.BLUETOOTH_OFF)
        val address = prefs.getString(ADDRESS, null) ?: throw DongleUnavailable(StopReason.NO_DONGLE)
        return adapter.getRemoteDevice(address)
    }

    companion object {
        private const val HOLD_OFF = "hold_off"
        private const val WHILE_CHARGING = "read_while_charging"
        private const val NAME = "name"
        private const val ADDRESS = "address"

        /** What to ask the user for. Up to Android 11 the manifest is enough. */
        val PERMISSIONS: Array<String> = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

        @SuppressLint("StaticFieldLeak") // the application context
        private var instance: Dongle? = null

        /** Debug builds only, set before the app starts: a dongle that is no real one (src/debug, FileDongle.kt). Release builds never set it. */
        @Volatile var fake: FakeDongleLink? = null

        @MainThread
        fun of(context: Context): Dongle = instance ?: Dongle(context.applicationContext).also { instance = it }
    }
}

private object AndroidClock : Clock {
    override fun now() = SystemClock.elapsedRealtime()
    override fun utcMs() = System.currentTimeMillis()
    override fun sleep(ms: Long) = Thread.sleep(ms)
}
