package yabrp.android.drive

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import yabrp.shared.api.LiveSample
import kotlin.math.min

internal const val EVERY_MS = 5_000L

/** The battery test plays its positions at this rate. */
const val GPS_EVERY_S = (EVERY_MS / 1000).toInt()

/** Faster than walking. */
private const val MOVES_KMH = 7f

/** While the car itself says that it charges. It cannot drive then, and the charge stops need a position at least every minute (ChargeStops.kt). */
internal const val CHARGING_EVERY_MS = 20_000L

/** While somebody sees the map, as Google Maps asks. */
private const val SEEN_MS = 1_000L

/** A position can come a bit early. */
private const val EARLY_MS = 500L

/** A position from GPS, with its speed and direction when GPS knows them, and how old it was when it came. Each object is one position. */
class Fix(val lat: Double, val lon: Double, val speedMps: Double? = null, val headingDeg: Double? = null, val ageMs: Long = 0)

/** A worse position can be on another road. */
private const val WORST_ACCURACY_M = 200f

/**
 * The position during a trip, every 5 seconds, with its accuracy in metres when Android knows it. While somebody sees the map, Android gives one
 * each second, and [onPlace] gets them all for the arrow on the map.
 */
class Gps(private val context: Context, private val onFix: (LiveSample, Float?) -> Unit) {
    private val manager = context.getSystemService(LocationManager::class.java)
    private var listener: LocationListenerCompat? = null
    private var source: String? = null
    private var seen = false
    private var sentAt = -100_000L

    /** Every position, also those between two of the trip. */
    var onPlace: (Fix) -> Unit = {}

    /** For the dongle's thread: the car moves, it stands still, or null when GPS is silent. */
    val moving: Boolean? get() = if (SystemClock.elapsedRealtime() - fixAt > 60_000) null else speedKmh > 5
    @Volatile private var speedKmh = 0f
    @Volatile private var fixAt = -100_000L

    /** The time between two positions now. */
    var everyMs = EVERY_MS
        private set

    @SuppressLint("MissingPermission") // The caller checks it
    fun start() {
        if (listener != null) return
        val providers = manager.allProviders
        val source = listOf("fused", LocationManager.GPS_PROVIDER).firstOrNull { it in providers } ?: return
        this.source = source
        val new = LocationListenerCompat(::fix)
        listener = new
        ask(new)
    }

    @SuppressLint("MissingPermission")
    private fun ask(to: LocationListenerCompat) {
        // A car that charges stands, so it needs no position each second, also when somebody sees the map.
        val every = if (everyMs == CHARGING_EVERY_MS || !seen) everyMs else SEEN_MS
        val request = LocationRequestCompat.Builder(every).setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY).setMinUpdateIntervalMillis(min(every, 2_000)).build()
        LocationManagerCompat.requestLocationUpdates(manager, source ?: return, request, to, Looper.getMainLooper())
    }

    /** Whether somebody sees the map, on the phone or in the car. Nobody needs a position each second then. */
    @SuppressLint("MissingPermission")
    fun seen(on: Boolean) {
        if (seen == on) return
        seen = on
        val now = listener ?: return
        LocationManagerCompat.removeUpdates(manager, now)
        ask(now)
    }

    /** A position every 20 s while the car charges, every 5 s otherwise. */
    fun charging(on: Boolean) {
        val every = if (on) CHARGING_EVERY_MS else EVERY_MS
        if (every == everyMs) return
        everyMs = every
        val running = listener ?: return
        LocationManagerCompat.removeUpdates(manager, running)
        listener = null
        start()
    }

    private fun fix(location: Location) {
        if (listener == null || location.hasAccuracy() && location.accuracy > WORST_ACCURACY_M) return
        speedKmh = location.speed * 3.6f
        val now = SystemClock.elapsedRealtime()
        fixAt = now
        // It moves, whatever the car said before.
        if (location.hasSpeed() && speedKmh > MOVES_KMH) charging(false)
        val age = if (location.elapsedRealtimeNanos > 0) now - location.elapsedRealtimeNanos / 1_000_000 else 0
        onPlace(Fix(location.latitude, location.longitude, location.speed.toDouble().takeIf { location.hasSpeed() }, location.bearing.toDouble().takeIf { location.hasBearing() }, age))
        // The trip, the turns and the server keep the rhythm that their rules were made for.
        if (now - sentAt < EVERY_MS - EARLY_MS) return
        sentAt = now
        onFix(LiveSample(System.currentTimeMillis() / 1000.0, speed = speedKmh.toDouble().takeIf { location.hasSpeed() }, lat = location.latitude, lon = location.longitude, source = "obd"), if (location.hasAccuracy()) location.accuracy else null)
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        listener?.let { LocationManagerCompat.removeUpdates(manager, it) }
        listener = null
        everyMs = EVERY_MS
        fixAt = -100_000L
        sentAt = -100_000L
    }
}
