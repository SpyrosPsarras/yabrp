package yabrp.android.drive

import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Plan
import yabrp.shared.plan.SpeedCamera

/** The fixed speed camera ahead, [metres] along the road. [sound] is true once for each camera. */
data class CameraAhead(val camera: SpeedCamera, val metres: Double, val sound: Boolean)

/** So far before a camera its sign and sound come. The server keeps cameras 3 km from a country without warnings, so the car is never there then. */
private const val WARN_M = 500.0

/** As long as the map shows the turn, the turn counts and the camera waits. */
private const val TURN_M = 1_500.0

/** As near as the card of the charger. */
private const val STOP_M = 1_000.0

/** The cameras of the [plan] that the server sent, from the phone's own data, so a drive needs no network for them. Plain Kotlin. */
class CameraWatch(private val plan: Plan) {
    /** The metres of the drawn line for one metre of the plan. */
    private val scale = decodePolyline(plan.polyline).zipWithNext(::distanceM).sum() / plan.stops.sumOf { it.distanceM }.coerceAtLeast(1.0)
    private val sounded = HashSet<SpeedCamera>()

    /** Null when no camera is near, and while a turn, a stop, a battery warning or a question is: those come first, never a camera. */
    fun at(state: DriveState, turn: NextTurn?): CameraAhead? {
        val status = state.status ?: return null
        if (status.offRoute || state.asks || state.low != null || (state.ahead.firstOrNull()?.distanceM ?: Double.MAX_VALUE) < STOP_M) return null
        if (turn?.turn != null && turn.metres < TURN_M) return null
        val here = status.distanceM * scale
        val camera = plan.cameras.firstOrNull { it.lineM >= here } ?: return null
        val metres = camera.lineM - here
        return if (metres > WARN_M) null else CameraAhead(camera, metres, sounded.add(camera))
    }
}
