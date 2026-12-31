package yabrp.android.drive

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.TrafficStats
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.health.SystemHealthManager
import android.os.health.UidHealthStats
import android.os.Vibrator
import android.provider.Settings
import android.view.PixelCopy
import android.view.Window
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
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
import yabrp.android.MainActivity
import yabrp.android.MapFrames
import yabrp.android.MapThrift
import yabrp.android.R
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

/** The whole minutes that are left of [ms], at least 1 while anything is left: "1 min left" until the end. */
fun minutesLeft(ms: Long) = ((ms + 59_999) / 60_000).coerceAtLeast(if (ms > 0) 1 else 0)

/**
 * What made the battery counter of a part more than yabrp, as far as an app can see it: a charger, a screen or an app in front that the
 * part did not want, sound that plays, and other apps on the network. Other apps' CPU is hidden from an app.
 */
fun disturbed(wants: String, plugged: Boolean, screenOnShare: Double, shownShare: Double, audioShare: Double, othersBytes: Long): List<String> = buildList {
    if (plugged) add("plugged in")
    val screenOn = "screen on" in wants
    if (screenOn && screenOnShare < 0.95) add("screen off for a while")
    if (!screenOn && screenOnShare > 0.05) add("screen on for a while")
    if ("yabrp shown" in wants && shownShare < 0.95) add("another app in front for a while")
    if ("yabrp not shown" in wants && shownShare > 0.05) add("yabrp in front for a while")
    if (audioShare > 0.05) add("sound played")
    if (othersBytes > OTHERS_BYTES) add("other apps used ${othersBytes / 1000} KB of network")
}

/**
 * The comparison per setting: the minutes of each setting added up, then how far "as now" and "as now again" lie apart, which is the
 * noise of this run. A difference between two settings smaller than that says nothing.
 */
internal fun compareSummary(slices: List<Pair<String, DoubleArray>>): String = buildString {
    val columns = listOf("minutes", "charge_used_mAh", "android_cpu_mAh", "android_mobile_mAh", "bytes", "app_cpu_s", "map_frames")
    appendLine("# per setting, the minutes of each added up. The bytes say little here: the map loads its tiles some minutes ahead, also for the next setting.")
    appendLine("setting,slices," + columns.joinToString(","))
    val sums = slices.groupBy({ it.first }, { it.second }).mapValues { (_, rows) -> rows.size to DoubleArray(columns.size) { i -> rows.sumOf { it[i] } } }
    for ((name, sum) in sums) appendLine("$name,${sum.first}," + sum.second.joinToString(",") { "%.2f".format(it) })
    val a = sums["as now"]?.second
    val b = sums["as now again"]?.second
    if (a != null && b != null) appendLine("noise: as now again against as now, per column," + columns.indices.drop(1).joinToString(",") { i ->
        // Per minute, because the two can have a few seconds more or less.
        val (x, y) = a[i] / a[0] to b[i] / b[0]
        if (x == 0.0 && y == 0.0) "${columns[i]} 0" else "${columns[i]} %+.0f%%".format((y - x) / maxOf(abs(x), abs(y)) * 100)
    })
}

/** Less than this of other apps on the network in a part is the phone's own background. */
private const val OTHERS_BYTES = 200_000L

/** One second of the standard drive of docs/measuring.md. [state] is a, b, c or d. */
data class DriveSecond(val t: Int, val lat: Double, val lon: Double, val kmh: Double, val state: String)

/** What covers the whole screen during a zero line: nothing but black, or a still picture of the drive. */
sealed interface Cover {
    data object Black : Cover
    data class Picture(val bitmap: Bitmap) : Cover

