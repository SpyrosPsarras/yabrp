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
    }

    override fun onStop() {
        super.onStop()
        driving.screenHides()
    }

    private fun readShare(intent: Intent) {
        if (intent.action == SHOW_DRIVE && driving.live.state.value.running) return model.openNavigation()
        // Opening the app again from the recent apps repeats the old intent.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let(model::share)
            // "Open in the app" on the page of a yabrp server.
            Intent.ACTION_VIEW -> intent.dataString?.takeIf(::hasTrip)?.let(model::share)
        }
    }
}
