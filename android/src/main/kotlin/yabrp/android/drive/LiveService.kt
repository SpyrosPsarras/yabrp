package yabrp.android.drive

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.car.app.connection.CarConnection
import androidx.car.app.notification.CarAppExtender
import androidx.car.app.notification.CarNotificationManager
import androidx.car.app.notification.CarPendingIntent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import yabrp.android.CarService
import yabrp.android.MainActivity
import yabrp.android.R
import yabrp.android.TAG
import yabrp.android.percent
import yabrp.shared.api.LiveSample
import yabrp.shared.api.Notice
import yabrp.shared.api.NoticeKind
import kotlin.math.ceil
import kotlin.math.roundToInt

const val SHOW_DRIVE = "yabrp.SHOW_DRIVE"
private const val STOP = "yabrp.STOP"
private const val ONGOING = "drive"
private const val WARNINGS = "warnings"
private const val NEWS = "news"

/** Keeps yabrp alive with the screen off, while it reads the dongle or follows a trip (design 11.3). */
class LiveService : Service() {
    private val scope = MainScope()

    /** A car session binds it while the car shows yabrp, so that a drive may start it there (Android 14, while-in-use location). */
    override fun onBind(intent: Intent?): IBinder = Binder()

    /** Started, and not only bound. Then it stays when the car screen closes. */
    private var started = false

