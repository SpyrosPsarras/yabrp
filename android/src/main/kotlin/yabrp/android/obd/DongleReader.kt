package yabrp.android.obd

import yabrp.shared.api.LiveSample
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** How far a run goes. The test screen uses the first three. */
enum class Extent {
    /** The dongle and its 12 V. The car gets nothing. */
    VOLTAGE,

    /** One request to the car. */
    CHECK,

    /** One round, at most 8 requests and one repeat. */
    ROUND,

    /** Until a rule of design 11.7 stops it. */
    READ,
}

/** [short] is two or three words for a screen, [text] the whole sentence. */
enum class StopReason(val short: String, val text: String) {
    CAR_OFF("Car off", "The car is off."),
    AC_CHARGING("AC charging", "AC charging. No live battery."),

    /** The driver may allow this charge with a tap. */
    FAST_CHARGING("Fast charging", "Fast charging. Read the battery? Keep the car on and unlocked."),

    /** No answer, or a state that says neither. */
    CAR_OFF_OR_CHARGING("Car silent", "Car off or charging. No live battery."),
    UNREACHABLE("Dongle busy", "Cannot connect to the dongle. Most likely another device uses it, such as a sensor at home or another app. If it is the one at home, drive off and tap Retry. Else check that the dongle is plugged in."),
    OTHER_DEVICE("Dongle shared", "Another device uses the dongle at the same time. Disconnect that one, then tap Retry."),
    DONGLE_FAULT("Dongle silent", "The dongle does not answer. It can be busy with another device. If not, unplug it and plug it in again, then tap Retry."),
    LINK_LOST("Connection lost", "The connection to the dongle is gone."),
    CAR_SCREEN("Android Auto gone", "Live battery stopped, because Android Auto disconnected."),
    USER("Stopped", "Live battery stopped."),
    NO_PERMISSION("Bluetooth not allowed", "yabrp may not use Bluetooth. Allow \"Nearby devices\" for yabrp in Android's settings."),
    BLUETOOTH_OFF("Bluetooth off", "Bluetooth is off."),
    NO_DONGLE("No dongle", "No dongle chosen."),
    FINISHED("Test done", "Test finished."),
}

sealed interface DongleState {
    data object Idle : DongleState
    data object Checking : DongleState
    data object Reading : DongleState

    /** [detail] is for the test screen, for example "13.1 V, state 4". */
    data class Stopped(val reason: StopReason, val detail: String = "") : DongleState
}

/** When the last check found the car off, charging or silent. It must outlive the app. */
interface HoldOff {
    var sinceUtcMs: Long?
}

/** The phone cannot start a connection. */
class DongleUnavailable(val reason: StopReason) : IOException(reason.name)

/** Measured on the owner's car: 12.2 to 12.7 V when it is off, 13.0 to 15.0 V when it is on or charging. */
private const val CAR_AWAKE_VOLTS = 12.8
private const val HOLD_OFF_MS = 120_000L
private const val ROUND_MS = 5_000L
private const val SLOW_VALUES_MS = 60_000L
private const val STANDING_STILL_MS = 600_000L
private const val SLOW_ROUND_MS = 60_000L
private const val MAX_JUMP_PERCENT = 5.0
private const val DC_ROUND_MS = 30_000L
private const val AC_ROUND_MS = 60_000L
private val CHARGES = listOf(3, 4, MODE_DC)

/** After these only a tap may ask the car within the next two minutes. With the switch on, a charge does not stop the reader. */
private val QUIET = setOf(StopReason.CAR_OFF, StopReason.AC_CHARGING, StopReason.CAR_OFF_OR_CHARGING)

/**
 * Reads the car within the rules of design 11.7. [open], [retry] block until reading stops, so they need a thread of their own.
 * [stop] and [carScreen] work from any thread.
 *
 * [movement] says if the car moves, from GPS during a trip. Null means that there is no trip.
 */
