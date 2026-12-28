package yabrp.shared.live

import yabrp.shared.api.LiveSample
import yabrp.shared.car.Lesson

/** A dongle tells the power every 5 seconds. After a longer silence the energy in between is unknown. */
private const val POWER_GAP_S = 15.0

/**
 * Adds up what a drive says about the car itself. A stretch is a piece of driving between two battery values, without charging, standing
 * or silence in it. Unlike the trip correction it forgets nothing, because it is about the whole drive.
 */
internal class LessonBook(private val batteryWh: Double) {
    private var total = Lesson()
    private var stretch = Lesson()
    private var from: Double? = null

    /** Driven since the last battery value. */
    private var driven = Lesson()
    /** Until when the energy is known. */
    private var knownUntil = 0.0
    private var power: Double? = null
    private var energy = 0.0
    private var metered = false

    val lesson get() = total + stretch

    fun begin(percent: Double, utc: Double) {
        close()
        from = percent
        energy = 0.0
        knownUntil = utc
        metered = true
    }

    fun close() {
        total += stretch
        stretch = Lesson()
        driven = Lesson()
        from = null
    }

    fun power(sample: LiveSample, utc: Double) {
        val kw = sample.power ?: return
        val seconds = utc - knownUntil
        if (seconds <= POWER_GAP_S) energy += ((power ?: kw) + kw) / 2 * seconds / 3.6 else metered = false
        knownUntil = utc
        power = kw
    }

    /** The driver tells the battery himself. The first value begins the drive, and nothing else would. */
    fun type(percent: Double, metres: Double, modelWh: Double, hillWh: Double, heatWh: Double, utc: Double) =
        if (from == null) begin(percent, utc) else add(percent, metres, modelWh, hillWh, heatWh, utc)

    /** A drive on without a battery value at its end, in the numbers of the model. */
    fun drive(metres: Double, modelWh: Double, hillWh: Double, heatWh: Double) {
        driven = driven.run { copy(metres = this.metres + metres, modelWh = this.modelWh + modelWh, hillWh = this.hillWh + hillWh, heatWh = this.heatWh + heatWh) }
    }

    /** The drive since the last call, in the numbers of the model, and the battery at its end. */
    fun add(percent: Double, metres: Double, modelWh: Double, hillWh: Double, heatWh: Double, utc: Double) {
        val points = (from ?: return) - percent
        drive(metres, modelWh, hillWh, heatWh)
        val good = metered && utc - knownUntil <= POWER_GAP_S
        stretch = stretch.run {
            copy(
                metres = this.metres + driven.metres, modelWh = this.modelWh + driven.modelWh, hillWh = this.hillWh + driven.hillWh, heatWh = this.heatWh + driven.heatWh,
                usedWh = if (good) energy else points / 100 * batteryWh, points = points, stretches = 1,
                meteredWh = if (good) energy else 0.0, meteredPoints = if (good) points else 0.0,
            )
        }
        driven = Lesson()
    }
}
