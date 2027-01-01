package yabrp.server.planner

import yabrp.shared.geo.distanceM
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.NearbyCharger
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.StayCharge
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehicleProfile
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** A shorter stay leaves too little time between the walks. AC then adds a few percent, and the bother is the same. */
internal const val STAY_MIN_S = 20 * 60.0

/** A car that starts this close to the charger is there already, and perhaps in the middle of its charge. */
private const val HERE_S = 180.0

/** About 7 minutes on foot each way. The chargers of a big shopping centre are often this far from its entrance. */
internal const val NEAR_STOP_M = 600.0

/** On foot: about 80 m a minute, on ways 1.3 times as long as the straight line. */
private const val WALK_M_PER_S = 80 / 60.0
private const val WALK_FACTOR = 1.3

/** Walks this close are the same walk. Then more plugs and a slower charger win. */
private const val SAME_WALK_M = 100.0

/** Plugging in, paying, and moving the car. So a charge that saves nothing does not happen. */
private const val BOTHER_S = 60.0

/** Once the car charges, it may as well charge until the user comes back. Never enough to decide anything else. */
private const val CREDIT_S_PER_PERCENT = 0.1

/** For a driver who waits: a charger that gives much is worth some steps more. No car charges 1% in so few seconds, so nobody waits longer for it. */
private const val WAITING_CREDIT_S_PER_PERCENT = 5.0

/** Less is no charge, also for a user who chose the charger. */
private const val LEAST_PERCENT = 1.0

/** What the plan lists for the user to choose from. */
private const val SHOWN = 6

/** A charger near a stop of the user and the way of the car from the stop to it. */
internal class NearCharger(val plugged: Plugged, val metres: Double, val detour: Detour) {
    /** One way. */
    val walkSeconds get() = metres * WALK_FACTOR / WALK_M_PER_S

    fun forUser() = NearbyCharger(plugged.forUser(), metres.roundToInt())
}

/** A way to leave a stop of the user after charging near it. [left] is when the car is back at the stop, in seconds from the start. */
internal class StayOption(val level: Double, val battery: Double, val left: Double, val cost: Double, val twin: Node)

/**
 * Charging during a stay at a stop of the user, at a charger a short walk away. [usable] are in the order of design: a short walk,
 * more plugs, a slower charger. [forced] when the user chose one or always wants to charge: then the car charges there whenever it can.
 * With [always] a short stay gets as long as the charge. [here] when the car of a running trip is at the stop.
 */
internal class StayCharging(val shown: List<NearCharger>, private var usable: List<NearCharger>, forced: Boolean, private var always: Boolean, private val batteryWh: Double, private val here: Boolean) {
    var forced = forced
        private set
    private val twins = HashMap<NearCharger, Node>()

    /** What is left of a charge that the driver waits for. It began before this plan, with the walks in it. */
    private fun rest(place: Node) = place.staySeconds.takeIf { here && always && it > 0 && it < STAY_MIN_S }

    /** The stop at the charger, with the user's name and wishes. The stay grows by the walk both ways. */
    fun twin(place: Node, near: NearCharger) = twins.getOrPut(near) {
        Node(
            StopKind.STOP, place.name, near.plugged.charger.position, place.index, near.plugged, near.detour, place.minArrival,
            staySeconds = rest(place) ?: (place.staySeconds + 2 * near.walkSeconds),
            leaveSeconds = if (place.leaveSeconds > 0) place.leaveSeconds + near.walkSeconds else 0.0,
            stay = this, during = near,
        )
    }

    /** What [find] finds when the user always charges here. Null when he does already, or when he does not want to. */
    suspend fun <T> ifAlways(find: suspend () -> T): T? {
        if (forced || usable.isEmpty()) return null
        forced = true
        always = true
        try {
            return find()
        } finally {
            forced = false
            always = false
        }
    }

    /** Alternatives charge at the charger of the plan or not at all, so the stop does not jump. */
    fun keep(near: NearCharger) {
        usable = listOf(near)
    }

    /**
     * For a car that arrives at [place] with [battery] at [arrived] and would leave at [left] without charging: each battery % it
     * can leave with, at the first charger that gets there. Nothing for a short stay or a battery that is full.
     */
    fun options(place: Node, battery: Double, arrived: Double, left: Double, floor: Double, levels: List<Double>): List<StayOption> {
        if (left - arrived < STAY_MIN_S - EPSILON) {
            if (always) return waiting(place, battery, arrived, floor, levels)
            if (!(forced && arrived < HERE_S)) return emptyList()
        }
        class Way(val twin: Node, val near: NearCharger, val atCharger: Double, val back: Double, val top: Double)
        val ways = usable.mapNotNull { near ->
            val atCharger = battery - near.detour.wh / batteryWh * 100
            // The car must arrive at the charger with the minimum too.
            if (atCharger < floor - EPSILON) return@mapNotNull null
            val twin = twin(place, near)
            val there = arrived + near.detour.seconds
            val leave = twin.leave(there, there)
            Way(twin, near, atCharger, leave + near.detour.seconds, near.plugged.charging.reach(atCharger, leave - there, levels.last()))
        }
        return (levels + ways.map { it.top }).distinct().mapNotNull { level ->
            val way = ways.firstOrNull { level >= it.atCharger + LEAST_PERCENT - EPSILON && level <= it.top + EPSILON } ?: return@mapNotNull null
            StayOption(level, level - way.near.detour.wh / batteryWh * 100, way.back, BOTHER_S - CREDIT_S_PER_PERCENT * level, way.twin)
        }
    }

