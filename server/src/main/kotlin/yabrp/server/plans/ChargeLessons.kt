package yabrp.server.plans

import org.slf4j.LoggerFactory
import yabrp.server.planner.curve
import yabrp.server.planner.kwAt
import yabrp.server.vehicles.catalogue
import yabrp.shared.plan.VehicleProfile
import java.util.Locale
import kotlin.math.min

/** Above this the end of the curve depends on the charger and the car's own mood more than on the curve. */
private const val TOP_PERCENT = 80.0

/** A cold battery charges slower. The curve is that of a warm one. */
private const val WARM_C = 15.0
private const val SHORTEST_S = 300.0
private const val LONGEST_GAP_S = 180.0
private const val LEAST_POINTS = 3.0
private const val LEAST_KW = 5.0

/**
 * How many times as fast as the curve of [car] a DC charge was, from the measured power. Null for a charge that says too little: AC, short,
 * cold, without power, or with gaps. The car tells power out of its battery, so the curve, which is power from the charger, counts with its losses.
 */
fun chargeSeen(charge: List<Kept>, car: VehicleProfile): Double? {
    if (charge.any { it.dcfc != true } || charge.any { (it.battTemp ?: WARM_C) < WARM_C }) return null
    val used = charge.filter { it.power != null && it.soc != null && it.soc <= TOP_PERCENT }
    val curve = car.curve()
    var seconds = 0.0
    var realWh = 0.0
    var modelWh = 0.0
    for ((a, b) in used.zipWithNext()) {
        val dt = b.utc - a.utc
        if (dt <= 0 || dt > LONGEST_GAP_S) return null
        seconds += dt
        realWh += -(a.power!! + b.power!!) / 2 * dt / 3.6
        modelWh += min(car.dcKw, curve.kwAt((a.soc!! + b.soc!!) / 2)) * car.chargeEfficiency * dt / 3.6
    }
    val points = (used.lastOrNull()?.soc ?: 0.0) - (used.firstOrNull()?.soc ?: 0.0)
    if (seconds < SHORTEST_S || points < LEAST_POINTS || realWh / seconds * 3.6 < LEAST_KW || modelWh <= 0) return null
    return (realWh / modelWh).takeIf { it in 0.3..1.5 }
}

private val log = LoggerFactory.getLogger("yabrp.server.charging")

/** Teaches the settings of the car [vehicleId] what one [charge] showed. */
suspend fun learnCharge(charge: List<Kept>, vehicleId: String?, cars: CarSettingsStore, nowMs: Long) {
    val car = catalogue.find { it.id == vehicleId } ?: return
    val seen = chargeSeen(charge, car) ?: return log.info("charge of {} samples says too little", charge.size)
    val after = cars.put(car.id, cars.get(car.id).learnCharge(seen, nowMs))
    log.info("charge of {} samples went {} times the curve, the factor is now {}", charge.size, "%.3f".format(Locale.ROOT, seen), "%.3f".format(Locale.ROOT, after.charge?.factor ?: 1.0))
}
