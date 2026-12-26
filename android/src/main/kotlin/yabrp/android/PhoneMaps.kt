package yabrp.android

import android.annotation.SuppressLint
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView
import com.google.android.libraries.navigation.NavigationView
import yabrp.shared.plan.Plan

/** The app is dark now. The maps are not part of the Material theme and need to know. */
val LocalDark = staticCompositionLocalOf { true }

@Composable
fun RouteMap(plan: Plan, key: MapKey, modifier: Modifier) {
    if (key == MapKey.READY) return PlanMap(plan, modifier)
    val night = LocalDark.current
    AndroidView(::RouteSketch, modifier) {
        it.dark = night
        it.show(plan)
    }
}

/** The Google map. It is the one inside the Navigation SDK. */
@Composable
private fun PlanMap(plan: Plan, modifier: Modifier) {
    val context = LocalContext.current
    val night = LocalDark.current
    var map by remember { mutableStateOf<GoogleMap?>(null) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val view = remember { MapView(context).apply { onCreate(null); getMapAsync { map = it } } }
    DisposableEffect(view) { onDispose { view.onDestroy() } }
    LifecycleStartEffect(view) { view.onStart(); onStopOrDispose { view.onStop() } }
    LifecycleResumeEffect(view) { view.onResume(); onPauseOrDispose { view.onPause() } }
    LaunchedEffect(map, plan, night) { map?.show(plan, context.resources.displayMetrics.density, night) }
    LaunchedEffect(map, plan, size) { map?.fit(plan, size.width, size.height) }
    AndroidView({ view }, modifier.onSizeChanged { size = it })
}

/** Google's guidance: turn card, map and voice. */
@SuppressLint("MissingPermission") // Guidance runs only with the permission.
@Composable
fun NavigationMap(plan: Plan?, modifier: Modifier) {
    val context = LocalContext.current
    val night = LocalDark.current
    val view = remember {
        NavigationView(context).apply {
            onCreate(null)
            getMapAsync {
                it.show(plan, context.resources.displayMetrics.density, night)
                it.followMyLocation(GoogleMap.CameraPerspective.TILTED)
            }
        }
    }
    DisposableEffect(view) { onDispose { view.onDestroy() } }
    LifecycleStartEffect(view) { view.onStart(); onStopOrDispose { view.onStop() } }
    LifecycleResumeEffect(view) { view.onResume(); onPauseOrDispose { view.onPause() } }
    AndroidView({ view }, modifier)
}
