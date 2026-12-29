package yabrp.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import yabrp.android.drive.SHOW_DRIVE
import yabrp.android.drive.driving

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // After a rotation the intent is the old one.
        if (savedInstanceState == null) readShare(intent)
        setContent { YabrpApp(model) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readShare(intent)
    }

    override fun onStart() {
        super.onStart()
        driving.screenShows(phone = true)
        if (driving.canDemo) driving.batteryTest.window = java.lang.ref.WeakReference(window)
    }

    override fun onStop() {
        super.onStop()
        driving.screenHides(phone = true)
    }

    private fun readShare(intent: Intent) {
        if (intent.action == SHOW_DRIVE && driving.live.state.value.running) return model.openNavigation()
        // Opening the app again from the recent apps repeats the old intent.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let { text -> driving.whenStanding("The shared place") { model.share(text) } }
            NAVIGATE, CAR_NAVIGATE -> geoAsk(intent.action, intent.dataString)?.let(::answer)
            // "Open in the app" on the page of a yabrp server.
            Intent.ACTION_VIEW -> intent.dataString?.takeIf(::hasTrip)?.let { link -> driving.whenStanding("The shared trip") { model.share(link) } } ?: geoAsk(intent.action, intent.dataString)?.let(::answer)
        }
    }

    /** "Navigate to ..." on the phone. The driver sees the plan before the drive starts. */
    private fun answer(ask: GeoAsk) {
        when (ask) {
            is GeoAsk.Go -> driving.whenStanding("The way to ${ask.place?.label ?: ask.words}") { if (ask.place != null) model.planTo(ask.place) else model.ask(ask.words) }
            is GeoAsk.Find -> driving.whenStanding("The search for ${ask.words}") { model.ask(ask.words) }
            GeoAsk.End -> driving.end()
            is GeoAsk.Voice -> model.setSound(if (ask.on) Sound.ON else Sound.OFF)
            GeoAsk.Follow, GeoAsk.Overview -> if (driving.live.state.value.running) model.openNavigation()
            GeoAsk.Unknown -> android.widget.Toast.makeText(this, "yabrp cannot do that.", android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
