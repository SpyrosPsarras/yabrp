package yabrp.android.drive

import android.app.Activity
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.SystemClock
import android.net.ConnectivityManager
import android.net.Network
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import yabrp.android.chargesNear
import yabrp.android.App
import yabrp.android.CarBattery
import yabrp.android.Guidance
import yabrp.android.ServerException
import yabrp.android.Sound
import yabrp.android.googleGuides
import yabrp.android.networkChanged
import yabrp.android.obd.Dongle
import yabrp.android.obd.DongleState
import yabrp.shared.api.ChargerSearch
import yabrp.shared.api.FoundCharger
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.PlanWhy
import yabrp.shared.api.Position
import yabrp.shared.api.RoadRequest
import yabrp.android.leavesMaps
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.Stop
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

val Context.driving get() = (applicationContext as App).driving

/** Samples go to the server this often. Each call wakes the radio of the phone (docs/measuring.md). */
internal const val FLUSH_MS = 30_000L

/** A value of the car that says it charges counts this long. */
private const val CHARGE_VALUE_S = 70.0

/** So long the screen stays on when the car stands. */
private const val SCREEN_MS = 10 * 60_000L

private const val ELSEWHERE_M = 5_000.0

private fun utc() = System.currentTimeMillis() / 1000.0

/** Joins the parts of a drive: GPS, dongle, trip, guidance, service and notifications. For the phone and the car. Main thread only. */
class Driving(private val app: App, private val scope: CoroutineScope) {
    val dongle = Dongle.of(app)
    val live = LiveDrive(scope, { app.model.client() }, { app.model.state.value.vehicle?.id }, ::newPlan, { app.model.state.value.run { wishes to carValues } }, { lesson, reference, battery -> app.model.learn(lesson, reference, battery) }, { app.model.state.value.autoReplan }, ::taken, Outbox(File(app.filesDir, "outbox")))
    private val gps = Gps(app) { sample, accuracyM ->
        // A battery test plays its own positions and keeps GPS on only for what it costs.
        if (replaying) return@Gps
        add(sample)
        if (oneMoreTry.now(dongle.state.value, sample, accuracyM)) dongle.retry()
    }
    private val notifier = Notifier(app)

    /** Every position of the car, for the arrow on the map. The trip gets one each 5 seconds. */
    val place = MutableStateFlow<Fix?>(null)

    /** For tests: the time between two positions now. */
    internal val gpsEveryMs get() = gps.everyMs

    /** PROTOTYPE. Turns without Google. Null when Google guides, or the plan has no turns. */
    val turn = MutableStateFlow<NextTurn?>(null)
    private var guide: TurnGuide? = null

    /** The fixed speed camera ahead, when the driver wants to know. Null when there is none, or something else comes first. */
    val camera = MutableStateFlow<CameraAhead?>(null)
    private val cameras = CameraWatch()

    /** yabrp gives turns now, without Google. The car has to know, because only one app may. */
    val guiding = MutableStateFlow(false)

    /** Another app gives the turns. The drive with its battery goes on. */
    val yielded = MutableStateFlow(false)

    /** The stops that Google Maps got from yabrp. Null when it did not get any. */
    val handed = MutableStateFlow<List<LatLon>?>(null)

    /** Google Maps got these [stops] and leads now. yabrp goes on with everything else. */
    fun handOver(stops: List<LatLon>) {
        handed.value = stops
        silence()
    }

    /** Something that the driver has to know and that is not about the trip. Null when all is well. */
    val trouble = MutableStateFlow<String?>(null)

    /** The car asked for a test drive, so the next drive is a simulated one (Google's rule NF-7). */
    var autoDrive = false

    /** Other roads to the next stop, as long as the fork is ahead. */
    val roads = MutableStateFlow<List<RoadAhead>>(emptyList())
    private var roadsAskedM = 0.0
    private var roadsFor: Pair<String, Int>? = null

