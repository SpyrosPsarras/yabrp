package yabrp.server.planner

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import yabrp.shared.plan.ChargeStops
import yabrp.shared.plan.PlugsNow
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug
import kotlin.math.pow
import kotlin.time.TimeMark

/** Battery % closer than this are the same. */
internal const val EPSILON = 1e-6

private const val CHARGE_STEP_PERCENT = 5

/** By how many plans failed. From the last one on, a plan has to survive a charger on the wrong side of the motorway. */
private val RESERVE_PERCENT = listOf(0.0, 3.0, 15.0)
private const val DOUBT_SECONDS = 300.0

/** Network preferences multiply the charge time in the search, not in the plan. */
private const val PREFERRED_NETWORK = 0.8
private const val FAVORITE_NETWORK = 0.6

/** A favourite is also worth a detour of this many seconds. */
private const val FAVORITE_BONUS_S = 300.0
private const val AVOIDED_NETWORK = 2.0

/** An assumption, not a measurement: so often a plug is taken or broken. Replace it when drives tell how often that happens. */
private const val PLUG_TROUBLE = 0.1

/** What it costs then to find another charger and to get there. */
private const val TROUBLE_SECONDS = 1_800.0

/** Below this arrival another charger is hard to reach: at 10% the trouble counts twice. */
private const val FEW_PERCENT = 20.0

/** What the trouble with the plugs costs on average. A charger without a number of plugs counts as one with two. */
internal fun plugRisk(plugs: Int?) = PLUG_TROUBLE.pow((plugs ?: 2).coerceAtLeast(1)) * TROUBLE_SECONDS

/** With a single plug it counts more the emptier the car arrives. Two are hardly ever in trouble together. */
internal fun lowArrival(plugs: Int?, arrivalPercent: Double) = if (plugs == 1 && arrivalPercent < FEW_PERCENT) 1 + (FEW_PERCENT - arrivalPercent) / 10 else 1.0

/** How the car charges at a charger. */
internal class Plugged(val charger: Charger, val plug: VehiclePlug, val powerKw: Double, val charging: Charging, val powerKnown: Boolean = true) {
    val slow get() = plug == VehiclePlug.TYPE2

    /** Null when the source does not say. */
    val plugs = charger.connectors.filter { it.plug.name == plug.name }.mapNotNull { it.count }.takeIf { it.isNotEmpty() }?.sum()

    /** The plugs that charge the car as fast as this one. */
    val now = charger.connectors.find { it.plug.name == plug.name && it.powerKw == powerKw }?.now
}

/** Older news about free plugs do not change a plan. */
private const val NEWS_MS = 15 * 60_000

/** Who charges now is gone after about this time. */
private const val CHARGE_S = 3600.0
private const val ALL_BUSY_S = 900.0

/** A broken charger can be repaired, but not soon. */
private const val ALL_BROKEN_S = 1800.0
private const val REPAIR_S = 6 * 3600.0

/**
 * What it costs in seconds that no plug is free, for a car that is there in [seconds] from now. An estimate. It only decides between
 * chargers that are almost as good. The times of the plan do not have it.
 */
internal fun PlugsNow.wait(seconds: Double, nowMs: Long): Double = when {
    free > 0 || nowMs - atMs > NEWS_MS || seconds < 0 -> 0.0
    broken == known -> if (seconds < REPAIR_S) ALL_BROKEN_S else 0.0
    else -> ALL_BUSY_S * (1 - seconds / CHARGE_S).coerceAtLeast(0.0)
}

/** A place the plan can stop at. [index] is its point on the base road. */
internal class Node(
    val kind: StopKind,
    val name: String,
    val position: LatLon,
    val index: Int,
    val plugged: Plugged? = null,
    /** A guess, until the route source has told the real one. */
    var detour: Detour = Detour.NONE,
    /** What the user wants at this stop. Seconds count from the start of the trip. */
    val minArrival: Double? = null,
    var chargeTo: Double? = null,
    val staySeconds: Double = 0.0,
    val leaveSeconds: Double = 0.0,
    /** For a charger without a free plug, see [wait]. */
    val busySeconds: Double = 0.0,
    /** Where the part of the trip between two stops of the user begins, because a road can pass a charger there and back. */
    val section: Int = 0,
    /** Chargers a short walk from a stop of the user. */
    val stay: StayCharging? = null,
    /** The car charges here during the stay at a stop of the user, see [StayCharging.twin]. */
    val during: NearCharger? = null,
) {
    /** The straight line, before anybody asked for the road. */
    val guess = detour

    /** When the car leaves, if it arrives at [arrival] and could go on at [ready]. */
    fun leave(arrival: Double, ready: Double) = maxOf(ready, arrival + staySeconds, leaveSeconds)
}

