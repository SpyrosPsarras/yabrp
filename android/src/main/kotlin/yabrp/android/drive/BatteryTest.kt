package yabrp.android.drive

import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.PixelCopy
import android.view.Window
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.android.App
import yabrp.android.ServerException
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.Stop
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * How long a part must last so that two runs can tell 5% apart: the counter can be off by one step at each end, and that must stay
 * below 2.5% of what the part uses. [stepUah] is the step of the counter, [mA] the current of the part.
 */
fun neededMinutes(stepUah: Long, mA: Double) = 2 * stepUah / 1000.0 / 0.025 / mA * 60

/** One second of the standard drive of docs/measuring.md. [state] is a, b, c or d. */
data class DriveSecond(val t: Int, val lat: Double, val lon: Double, val kmh: Double, val state: String)

/** What covers the whole screen during a zero line: nothing but black, or a still picture of the drive. */
sealed interface Cover {
    data object Black : Cover
    data class Picture(val bitmap: Bitmap) : Cover
}

/**
 * Debug builds only. The true battery use of docs/measuring.md, on a real phone without a charger: two zero lines, the standard
 * drive with its states, and the app in the background. It reads Android's battery counter at the start and end of each part and
 * every 10 seconds. The result has no position, place or name in it.
 */
class BatteryTest(private val app: App, private val driving: Driving, private val scope: CoroutineScope) {
    class Reading(
        val elapsedMs: Long, val chargeUah: Long, val currentUa: Long, val voltageMv: Int, val tempDeciC: Int, val level: Int, val plugged: Int,
        val screenOn: Boolean, val yabrpShows: Boolean, val brightness: Int, val rxBytes: Long, val txBytes: Long, val cpuMs: Long,
    )

    class Part(val name: String, val wants: String, val readings: MutableList<Reading> = mutableListOf())

    /** What the page shows. Null before the first test. */
    val status = MutableStateFlow<String?>(null)
    val cover = MutableStateFlow<Cover?>(null)
    val result = MutableStateFlow<String?>(null)
    val running get() = job?.isActive == true

    /** The window of the phone, for the picture of the drive. */
    var window: WeakReference<Window>? = null

    private val parts = mutableListOf<Part>()
    private var planId: String? = null
    private var job: Job? = null
    private val battery = app.getSystemService(BatteryManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)

    fun drive(): List<DriveSecond>? = runCatching {
        app.assets.open(DRIVE_FILE).bufferedReader().readLines().filter { !it.startsWith("#") && it.isNotBlank() }.map {
            val (t, lat, lon, kmh, state) = it.split(",")
            DriveSecond(t.toInt(), lat.toDouble(), lon.toDouble(), kmh.toDouble(), state)
        }
    }.getOrNull()

    private fun trip(): JsonObject = Json.parseToJsonElement(app.assets.open(DRIVE_FILE).bufferedReader().useLines { lines -> lines.first { it.startsWith("# trip ") }.removePrefix("# trip ") }).jsonObject