    /** Asks once for each next stop, and again every 30 km. The free road server allows no more, and Google's costs money. */
    private fun lookForRoads(state: DriveState) {
        val status = state.status ?: return
        val here = state.position ?: return
        val plan = state.plan ?: return
        val next = state.ahead.firstOrNull() ?: return
        roads.update { all -> all.filter { status.distanceM < it.untilM } }
        val key = plan.id to next.index
        if (roadsFor == key && status.distanceM < roadsAskedM + 30_000 || next.distanceM < 15_000 || status.offRoute || state.atPort) return
        if (app.model.state.value.status?.sources.let { it == null || it == "google" }) return
        roadsFor = key
        roadsAskedM = status.distanceM
        roads.value = emptyList()
        val stop = plan.plan.stops[next.index]
        scope.launch {
            val reply = try {
                app.model.client().road(RoadRequest(listOf(Position(here.lat, here.lon), Position(stop.lat, stop.lon)), avoidFerries = app.model.state.value.wishes.avoidFerries, others = true))
            } catch (_: ServerException) {
                return@launch
            }
            // The driver needs a moment to choose, and the answer took one too.
            if (roadsFor == key) roads.value = reply.others.map { RoadAhead(it, reply.minutes, status.distanceM + it.forkM - 2_000) }.filter { it.untilM > status.distanceM + 1_000 }
        }
    }

    /** The phone has no internet. */
    val offline = MutableStateFlow(false)

    private val networks = MutableStateFlow(0)