    /**
     * The driver waits for the car, so each level comes from the charger that is done first. It charges for [STAY_MIN_S] at least, or until the
     * car is full, because he wants a charge and not a sign of one. A car that is there already has only the rest of that time left. How much more is worth it the search decides, as at a charger on the road.
     */
    private fun waiting(place: Node, battery: Double, arrived: Double, floor: Double, levels: List<Double>): List<StayOption> = usable.flatMap { near ->
        val atCharger = battery - near.detour.wh / batteryWh * 100
        if (atCharger < floor - EPSILON || atCharger + LEAST_PERCENT > levels.last() + EPSILON) return@flatMap emptyList()
        val twin = twin(place, near)
        val there = arrived + near.detour.seconds
        val least = minOf(rest(place) ?: STAY_MIN_S, near.plugged.charging.seconds(atCharger, levels.last()))
        val first = near.plugged.charging.reach(atCharger, least, levels.last())
        (levels.filter { it > first } + first).filter { it > atCharger }.map { level ->
            val left = twin.leave(there, there + near.plugged.charging.seconds(atCharger, level)) + near.detour.seconds
            StayOption(level, level - near.detour.wh / batteryWh * 100, left, BOTHER_S - WAITING_CREDIT_S_PER_PERCENT * level, twin)
        }
    }
}

/** The highest whole battery % that charging from [from] reaches in [seconds], at most [most]. [from] when it reaches none. */
private fun Charging.reach(from: Double, seconds: Double, most: Double): Double {
    if (seconds(from, most) <= seconds) return most
    var low = ceil(from).toInt()
    var high = floor(most).toInt()
    if (low > high || seconds(from, low.toDouble()) > seconds) return from
    while (low < high) {
        val middle = (low + high + 1) / 2
        if (seconds(from, middle.toDouble()) <= seconds) low = middle else high = middle - 1
    }
    return low.toDouble()
}

/**
 * The chargers within [NEAR_STOP_M] of [place] that the user's filters allow and whose power is known. Each kind of plug of a station
 * counts by itself, because a slow one leaves no finished car on a fast one. Null when there is none. [detour] is the way of the car
 * from the place to a charger so far away in a straight line.
 */
internal fun VehicleProfile.stayCharging(
    place: LatLon,
    wish: ChargeNear?,
    near: List<Charger>,
    preferences: Preferences,
    how: StayCharge = preferences.stayCharge,
    here: Boolean = false,
    detour: (LatLon, Double) -> Detour,
): StayCharging? {
    fun Set<String>.has(network: String?) = network != null && any { it.equals(network, ignoreCase = true) }
    val found = near.asSequence()
        .filter { it.id !in preferences.excludedChargers && !preferences.avoidedNetworks.has(it.network) }
        .map { it to distanceM(it.position, place) }
        .filter { (_, metres) -> metres <= NEAR_STOP_M }
        .flatMap { (charger, metres) ->
            charger.connectors.groupBy { it.plug }.values.mapNotNull { plug(charger.copy(connectors = it), preferences.minChargerKw, preferences.plugs) }
                .filter { (it.plugs ?: 1) >= preferences.minPlugs }
                .map { NearCharger(it, metres, detour(charger.position, metres)) }
        }
        .sortedWith(compareBy<NearCharger>({ floor(it.metres / SAME_WALK_M) }, { -(it.plugs ?: 1) }, { it.plugged.powerKw }, { it.metres }))
        .toList()
    if (found.isEmpty()) return null
    val usable = when {
        wish == null -> if (how == StayCharge.NEVER) emptyList() else found
        wish.chargerId == null -> emptyList()
        else -> found.filter { it.plugged.charger.id == wish.chargerId && (wish.plug == null || it.plugged.plug == wish.plug) }
            .sortedByDescending { it.plugged.powerKw }.take(1)
    }
    val always = how == StayCharge.ALWAYS && usable.isNotEmpty()
    return StayCharging(found.take(SHOWN), usable.take(SHOWN), forced = always || wish?.chargerId != null && usable.isNotEmpty(), always, batteryWh, here)
}

private val NearCharger.plugs get() = plugged.plugs
