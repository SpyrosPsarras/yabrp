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

/** While the car itself says that it charges. It cannot drive then, and the charge stops need a position at least every minute (ChargeStops.kt). */
/** Faster than walking. */
private const val MOVES_KMH = 7f

internal const val CHARGING_EVERY_MS = 20_000L

/** A worse position can be on another road. */
private const val WORST_ACCURACY_M = 200f

/** The position during a trip, every 5 seconds, with its accuracy in metres when Android knows it. */
class Gps(private val context: Context, private val onFix: (LiveSample, Float?) -> Unit) {
    private val manager = context.getSystemService(LocationManager::class.java)
    private var listener: LocationListenerCompat? = null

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
        val new = LocationListenerCompat(::fix)
        listener = new
        val request = LocationRequestCompat.Builder(everyMs).setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY).setMinUpdateIntervalMillis(min(everyMs, 2_000)).build()
        LocationManagerCompat.requestLocationUpdates(manager, source, request, new, Looper.getMainLooper())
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
        fixAt = SystemClock.elapsedRealtime()
        // It moves, whatever the car said before.
        if (location.hasSpeed() && speedKmh > MOVES_KMH) charging(false)
        onFix(LiveSample(System.currentTimeMillis() / 1000.0, speed = speedKmh.toDouble().takeIf { location.hasSpeed() }, lat = location.latitude, lon = location.longitude, source = "obd"), if (location.hasAccuracy()) location.accuracy else null)
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        listener?.let { LocationManagerCompat.removeUpdates(manager, it) }
        listener = null
        everyMs = EVERY_MS
        fixAt = -100_000L
    }
}