class DongleReader(
    private val link: DongleLink,
    private val clock: Clock,
    private val holdOff: HoldOff,
    private val movement: () -> Boolean? = { null },
    private val onState: (DongleState) -> Unit = {},
    private val onSample: (LiveSample) -> Unit = {},
) {
    private class Stop(val reason: StopReason) : Exception()

    private val running = AtomicBoolean()
    private val elm = Elm(link, clock)

    @Volatile private var stopRequest: StopReason? = null
    @Volatile private var carScreen = false
    @Volatile private var carScreenAtStart = false

    /** Requests that went to the car since the last start. */
    @Volatile var requests = 0
        private set

    private var detail = ""
    private var mayRepeat = true
    private var lastBattery: Double? = null
    private var movedAt = 0L
    @Volatile private var dcAllowed = false

    /** The state of the car while it reads, else null. */
    @Volatile private var mode: Int? = null

    /**
     * False, the default: AC charging is never read, and a DC charge only after a tap on Read (design 11.7, rule 7). True: every charge
     * is read by itself, for a car without an active alarm. Back to false stops the reading of a charge at once.
     */
    @Volatile var readWhileCharging = false
        set(value) {
            field = value
            mode?.takeIf { !allowed(it) }?.let { stop(reasonFor(it)) }
        }

    /** During a demo drive the dongle must stay alone. */
    @Volatile var blocked = false
        set(value) {
            field = value
            if (value) stop()
        }

    /** yabrp came to the front, on the phone or in the car. */
    fun open() {
        val since = holdOff.sinceUtcMs
        if (since != null && abs(clock.utcMs() - since) < HOLD_OFF_MS) return
        start(Extent.READ)
    }

    /** The driver tapped Retry. */
    fun retry(extent: Extent = Extent.READ) = start(extent)

    /** The driver tapped Read during a DC charge. It allows this charge, as long as this connection lasts. */
    fun readCharge() = start(Extent.READ, dcTapped = true)

    fun stop() = stop(StopReason.USER)

    fun carScreen(connected: Boolean) {
        carScreen = connected
        if (!connected && carScreenAtStart) stop(StopReason.CAR_SCREEN)
    }

    private fun stop(reason: StopReason) {
        if (!running.get()) return
        stopRequest = reason
        link.close() // ends a read that waits
    }

    private fun start(extent: Extent, dcTapped: Boolean = false) {
        if (blocked || !running.compareAndSet(false, true)) return
        try {
            dcAllowed = dcTapped
            stopRequest = null
            carScreenAtStart = carScreen
            requests = 0
            detail = ""
            var connected = false
            val reason = try {
                onState(DongleState.Checking)
                link.open()
                connected = true
                read(extent)
            } catch (e: Stop) {
                e.reason
            } catch (e: DongleUnavailable) {
                e.reason
            } catch (e: DongleFault) {
                detail = e.message.orEmpty()
                StopReason.DONGLE_FAULT
            } catch (_: IOException) {
                if (connected) StopReason.LINK_LOST else StopReason.UNREACHABLE
            } finally {
                mode = null
                link.close()
            }
            val why = stopRequest ?: reason
            // The car went to sleep or charges while yabrp was reading. Opening yabrp again must not wake it either.
            if (why in QUIET && holdOff.sinceUtcMs == null) holdOff.sinceUtcMs = clock.utcMs()
            onState(DongleState.Stopped(why, detail))
        } finally {
            running.set(false)
        }
    }

    private fun read(extent: Extent): StopReason {
        elm.setUp()
        val volts = elm.volts() ?: throw DongleFault("ATRV: no voltage")
        detail = "$volts V"
        if (extent == Extent.VOLTAGE) return StopReason.FINISHED

        // Written before the request, so that it counts even when Android ends the app here.
        holdOff.sinceUtcMs = clock.utcMs()
        if (volts <= CAR_AWAKE_VOLTS) return StopReason.CAR_OFF
        mayRepeat = false
        var start = clock.now()
        var mode = requireCarOn(volts)
        holdOff.sinceUtcMs = null
        if (extent == Extent.CHECK) return StopReason.FINISHED

        onState(DongleState.Reading)
        mayRepeat = true
        lastBattery = null
        movedAt = start
        var slowAt: Long? = null
        while (true) {
            val repeatedBefore = !mayRepeat
            val slow = mode !in CHARGES && slowAt.let { it == null || start - it >= SLOW_VALUES_MS }
            onSample(round(mode, slow, capacity = slow && slowAt == null))
            if (slow) slowAt = start
            if (extent == Extent.ROUND) return StopReason.FINISHED
            // One repeat in two rounds. So a car that switches off gets at most 9 requests, also over a bad connection.
            if (repeatedBefore) mayRepeat = true
            start = waitForNextRound(start, mode)
            mode = requireCarOn(volts)
        }
    }

    /** Returns [MODE_ON], or a charge that may be read. Anything else stops the reader. */
    private fun requireCarOn(volts: Double): Int {
        val mode = ask(Value.MODE)?.toInt()
        detail = "$volts V, state ${mode ?: "unknown"}"
        // The charge is over. The next one needs a new tap.
        if (mode == MODE_ON) dcAllowed = false
        if (mode == null || !allowed(mode)) throw Stop(reasonFor(mode))
        this.mode = mode
        return mode
    }

    private fun allowed(mode: Int) = mode == MODE_ON || mode in CHARGES && readWhileCharging || mode == MODE_DC && dcAllowed

    private fun reasonFor(mode: Int?) = when (mode) {
        0 -> StopReason.CAR_OFF
        3, 4 -> StopReason.AC_CHARGING
        MODE_DC -> StopReason.FAST_CHARGING
        else -> StopReason.CAR_OFF_OR_CHARGING
    }

    /** A charge round reads battery, power and temperatures, so a car that switches off still gets at most 9 requests (rule 6). */
    private fun round(mode: Int, slow: Boolean, capacity: Boolean): LiveSample {
        val wanted = buildList {
            addAll(listOf(Value.BATTERY, Value.VOLTAGE, Value.CURRENT))
            if (mode in CHARGES) addAll(listOf(Value.TEMPERATURE_MAX, Value.TEMPERATURE_MIN))
            if (slow) addAll(listOf(Value.TEMPERATURE_MAX, Value.TEMPERATURE_MIN, Value.ODOMETER))
            if (capacity) add(Value.CAPACITY)
        }
        val values = wanted.mapNotNull { value -> ask(value)?.let { value to it } }.toMap().toMutableMap()
        values[Value.BATTERY]?.let { battery ->
            val before = lastBattery
            if (movement() == null && battery != before) movedAt = clock.now()
            if (before != null && abs(dashboardPercent(battery) - dashboardPercent(before)) > MAX_JUMP_PERCENT) values -= Value.BATTERY
            lastBattery = battery
        }
        return liveSample(clock.utcMs(), mode, values)
    }

    /** Null when the car answered, but not with a value that can be true. */
    private fun ask(value: Value): Double? {
        while (true) {
            stopRequest?.let { throw Stop(it) }
            requests++
            when (val reply = elm.request("22${value.did}")) {
                is Reply.Data -> return value.decode(reply.bytes)
                is Reply.Refused, Reply.Unusable -> return null
                Reply.NotOurs -> throw Stop(StopReason.OTHER_DEVICE)
                Reply.NoAnswer -> {
                    detail = "no answer to ${value.did}"
                    if (!mayRepeat) throw Stop(StopReason.CAR_OFF_OR_CHARGING)
                    mayRepeat = false
                }
            }
        }
    }

    private fun waitForNextRound(start: Long, mode: Int): Long {
        while (true) {
            stopRequest?.let { throw Stop(it) }
            val now = clock.now()
            if (movement() == true) movedAt = now
            val every = when (mode) {
                MODE_DC -> DC_ROUND_MS
                3, 4 -> AC_ROUND_MS
                else -> if (now - movedAt >= STANDING_STILL_MS) SLOW_ROUND_MS else ROUND_MS
            }
            val left = start + every - now
            if (left <= 0) return now
            clock.sleep(left.coerceAtMost(250))
        }
    }
}
