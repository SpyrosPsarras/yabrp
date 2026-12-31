package yabrp.android.drive

import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.live.toLine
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

/** GPS in a car is right to about 10 m, and the line is the middle of a road that can be wide. A road beside the planned one is mostly further away. */
private const val ON_ROAD_M = 40.0

/** The place on the line comes from the same position, so the car is close to it, unless it turned round. */
private const val AROUND_M = 100.0

/** Further away than this from a camera, the next way past it is a new one, with a sound. */
private const val AGAIN_M = 2 * WARN_M

/** The cameras of the plan that the server sent, from the phone's own data, so a drive needs no network for them. One for all plans of a drive. Plain Kotlin. */
class CameraWatch {
    private var cameras = emptyList<SpeedCamera>()
    private var toLine: ((Double) -> Double)? = null
    private var line = emptyList<LatLon>()
    private var lineM = emptyList<Double>()

    /** By their places, because the same camera is at another metre of the next plan. */
    private val sounded = HashSet<LatLon>()

    /** Another plan of the same drive. Null at its end. */
    fun follow(plan: Plan?) {
        if (plan == null) sounded.clear()
        cameras = plan?.cameras.orEmpty()
        toLine = plan?.profile?.toLine()
        line = if (cameras.isEmpty()) emptyList() else decodePolyline(plan!!.polyline)
        lineM = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    }

    /** Null when no camera is near or the car is beside the planned road, and while a turn, a stop, a battery warning or a question is: those come first, never a camera. */
    fun at(state: DriveState, turn: NextTurn?): CameraAhead? {
        val place = state.position ?: return null
        sounded.removeAll { distanceM(it, place) > AGAIN_M }
        if (cameras.isEmpty()) return null
        val status = state.status ?: return null
        if (status.offRoute || state.asks || state.low != null || (state.ahead.firstOrNull()?.distanceM ?: Double.MAX_VALUE) < STOP_M) return null
        if (turn?.turn != null && turn.metres < TURN_M) return null
        val here = toLine?.invoke(status.distanceM) ?: return null
        if (!isOnRoad(place, here)) return null
        val camera = cameras.firstOrNull { it.lineM >= here } ?: return null
        val metres = camera.lineM - here
        return if (metres > WARN_M) null else CameraAhead(camera, metres, sounded.add(LatLon(camera.lat, camera.lon)))
    }

    /** The drive counts a car up to 1 km beside the road as on it. */
    private fun isOnRoad(place: LatLon, here: Double): Boolean {
        fun point(metres: Double) = lineM.binarySearch(metres).let { if (it >= 0) it else -it - 1 }.coerceIn(0, line.lastIndex)
        return line.nearest(place, (point(here - AROUND_M) - 1).coerceAtLeast(0), point(here + AROUND_M)).distanceM <= ON_ROAD_M
    }
}
