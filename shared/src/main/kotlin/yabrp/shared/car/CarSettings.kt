package yabrp.shared.car

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** Before the first drive, two out of three cars are within this share of the profile. */
private const val PRIOR = 0.15

/** Wind that no forecast had, load, tyres and the errors of the model make one drive this wrong. */
private const val CONDITIONS = 0.08

/** The model of the heating is right to this share, and that of the hills to the next one. */
private const val HEAT_DOUBT = 0.3
private const val HILL_DOUBT = 0.1

/** The battery % at each end of a stretch, in points. */
private const val POINTS_DOUBT = 1.0

/** Voltage and current of the car. */
private const val METER_DOUBT = 0.03
private const val MIN_METRES = 20_000.0
private const val MIN_POINTS = 10.0
private const val MOST_PER_DRIVE = 0.05

/** It never gets surer than this, so it can follow winter tyres and an older battery. */
private const val SUREST = 0.04
private const val LEARNED_LOWEST = 0.7
private const val LEARNED_HIGHEST = 1.5

private const val BATTERY_PRIOR = 0.1
private const val BATTERY_MIN_POINTS = 20.0
private const val BATTERY_MOST_PER_DRIVE = 0.03
private const val BATTERY_SUREST = 0.02

/** The charge curve of a profile is a guess. One good charge is right to the next share: chargers that share power, warm or cool cells. */
private const val CHARGE_PRIOR = 0.1
private const val CHARGE_DOUBT = 0.1
private const val CHARGE_SUREST = 0.03
private const val CHARGE_MOST_SLOWER = 0.05
private const val CHARGE_MOST_FASTER = 0.02
val CHARGE_FACTORS = 0.5..1.1

/** The numbers of a car that the user can change, and their limits. */
@Serializable
data class CarFacts(val referenceWhPerKm: Double, val usableKwh: Double, val grossKwh: Double) {
    val references get() = referenceWhPerKm * 0.6..referenceWhPerKm * 1.7
    val batteries get() = usableKwh * 0.5..grossKwh

    /** What is wrong with these values, for the user, or null. */
    fun problem(values: CarValues): String? = when {
        values.referenceWhPerKm?.let { it in references } == false -> "The consumption must be ${kwh(references.start)} to ${kwh(references.endInclusive)} kWh/100 km"
        values.usableKwh?.let { it in batteries } == false -> "The usable battery must be ${round(batteries.start)} to ${round(batteries.endInclusive)} kWh"
        values.chargeFactor?.let { it in CHARGE_FACTORS } == false -> "The charging speed must be 50 to 110% of the profile"
        else -> null
    }

    private fun kwh(whPerKm: Double) = round(whPerKm / 10)

    private fun round(value: Double) = (value * 10).toInt() / 10.0
}

/** For one plan. Null means the number of the car's profile. */
@Serializable
data class CarValues(
    /** At a steady 110 km/h, flat, 20 °C, no wind. */
    val referenceWhPerKm: Double? = null,
    val usableKwh: Double? = null,
    /** Times the power of the charge curve of the profile. */
    val chargeFactor: Double? = null,
)

/** What one drive says about the car, from the stretches where the car told its battery %. */
data class Lesson(
    val metres: Double = 0.0,
    /** Air drag and rolling, as the plan had them for this road at the real speed. */
    val modelWh: Double = 0.0,
    /** All energy that left the battery. */
    val usedWh: Double = 0.0,
    val hillWh: Double = 0.0,
    val heatWh: Double = 0.0,
    val points: Double = 0.0,
    val stretches: Int = 0,
    /** The part of [usedWh] and [points] that comes with measured power. */
    val meteredWh: Double = 0.0,
    val meteredPoints: Double = 0.0,
) {
    /** How much more than the plan the car needs for driving. */
    val factor get() = (usedWh - hillWh - heatWh) / max(modelWh, 1.0)

    operator fun plus(other: Lesson) = Lesson(
        metres + other.metres, modelWh + other.modelWh, usedWh + other.usedWh, hillWh + other.hillWh, heatWh + other.heatWh,
        points + other.points, stretches + other.stretches, meteredWh + other.meteredWh, meteredPoints + other.meteredPoints,
    )
}

@Serializable
data class Learned(
    val referenceWhPerKm: Double,
    /** Two out of three times the truth is within this share. */
    val spread: Double,
    val km: Double,
    val drives: Int,
    val sinceMs: Long,
    val lastMs: Long,
    /** Null when no drive had measured power. */
    val usableKwh: Double? = null,
    val usableSpread: Double = BATTERY_PRIOR,
    /** Whether [referenceWhPerKm] comes from measured power, so that the size of the battery is not in it. */
    val metered: Boolean = false,
    /** Before the last drive, so that the user can take it back. */
    val before: Learned? = null,
)

/** How fast the car charged, against the curve of its profile. The server learns it from charges with measured power. */
@Serializable
data class ChargeLearned(
    val factor: Double = 1.0,
    val spread: Double = CHARGE_PRIOR,
    val charges: Int = 0,
    val sinceMs: Long = 0,
    val lastMs: Long = 0,
    /** What the last charge showed, so that a faster curve needs two charges that agree. */
    val lastSeen: Double? = null,
)

