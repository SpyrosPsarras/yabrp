package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import yabrp.android.ServerException
import yabrp.android.YabrpClient
import yabrp.android.problem
import yabrp.shared.api.LiveSample
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.Notice
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ReplanRequest
import yabrp.shared.geo.LatLon
import yabrp.shared.live.TripTracker
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop

private const val NO_GPS_S = 60
private const val LIVE_LOST_S = 600
private const val ARRIVED_M = 200.0
private const val END_AFTER_ARRIVAL_S = 1_800

data class DriveState(
    /** The plan that the car follows. Null without a trip. */
    val plan: PlanResponse? = null,
    val demo: Boolean = false,
    /** Null before the first position or battery value. */
    val status: LiveStatus? = null,
    val position: LatLon? = null,
    /** Why the next arrival is not as planned. */
    val reason: String? = null,
    /** The warning or the good news that the driver has not answered yet. */
    val notice: Notice? = null,
    /** What came out of a replan, or what to do without one. */
    val message: String? = null,
    val replanning: Boolean = false,
    val noGps: Boolean = false,
    /** The car has said nothing for 10 minutes, but did before. */
    val liveLost: Boolean = false,
    val arrived: Boolean = false,
    /** The last battery value came from the driver, not from the car. */
    val typed: Boolean = false,
) {
    val running get() = plan != null
}

/**
 * The trip on the phone (design 11.3 and 11.4). It gets positions and battery values, and works without a signal. It knows nothing
 * of Android. Use it from one thread.
 */