    private fun watchNetwork() {
        val network = app.getSystemService(ConnectivityManager::class.java) ?: return
        offline.value = network.activeNetwork == null
        networkChanged(network.activeNetwork)
        network.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(it: Network) { offline.value = false; networkChanged(it); networks.update { n -> n + 1 } }
            override fun onLost(it: Network) { offline.value = true; networkChanged(null) }
        })
    }

    /** Somebody else drives, and the one with the phone says so. It counts until the drive ends. */
    val passenger = MutableStateFlow(false)

    /** The car moves and the phone may be in the hand of its driver: then there is only the drive, its sheet and the warnings. A demo moves no car. */
    val locked = combine(live.state, passenger) { state, passenger -> state.running && !state.demo && !state.arrived && !passenger && (state.speedKmh ?: 0.0) >= STANDS_KMH }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Somebody tried to leave the drive while the car moves. The sheet then says why it did not work. */
    val turnedAway = MutableStateFlow(false)

    /** What another app asked for while the car moves, in words, and what to do when it stands. */
    val waits = MutableStateFlow<String?>(null)
    private var later: (() -> Unit)? = null

    /** Does it now, or when the car stands. The newest one counts. */
    fun whenStanding(what: String, act: () -> Unit) {
        if (!locked.value) return act()
        later = act
        waits.value = what
    }

    /** Set it when the car stood at a charger of the plan and nobody told the battery since. The screens ask until [charged]. */
    val chargeQuestion = MutableStateFlow<ChargeQuestion?>(null)

    /**
     * The answer of the driver. Null: the car did not charge, so the battery stays as it is. The number is what the car had when it
     * left the charger. An answer can come much later, so what the car used since then goes off.
     */
    fun charged(percent: Int?) {
        val question = chargeQuestion.value ?: return
        chargeQuestion.value = null
        if (percent == null) return live.notCharged()
        // The tracker knows the road since the charger, also when the battery shown has been at 0% for a while.
        if (live.state.value.unseenCharge != null) return live.charged(percent)
        val now = live.state.value.status?.batteryPercent ?: return
        live.type((percent - (question.batteryPercent - now).coerceAtLeast(0.0)).roundToInt().coerceIn(0, 100))
    }

    /** Another navigation app took over: no turns, no voice and nothing for the car's own display. */
    fun yieldTurns() {
        if (guiding.value) silence()
    }

    private fun silence() {
        yielded.value = true
        guiding.value = false
        turn.value = null
        if (voiced) voice.stop()
    }

    fun takeTurns() {
        yielded.value = false
        handed.value = null
        guiding.value = guide != null && live.state.value.running
    }
    private var voiced = false
    private val voice by lazy { voiced = true; Voice(app) }

    private fun guide(response: PlanResponse) {
        guide = TurnGuide(response.plan).takeIf { it.hasTurns && !googleGuides(app.model.state.value.mapKey) }
        cameras.follow(response.plan)
        lost = 0
        if (guide == null) turn.value = null
        guiding.value = guide != null && !yielded.value
        // It needs a moment to start.
        voice
    }

    private fun add(sample: LiveSample) {
        live.add(sample)
        watchCameras()
        val (lat, lon) = (sample.lat ?: return) to (sample.lon ?: return)
        val now = live.state.value
        val stop = now.status?.chargeStop
        val (next, words) = guide?.at(LatLon(lat, lon), sample.utc ?: utc(), stop) ?: return
        turn.value = next.takeUnless { yielded.value }
        if (words != null) say(words)
        // A few fixes in a row, because one can be wrong. At a charger or a ferry port no road of the plan is close.
        lost = if (next.turn != null || now.run { atCharger || atPort || (ahead.firstOrNull()?.distanceM ?: 0.0) < 500 && goal() == null || (speedKmh ?: 0.0) < STANDS_KMH }) 0 else lost + 1
        if (lost >= 3) live.reroute(PlanWhy.BESIDE_ROAD)
        // The live drive asks for the way back by itself.
        val past = now.status?.pastChargeStop == true
        if (past && !toldPast) say("You passed the charger. Turn back when you can")
        toldPast = past
    }

    private var toldPast = false

    private fun watchCameras() {
        val ahead = if (app.model.state.value.speedCameras) cameras.at(live.state.value, turn.value) else null
        camera.value = ahead
        if (ahead?.sound == true && app.model.state.value.sound != Sound.OFF) beep?.startTone(ToneGenerator.TONE_PROP_BEEP, BEEP_MS)
    }

    /** One short tone, not the voice: quieter than a turn or a warning. Null when the phone has no sound for it, and then the drive goes on without. */
    private val beep by lazy { runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60) }.getOrNull() }

    private fun say(words: String) {
        if (!yielded.value && app.model.state.value.sound == Sound.ON) voice.say(words)
    }

    private fun taken(words: String) {
        if (app.model.state.value.sound != Sound.OFF) voice.say(words.replace("%", " percent"), warning = true)
    }

    /** Other chargers around one that is not there, or that does not work. */
    data class Elsewhere(val missing: PlanStop, /** Null while the server looks. */ val found: List<FoundCharger>? = null, val problem: String? = null)

    val elsewhere = MutableStateFlow<Elsewhere?>(null)

    fun notHere(stop: PlanStop) {
        val vehicle = app.model.state.value.vehicle?.id ?: return
        if (offline.value) {
            elsewhere.value = Elsewhere(stop, emptyList(), "Offline\nWithout a network yabrp cannot look for others.")
            return
        }
        elsewhere.value = Elsewhere(stop)
        scope.launch {
            // A bit slower is fine, but not a plug for the night.
            val least = ((stop.charger?.powerKw ?: 50.0) * 0.6).coerceIn(20.0, 100.0)
            val answer = try {
                val all = app.model.client().chargers(ChargerSearch(vehicle, encodePolyline(listOf(LatLon(stop.lat, stop.lon))), withinM = ELSEWHERE_M, minKw = least))
                val found = all.filter { it.charger.id != stop.charger?.id && it.charger.now?.let { plugs -> plugs.known > 0 && plugs.broken == plugs.known } != true }.sortedBy { it.besideM }.take(4)
                Elsewhere(stop, found, "There is no other fitting charger within ${(ELSEWHERE_M / 1_000).roundToInt()} km.".takeIf { found.isEmpty() })
            } catch (e: ServerException) {
                Elsewhere(stop, emptyList(), e.message)
            }
            if (elsewhere.value?.missing === stop) elsewhere.value = answer
        }
    }

    /** The driver looked at the others and keeps the charger of the plan. */
    fun stay() { elsewhere.value = null }

    fun goTo(found: FoundCharger) {
        val missing = elsewhere.value?.missing
        elsewhere.value = null
        // Near a place where the driver stays, the server only changes the charger when the walk is still short.
        val near = ChargeNear(found.charger.id, found.charger.plug).takeIf { missing?.chargesNear == true }
        live.goNow(Stop(found.lat, found.lon, found.charger.name, chargeHere = true, chargeNear = near), missing?.charger?.id)
    }

    /** Fixes in a row beside the road of the plan. */
    private var lost = 0

    private val recorder = DriveRecorder(System::currentTimeMillis)
    private var oneMoreTry = OneMoreTry()
    private var demo: Job? = null

    /** Only a tap stops the demo. */
    val paused = MutableStateFlow(false)

    /** The screen of the phone stays on during a drive, and may go dark when the car stands for long. */
    val screenOn = MutableStateFlow(false)

    /** The plan of the user. A replan in a demo replaces it only until the demo ends. */
    private var beforeDemo: PlanResponse? = null

    /** The plan that the running drive follows. The plan page can show another trip meanwhile, and the drive leaves that one alone. */
    private var driven: PlanResponse? = null
    private val onPlanPage get() = driven != null && app.model.state.value.plan?.id == driven?.id

    /** The yabrp screens that somebody can see now, on the phone and in the car. */
    private var visible = 0

    /** A demo drive exists only in builds for tests. */
    val canDemo = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /** A yabrp screen shows on the phone or in the car. */
    val shows get() = visible > 0

    /** yabrp is in front on the phone. */
    val phoneSeen = MutableStateFlow(false)

    /** Builds for tests: the true battery use of docs/measuring.md. */
    val batteryTest by lazy { BatteryTest(app, this, scope) }
    private var replay: Job? = null
    val replaying get() = replay?.isActive == true

    /** For the battery test: says [words] whatever the setting of the sound. */
    fun speak(words: String) = voice.say(words, warning = true)

    /** Only when yabrp has a voice already: asking must not start one. */
    val speaking get() = voiced && voice.speaking

    /**
     * Builds for tests: a real drive of [response], with samples to the server and GPS on, but the positions come from [seconds], at
     * the rate that the app asks GPS for. [each] hears of every second. The drive does not go into the user's drives.
     */
    fun replay(response: PlanResponse, seconds: List<DriveSecond>, each: (DriveSecond) -> Unit) {
        if (!canDemo) return
        begin(response, activity = null, guided = false)
        if (!live.state.value.running) return
        replay = scope.launch {
            val start = android.os.SystemClock.elapsedRealtime()
            for (second in seconds) {
                delay(start + second.t * 1000L - android.os.SystemClock.elapsedRealtime())
                each(second)
                if (second.t % GPS_EVERY_S == 0) add(LiveSample(utc(), speed = second.kmh, lat = second.lat, lon = second.lon, source = "obd"))
            }
        }
    }

    // ---- A drive that Android ended goes on

    private val keeper = DriveKeeper(app.filesDir)

    /** The drive that ran when Android ended the app, until it goes on or the driver says No. */
    private var kept = keeper.load()

    /** The destination of a kept drive that is too old to go on by itself. The phone asks, and [goOnWithKept] takes the answer. */
    val keptTo = MutableStateFlow<String?>(null)

    /** A young drive goes on by itself, where the car is now. Without the yes to the location there is none. */
    private fun resumeKept() {
        val (response, drive) = kept ?: return
        if (!app.mayFollow) return goOnWithKept(false)
        if (System.currentTimeMillis() - drive.atMs < GOES_ON_MS) goOnWithKept(true) else keptTo.value = response.plan.stops.last().name
    }

    /** A kept drive went on. The map says so for a moment, and needs no answer. */
    val wentOn = MutableStateFlow(false)

    /** The sign is on the screen now, and stays for 6 seconds. */
    fun sawWentOn() = scope.launch { delay(6_000); wentOn.value = false }

    fun goOnWithKept(yes: Boolean) {
        val (response, drive) = kept ?: return
        kept = null
        keptTo.value = null
        notifier.reopen(null)
        if (yes && app.mayFollow) begin(response, activity = null, kept = drive)
        wentOn.value = yes && live.state.value.running
        recorder.record = drive.record
        if (!live.state.value.running) {
            // What was driven still goes into the drives.
            recorder.finish()?.let(app.model::keepDrive)
            return keeper.forget()
        }
        drive.handed?.map { LatLon(it.lat, it.lon) }?.let(::handOver)
    }

    /** Android started the service again after it ended the app, and nobody may look. */
    internal fun restarted() {
        keepAlive(live.state.value.running, dongle.state.value == DongleState.Reading)
        keptTo.value?.let { notifier.reopen("Go on with the drive to $it?", "Tap to answer.", urgent = false) }
    }

    /** Written when the drive changes, at most every 10 seconds. A demo and a battery test are no drives of the car. */
    private fun keepDrive() = scope.launch {
        var savedAt = Long.MIN_VALUE / 2
        combine(live.state, handed, ::Pair).collectLatest { (state, stops) ->
            val plan = state.plan?.takeIf { !state.demo && replay == null }
            // A drive that ended never comes back. One that waits for the answer of the driver stays.
            if (plan == null) {
                if (kept == null) keeper.forget()
                return@collectLatest
            }
            // Before the first position the tracker knows nothing yet, and the drive that went on keeps its file.
            val status = state.status ?: return@collectLatest
            delay(savedAt + KEEP_EVERY_MS - android.os.SystemClock.elapsedRealtime())
            savedAt = android.os.SystemClock.elapsedRealtime()
            keeper.save(plan, KeptDrive(plan.id, System.currentTimeMillis(), state.passed, status.visits, status.correction, live.typedSample, stops?.map { Position(it.lat, it.lon) }, recorder.record))
        }
    }

    init {
        // A No that was saved before the app ended, or a permission taken back, comes before anything can be sent.
        if (!app.mayLocate) live.forgetPositions()
        watchNetwork()
        // A plan that waits for a pause goes out at once with the network back. LiveDrive.online is the one rule for it.
        scope.launch { networks.drop(1).collect { live.online() } }
        gps.onPlace = { place.value = it }
        dongle.movement = { gps.moving }
        scope.launch {
            // Null without a drive.
            combine(live.state, paused) { state, paused -> if (state.running) !paused && (state.speedKmh ?: 0.0) >= STANDS_KMH else null }.distinctUntilChanged().collectLatest { moves ->
                screenOn.value = moves != null
                if (moves != false) return@collectLatest
                delay(SCREEN_MS)
                screenOn.value = false
            }
        }
        scope.launch {
            dongle.sample.filterNotNull().collect { sample ->
                // Outside a drive the values only go to the server, and that needs the user's yes.
                if (live.state.value.running || app.model.state.value.location == true) live.add(sample)
                sample.soc?.let { app.model.carBattery(CarBattery(it, live = true, atMs = System.currentTimeMillis())) }
            }
        }
        scope.launch {
            live.state.collect { state ->
                notifier.show(state, visible > 0)
                recorder.add(state)
                lookForRoads(state)
                val status = state.status
                if (status?.batteryLive != true && !state.demo) app.model.carEstimate(status?.batteryPercent?.takeIf { state.running && !state.atCharger })
            }
        }
        scope.launch {
            live.state.map { it.urgency?.takeIf { now -> now.level > 0 } }.distinctUntilChanged { a, b -> a?.level == b?.level }.collect {
                if (it != null && app.model.state.value.sound != Sound.OFF) voice.say(it.text, warning = true)
            }
        }
        scope.launch {
            live.state.map { it.news }.distinctUntilChanged { a, b -> a?.kind == b?.kind && a?.stopIndex == b?.stopIndex && a?.sinceUtc == b?.sinceUtc }.collect {
                if (it != null && app.model.state.value.sound != Sound.OFF) voice.say(it.text.replace("%", " percent").removeSuffix(" Replan?"), warning = true)
            }
        }
        scope.launch {
            combine(live.state, handed) { state, stops -> state.running && stops != null && state.leavesMaps(stops) }.distinctUntilChanged().collect {
                if (it && app.model.state.value.sound != Sound.OFF) voice.say("The stops changed. Send them to Google Maps again", warning = true)
            }
        }
        scope.launch {
            // A battery value or a new plan ends the question.
            live.state.map { it.unseenCharge }.distinctUntilChanged().collect { index ->
                val state = live.state.value
                val stop = index?.let { state.plan?.plan?.stops?.getOrNull(it) }
                chargeQuestion.value = stop?.let { ChargeQuestion(it.name, state.status?.batteryPercent ?: 0.0, it.departurePercent ?: 80.0, near = state.unseenInstead) }
            }
        }
        scope.launch {
            locked.collect { still ->
                if (still) return@collect
                turnedAway.value = false
                waits.value = null
                later?.also { later = null }?.invoke()
            }
        }
        scope.launch {
            val stands = live.state.scan(Stand.NONE) { before, now -> if (now.stand == Stand.NONE && !now.demo && before != Stand.NONE) Stand.ENDED else now.stand }
            combine(stands, dongle.state, dongle.readWhileCharging, dongle.sample) { stand, state, always, sample ->
                // Before the first drive an older note still counts, for example when Android has ended the app at home.
                unplugs(state, always, readsCharge(state, sample), stand).takeIf { it || always || stand != Stand.NONE }
            }.distinctUntilChanged().collect { if (it != null) notifier.unplug(it && dongle.chosen != null) }
        }
        val trip = live.state.map { it.running }.distinctUntilChanged()
        scope.launch {
            trip.collectLatest { running ->
                if (!running) cleanUp()
                while (running) {
                    delay(5_000)
                    live.tick(utc())
                }
            }
        }
        scope.launch {
            // A car that charges cannot drive, so GPS may be slow until its next value: the dongle reads a charge every 30 s (DC) or 60 s (AC).
            combine(trip, dongle.sample) { running, sample -> sample?.takeIf { running && it.isCharging == 1 && (it.speed ?: 0.0) < 1 }?.let { (it.utc ?: 0.0) + CHARGE_VALUE_S - utc() } ?: 0.0 }
                .collectLatest { leftS ->
                    gps.charging(leftS > 0)
                    if (leftS <= 0) return@collectLatest
                    delay((leftS * 1000).toLong())
                    gps.charging(false)
                }
        }
        val reading = dongle.state.map { it == DongleState.Reading }.distinctUntilChanged()
        val busy = combine(trip, reading) { running, reads -> running to reads }.distinctUntilChanged()
        scope.launch {
            busy.collectLatest { (running, reads) ->
                keepAlive(running, reads)
                while (running || reads) {
                    delay(FLUSH_MS)
                    live.flush()
                }
                live.flush()
            }
        }
        scope.launch {
            // Without a position there is no drive, and nothing that yabrp knew of it may still leave the phone.
            app.model.state.map { it.location }.distinctUntilChanged().collect {
                if (it != false) return@collect
                live.forgetPositions()
                if (!live.state.value.running || live.state.value.demo) return@collect
                gps.stop()
                end()
            }
        }
        scope.launch {
            var guided = false
            Guidance.state.collect {
                // Guidance and trip end together. When Google fails, the battery goes on without turns.
                if (guided && !it.running && it.message == null) live.stop()
                guided = it.running
            }
        }
        keepDrive()
        resumeKept()
    }

    /** Android starts the service only while a yabrp screen shows on the phone, or from the car. Without it a drive stops when the phone sleeps. */
    private fun keepAlive(running: Boolean, reads: Boolean) {
        val types = (if (reads && dongle.mayConnect) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0) or
            (if (running && app.mayLocate) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        val alive = LiveService.run(app, types)
        // Without the service Android could stop the reading at any time, with a request on its way.
        if (!alive && reads) dongle.stop()
        trouble.value = if (alive || !running) null else "Android may stop this drive when yabrp is not on the screen. Open yabrp on the phone once, when you are parked."
        // Nobody sees a screen, for example after Android started the service again. One tap opens yabrp, and then Android allows it.
        notifier.reopen(live.state.value.plan?.takeIf { !alive && running && visible == 0 }?.let { "Tap to go on with the drive to ${it.plan.stops.last().name}" }, "Android did not let it go on in the background.")
    }

    /** A yabrp screen shows. On the phone that also checks the dongle (design 11.7, rule 1). */
    fun screenShows(phone: Boolean) {
        visible++
        gps.seen(true)
        if (phone) phoneSeen.value = true
        notifier.show(live.state.value, true)
        if (phone) dongle.open()
        // The drive began in the car with the phone locked, and now Android allows the service.
        if (phone) tryAgain()
    }

    /** A yabrp screen shows, or the car holds the service. A drive that Android refused before, also one that went on after Android ended the app, may now keep GPS on. */
    fun tryAgain() {
        if (trouble.value != null) keepAlive(live.state.value.running, dongle.state.value == DongleState.Reading)
    }

    fun screenHides(phone: Boolean = false) {
        visible = max(0, visible - 1)
        gps.seen(visible > 0)
        if (phone) phoneSeen.value = false
    }

    /** A drive that still runs ends too, because the user asked for that, and its message would hide this one. */
    private fun refuse(reason: String) {
        if (live.state.value.running) end()
        live.refuse(reason)
    }

    /** The driver tapped Navigate or Start drive. Google's terms need an [activity]. */
    fun begin(response: PlanResponse, activity: Activity?, guided: Boolean = true, kept: KeptDrive? = null) {
        wentOn.value = false
        yielded.value = false
        handed.value = null
        passenger.value = false
        if (autoDrive) return demo(response, DemoKind.NORMAL, 5)
        if (response.plan.weatherToTry) return live.refuse(TRY_WEATHER)
        if (!app.mayFollow) return refuse("Allow the precise location for yabrp on the phone, then tap again.")
        val location = app.getSystemService(LocationManager::class.java)
        if (!LocationManagerCompat.isLocationEnabled(location)) return refuse("Location is switched off on this phone. Switch it on, then tap again.")
        demo?.cancel()
        // Another trip instead of the drive that waits for an answer, for example from the car: that is a No.
        if (kept == null && !live.state.value.running) this.kept?.let { goOnWithKept(false) }
        // Another trip straight after this one is a drive of its own.
        recorder.finish()?.let(app.model::keepDrive)
        beforeDemo = null
        dongle.blocked = false
        live.start(response, kept = kept)
        driven = response
        guide(response)
        oneMoreTry = OneMoreTry()
        if (live.state.value.running) {
            gps.start()
            dongle.open()
        }
        if (guided && googleGuides(app.model.state.value.mapKey)) Guidance.start(app, response, activity)
    }

    /** Drives the plan [times] faster than a real car. The dongle stays out of it, and the server gets no samples. */
    fun demo(response: PlanResponse, kind: DemoKind, times: Int) {
        if (!canDemo && !autoDrive) return
        yielded.value = false
        handed.value = null
        demo?.cancel()
        paused.value = false
        gps.stop()
        dongle.blocked = true
        live.start(response, demo = true)
        if (!live.state.value.running) return cleanUp()
        guide(response)
        driven = response
        beforeDemo = response
        demo = scope.launch {
            var plan = response
            val car = DemoDrive(plan.plan, kind, utc())
            // One clock for the tracker, the turns and the arrow. The loop and the frames of the map only look at it, so a late one costs nothing.
            val clock = DemoClock(SystemClock.uptimeMillis(), car.utc, times.toDouble())
            val said = ArrayDeque<LiveSample>()
            // The turns need a car that moves in small steps.
            fun drive(nowMs: Long) { said += car.run(clock.utc(nowMs), if (times < 20) 1.0 else 5.0) }
            val track = DemoTrack(times, car, clock, ::drive)
            demoPace.value = times
            // The arrow is there from the first moment, and not only with the first position.
            place.value = car.place.let { Fix(it.lat, it.lon, track = track) }
            while (true) {
                delay(DEMO_TICK_MS)
                val nowMs = SystemClock.uptimeMillis()
                val waits = live.state.value.run { replanning || seeking || rerouting || asks }
                // A real car goes on too, but at 100x the answer would come 30 km too late.
                val pace = if (paused.value) 0 else if (waits) min(times, DEMO_ANSWER_TIMES) else times
                clock.go(nowMs, pace.toDouble(), atOnce = pace == 0)
                demoPace.value = pace
                drive(nowMs)
                while (said.isNotEmpty()) {
                    val sample = said.removeFirst()
                    place.value = Fix(sample.lat!!, sample.lon!!, sample.speed?.div(3.6), track = track)
                    add(sample)
                }
                val now = live.state.value.plan ?: return@launch
                if (now.id != plan.id) {
                    plan = now
                    car.follow(plan.plan)
                }
            }
        }
    }

    /** The pace of the demo now. It is slower while yabrp waits for an answer. */
    val demoPace = MutableStateFlow(1)

    /** The driver has charged at stop number [index], or goes on without it. A tap, so the dongle may ask the car again. */
    fun goOn(index: Int?) {
        dongle.retry()
        // The car drives off now, so GPS does not wait for the next value of the car.
        gps.charging(false)
        // Google would still lead to a charger that the driver skips.
        if (index != null && handed.value != null && !live.state.value.atCharger) handed.value = emptyList()
        index?.let(live::goOn)
        if (Guidance.state.value.running) Guidance.next()
    }

    fun end() {
        if (Guidance.state.value.running) Guidance.stop()
        live.stop()
    }

    private fun cleanUp() {
        recorder.finish()?.takeIf { replay == null }?.let(app.model::keepDrive)
        replay?.cancel()
        replay = null
        demo?.cancel()
        demo = null
        gps.stop()
        dongle.blocked = false
        if (voiced) voice.stop()
        guide = null
        guiding.value = false
        yielded.value = false
        handed.value = null
        passenger.value = false
        turnedAway.value = false
        chargeQuestion.value = null
        roads.value = emptyList()
        roadsFor = null
        turn.value = null
        cameras.follow(null)
        camera.value = null
        place.value = null
        elsewhere.value = null
        toldPast = false
        beforeDemo?.takeIf { onPlanPage }?.let(app.model::replace)
        beforeDemo = null
        driven = null
    }

    private fun newPlan(response: PlanResponse) {
        if (onPlanPage) app.model.replace(response)
        driven = response
        guide(response)
        if (Guidance.state.value.running) Guidance.start(app, response, activity = null)
    }

    private companion object {
        const val DEMO_TICK_MS = 100L
        const val BEEP_MS = 150
    }
}