    fun start(zeroMinutes: Int, backgroundMinutes: Int) {
        if (running) return
        parts.clear()
        result.value = null
        job = scope.launch {
            try {
                run(zeroMinutes * 60_000L, backgroundMinutes * 60_000L)
                status.value = "Done."
            } catch (e: ServerException) {
                status.value = "Stopped: ${e.message}"
            } finally {
                cover.value = null
                if (driving.replaying) driving.end()
                // Also after a stop: the drive of the test is no drive of the user.
                planId?.let { id -> scope.launch { forget(id) } }
                planId = null
                result.value = report()
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    private suspend fun run(zeroMs: Long, backgroundMs: Long) {
        val seconds = drive() ?: return run { status.value = "This build has no standard drive." }
        tell("The test runs for about ${(2 * zeroMs + backgroundMs) / 60_000 + seconds.last().t / 60 + 1} minutes. Leave the phone lying still, and do what it says.")
        cover.value = Cover.Black
        measure(Part("zero: black page", "screen on, black"), zeroMs)
        cover.value = null
        status.value = "Planning the standard drive."
        val response = plan()
        planId = response.id
        var picture: Bitmap? = null
        var part: Part? = null
        var stateNow = ""
        driving.replay(response, seconds) { second ->
            if (second.state == stateNow) return@replay
            part?.let { it.readings += read(); parts += it }
            stateNow = second.state
            part = Part(NAMES[stateNow] ?: stateNow, WANTS[stateNow] ?: "").also { it.readings += read() }
            tell(SAY[stateNow] ?: "")
        }
        if (!driving.replaying) throw ServerException("NO_DRIVE", driving.live.state.value.message ?: "The drive did not start.")
        // A minute into the drive the map follows the car. That is the picture for the second zero line.
        val began = SystemClock.elapsedRealtime()
        while (driving.replaying) {
            delay(SAMPLE_MS)
            part?.readings?.add(read())
            if (picture == null && SystemClock.elapsedRealtime() - began > 60_000) picture = capture()
        }
        part?.let { it.readings += read(); parts += it }
        driving.end()
        tell("The drive is over. Press the power button now, and leave the phone for ${backgroundMs / 60_000} minutes. Then open yabrp again.")
        val background = Part("e: no trip, yabrp in the background", "screen off, yabrp not shown")
        background.readings += read()
        val left = SystemClock.elapsedRealtime()
        // The app may not run at all now. The part ends when it shows again, after the time.
        while (SystemClock.elapsedRealtime() - left < backgroundMs || !driving.shows) {
            delay(SAMPLE_MS)
            background.readings += read()
        }
        background.readings += read()
        parts += background
        picture?.let { cover.value = Cover.Picture(it) }
        measure(Part(if (picture != null) "zero: still picture of the drive" else "zero: black page again, no picture", "screen on, nothing moves"), zeroMs)
        cover.value = null
        tell("The test is done. Share the result from this page.")
    }

    private suspend fun measure(part: Part, ms: Long) {
        status.value = part.name
        part.readings += read()
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            delay(minOf(SAMPLE_MS, end - SystemClock.elapsedRealtime()).coerceAtLeast(1))
            part.readings += read()
        }
        parts += part
    }

    private suspend fun plan() = app.model.state.value.let { state ->
        val trip = trip()
        val stops = trip["stops"]!!.jsonArray.mapIndexed { i, it ->
            val stop = it.jsonObject
            Stop(stop["lat"]!!.jsonPrimitive.double, stop["lon"]!!.jsonPrimitive.double, stop["label"]!!.jsonPrimitive.content, chargeHere = "charger" in stop, chargeToPercent = stop["chargeTo"]?.jsonPrimitive?.int?.toDouble())
        }
        val vehicle = state.vehicle?.id ?: throw ServerException("NO_CAR", "Choose a car first.")
        app.model.client().plan(PlanRequest(stops, trip["battery"]!!.jsonPrimitive.double, vehicle, preferences = state.wishes, car = state.carValues))
    }

    /** The drive of the test is no drive of the user. The server keeps it under the ID of its first plan. */
    private suspend fun forget(planId: String) {
        runCatching { app.model.client().forgetDrive(planId) }
    }

    private suspend fun capture(): Bitmap? {
        val window = window?.get() ?: return null
        if (Build.VERSION.SDK_INT < 26 || !driving.shows || window.decorView.width == 0) return null
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        val ok = suspendCancellableCoroutine { done -> PixelCopy.request(window, bitmap, { done.resume(it == PixelCopy.SUCCESS) }, Handler(Looper.getMainLooper())) }
        return bitmap.takeIf { ok }
    }

    private fun tell(text: String) {
        status.value = text
        if (text.isEmpty()) return
        app.getSystemService(Vibrator::class.java)?.let { if (Build.VERSION.SDK_INT >= 26) it.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400), -1)) else @Suppress("DEPRECATION") it.vibrate(800) }
        driving.speak(text)
    }

    private fun read(): Reading {
        val sticky = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val uid = Process.myUid()
        return Reading(
            SystemClock.elapsedRealtime(), battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER), battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1, sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1,
            sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1, sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1,
            power.isInteractive, driving.shows, runCatching { Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS) }.getOrDefault(-1),
            TrafficStats.getUidRxBytes(uid), TrafficStats.getUidTxBytes(uid), Process.getElapsedCpuTime(),
        )
    }

    /** The file to share: one line per part, and what the counter allows. No position, place or name. */
    fun report(): String = buildString {
        val all = parts.flatMap { it.readings }.zipWithNext().map { (a, b) -> abs(b.chargeUah - a.chargeUah) }.filter { it > 0 }
        val stepUah = all.minOrNull()
        appendLine("# yabrp battery test, docs/measuring.md")
        appendLine("# phone ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, app ${app.packageManager.getPackageInfo(app.packageName, 0).versionName}")
        appendLine("# smallest step of the charge counter seen: ${stepUah ?: "none"} µAh")
        appendLine("part,wants,minutes,charge_used_mAh,mA_from_counter,mA_mean_current_now,needed_minutes_for_5pct,screen_on_share,yabrp_shown_share,brightness,temp_start_C,temp_end_C,level_start,level_end,plugged,rx_bytes,tx_bytes,app_cpu_s")
        for (part in parts) {
            val first = part.readings.firstOrNull() ?: continue
            val last = part.readings.last()
            val hours = (last.elapsedMs - first.elapsedMs) / 3_600_000.0
            val usedMah = (first.chargeUah - last.chargeUah) / 1000.0
            val mA = if (hours > 0) usedMah / hours else 0.0
            // Android gives the current in µA, negative while the battery gives power on most phones, and positive on some.
            val currents = part.readings.map { it.currentUa }
            val meanNow = currents.average().let { if (currents.count { it < 0 } > currents.size / 2) -it else it } / 1000
            val needed = if (stepUah != null && mA > 0) neededMinutes(stepUah, mA) else null
            val n = part.readings.size.toDouble()
            appendLine(listOf(
                part.name, part.wants, "%.1f".format(hours * 60), "%.1f".format(usedMah), "%.0f".format(mA), "%.0f".format(meanNow), needed?.let { "%.0f".format(it) } ?: "",
                "%.2f".format(part.readings.count { it.screenOn } / n), "%.2f".format(part.readings.count { it.yabrpShows } / n), part.readings.map { it.brightness }.distinct().joinToString("/"),
                "%.1f".format(first.tempDeciC / 10.0), "%.1f".format(last.tempDeciC / 10.0), first.level, last.level, part.readings.maxOf { it.plugged },
                last.rxBytes - first.rxBytes, last.txBytes - first.txBytes, "%.1f".format((last.cpuMs - first.cpuMs) / 1000.0),
            ).joinToString(","))
        }
    }

    private companion object {
        const val DRIVE_FILE = "standard-drive.csv"
        const val SAMPLE_MS = 10_000L
        val NAMES = mapOf("a" to "a: drive, yabrp in front", "b" to "b: drive, screen off", "c" to "c: drive, another app in front", "d" to "d: standing at the charger")
        val WANTS = mapOf("a" to "screen on, yabrp shown", "b" to "screen off", "c" to "screen on, yabrp not shown", "d" to "screen on, yabrp shown")
        val SAY = mapOf(
            "a" to "Keep yabrp on the screen.",
            "b" to "Press the power button now, so that the screen is off.",
            "d" to "Turn the screen on and show yabrp. The car stands at the charger.",
            "c" to "Open another app now, for example the clock, and leave it on the screen.",
        )
    }
}