class LiveDrive(
    private val scope: CoroutineScope,
    private val client: () -> YabrpClient,
    private val vehicleId: () -> String?,
    /** A replan made a new plan. */
    private val onPlan: (PlanResponse) -> Unit,
    private val now: () -> Double = { System.currentTimeMillis() / 1000.0 },
) {
    private val mutable = MutableStateFlow(DriveState())
    val state: StateFlow<DriveState> = mutable

    private val outbox = Outbox()
    private var tracker: TripTracker? = null
    private var profile: EnergyProfile? = null
    private var profileVersion = 0
    private var forecast = ""
    private val ignored = mutableSetOf<Triple<NoticeKind, Int?, Double>>()
    private var time = 0.0
    private var fixTime = 0.0
    private var arrivedAt: Double? = null

    fun start(response: PlanResponse, demo: Boolean = false) {
        if (response.plan.profile == null || response.plan.status != PlanStatus.OK) {
            mutable.value = DriveState(message = "yabrp has no road for this plan, so it cannot follow it. Plan the trip again.")
            return
        }
        time = 0.0
        fixTime = now()
        follow(response)
        mutable.value = DriveState(response, demo)
    }

    private fun follow(response: PlanResponse) {
        tracker = TripTracker(response.plan)
        profile = response.plan.profile
        profileVersion = 0
        forecast = forecastChange(null, null)
        ignored.clear()
        arrivedAt = null
    }

    /** A drive that cannot start, with the reason. */
    fun refuse(reason: String) = mutable.update { if (it.running) it else DriveState(message = reason) }

    fun stop() {
        tracker = null
        mutable.value = DriveState()
    }

    /** A position, a battery value, or both. Without a trip it only goes to the server. */
    fun add(sample: LiveSample) {
        val state = state.value
        if (!state.demo) outbox.add(state.plan?.id, sample)
        val tracker = tracker ?: return
        if (!tracker.add(sample)) return
        time = sample.utc ?: time
        if (sample.soc != null) mutable.update { it.copy(typed = sample.source == "manual") }
        val (lat, lon) = sample.lat to sample.lon
        if (lat != null && lon != null) {
            fixTime = time
            mutable.update { it.copy(position = LatLon(lat, lon), noGps = false) }
        }
        refresh()
    }

    private fun refresh() {
        val status = tracker?.status() ?: return
        val open = status.notices.filter { it.key !in ignored }
        val last = status.stops.singleOrNull()
        if (last != null && last.distanceM < ARRIVED_M && arrivedAt == null) arrivedAt = status.utc
        mutable.update {
            it.copy(
                status = status,
                reason = status.why?.let { why -> reason(why, forecast) },
                // On a ferry nobody can do anything about it. It comes back after the port.
                notice = (open.firstOrNull { notice -> notice.kind != NoticeKind.SURPLUS } ?: open.firstOrNull()).takeIf { _ -> it.copy(status = status).atPort.not() },
                // The dongle is silent at a charger, because yabrp does not ask a car that charges, and on a ferry the car is off.
                liveLost = (status.batteryAgeS ?: 0) > LIVE_LOST_S && it.copy(status = status).run { !atCharger && !atPort && !typed },
                arrived = arrivedAt != null,
            )
        }
    }

    private val Notice.key get() = Triple(kind, stopIndex, sinceUtc)

    /** The driver has seen the warning. It comes back only after it ended and started again. */
    fun ignore() {
        state.value.notice?.let { ignored += it.key }
        refresh()
    }

    /** The driver read the battery on the dashboard. */
    fun type(percent: Int) {
        val state = state.value
        add(LiveSample(if (state.demo) time else now(), percent.toDouble(), lat = state.position?.lat, lon = state.position?.lon, source = "manual"))
    }

    fun clearMessage() = mutable.update { it.copy(message = null) }

    /** Call it every few seconds with the time now. */
    fun tick(utc: Double) {
        if (!state.value.running) return
        if (arrivedAt.let { it != null && utc - it > END_AFTER_ARRIVAL_S }) return stop()
        if (!state.value.demo) mutable.update { it.copy(noGps = utc - fixTime > NO_GPS_S && !it.atPort) }
    }

    fun replan() {
        val old = state.value
        val plan = old.plan ?: return
        val status = old.status
        val here = old.position
        if (old.replanning) return
        if (status == null || here == null) return mutable.update { it.copy(message = "No position yet, so there is nothing to plan from. Wait for GPS.") }
        mutable.update { it.copy(replanning = true, message = null) }
        scope.launch {
            val message = try {
                val response = plan(plan, status, here)
                val problem = problem(response.plan)
                when {
                    state.value.plan !== plan -> null // The trip ended while the server was thinking.
                    problem != null -> "${problem.second} The old plan stays."
                    else -> {
                        follow(response)
                        mutable.update { DriveState(response, it.demo, position = it.position, replanning = true, typed = it.typed) }
                        // The plan starts at this battery %. Only a value of the car may count as live.
                        tracker?.add(LiveSample(time, status.batteryPercent.takeIf { status.batteryLive }, lat = here.lat, lon = here.lon, source = if (old.typed) "manual" else null))
                        refresh()
                        onPlan(response)
                        "New plan. " + nextStop(response.plan) + response.plan.note?.takeIf { it != plan.plan.note }?.let { " $it." }.orEmpty()
                    }
                }
            } catch (e: ServerException) {
                if (e.code == "UNREACHABLE") offlineAdvice(plan.plan, status) else e.message
            }
            if (message != null) mutable.update { it.copy(message = message, replanning = false) }
        }
    }

    private suspend fun plan(old: PlanResponse, status: LiveStatus, here: LatLon): PlanResponse = try {
        client().replan(old.id, ReplanRequest(here.lat, here.lon, status.batteryPercent, status.correction, profileVersion, status.distanceM))
    } catch (e: ServerException) {
        // The server keeps plans in memory, so it forgets them when it restarts.
        val vehicle = vehicleId()
        if (e.code !in FORGOTTEN || vehicle == null) throw e
        val rest = old.plan.stops.withIndex().filter { (i, stop) -> stop.charger == null && status.stops.any { it.index == i && it.distanceM > ARRIVED_M } }
        client().plan(PlanRequest(listOf(Stop(here.lat, here.lon, "Your position")) + rest.map { (_, stop) -> Stop(stop.lat, stop.lon, stop.name) }, status.batteryPercent, vehicle))
    }

    /** Sends what waits. Call it every 30 seconds, and when a trip ends. */
    suspend fun flush() {
        val reply = outbox.send(client(), profileVersion) ?: return
        val new = reply.profile
        if (reply.planId != state.value.plan?.id || new == null) return
        forecast = forecastChange(profile, new)
        profile = new
        profileVersion = reply.profileVersion
        tracker?.use(new)
        refresh()
    }
}

val FORGOTTEN = setOf("NOT_FOUND", "NO_LIVE")
