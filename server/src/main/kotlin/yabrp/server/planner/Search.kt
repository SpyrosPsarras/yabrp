package yabrp.server.planner

import yabrp.shared.plan.ChargeStops
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug

/** Battery % closer than this are the same. */
internal const val EPSILON = 1e-6

private const val CHARGE_STEP_PERCENT = 5

/** Network preferences multiply the charge time in the search, not in the plan. */
private const val PREFERRED_NETWORK = 0.8
private const val AVOIDED_NETWORK = 2.0

/** How the car charges at a charger. */
internal class Plugged(val charger: Charger, val plug: VehiclePlug, val powerKw: Double, val charging: Charging)

/** A place the plan can stop at. [index] is its point on the base road. */
internal class Node(
    val kind: StopKind,
    val name: String,
    val position: LatLon,
    val index: Int,
    val plugged: Plugged? = null,
    val detour: Detour = Detour.NONE,
)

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
    /** Replaces every minimum on the first leg. For a car that is already on its way with a low battery. */
    private val firstMinimum: Double? = null,
    private val leg: (Node, Node) -> Leg,
) {
    /** The best way to arrive at a node with this battery %, to the whole percent. */
    private class State(val node: Int, val battery: Double, val cost: Double, val before: State?, val chargedTo: Double?)

    private class Departure(val state: State, val battery: Double, val cost: Double, val chargedTo: Double?)

    private val chargeLevels = (CHARGE_STEP_PERCENT..100 step CHARGE_STEP_PERCENT).map { it.toDouble() }
        .filter { it < preferences.maxChargePercent } + preferences.maxChargePercent
    private val stopCost = preferences.stopOverheadMinutes * 60 + when (preferences.chargeStops) {
        ChargeStops.OPTIMAL -> 0
        ChargeStops.FEWER -> 15 * 60
        ChargeStops.FEWEST -> 45 * 60
    }
    private val networkFactor = nodes.map { node ->
        val network = node.plugged?.charger?.network
        fun Set<String>.has() = network != null && any { it.equals(network, ignoreCase = true) }
        when {
            preferences.avoidedNetworks.has() -> AVOIDED_NETWORK
            preferences.preferredNetworks.has() -> PREFERRED_NETWORK
            else -> 1.0
        }
    }

    fun passes(from: Node, walk: Walk, to: Node): Boolean {
        if (firstMinimum != null && from.kind == StopKind.ORIGIN) return walk.lowest >= firstMinimum - EPSILON
        val floor = preferences.minArrivalChargerPercent
        val arrival = if (to.kind == StopKind.DESTINATION) preferences.minArrivalDestinationPercent else floor
        return walk.lowest >= floor - EPSILON && walk.end >= arrival - EPSILON
    }

    fun best(allowed: (Charger) -> Boolean = { true }): Found {
        val states = Array(nodes.size) { arrayOfNulls<State>(101) }
        states[0][start.toInt()] = State(0, start, 0.0, null, null)
        for (from in nodes.indices) {
            val node = nodes[from]
            if (node.kind == StopKind.DESTINATION) break
            val departures = departures(from, states[from].filterNotNull()).sortedByDescending { it.battery }
            if (departures.isEmpty()) continue
            for (to in from + 1..nodes.lastIndex) {
                val target = nodes[to]
                val isCharger = target.kind == StopKind.CHARGER
                if (isCharger && !allowed(target.plugged!!.charger)) continue
                val leg = leg(node, target)
                for (departure in departures) {
                    val walk = leg.walk(departure.battery)
                    // With less battery it fails too.
                    if (!passes(node, walk, target)) break
                    val cost = departure.cost + leg.seconds
                    val bucket = (walk.end + EPSILON).toInt().coerceIn(0, 100)
                    val known = states[to][bucket]
                    if (known == null || cost < known.cost - EPSILON || cost < known.cost + EPSILON && walk.end > known.battery) {
                        states[to][bucket] = State(to, walk.end, cost, departure.state, departure.chargedTo)
                    }
                }
                // Never past a stop of the user.
                if (!isCharger) break
            }
        }
        states.last().filterNotNull().minByOrNull { it.cost }?.let { return Found(choice(it), null) }

        val furthest = states.indexOfLast { row -> row.any { it != null } }
        val reached = states[furthest].filterNotNull().maxBy { it.battery }
        return Found(
            choice(reached, goOn = true),
            nodes[furthest] to nodes.drop(furthest + 1).first { it.kind != StopKind.CHARGER || allowed(it.plugged!!.charger) },
        )
    }

    private fun departures(from: Int, arrivals: List<State>): List<Departure> {
        val plugged = nodes[from].plugged ?: return arrivals.map { Departure(it, it.battery, it.cost, null) }
        val charged = chargeLevels.mapNotNull { level ->
            arrivals.filter { it.battery < level - EPSILON }
                .map { Departure(it, level, it.cost + stopCost + plugged.charging.seconds(it.battery, level) * networkFactor[from], level) }
                .minByOrNull { it.cost }
        }
        if (nodes[from].kind == StopKind.CHARGER) return charged
        // The user wants to charge here, but the battery is already above the maximum.
        val full = preferences.maxChargePercent
        return charged + arrivals.filter { it.battery >= full - EPSILON }.map { Departure(it, it.battery, it.cost + stopCost, full) }
    }

    /** With [goOn], the car drives on past its reach: a full charge, then every stop that is left. */
    private fun choice(last: State, goOn: Boolean = false): Choice {
        val path = generateSequence(last) { it.before }.toList().asReversed()
        val rest = if (goOn) nodes.drop(last.node + 1).filter { it.kind != StopKind.CHARGER } else emptyList()
        fun full(node: Node) = node.plugged?.let { preferences.maxChargePercent }
        val chargeTo = path.drop(1).map { it.chargedTo } + (if (goOn) full(nodes[last.node]) else null) + rest.map(::full)
        return Choice(path.map { nodes[it.node] } + rest, chargeTo, last.cost)
    }

    /**
     * The next best choices, best first. A choice that only adds a stop to a better one is no alternative, so each has to
     * miss a charger of every better one. That gives the branches: the same search again, without one of those chargers.
     */
    fun alternatives(chosen: Choice, count: Int): List<Choice> {
        class Branch(val without: Set<String>, val choice: Choice)

        val accepted = mutableListOf(chosen)
        val tried = mutableSetOf<Set<String>>()
        val open = mutableListOf<Branch>()
        fun branch(without: Set<String>, choice: Choice) {
            for (id in choice.chargerIds) {
                val next = without + id
                if (!tried.add(next)) continue
                val found = best { it.id !in next }
                if (found.gap == null) open += Branch(next, found.choice)
            }
        }
        branch(emptySet(), chosen)
        while (accepted.size <= count) {
            val next = open.minByOrNull { it.choice.cost } ?: break
            open -= next
            if (accepted.none { next.choice.chargerIds.containsAll(it.chargerIds) }) accepted += next.choice
            branch(next.without, next.choice)
        }
        return accepted.drop(1)
    }
}
