package yabrp.android

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Messenger
import android.util.Log
import com.google.android.libraries.mapsplatform.turnbyturn.TurnByTurnManager
import com.google.android.libraries.mapsplatform.turnbyturn.model.NavInfo
import com.google.android.libraries.navigation.AudioGuidanceSettings
import com.google.android.libraries.navigation.NavigationApi
import com.google.android.libraries.navigation.NavigationUpdatesOptions
import com.google.android.libraries.navigation.Navigator
import com.google.android.libraries.navigation.SimulationOptions
import com.google.android.libraries.navigation.Waypoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import yabrp.shared.api.PlanResponse
import yabrp.shared.plan.PlanStop

data class Drive(
    val running: Boolean = false,
    val planId: String? = null,
    val stops: List<PlanStop> = emptyList(),
    /** The finished drives. The car is on its way to stop [leg] + 1. */
    val leg: Int = 0,
    val arrived: Boolean = false,
    val message: String? = null,
    val turn: NavInfo? = null,
) {
    val lines get() = driveLines(stops, leg, turn?.distanceToNextDestinationMeters?.toDouble(), arrived)
}

/**
 * Google's guidance is off, also when a server sends an Android key. yabrp gives the turns itself, and the map needs none of this.
 * Turn it on again only when these three are done (review of 2026-12-27):
 * - F2: destinations come with the route token of the server, so its spending guard counts them, and not straight from [Guidance].
 * - F5: guidance ends with the trip, also when the trip ends by itself, and an answer to the terms dialog after End starts nothing.
 * - F7: "Sound off" and "Warnings only" also silence Google's voice.
 */
private val GOOGLE_GUIDANCE = false

/** Whether Google gives the turns. Everything that depends on it asks here. */
fun googleGuides(key: MapKey) = GOOGLE_GUIDANCE && key == MapKey.READY

/**
 * Google's one navigator, for the phone and the car. Main thread only.
 * Do not touch it before the Google key is set. Nobody has run it with a real key yet.
 */
object Guidance {
    private val main = Handler(Looper.getMainLooper())
    private val mutable = MutableStateFlow(Drive())
    val state: StateFlow<Drive> = mutable
    private var navigator: Navigator? = null

    /** Goes up with each start and stop, so late answers of an old one do nothing. */
    private var generation = 0

    /** Asks for Google's terms first when they are not accepted. That works only with an [activity]. */
    fun start(app: App, response: PlanResponse, activity: Activity?) {
        // Whoever calls this, nothing of it may reach Google.
        if (!GOOGLE_GUIDANCE) return
        val reason = when {
            navigateBlocked(app.model.state.value.mapKey, response.plan) != null -> navigateBlocked(app.model.state.value.mapKey, response.plan)
            !app.mayLocate -> "Allow the location for yabrp on the phone, then tap Navigate again."
            !NavigationApi.areTermsAccepted(app) && activity == null -> "Tap Navigate on the phone once, to read Google's navigation terms."
            else -> null
        }
        if (reason != null) return fail(reason)
        if (!NavigationApi.areTermsAccepted(app)) {
            Log.i(TAG, "Asking for Google's navigation terms")
            val asked = ++generation
            // With a key that Google refuses, the dialog never comes and nobody says so. A dialog takes the focus.
            main.postDelayed({
                if (asked == generation && activity!!.hasWindowFocus()) fail("Google did not answer. Check the internet connection and the Android key of your server.")
            }, 10_000)
            NavigationApi.showTermsAndConditionsDialog(activity!!, "yabrp") { accepted ->
                Log.i(TAG, "Navigation terms accepted: $accepted")
                if (accepted) start(app, response, activity) else fail("Navigation needs Google's terms. Planning works without them.")
            }
            return
        }
        // shortcut: Google takes 25 destinations at once, so guidance ends at the 25th. Upgrade when somebody plans that many stops.
        val stops = response.plan.stops.take(MAX_DESTINATIONS + 1)
        val mine = ++generation
        mutable.value = Drive(running = true, planId = response.id, stops = stops, message = "Finding the route")
        NavigationApi.getNavigator(app, object : NavigationApi.NavigatorListener {
            override fun onNavigatorReady(ready: Navigator) {
                if (navigator == null) {
                    navigator = ready
                    setUp(app, ready)
                }
                if (mine == generation) route(ready, stops, mine, attempt = 1)
            }

            override fun onError(code: Int) {
                if (mine != generation) return
                fail(
                    when (code) {
                        NavigationApi.ErrorCode.NOT_AUTHORIZED -> "Google refused the key of your server for navigation. Check the key and its limits."
                        NavigationApi.ErrorCode.TERMS_NOT_ACCEPTED -> "Google's navigation terms are not accepted."
                        NavigationApi.ErrorCode.NETWORK_ERROR -> "Navigation needs an internet connection to start."
                        NavigationApi.ErrorCode.LOCATION_PERMISSION_MISSING -> "Allow the location for yabrp on the phone."
                        else -> "Google's navigation did not start (error $code)."
                    },
                )
            }
        })
    }

