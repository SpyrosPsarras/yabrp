package yabrp.android.drive

import kotlinx.serialization.Serializable
import yabrp.android.percent
import java.time.Instant
import java.util.Locale
import kotlin.math.max

/** One drive, for the history on this phone. */
@Serializable
data class DriveRecord(
    val startMs: Long, val endMs: Long, val from: String, val to: String, val metres: Double, val startPercent: Double, val endPercent: Double,
    val charges: List<ChargeRecord> = emptyList(),
    /** The usable battery that the plan counted with. */
    val batteryKwh: Double,
    /** False when no value came from the car, so the battery is what yabrp worked out. */
    val live: Boolean,
    val points: List<DrivePoint> = emptyList(),
) {
    /** What the drive took from the battery. */
    val usedKwh get() = (startPercent + charges.sumOf { it.toPercent - it.fromPercent } - endPercent) / 100 * batteryKwh
    val kwhPer100Km get() = if (metres < 1_000) null else usedKwh / (metres / 100_000)
    val minutes get() = (endMs - startMs) / 60_000.0
}

@Serializable
data class ChargeRecord(val name: String, val fromPercent: Double, val toPercent: Double, val startMs: Long, val endMs: Long)

@Serializable
data class DrivePoint(val ms: Long, val metres: Double, val percent: Double, val kmh: Double? = null, /** What the plan in use expected there. */ val expected: Double? = null)

/** So many points more, away from a charger, are the charge before. */
private const val SILENT_CHARGE = 5.0

/** Writes down a drive while it runs. A replan starts the metres of the plan again, but not those of the drive. */
class DriveRecorder(private val now: () -> Long) {
    /** The drive so far. Set it to go on with a drive that Android ended. */
    var record: DriveRecord? = null
    private var plan: String? = null
    private var planM = 0.0
    private var expected: Double? = null

    fun add(state: DriveState) {
        val status = state.status ?: return
        val plan = state.plan ?: return
        // A demo is no drive of this car.
        if (state.demo) return
        val percent = status.batteryPercent
        expected = status.expectedPercent
        val old = record ?: DriveRecord(
            now(), now(), plan.plan.stops.first().name, plan.plan.stops.last().name, 0.0, percent, percent, batteryKwh = (plan.plan.profile?.batteryWh ?: return) / 1000, live = false,
        )
        val before = if (plan.id == this.plan) planM else status.distanceM
        // A position a little behind the last one is GPS, not a way back.
        val metres = old.metres + max(0.0, status.distanceM - before)
        this.plan = plan.id
        planM = max(before, status.distanceM)
        val charges = if (!state.atCharger) {
            // The car was silent at the charger, and only now it is known what it charged. Nothing else gives so much.
            if (percent - old.endPercent < SILENT_CHARGE) old.charges else old.charges.dropLast(1) + listOfNotNull(old.charges.lastOrNull()?.run { copy(toPercent = max(toPercent, percent)) })
        } else {
            val name = plan.plan.stops.getOrNull(state.ahead.first().index)?.name ?: "Charger"
            val last = old.charges.lastOrNull()?.takeIf { it.name == name }
            if (last != null) old.charges.dropLast(1) + last.copy(toPercent = max(last.toPercent, percent), endMs = now()) else old.charges + ChargeRecord(name, percent, percent, now(), now())
        }
        val last = old.points.lastOrNull()
        val point = if (last == null || metres - last.metres >= stepM || percent - last.percent >= 5) listOf(DrivePoint(now(), metres, percent, state.speedKmh, status.expectedPercent)) else emptyList()
        record = old.copy(endMs = now(), to = plan.plan.stops.last().name, metres = metres, endPercent = percent, charges = charges, live = old.live || status.batteryLive, points = thin(old.points + point))
    }

    /** So many metres lie between two points of the line. It grows with the drive, so that a long one is not larger in the store. */
    private var stepM = 500.0

    private fun thin(points: List<DrivePoint>): List<DrivePoint> {
        if (points.size <= MOST_POINTS) return points
        stepM *= 2
        return points.filterIndexed { i, _ -> i % 2 == 0 || i == points.lastIndex }
    }

    /** Null when nobody drove. A charger where nothing was charged is none. */
    fun finish(): DriveRecord? {
        val done = record?.takeIf { it.metres >= SHORTEST_M }
        record = null
        plan = null
        planM = 0.0
        stepM = 500.0
        val endExpected = expected
        expected = null
        return done?.run { copy(charges = charges.filter { it.toPercent - it.fromPercent >= 1 }, points = (points + DrivePoint(endMs, metres, endPercent, expected = endExpected)).distinctBy { it.metres to it.percent }) }
    }

    private companion object {
        const val MOST_POINTS = 120
        const val SHORTEST_M = 1_000.0
    }
}

/** For a table program: one line for each point. The names of the places are not in it. */
fun csv(record: DriveRecord) = (listOf("time,km,battery_percent,speed_kmh") + record.points.map { "%s,%.2f,%.1f,%s".format(Locale.ROOT, Instant.ofEpochMilli(it.ms), it.metres / 1000, it.percent, it.kmh?.let { v -> "%.0f".format(Locale.ROOT, v) }.orEmpty()) }).joinToString("\n")

fun consumed(record: DriveRecord) = record.kwhPer100Km?.let { "%.1f kWh/100 km".format(Locale.ROOT, it) }

fun batteryChange(record: DriveRecord) = "${percent(record.startPercent)} to ${percent(record.endPercent)}"