/** The stops of a plan. [chargeTo] is null where the car does not charge. [cost] is in seconds, with the user's preferences. */
internal class Choice(val nodes: List<Node>, val chargeTo: List<Double?>, val cost: Double) {
    val chargerIds = nodes.filter { it.kind == StopKind.CHARGER }.map { it.plugged!!.charger.id }.toSet()
}

/** [gap] is null when the choice reaches the destination. Otherwise no node between these two is in reach. */
internal class Found(val choice: Choice, val gap: Pair<Node, Node>?)

/**
 * The shortest-time search of design 8.4 step 7. The [nodes] are sorted as the car passes them: the origin,
 * then for each section its chargers and the stop that ends it. So one pass in order finds the best time to every state.
 */
internal class Search(
    private val nodes: List<Node>,
    private val start: Double,
    private val preferences: Preferences,
    /** The last point of the road that the car gets to from a node with this battery %, without going below a floor. */
    private val reach: (Node, Double, Double) -> Int,
    /** Replaces every minimum on the first leg. For a car that is already on its way with a low battery. */
    private val firstMinimum: Double? = null,
    private val leg: (Node, Node) -> Leg,
) {
    /** The best way to arrive at a node with this battery %, to the whole percent. */
    private class State(val node: Int, val battery: Double, val cost: Double, val time: Double, val before: State?, val chargedTo: Double?, val via: Node?)

    /**
     * [time] is when the car leaves, in seconds from the start. The cost has the wishes of the user in it, the time has not.
     * [via] is where the car charged instead of the node.
     */
    private class Departure(val state: State, val battery: Double, val cost: Double, val time: Double, val chargedTo: Double?, val via: Node? = null)

    private val grid = (CHARGE_STEP_PERCENT..100 step CHARGE_STEP_PERCENT).map { it.toDouble() }
    private val chargeLevels = grid.filter { it < preferences.maxChargePercent } + preferences.maxChargePercent
    private val overhead = preferences.stopOverheadMinutes * 60

    /** What a stop costs in seconds, without the charging. */
    private val stopCost = overhead + when (preferences.chargeStops) {
        ChargeStops.OPTIMAL -> 0
        ChargeStops.FEWER -> 15 * 60
        ChargeStops.FEWEST -> 45 * 60
    }
    private val favorite = nodes.map { node -> preferences.favoriteNetworks.any { it.equals(node.plugged?.charger?.network, ignoreCase = true) } }
    private val networkFactor = nodes.mapIndexed { i, node ->
        val network = node.plugged?.charger?.network
        fun Set<String>.has() = network != null && any { it.equals(network, ignoreCase = true) }
        when {
            favorite[i] -> FAVORITE_NETWORK
            preferences.avoidedNetworks.has() -> AVOIDED_NETWORK
            preferences.preferredNetworks.has() -> PREFERRED_NETWORK
            else -> 1.0
        }
    }

    /** A stop can allow less than the rest of the trip. */
    private val lowestArrival = minOf(preferences.minArrivalChargerPercent, nodes.mapNotNull { it.minArrival }.minOrNull() ?: 100.0)

    fun passes(from: Node, walk: Walk, to: Node, reserve: Double = 0.0): Boolean {
        if (firstMinimum != null && from.kind == StopKind.ORIGIN) return walk.lowest >= firstMinimum - EPSILON
        val floor = preferences.minArrivalChargerPercent + reserve
        val arrival = to.minArrival?.plus(reserve) ?: if (to.kind == StopKind.DESTINATION) preferences.minArrivalDestinationPercent + reserve else floor
        return walk.lowest >= (if (to.minArrival == null) floor else minOf(floor, arrival)) - EPSILON && walk.end >= arrival - EPSILON
    }

    /** What a stop costs in the search, in seconds: the charging with the network preferences and the overhead. */
    fun stopCost(node: Node, chargeSeconds: Double, arrivalPercent: Double) = when {
        node.plugged == null -> 0.0
        node.during != null -> chargeSeconds
        else -> nodes.indexOf(node).let { stopCost(it, arrivalPercent) + chargeSeconds * networkFactor[it] }
    }

    /** Where the user wants to charge there is no other choice. */
    private val risk = DoubleArray(nodes.size) { i -> nodes[i].run { if (kind == StopKind.CHARGER && preferences.avoidSinglePlug) plugRisk(plugged!!.plugs) else 0.0 } }

    private fun stopCost(node: Int, arrivalPercent: Double) = nodes[node].busySeconds + risk[node] * lowArrival(nodes[node].plugged?.plugs, arrivalPercent) + if (favorite[node]) maxOf(0.0, stopCost - FAVORITE_BONUS_S) else stopCost

    /**
     * With [careful] above 0, after that many plans that failed on the real road, it keeps more in the battery on legs that are only
     * an estimate and prefers the checked ones. Else a long plan gets as many new surprises as the one before. [reserve] is that much, in points.
     */
    suspend fun best(careful: Int = 0, reserve: Double = RESERVE_PERCENT[minOf(careful, RESERVE_PERCENT.lastIndex)], allowed: (Plugged) -> Boolean = { true }): Found {
        val states = Array(nodes.size) { arrayOfNulls<State>(101) }
        states[0][start.toInt()] = State(0, start, 0.0, 0.0, null, null, null)
        for (from in nodes.indices) {
            currentCoroutineContext().ensureActive()
            val node = nodes[from]
            if (node.kind == StopKind.DESTINATION) break
            val departures = departures(from, states[from].filterNotNull()).sortedByDescending { it.battery }
            if (departures.isEmpty()) continue
            val floor = firstMinimum?.takeIf { node.kind == StopKind.ORIGIN } ?: lowestArrival
            val reach = reach(node, departures.first().battery, floor)
            for (to in from + 1..nodes.lastIndex) {
                val target = nodes[to]
                // The nodes are in the order of the road, so the car gets to none of the rest.
                if (target.index > reach) break
                val isCharger = target.kind == StopKind.CHARGER
                if (isCharger && !allowed(target.plugged!!)) continue
                val leg = leg(node, target)
                val spare = if (leg.measured) 0.0 else reserve
                val doubt = if (leg.measured) 0.0 else careful * DOUBT_SECONDS
                for (departure in departures) {
                    val walk = leg.walk(departure.battery)
                    // With less battery it fails too.
                    if (!passes(node, walk, target, spare)) break
                    val cost = departure.cost + leg.seconds + doubt
                    val bucket = (walk.end + EPSILON).toInt().coerceIn(0, 100)
                    val known = states[to][bucket]
                    if (known == null || cost < known.cost - EPSILON || cost < known.cost + EPSILON && walk.end > known.battery) {
                        states[to][bucket] = State(to, walk.end, cost, departure.time + leg.seconds, departure.state, departure.chargedTo, departure.via)
                    }
                }
                // Never past a stop of the user.
                if (!isCharger) break
            }
        }
        states.last().filterNotNull().minByOrNull { it.cost }?.let { return Found(choice(it), null) }

        val furthest = states.indexOfLast { row -> row.any { it != null } }
        val arrivals = states[furthest].filterNotNull()
        // Charging makes every arrival equal, so the fastest one has no stop for nothing.
        val reached = if (nodes[furthest].plugged == null) arrivals.maxBy { it.battery } else arrivals.minBy { it.cost }
        return Found(
            choice(reached, goOn = true),
            nodes[furthest] to nodes.drop(furthest + 1).first { it.kind != StopKind.CHARGER || allowed(it.plugged!!) },
        )
    }

    private fun departures(from: Int, arrivals: List<State>): List<Departure> {
        val node = nodes[from]
        val plugged = node.plugged ?: return node.stay?.let { stay(node, it, arrivals) } ?: arrivals.map { plain(node, it) }
        fun departure(state: State, level: Double): Departure {
            val charging = plugged.charging.seconds(state.battery, level)
            val ready = state.time + overhead + charging
            val left = node.leave(state.time, ready)
            return Departure(state, maxOf(level, state.battery), state.cost + stopCost(from, state.battery) + charging * networkFactor[from] + left - ready, left, level)
        }
        val charged = (node.chargeTo?.let(::listOf) ?: chargeLevels).mapNotNull { level ->
            arrivals.filter { it.battery < level - EPSILON }.map { departure(it, level) }.minByOrNull { it.cost }
        }
        if (node.kind == StopKind.CHARGER) return charged
        // The user wants to charge here, but the battery is already above the maximum.
        val full = node.chargeTo ?: preferences.maxChargePercent
        return charged + arrivals.filter { it.battery >= full - EPSILON }.map { departure(it, full) }
    }

    /** Charging near a stop of the user: the best way to leave with each battery %. A charger the user chose replaces the stop. */
    private fun stay(node: Node, stay: StayCharging, arrivals: List<State>): List<Departure> {
        val floor = node.minArrival ?: preferences.minArrivalChargerPercent
        // The limit of the stop can be above the one of the road, because the time there costs nothing.
        val levels = node.chargeTo?.let { most -> grid.filter { it < most } + most } ?: chargeLevels
        val charged = arrivals.flatMap { state ->
            stay.options(node, state.battery, state.time, node.leave(state.time, state.time), floor, levels)
                .map { Departure(state, it.battery, state.cost + it.left - state.time + it.cost, it.left, it.level, it.twin) }
        }
        val plain = arrivals.filter { state -> !stay.forced || charged.none { it.state === state } }.map { plain(node, it) }
        return plain + charged.groupBy { it.chargedTo }.values.map { same -> same.minBy { it.cost } }
    }

    private fun plain(node: Node, state: State): Departure {
        val left = node.leave(state.time, state.time)
        return Departure(state, state.battery, state.cost + left - state.time, left, null)
    }

    /** With [goOn], the car drives on past its reach: a full charge, then every stop that is left. */
    private fun choice(last: State, goOn: Boolean = false): Choice {
        val path = generateSequence(last) { it.before }.toList().asReversed()
        val rest = if (goOn) nodes.drop(last.node + 1).filter { it.kind != StopKind.CHARGER } else emptyList()
        fun full(node: Node) = node.plugged?.let { node.chargeTo ?: preferences.maxChargePercent }
        val chargeTo = path.drop(1).map { it.chargedTo } + (if (goOn) full(nodes[last.node]) else null) + rest.map(::full)
        return Choice(path.mapIndexed { i, state -> path.getOrNull(i + 1)?.via ?: nodes[state.node] } + rest, chargeTo, last.cost)
    }

    /**
     * The next best choices, best first. A choice that only adds a stop to a better one is no alternative, so each has to
     * miss a charger of every better one. That gives the branches: the same search again, without one of those chargers.
     * After [until] it looks no further and takes the best of what it has. A choice that is not [good] does not count.
     */
    suspend fun alternatives(
        chosen: Choice,
        count: Int,
        until: TimeMark,
        careful: Int,
        good: (Choice) -> Boolean,
        allowed: (Plugged) -> Boolean,
    ): List<Choice> {
        class Branch(val without: Set<String>, val choice: Choice)

        val accepted = mutableListOf<Choice>()
        val tried = mutableSetOf<Set<String>>()
        val open = mutableListOf<Branch>()
        suspend fun branch(without: Set<String>, choice: Choice) {
            for (id in choice.chargerIds) {
                if (until.hasPassedNow()) return
                val next = without + id
                if (!tried.add(next)) continue
                val found = best(careful) { allowed(it) && it.charger.id !in next }
                if (found.gap == null) open += Branch(next, found.choice)
            }
        }
        branch(emptySet(), chosen)
        while (accepted.size < count) {
            val next = open.minByOrNull { it.choice.cost } ?: break
            open -= next
            if (good(next.choice) && (accepted + chosen).none { next.choice.chargerIds.containsAll(it.chargerIds) }) accepted += next.choice
            branch(next.without, next.choice)
        }
        return accepted
    }
}