    private fun setUp(app: Application, ready: Navigator) {
        ready.setAudioGuidanceSettings(
            AudioGuidanceSettings.builder().setGuidanceMode(AudioGuidanceSettings.GuidanceMode.VOICE_ALERTS_AND_GUIDANCE).setBluetoothAudioEnabled(true).build(),
        )
        ready.addArrivalListener { mutable.update { it.copy(arrived = true) } }
        val feed = ready.registerServiceForNavUpdates(
            app.packageName,
            TurnFeedService::class.java.name,
            NavigationUpdatesOptions.builder().setNumNextStepsToPreview(1)
                .setGeneratedStepImagesType(NavigationUpdatesOptions.GeneratedStepImagesType.BITMAP)
                .setDisplayMetrics(app.resources.displayMetrics).build(),
        )
        Log.i(TAG, "Navigator ready, turn feed $feed")
    }

    private fun route(navigator: Navigator, stops: List<PlanStop>, mine: Int, attempt: Int) {
        try {
            val waypoints = stops.drop(1).map { Waypoint.builder().setLatLng(it.lat, it.lon).setTitle(it.name).build() }
            navigator.setDestinations(waypoints) { result ->
                main.post {
                    val status = result.routeStatus
                    Log.i(TAG, "Route to ${waypoints.size} destinations: $status")
                    when {
                        mine != generation -> Unit
                        status == Navigator.RouteStatus.OK -> {
                            navigator.startGuidance()
                            mutable.update { it.copy(message = null) }
                        }
                        status == Navigator.RouteStatus.LOCATION_UNKNOWN && attempt < 10 -> {
                            mutable.update { it.copy(message = "Waiting for GPS") }
                            main.postDelayed({ if (mine == generation) route(navigator, stops, mine, attempt + 1) }, 3000)
                        }
                        else -> fail("Google found no route ($status).")
                    }
                }
            }
        } catch (e: Waypoint.UnsupportedPlaceIdException) {
            fail("Google cannot use one of the stops.")
        }
    }

    /** The driver has charged. Google bills nothing for this (design F28). */
    fun next() {
        val navigator = navigator ?: return
        if (navigator.continueToNextDestination() == null) return stop()
        mutable.update { it.copy(leg = it.leg + 1, arrived = false, turn = null) }
        navigator.startGuidance()
    }

    /** The test drive that Google's car rules ask for. */
    fun simulate() {
        navigator?.simulator?.simulateLocationsAlongExistingRoute(SimulationOptions().speedMultiplier(5f))
    }

    private fun fail(reason: String) {
        Log.w(TAG, "No guidance: $reason")
        stop()
        mutable.value = Drive(message = reason)
    }

    fun stop() {
        generation++
        mutable.value = Drive()
        navigator?.run {
            stopGuidance()
            clearDestinations()
            simulator.unsetUserLocation()
        }
    }

    fun clearMessage() = mutable.update { if (it.running) it else Drive() }

    fun onTurn(info: NavInfo) = mutable.update { if (it.running) it.copy(turn = info) else it }

    private const val MAX_DESTINATIONS = 25
}

/** The Navigation SDK binds to this and sends one message a second. */
class TurnFeedService : Service() {
    private val messenger by lazy {
        val reader = TurnByTurnManager.createInstance()
        Messenger(Handler(Looper.getMainLooper()) { message ->
            if (message.what == TurnByTurnManager.MSG_NAV_INFO) reader.readNavInfoFromBundle(message.data)?.let(Guidance::onTurn)
            true
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder
}