    /** The test is done: the result, until the user closes it. */
    data object Result : Cover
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
        val phoneRxBytes: Long, val phoneTxBytes: Long, val audio: Boolean, val health: Health?, val mapFrames: Long,
    )

    /** Android's own count for yabrp alone, from its battery statistics: estimated mA·ms of the CPU and the radios, GPS and wake lock time. */
    class Health(val cpuMams: Long, val mobileMams: Long, val wifiMams: Long, val gpsMs: Long, val wakelockMs: Long)

    class Part(val name: String, val wants: String, val readings: MutableList<Reading> = mutableListOf())

    /** What the page shows. Null before the first test. */
    val status = MutableStateFlow<String?>(null)
    val cover = MutableStateFlow<Cover?>(null)

    /** A line on the cover, so that a black page or a still picture does not look like a frozen app: "Measuring, 7 min left". */
    val coverNote = MutableStateFlow<String?>(null)
    val result = MutableStateFlow<String?>(null)
    val running get() = job?.isActive == true

    /** The window of the phone, for the picture of the drive. */
    var window: WeakReference<Window>? = null

    private val parts = mutableListOf<Part>()
    private var planId: String? = null
    private var job: Job? = null
    private val battery = app.getSystemService(BatteryManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private val audio = app.getSystemService(AudioManager::class.java)
    private val marker = app.getSharedPreferences("battery-test", Context.MODE_PRIVATE)

    init {
        // A test that had begun and never came to its end: Android or the user ended the app.
        val began = marker.getLong("began", 0)
        if (began > 0) {
            status.value = "The last test was ended before it was done, during \"${marker.getString("part", "")}\", ${(System.currentTimeMillis() - began) / 60_000} min after its start or less. Start it again."
            marker.edit().clear().apply()
        }
    }

    fun drive(): List<DriveSecond>? = runCatching {
        app.assets.open(DRIVE_FILE).bufferedReader().readLines().filter { !it.startsWith("#") && it.isNotBlank() }.map {
            val (t, lat, lon, kmh, state) = it.split(",")
            DriveSecond(t.toInt(), lat.toDouble(), lon.toDouble(), kmh.toDouble(), state)
        }
    }.getOrNull()

    private fun trip(): JsonObject = Json.parseToJsonElement(app.assets.open(DRIVE_FILE).bufferedReader().useLines { lines -> lines.first { it.startsWith("# trip ") }.removePrefix("# trip ") }).jsonObject

    fun start(zeroMinutes: Int, backgroundMinutes: Int) = launch { run(zeroMinutes * 60_000L, backgroundMinutes * 60_000L) }

    /**
     * The settings of [MapThrift] side by side in one run: the setting changes every minute for 16 minutes on the E6 at 84 to 113 km/h,
     * so that each one drives a bit of every part of the road. "As now" comes twice, and the two tell how large the noise is.
     */
    fun compare() = launch { runCompare() }

    private fun launch(test: suspend () -> Unit) {
        if (running) return
        parts.clear()
        result.value = null
        marker.edit().putLong("began", System.currentTimeMillis()).apply()
        job = scope.launch {
            var done = false
            try {
                test()
                status.value = "Done."
                done = true
            } catch (e: ServerException) {
                status.value = "Stopped: ${e.message}"
            } finally {
                cover.value = null
                coverNote.value = null
                if (driving.replaying) driving.end()
                // Also after a stop: the drive of the test is no drive of the user.
                planId?.let { id -> scope.launch { forget(id) } }
                planId = null
                result.value = report()
                marker.edit().clear().apply()
                notify(if (done) "Done. Open yabrp for the result." else null)
                if (done) cover.value = Cover.Result
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    private suspend fun runCompare() {
        val all = drive() ?: return run { status.value = "This build has no standard drive." }
        // A first minute as now that does not count: the start loads the map and the plan, whatever the setting. Then each round has every
        // setting once, and each setting has each place of a round once, because each minute of the road costs a little differently.
        val base = COMPARE.shuffled()
        val order = listOf(COMPARE.first()) + (0 until COMPARE_ROUNDS).flatMap { round -> base.indices.map { base[(it + round) % base.size] } }
        // The replay counts the seconds from its own start.
        val seconds = all.filter { it.t in COMPARE_FROM until COMPARE_FROM + order.size * COMPARE_S }.map { it.copy(t = it.t - COMPARE_FROM) }
        val before = MapThrift.lessData to MapThrift.calmFrames
        tell("The comparison runs for about ${order.size * COMPARE_S / 60 + 1} minutes. Keep yabrp on the screen and leave the phone lying still.")
        status.value = "Planning the standard drive."
        // No warning and no new plan on the way: they would cost more than any setting, at a minute of their own.
        val response = plan(seconds.first())
        planId = response.id
        var part: Part? = null
        var slice = -1
        try {
            driving.replay(response, seconds) { second ->
                val index = (second.t / COMPARE_S).coerceIn(0, order.lastIndex)
                val (name, less, calm) = order[index]
                if (index == slice) return@replay
                slice = index
                part?.let { it.readings += read(health = true); parts += it }
                MapThrift.lessData = less
                MapThrift.calmFrames = calm
                status.value = if (index == 0) "Starting, minute 1 of ${order.size}." else "Comparing: $name, minute ${index + 1} of ${order.size}."
                marker.edit().putString("part", name).apply()
                part = Part(if (index == 0) "start, not counted" else "compare: $name", "screen on, yabrp shown").also { it.readings += read(health = true) }
            }
            if (!driving.replaying) throw ServerException("NO_DRIVE", driving.live.state.value.message ?: "The drive did not start.")
            while (driving.replaying) {
                delay(SAMPLE_MS)
                part?.readings?.add(read())
            }
            part?.let { it.readings += read(health = true); parts += it }
            driving.end()
        } finally {
            MapThrift.lessData = before.first
            MapThrift.calmFrames = before.second
        }
        tell("The comparison is done. The result is on the screen.")
    }

    private suspend fun run(zeroMs: Long, backgroundMs: Long) {
        val seconds = drive() ?: return run { status.value = "This build has no standard drive." }
        tell("The test runs for about ${(2 * zeroMs + backgroundMs) / 60_000 + seconds.last().t / 60 + 1} minutes. Leave the phone lying still, and do what it says.")
        cover.value = Cover.Black
        measure(Part("zero: black page", "screen on, yabrp shown, black"), zeroMs)
        cover.value = null
        status.value = "Planning the standard drive."
        val response = plan()
        planId = response.id
        var picture: Bitmap? = null
        var part: Part? = null
        var stateNow = ""
        driving.replay(response, seconds) { second ->
            if (second.state == stateNow) return@replay
            part?.let { it.readings += read(health = true); parts += it }
            stateNow = second.state
            part = Part(NAMES[stateNow] ?: stateNow, WANTS[stateNow] ?: "").also { it.readings += read(health = true) }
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
        part?.let { it.readings += read(health = true); parts += it }
        driving.end()
        tell("The drive is over. Press the power button now, and leave the phone for ${backgroundMs / 60_000} minutes. Then open yabrp again.")
        val background = Part("e: no trip, yabrp in the background", "screen off, yabrp not shown")
        background.readings += read(health = true)
        val left = SystemClock.elapsedRealtime()
        // The app may not run at all now. The part ends when it shows again, after the time.
        var asked = false
        while (SystemClock.elapsedRealtime() - left < backgroundMs || !driving.shows) {
            delay(SAMPLE_MS)
            background.readings += read()
            if (!asked && SystemClock.elapsedRealtime() - left >= backgroundMs) {
                asked = true
                notify("The background part is over. Open yabrp now: the test goes on when it is on the screen.")
            }
        }
        background.readings += read(health = true)
        parts += background
        picture?.let { cover.value = Cover.Picture(it) }
        measure(Part(if (picture != null) "zero: still picture of the drive" else "zero: black page again, no picture", "screen on, yabrp shown, nothing moves"), zeroMs)
        cover.value = null
        tell("The test is done. The result is on the screen.")
    }

    private suspend fun measure(part: Part, ms: Long) {
        status.value = part.name
        marker.edit().putString("part", part.name).apply()
        part.readings += read(health = true)
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            minutesLeft(end - SystemClock.elapsedRealtime()).let { left -> "Measuring, $left min left. Do not touch the phone." }.let { if (it != coverNote.value) { coverNote.value = it; notify(it) } }
            delay(minOf(SAMPLE_MS, end - SystemClock.elapsedRealtime()).coerceAtLeast(1))
            part.readings += read()
        }
        coverNote.value = null
        part.readings += read(health = true)
        parts += part
    }

    /** The trip of the standard drive, or with [from] a trip from there to its destination with a full enough battery, without a stop. */
    private suspend fun plan(from: DriveSecond? = null) = app.model.state.value.let { state ->
        val trip = trip()
        val all = trip["stops"]!!.jsonArray.mapIndexed { i, it ->
            val stop = it.jsonObject
            Stop(stop["lat"]!!.jsonPrimitive.double, stop["lon"]!!.jsonPrimitive.double, stop["label"]!!.jsonPrimitive.content, chargeHere = "charger" in stop, chargeToPercent = stop["chargeTo"]?.jsonPrimitive?.int?.toDouble())
        }
        val stops = if (from == null) all else listOf(Stop(from.lat, from.lon, "Start"), all.last())
        val vehicle = state.vehicle?.id ?: throw ServerException("NO_CAR", "Choose a car first.")
        app.model.client().plan(PlanRequest(stops, if (from == null) trip["battery"]!!.jsonPrimitive.double else COMPARE_BATTERY, vehicle, preferences = state.wishes, car = state.carValues))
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

    /** What the test does or waits for, in the notification shade. Null takes it away. */
    private fun notify(text: String?) {
        val shade = NotificationManagerCompat.from(app)
        if (text == null) return shade.cancel(NOTE_ID)
        shade.createNotificationChannel(NotificationChannelCompat.Builder(NOTE_CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName("Battery test").build())
        val open = PendingIntent.getActivity(app, NOTE_ID, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val note = NotificationCompat.Builder(app, NOTE_CHANNEL).setSmallIcon(R.drawable.ic_zap).setContentTitle("Battery test").setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(open).setOnlyAlertOnce(true).setSilent(true).build()
        if (shade.areNotificationsEnabled()) try {
            shade.notify(NOTE_ID, note)
        } catch (_: SecurityException) {
            // No permission for notifications: the page and the voice still tell it.
        }
    }

    private fun tell(text: String) {
        status.value = text
        if (text.isEmpty()) return
        notify(text)
        app.getSystemService(Vibrator::class.java)?.let { if (Build.VERSION.SDK_INT >= 26) it.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400), -1)) else @Suppress("DEPRECATION") it.vibrate(800) }
        driving.speak(text)
    }

    /** Android's battery statistics of yabrp alone, at the start and end of each part: no permission is needed for the app's own UID. */
    private fun health(): Health? = runCatching {
        val stats = app.getSystemService(SystemHealthManager::class.java).takeMyUidSnapshot()
        fun measurement(key: Int) = if (stats.hasMeasurement(key)) stats.getMeasurement(key) else 0L
        fun timer(key: Int) = if (stats.hasTimer(key)) stats.getTimerTime(key) else 0L
        val wakelocks = if (stats.hasTimers(UidHealthStats.TIMERS_WAKELOCKS_PARTIAL)) stats.getTimers(UidHealthStats.TIMERS_WAKELOCKS_PARTIAL).values.sumOf { it.time } else 0L
        Health(measurement(UidHealthStats.MEASUREMENT_CPU_POWER_MAMS), measurement(UidHealthStats.MEASUREMENT_MOBILE_POWER_MAMS), measurement(UidHealthStats.MEASUREMENT_WIFI_POWER_MAMS), timer(UidHealthStats.TIMER_GPS_SENSOR), wakelocks)
    }.getOrNull()

    private fun read(health: Boolean = false): Reading {
        val sticky = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val uid = Process.myUid()
        return Reading(
            SystemClock.elapsedRealtime(), battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER), battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1, sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1,
            sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1, sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1,
            power.isInteractive, driving.shows, runCatching { Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS) }.getOrDefault(-1),
            TrafficStats.getUidRxBytes(uid), TrafficStats.getUidTxBytes(uid), Process.getElapsedCpuTime(),
            TrafficStats.getTotalRxBytes(), TrafficStats.getTotalTxBytes(), audio?.isMusicActive == true && !driving.speaking, if (health) health() else null, MapFrames.phone,
        )
    }

    /** The file to share: one line per part, and what the counter allows. No position, place or name. */
    fun report(): String = buildString {
        val all = parts.flatMap { it.readings }.zipWithNext().map { (a, b) -> abs(b.chargeUah - a.chargeUah) }.filter { it > 0 }
        val stepUah = all.minOrNull()
        appendLine("# yabrp battery test, docs/measuring.md")
        appendLine("# phone ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, app ${app.packageManager.getPackageInfo(app.packageName, 0).versionName}")
        appendLine("# smallest step of the charge counter seen: ${stepUah ?: "none"} µAh")
        appendLine("# charge_used_mAh is the whole phone. android_* is Android's own estimate for yabrp alone, also with other apps open. disturbed says what an app can see of the rest.")
        appendLine("part,wants,minutes,charge_used_mAh,mA_from_counter,mA_mean_current_now,needed_minutes_for_5pct,screen_on_share,yabrp_shown_share,brightness,temp_start_C,temp_end_C,level_start,level_end,plugged,rx_bytes,tx_bytes,app_cpu_s," +
            "android_cpu_mAh,android_mobile_mAh,android_wifi_mAh,android_gps_s,android_wakelock_s,other_apps_bytes,disturbed,map_frames")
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
            val others = (last.phoneRxBytes - first.phoneRxBytes + last.phoneTxBytes - first.phoneTxBytes) - (last.rxBytes - first.rxBytes + last.txBytes - first.txBytes)
            appendLine(listOf(
                part.name, part.wants, "%.1f".format(hours * 60), "%.1f".format(usedMah), "%.0f".format(mA), "%.0f".format(meanNow), needed?.let { "%.0f".format(it) } ?: "",
                "%.2f".format(part.readings.count { it.screenOn } / n), "%.2f".format(part.readings.count { it.yabrpShows } / n), part.readings.map { it.brightness }.distinct().joinToString("/"),
                "%.1f".format(first.tempDeciC / 10.0), "%.1f".format(last.tempDeciC / 10.0), first.level, last.level, part.readings.maxOf { it.plugged },
                last.rxBytes - first.rxBytes, last.txBytes - first.txBytes, "%.1f".format((last.cpuMs - first.cpuMs) / 1000.0),
                *androidColumns(part.readings.firstNotNullOfOrNull { it.health }, part.readings.lastOrNull { it.health != null }?.health),
                others, disturbed(part.wants, part.readings.any { it.plugged > 0 }, part.readings.count { it.screenOn } / n, part.readings.count { it.yabrpShows } / n, part.readings.count { it.audio } / n, others).joinToString("; ").ifEmpty { "no" },
                last.mapFrames - first.mapFrames,
            ).joinToString(","))
        }
        val slices = parts.filter { it.name.startsWith("compare: ") && it.readings.size > 1 }.map { part ->
            val (a, b) = part.readings.first() to part.readings.last()
            val (ha, hb) = part.readings.firstNotNullOfOrNull { it.health } to part.readings.lastOrNull { it.health != null }?.health
            part.name.removePrefix("compare: ") to doubleArrayOf(
                (b.elapsedMs - a.elapsedMs) / 60_000.0, (a.chargeUah - b.chargeUah) / 1000.0, if (ha != null && hb != null) (hb.cpuMams - ha.cpuMams) / 3_600_000.0 else 0.0,
                if (ha != null && hb != null) (hb.mobileMams - ha.mobileMams) / 3_600_000.0 else 0.0, (b.rxBytes - a.rxBytes + b.txBytes - a.txBytes).toDouble(), (b.cpuMs - a.cpuMs) / 1000.0, (b.mapFrames - a.mapFrames).toDouble(),
            )
        }
        if (slices.isNotEmpty()) {
            appendLine()
            append(compareSummary(slices))
        }
    }

    /** Empty where the phone gives none. A mA·ms of 0 at both ends means that the phone does not estimate it. */
    private fun androidColumns(a: Health?, b: Health?): Array<String> {
        if (a == null || b == null || b === a) return Array(5) { "" }
        fun mah(from: Long, to: Long) = if (from == 0L && to == 0L) "" else "%.2f".format((to - from) / 3_600_000.0)
        return arrayOf(mah(a.cpuMams, b.cpuMams), mah(a.mobileMams, b.mobileMams), mah(a.wifiMams, b.wifiMams), "%.0f".format((b.gpsMs - a.gpsMs) / 1000.0), "%.1f".format((b.wakelockMs - a.wakelockMs) / 1000.0))
    }

    private companion object {
        /** The E6 after the charger of the standard drive, 98 to 113 km/h and no turn for 17 minutes. */
        const val COMPARE_FROM = 2_740
        const val COMPARE_BATTERY = 80.0
        const val COMPARE_S = 60
        const val COMPARE_ROUNDS = 4
        val COMPARE = listOf(Triple("as now", false, false), Triple("less data", true, false), Triple("less data, 20 frames on straight roads", true, true), Triple("as now again", false, false))
        const val NOTE_ID = 7301
        const val NOTE_CHANNEL = "battery-test"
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