/** The consumption and the battery of the user's car. The phone and the web page share them through the server. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class CarSettings(
    /** The consumption follows what the drives teach. Otherwise [referenceWhPerKm] counts. */
    val automatic: Boolean = true,
    /** The user's own number. Kept in automatic mode, but not used. */
    val referenceWhPerKm: Double? = null,
    /** The user's own number. It counts in both modes. */
    val usableKwh: Double? = null,
    val learned: Learned? = null,
    /** Counts in both modes, as the battery. Always on the wire: null is a reset, and an app that does not know the field leaves it out. */
    @EncodeDefault
    val charge: ChargeLearned? = null,
    /** When somebody or a drive changed it. The newest one wins. */
    val changedMs: Long = 0,
) {
    fun values() = CarValues(if (automatic) learned?.referenceWhPerKm else referenceWhPerKm, usableKwh ?: learned?.usableKwh?.takeIf { automatic }, charge?.factor?.takeIf { it != 1.0 })

    fun newer(other: CarSettings) = if (other.changedMs > changedMs) other else this

    /** Takes back the last drive. */
    fun undo(nowMs: Long) = copy(learned = learned?.before, changedMs = nowMs)

    fun forget(nowMs: Long) = copy(learned = null, changedMs = nowMs)

    fun forgetCharge(nowMs: Long) = copy(charge = null, changedMs = nowMs)

    /**
     * After a charge that went [seen] times as fast as the curve of the profile. A Kalman filter as for the consumption, at most 5% slower
     * a charge. Faster only by 2%, and only when the charge before was faster too, so that one wrong value never makes it faster.
     */
    fun learnCharge(seen: Double, nowMs: Long): CarSettings {
        val old = charge ?: ChargeLearned(sinceMs = nowMs)
        val gain = old.spread.pow(2) / (old.spread.pow(2) + CHARGE_DOUBT.pow(2))
        val alone = seen > old.factor && (old.lastSeen ?: 0.0) <= old.factor
        val step = if (alone) 0.0 else (gain * (seen / old.factor - 1)).coerceIn(-CHARGE_MOST_SLOWER, CHARGE_MOST_FASTER)
        val spread = if (alone) old.spread else max(CHARGE_SUREST, old.spread * sqrt(1 - gain))
        val factor = (old.factor * (1 + step)).coerceIn(CHARGE_FACTORS)
        return copy(charge = old.copy(factor = factor, spread = spread, charges = old.charges + 1, lastMs = nowMs, lastSeen = seen), changedMs = nowMs)
    }

    /**
     * After a real drive whose plan had [reference] and [batteryKwh]. The new number is between the old one and the one of the drive,
     * each by its share of the doubt (a Kalman filter), and moves by at most 5% a drive.
     */
    fun learn(lesson: Lesson, car: CarFacts, reference: Double, batteryKwh: Double, nowMs: Long): CarSettings {
        if (!automatic || lesson.metres < MIN_METRES || lesson.points < MIN_POINTS || lesson.modelWh <= 0) return this
        val old = learned ?: Learned(values().referenceWhPerKm ?: car.referenceWhPerKm, PRIOR, 0.0, 0, nowMs, nowMs)
        val metered = lesson.meteredPoints > lesson.points * 0.9
        val read = if (metered) METER_DOUBT * lesson.usedWh else POINTS_DOUBT / 100 * batteryKwh * 1000 * sqrt(2.0 * lesson.stretches)
        val doubt = sqrt(
            CONDITIONS.pow(2) + (read.pow(2) + (HEAT_DOUBT * lesson.heatWh).pow(2) + (HILL_DOUBT * abs(lesson.hillWh)).pow(2)) / lesson.modelWh.pow(2),
        )
        val gain = old.spread.pow(2) / (old.spread.pow(2) + doubt.pow(2))
        val seen = reference * lesson.factor
        val step = (gain * (seen / old.referenceWhPerKm - 1)).coerceIn(-MOST_PER_DRIVE, MOST_PER_DRIVE)
        val next = (old.referenceWhPerKm * (1 + step)).coerceIn(car.referenceWhPerKm * LEARNED_LOWEST, car.referenceWhPerKm * LEARNED_HIGHEST)

        var size = old.usableKwh
        var sizeSpread = old.usableSpread
        if (lesson.meteredPoints >= BATTERY_MIN_POINTS) {
            val from = size ?: usableKwh ?: car.usableKwh
            val sizeDoubt = sqrt((POINTS_DOUBT * sqrt(2.0 * lesson.stretches) / lesson.meteredPoints).pow(2) + METER_DOUBT.pow(2))
            val sizeGain = sizeSpread.pow(2) / (sizeSpread.pow(2) + sizeDoubt.pow(2))
            val found = lesson.meteredWh / lesson.meteredPoints / 10
            size = (from * (1 + (sizeGain * (found / from - 1)).coerceIn(-BATTERY_MOST_PER_DRIVE, BATTERY_MOST_PER_DRIVE))).coerceIn(car.batteries)
            sizeSpread = max(BATTERY_SUREST, sizeSpread * sqrt(1 - sizeGain))
        }
        return copy(
            learned = Learned(
                next, max(SUREST, old.spread * sqrt(1 - gain)), old.km + lesson.metres / 1000, old.drives + 1, old.sinceMs, nowMs, size, sizeSpread, metered,
                // One step back is enough, and the settings stay small.
                before = learned?.copy(before = null),
            ),
            changedMs = nowMs,
        )
    }

    /**
     * The user's own battery size, or null for the default. A drive without measured power knows only points, so what it taught
     * about the consumption was right for the old size and moves with it.
     */
    fun battery(kwh: Double?, car: CarFacts, nowMs: Long): CarSettings {
        val before = values().usableKwh ?: car.usableKwh
        val changed = copy(usableKwh = kwh, changedMs = nowMs)
        val after = changed.values().usableKwh ?: car.usableKwh
        val old = learned?.takeIf { !it.metered } ?: return changed
        val share = (1 - (old.spread / PRIOR).pow(2)).coerceIn(0.0, 1.0)
        return changed.copy(learned = old.copy(referenceWhPerKm = old.referenceWhPerKm * (1 + share * (after / before - 1)), before = null))
    }
}
