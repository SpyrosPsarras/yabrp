package yabrp.android

import android.annotation.SuppressLint
import android.graphics.Rect
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView
import com.google.android.libraries.navigation.NavigationView
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import yabrp.android.drive.Fix
import yabrp.shared.plan.Plan

/**
 * The whole trip, or the open stop, in the part of the map that [covered] leaves free. [again] goes up when the user asks to see the whole trip.
 * During a drive [fixes] has every position of GPS, and the map takes them instead of [car]. [hidden] when something lies over all of it.
 */
@Composable
fun TripMap(scene: Scene, key: MapKey, covered: Rect, again: Int, modifier: Modifier, car: Pair<Double, Double>?, tap: ((Int) -> Unit)?, kind: MapKind = MapKind.GOOGLE, follow: Boolean = false, long: ((Double, Double) -> Unit)? = null, move: () -> Unit = {}, drag: ((Pair<Double, Double>, Pair<Double, Double>) -> Unit)? = null, northUp: Boolean = false, pace: Pair<Double, Double?>? = null, fixes: StateFlow<Fix?>? = null, hidden: Boolean = false) {
    if (kind != MapKind.GOOGLE) return KeylessTripMap(kind, scene, covered, again, modifier, car, tap, follow, long, move, drag, northUp, pace, fixes, hidden)
    // Google shows an empty map for a key that it refuses, without telling the app.
    var silent by rememberSaveable { mutableStateOf(false) }
    val density = LocalDensity.current
    val dark = LocalColours.current.dark
    Box(modifier) {
        if (key == MapKey.READY && !silent) return@Box PlanMap(scene, covered, again, { silent = true }, tap, Modifier.fillMaxSize())
        AndroidView(::RouteSketch, Modifier.fillMaxSize()) {
            it.dark = dark
            // The open stop is only marked here: without roads, there is nothing more to see close by.
            it.scene = scene
            it.tap = tap
            it.covered = covered
            it.car = car
            it.noteDp = 34f * density.fontScale
        }
        val note = if (key == MapKey.NONE) "Sketch, no Google key" else mapNote(key) ?: "Sketch of your route. The Google map did not load. Check the internet connection and the Android key of your server."
        Text(
            note,
            Modifier.padding(start = with(density) { covered.left.toDp() } + 12.dp, top = with(density) { covered.top.toDp() } + 12.dp, end = 80.dp)
                .background(LocalColours.current.panel, RoundedCornerShape(12.dp)).padding(10.dp, 5.dp),
            LocalColours.current.muted, style = Type.tiny, maxLines = if (key == MapKey.NONE) 1 else 4, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** PROTOTYPE. The maps that need no key. */
@Composable
private fun KeylessTripMap(kind: MapKind, scene: Scene, covered: Rect, again: Int, modifier: Modifier, car: Pair<Double, Double>?, tap: ((Int) -> Unit)?, follow: Boolean, long: ((Double, Double) -> Unit)?, move: () -> Unit, drag: ((Pair<Double, Double>, Pair<Double, Double>) -> Unit)?, northUp: Boolean, pace: Pair<Double, Double?>?, fixes: StateFlow<Fix?>?, hidden: Boolean) = key(kind) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val dark = LocalColours.current.dark
    var note by remember { mutableStateOf<String?>(null) }
    val map = remember { keylessMaps(kind, context, density.density, true)!! }
    DisposableEffect(map) {
        map.onNote = { note = it }
        onDispose { map.close() }
    }
    // Screen off, another app in front or a page over it: nobody sees the map, so it draws and loads nothing.
    LifecycleStartEffect(map, hidden) {
        map.seen(!hidden)
        onStopOrDispose { map.seen(false) }
    }
    LaunchedEffect(map, scene, dark) { map.show(scene, dark) }
    LaunchedEffect(map, covered) { map.cover(covered) }
    SideEffect { map.onTap = tap; map.onLongPress = long; map.onMove = move; map.onDrag = drag; map.northUp = northUp; map.pace = pace }
    LaunchedEffect(map, follow, fixes ?: car) {
        if (fixes != null) fixes.collect { map.car(it, follow) } else map.car(car?.let { Fix(it.first, it.second) }, follow)
    }
    LaunchedEffect(map, scene, covered, again, follow) {
        val open = scene.pins.filter { it.chosen }.map { it.lat to it.lon }
        if (!follow) map.fit(open.ifEmpty { scene.points })
    }
    Box(modifier) {
        AndroidView({ map.view }, Modifier.fillMaxSize())
        // The rules of OpenStreetMap: it may go after five seconds, when the (i) on the map still tells it.
        var fresh by remember { mutableStateOf(true) }
        LaunchedEffect(Unit) { delay(5_000); fresh = false }
        val credit = if (kind == MapKind.OSM && fresh) OSM_CREDIT else null
        (note ?: credit)?.let {
            Text(
                it, Modifier.align(Alignment.BottomCenter).padding(12.dp).padding(start = with(density) { covered.left.toDp() }, bottom = with(density) { covered.bottom.toDp() }).background(LocalColours.current.panel, RoundedCornerShape(12.dp)).padding(10.dp, 5.dp),
                LocalColours.current.muted, style = Type.tiny,
            )
        }
    }
}

/** The Google map. It is the one inside the Navigation SDK. */
@Composable
private fun PlanMap(scene: Scene, covered: Rect, again: Int, onSilent: () -> Unit, tap: ((Int) -> Unit)?, modifier: Modifier) {
    val context = LocalContext.current
    val dark = LocalColours.current.dark
    val density = LocalDensity.current.density
    var map by remember { mutableStateOf<GoogleMap?>(null) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val view = remember { MapView(context).apply { onCreate(null); getMapAsync { map = it } } }
    DisposableEffect(view) { onDispose { view.onDestroy() } }
    LifecycleStartEffect(view) { view.onStart(); onStopOrDispose { view.onStop() } }
    LifecycleResumeEffect(view) { view.onResume(); onPauseOrDispose { view.onPause() } }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(map) { map?.setOnMapLoadedCallback { loaded = true } }
    LaunchedEffect(Unit) {
        delay(20_000)
        if (!loaded) onSilent()
    }
    LaunchedEffect(map, scene, dark) { map?.show(context, scene, density, dark, tap) }
    LaunchedEffect(map, scene, size, covered, again) {
        val open = scene.pins.filter { it.chosen }.map { it.lat to it.lon }
        map?.fit(open.ifEmpty { scene.points }, size.width, size.height, covered, density)
    }
    AndroidView({ view }, modifier.onSizeChanged { size = it })
}

/** Google's guidance: turn card, map and voice. */
@SuppressLint("MissingPermission") // Guidance runs only with the permission.
@Composable
fun NavigationMap(plan: Plan?, modifier: Modifier) {
    val context = LocalContext.current
    val dark = LocalColours.current.dark
    val view = remember {
        NavigationView(context).apply {
            onCreate(null)
            getMapAsync {
                it.show(context, scene(plan), context.resources.displayMetrics.density, dark)
                it.followMyLocation(GoogleMap.CameraPerspective.TILTED)
            }
        }
    }
    DisposableEffect(view) { onDispose { view.onDestroy() } }
    LifecycleStartEffect(view) { view.onStart(); onStopOrDispose { view.onStop() } }
    LifecycleResumeEffect(view) { view.onResume(); onPauseOrDispose { view.onPause() } }
    AndroidView({ view }, modifier)
}