    private val screen = MutableStateFlow(true)
    private val car = MutableStateFlow(false)
    private val screenSwitch = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screen.value = intent.action == Intent.ACTION_SCREEN_ON
        }
    }
    private val carSwitch = Observer<Int> { car.value = it != CarConnection.CONNECTION_TYPE_NOT_CONNECTED }

    /** One, because each connection listens to the car by itself. */
    private val carType by lazy { CarConnection(this).type }

    override fun onCreate() {
        running = this
        screen.value = getSystemService(PowerManager::class.java)?.isInteractive != false
        ContextCompat.registerReceiver(this, screenSwitch, IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }, ContextCompat.RECEIVER_NOT_EXPORTED)
        carType.observeForever(carSwitch)
        scope.launch {
            // The ticks give an old charge value its age.
            val ticks = flow { while (true) { emit(Unit); delay(30_000) } }
            val drive = combine(driving.live.state, driving.dongle.sample, driving.turn, ticks) { state, sample, turn, _ -> Triple(state, sample, turn) }
            val readers = combine(screen, car, driving.phoneSeen) { screenOn, carOn, inFront -> Triple(screenOn, carOn, inFront) }
            var posted: Any? = null
            // Only what somebody can read. With yabrp in front or the screen off nobody reads it on the phone. Elsewhere on the phone the
            // metres to the turn count only in the steps of shadeMetres. A car shows only the turn, exactly.
            combine(drive, readers) { (state, sample, turn), (screenOn, carOn, inFront) ->
                val shade = if (screenOn && !inFront) ongoingText(state, sample, turn?.let { it.copy(metres = shadeMetres(it.metres)) }) else null
                val forCar = if (carOn) listOf(turn?.run { Triple(this.turn, noted(metres), noted(metres) <= NEAR_TURN_M) }) else null
                (shade to forCar).takeIf { shade != null || forCar != null }
            }
                .collect { seen ->
                    if (seen == null || seen == posted || types == 0) return@collect
                    posted = seen
                    posts++
                    NotificationManagerCompat.from(this@LiveService).notifyIfAllowed(ID, ongoing(this@LiveService))
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        started = true
        when {
            intent?.action == STOP -> if (driving.live.state.value.running) driving.end() else driving.dongle.stop()
            // Android started it again after it ended the app. The drive came back from its file, or there is none and it stops.
            intent == null -> driving.restarted()
            else -> show(types)
        }
        // Where Android allows it, a drive goes on with its voice and warnings after Android ended the app, without a tap.
        return if (types and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0) START_STICKY else START_NOT_STICKY
    }

    private fun show(types: Int) = ServiceCompat.startForeground(this, ID, ongoing(this), types)

    override fun onDestroy() {
        scope.cancel()
        unregisterReceiver(screenSwitch)
        carType.removeObserver(carSwitch)
        running = null
    }

    companion object {
        /** The Navigation SDK uses the same number, so the driver sees one notification. */
        const val ID = 1
        private var running: LiveService? = null
        private var types = 0

        /** The ongoing notification posted again, for the meter of debug builds (docs/measuring.md). Main thread only. */
        var posts = 0L

        /** Starts, changes or stops the service. False when Android does not allow it, because no yabrp screen is open. */
        fun run(context: Context, types: Int): Boolean {
            this.types = types
            if (types == 0) {
                // The car may still hold it, so it leaves the foreground by itself.
                running?.run { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE); started = false; stopSelf() }
                return true
            }
            return try {
                val bound = running
                if (bound == null) ContextCompat.startForegroundService(context, Intent(context, LiveService::class.java))
                else {
                    // First the foreground, which Android allows because the car bound it while it showed yabrp. Then started, so it stays.
                    bound.show(types)
                    if (!bound.started) context.startService(Intent(context, LiveService::class.java))
                }
                true
            } catch (e: RuntimeException) { // ForegroundServiceStartNotAllowedException, SecurityException
                Log.w(TAG, "The live service did not start: ${e.javaClass.simpleName}")
                false
            }
        }

        fun ongoing(context: Context): Notification {
            val state = context.driving.live.state.value
            val (title, text) = ongoingText(state, context.driving.dongle.sample.value, context.driving.turn.value)
            channels(context)
            val stop = PendingIntent.getService(context, 0, Intent(context, LiveService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
            return NotificationCompat.Builder(context, ONGOING).setSmallIcon(R.drawable.ic_navigate).setContentTitle(title).setContentText(text)
                .setContentIntent(openPhone(context)).setOngoing(true).setSilent(true).setShowWhen(false).setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(0, if (state.running) "End drive" else "Stop", stop).apply { ongoingPart(state)?.let { setProgress(100, it, false) } }
                .apply { context.driving.turn.value?.let { turn -> turnFor(context, this, turn) } }.build()
        }
    }
}

/** Few changes, because Android drops notifications that change many times a second. */
private fun noted(metres: Double) = (if (metres > 5_000) 1_000 else if (metres > 1_000) 100 else 50).let { (metres / it).toInt() * it }

/** The metres to the turn that are worth a new notification on the phone: each km, then 1 km, 500, 200 and 100 m. */
internal fun shadeMetres(metres: Double) = when {
    metres > 1_000 -> ceil(metres / 1_000) * 1_000
    else -> listOf(1_000.0, 500.0, 200.0, 100.0).last { metres <= it }
}

private fun far(metres: Double) = noted(metres).let { if (it >= 1_000) "%.1f km".format(java.util.Locale.ROOT, it / 1000.0) else "$it m" }

/** The next turn for the car, at the edge of its screen while another app is in front, and as a banner shortly before the turn (Google's rule NF-3). */
private fun turnFor(context: Context, builder: NotificationCompat.Builder, next: NextTurn) {
    val turn = next.turn ?: return
    val near = noted(next.metres) <= NEAR_TURN_M
    builder.setCategory(NotificationCompat.CATEGORY_NAVIGATION).extend(
        CarAppExtender.Builder().setContentTitle(far(next.metres)).setContentText(turn.text)
            .setLargeIcon(turnBitmap(turn, 128, android.graphics.Color.WHITE)).setSmallIcon(R.drawable.ic_navigate)
            .setImportance(if (near) NotificationManagerCompat.IMPORTANCE_HIGH else NotificationManagerCompat.IMPORTANCE_LOW)
            .setContentIntent(CarPendingIntent.getCarApp(context, LiveService.ID, Intent(Intent.ACTION_VIEW).setClassName(context, CarService::class.java.name), PendingIntent.FLAG_UPDATE_CURRENT)).build(),
    )
}

private const val NEAR_TURN_M = 300

/** How much of the trip is done, and at a charger how full the battery is, in percent. */
fun ongoingPart(state: DriveState): Int? {
    val status = state.status ?: return null
    val whole = state.plan?.plan?.stops?.sumOf { it.distanceM } ?: return null
    return (if (state.atCharger) status.batteryPercent else status.distanceM / whole.coerceAtLeast(1.0) * 100).roundToInt().coerceIn(0, 100)
}

/** The next turn comes first, because the driver reads it here when another app is in front. During a charge "72% · 38 kW · 18 min" does. */
fun ongoingText(state: DriveState, sample: LiveSample?, turn: NextTurn? = null, nowS: Double = System.currentTimeMillis() / 1000.0): Pair<String, String> {
    val charge = chargeLine(sample, nowS, state.takeIf { it.charging }?.chargeMinutesLeft())
    if (!state.running) return (charge ?: sample?.soc?.let { "Battery ${percent(it)}, live" } ?: "Reading the battery") to "yabrp reads the car while it is on"
    val facts = facts(state)
    val demo = if (state.demo) "Demo. " else ""
    val battery = "Battery ${facts.battery}, ${facts.source}"
    val next = listOf(facts.next, facts.distance, facts.arrival).filter { it != "" }.joinToString(", ")
    if (charge != null && state.atCharger) return "$demo$charge" to next
    val way = turn?.turn?.takeUnless { state.atPort || state.atCharger || state.arrived }?.let { "${far(turn.metres)}: ${it.text}" } ?: return "$demo$battery" to next
    return "$demo$way" to "Battery ${facts.battery}. $next"
}

private fun channels(context: Context) = NotificationManagerCompat.from(context).createNotificationChannelsCompat(
    listOf(
        NotificationChannelCompat.Builder(ONGOING, NotificationManagerCompat.IMPORTANCE_LOW).setName("Drive and live battery").build(),
        NotificationChannelCompat.Builder(WARNINGS, NotificationManagerCompat.IMPORTANCE_HIGH).setName("Battery warnings").build(),
        NotificationChannelCompat.Builder(NEWS, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName("Trip news").build(),
    ),
)

private fun openPhone(context: Context) = PendingIntent.getActivity(
    context, 1, Intent(context, MainActivity::class.java).setAction(SHOW_DRIVE), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
)

private fun NotificationManagerCompat.notifyIfAllowed(id: Int, notification: Notification) {
    // Up to Android 12 the permission does not exist, and Android says yes.
    if (areNotificationsEnabled()) try {
        notify(id, notification)
    } catch (_: SecurityException) {
        // The user took the permission back just now.
    }
}

/** Short, because a banner cuts off long lines. */
fun headline(notice: Notice): String {
    val now = percent(notice.percent ?: 0.0)
    return when (notice.kind) {
        NoticeKind.LOW_ARRIVAL -> if (now == "0%") "Not enough battery" else "Arrive with only $now"
        NoticeKind.LOW_ON_THE_WAY -> "Down to $now on the way"
        NoticeKind.OFF_ROUTE -> "Off the planned road"
        NoticeKind.SURPLUS -> if (notice.canSkip) "You can skip a charge stop" else "More battery than planned"
    }
}

/** Warnings and news while another app is in front (design 5.7, rule 6). Each one shows once. */
class Notifier(private val context: Context) {
    private var warned: Notice? = null
    private var told = false
    private var level = 0

    fun show(state: DriveState, inFront: Boolean) {
        val notice = state.news
        if (notice == null || inFront) {
            if (warned != null) NotificationManagerCompat.from(context).cancel(WARNING_ID)
            // Seen on the screen, so it is no news later.
            warned = notice
            level = state.urgency?.level ?: 0
        } else if ((state.urgency?.level ?: 0) > level || warned.let { it == null || it.kind != notice.kind || it.stopIndex != notice.stopIndex || it.sinceUtc != notice.sinceUtc }) {
            warned = notice
            // The same warning may alert again when it gets more urgent.
            if ((state.urgency?.level ?: 0) > level) NotificationManagerCompat.from(context).cancel(WARNING_ID)
            level = state.urgency?.level ?: 0
            post(WARNING_ID, if (notice.kind == NoticeKind.SURPLUS) NEWS else WARNINGS, headline(notice), listOfNotNull(notice.text, state.urgency?.text).joinToString(" "))
        }
        if (!state.liveLost || inFront) {
            if (told) NotificationManagerCompat.from(context).cancel(LOST_ID)
            told = state.liveLost
        } else if (!told) {
            told = true
            post(LOST_ID, NEWS, "Live battery lost", "yabrp goes on with an estimate. Tap to try again.")
        }
    }

    /** One tap opens yabrp: a drive that Android did not let go on, or one that waits for a yes. Null takes it away. */
    fun reopen(title: String?, text: String = "", urgent: Boolean = true) =
        if (title == null) NotificationManagerCompat.from(context).cancel(REOPEN_ID) else post(REOPEN_ID, if (urgent) WARNINGS else NEWS, title, text)

    /** The car stands now, or the drive is over, and the dongle is still in the car. */
    fun unplug(now: Boolean) = if (now) post(DONGLE_ID, NEWS, UNPLUG_SHORT, UNPLUG) else NotificationManagerCompat.from(context).cancel(DONGLE_ID)

    private fun post(id: Int, channel: String, title: String, text: String) {
        channels(context)
        val urgent = channel == WARNINGS
        val car = CarPendingIntent.getCarApp(context, id, Intent(Intent.ACTION_VIEW).setClassName(context, CarService::class.java.name), PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_navigate).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(openPhone(context)).setAutoCancel(true).setOnlyAlertOnce(true)
            .setPriority(if (urgent) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .extend(CarAppExtender.Builder().setContentIntent(car).setImportance(if (urgent) NotificationManagerCompat.IMPORTANCE_HIGH else NotificationManagerCompat.IMPORTANCE_DEFAULT).build())
        if (NotificationManagerCompat.from(context).areNotificationsEnabled()) try {
            CarNotificationManager.from(context).notify(id, builder)
        } catch (_: SecurityException) {
            // The user took the permission back just now.
        }
    }

    private companion object {
        const val WARNING_ID = 2
        const val LOST_ID = 3
        const val DONGLE_ID = 4
        const val REOPEN_ID = 5
    }
}
