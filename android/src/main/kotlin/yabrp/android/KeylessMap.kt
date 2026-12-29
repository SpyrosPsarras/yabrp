package yabrp.android

import android.content.Context
import android.graphics.Rect
import android.view.View
import yabrp.android.drive.Fix

/** PROTOTYPE. Which map the user wants. GOOGLE is the official one and needs a key. Without a key it is the sketch. */
enum class MapKind(val label: String) { GOOGLE("Google key"), WEB("Google website"), OSM("OpenStreetMap") }

/** The licence of the map data asks for it, on every map. */
const val OSM_CREDIT = "© OpenStreetMap contributors, OpenMapTiles, OpenFreeMap"

/** A map that needs no key, for the phone and the car. Pixels are those of [view]. */
interface KeylessMap {
    val view: View

    /** Gets a text when the map cannot show or needs the user, and null when it is fine. */
    var onNote: (String?) -> Unit
    var onTap: ((Int) -> Unit)?

    /** A long press on a place, with its latitude and longitude. */
    var onLongPress: ((Double, Double) -> Unit)?

    /** The user pulled the road from the first place to the second. Null when the road stays as it is. */
    var onDrag: ((Pair<Double, Double>, Pair<Double, Double>) -> Unit)?

    /** While it follows the car: north at the top, flat, with the car in the middle. Otherwise the map turns with the car. */
    var northUp: Boolean

    /** The speed in km/h and the metres to the next turn, for how close the map looks. */
    var pace: Pair<Double, Double?>?
        get() = null
        set(_) = Unit

    /** The user moved the map. */
    var onMove: () -> Unit

    fun show(scene: Scene, dark: Boolean)

    /** How much of each side something covers. */
    fun cover(sides: Rect)

    /** Shows all these places in the free part. */
    fun fit(points: List<Pair<Double, Double>>)
    fun car(position: Fix?, follow: Boolean)
    fun pan(dx: Float, dy: Float)
    fun zoom(factor: Float, x: Float, y: Float)

    /** A tap from the car, which sends no touches. */
    fun tap(x: Float, y: Float)

    /** Whether anybody can see it. A hidden map draws nothing and loads nothing, and comes back at the right place. */
    fun seen(on: Boolean)
    fun close()
}

/** The phone's map comes from here. Tests put their own in. */
@androidx.annotation.VisibleForTesting
internal var keylessMaps: (MapKind, Context, Float, Boolean) -> KeylessMap? = ::keylessMap

/** [info] is the (i) for the credits, which nobody can tap in a car. [density] is that of the screen, which in a car is not the one of the phone. */
fun keylessMap(kind: MapKind, context: Context, density: Float, info: Boolean = true): KeylessMap? = when (kind) {
    MapKind.GOOGLE -> null
    MapKind.WEB -> WebMap(context, density)
    MapKind.OSM -> LibreMap(context, density, info)
}
