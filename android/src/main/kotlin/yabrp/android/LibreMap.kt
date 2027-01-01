package yabrp.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.compose.ui.graphics.toArgb
import com.google.gson.JsonArray
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.ImageContent
import org.maplibre.android.maps.ImageStretches
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circlePitchAlignment
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.iconAllowOverlap
import org.maplibre.android.style.layers.PropertyFactory.iconAnchor
import org.maplibre.android.style.layers.PropertyFactory.iconIgnorePlacement
import org.maplibre.android.style.layers.PropertyFactory.iconImage
import org.maplibre.android.style.layers.PropertyFactory.iconOffset
import org.maplibre.android.style.layers.PropertyFactory.iconPitchAlignment
import org.maplibre.android.style.layers.PropertyFactory.iconRotate
import org.maplibre.android.style.layers.PropertyFactory.iconRotationAlignment
import org.maplibre.android.style.layers.PropertyFactory.lineCap
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineDasharray
import org.maplibre.android.style.layers.PropertyFactory.lineJoin
import org.maplibre.android.style.layers.PropertyFactory.lineOpacity
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.layers.PropertyFactory.symbolSortKey
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import yabrp.android.drive.Fix
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.Spot
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.geo.eastM
import yabrp.shared.geo.northM
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** PROTOTYPE. Vector maps from OpenStreetMap, drawn by MapLibre. OpenFreeMap serves them without a key, and anybody can host them. */
class LibreMap(private val context: Context, private val density: Float, private val info: Boolean = true) : KeylessMap {
    override var onNote: (String?) -> Unit = {}
    override var onMove: () -> Unit = {}
    override var northUp = false
        set(value) {
            if (field == value) return
            field = value
            if (seen) drawCar()
        }
    override var pace: Pair<Double, Double?>? = null
        set(value) {
            if (field == value) return
            val goal = zoomGoal()
            field = value
            band = speedBand(value?.first ?: 0.0, band)
            // The zoom goes to the new step also when the car stands.
            if (following && map != null && zoomGoal() != goal) loop.start()
        }

    /** The step of the speed for the zoom. */
    private var band = 0

    /** The car of a demo says itself where it is, so the arrow does not guess. */
    private val track get() = car?.track

    /** Many times as fast as a car: the zoom rests and shows more road, and a charger comes and goes too fast for a view of its own. */
    private val rushes get() = (track?.times ?: 1) > 5
    private val goal get() = scene.goal?.takeUnless { rushes }

    private fun zoomGoal() = track?.takeIf { it.times > 1 }?.let { demoZoom(it.times) } ?: followZoom(pace, band)

    private fun arrowAt(now: Long): Pair<LatLon, Double>? = track?.at(now) ?: glide.at(now)?.let { it to glide.heading }

    /** Goes to its goal bit by bit, so the map does not jump. */
    private var closeness = FOLLOW_ZOOM
    private var tilt = 50.0
    override var onDrag: ((Pair<Double, Double>, Pair<Double, Double>) -> Unit)? = null

    /** The place on the road that the finger holds. */
    private var held: Pair<Double, Double>? = null
    private var heldAt = PointF()
    override var onTap: ((Int) -> Unit)? = null
    override var onLongPress: ((Double, Double) -> Unit)? = null
    private var map: MapLibreMap? = null
    private var scene = Scene()
    private var dark: Boolean? = null

    /** The look that [show] asked for. A hidden map takes it when it is seen again. */
    private var wanted: Boolean? = null
    private var seen = true

    /** A fit or the end of following came while the map was hidden. */
    private var missed = false
    private var loading = false
    private var sides = Rect()
    private var car: Fix? = null

    /** Where the car is drawn. It moves at every frame between two positions, and the camera with it, so the car never leaves its place on the screen. */
    private var drawn: Pair<Double, Double>? = null
    private var drawnHeading = 0.0
    private val glide = Glide()

    /** The log of the walks (tools/walks) has positions, so only a debuggable build writes it, and only with the property set over adb. */
    private val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private fun logsArrow() = debuggable && Log.isLoggable(ARROW_LOG, Log.VERBOSE)
    private var frameAt = 0L
    private var zoomAt = 0L
    private val loop = FrameLoop { frame(it) }
    private var following = false
    private var userAt = 0L
    private var fitted: List<Pair<Double, Double>>? = null

    private val shown: MapView

    /** The car while the camera follows it. It stands still on the screen, so it lies on top: the map draws a moved marker some frames after a moved camera. */
    private val mark = ImageView(context).apply { visibility = View.GONE }

    @SuppressLint("ClickableViewAccessibility") // The menu of the trip does the same as a drag.
    private fun listen() = shown.setOnTouchListener { _, event -> held != null && drag(event) }

    init {
        MapLibre.getInstance(context)
        if (!cacheSet) {
            cacheSet = true
            // MapLibre's HTTP client writes a line for each tile and each request that it cancels, also when the map stops.
            HttpRequestUtil.setLogEnabled(false)
            // Room for about 20 runs of the standard drive of docs/measuring.md. OpenFreeMap changes the address of all tiles with each new map, about once a week.
            OfflineManager.getInstance(context).setMaximumAmbientCacheSize(
                CACHE_BYTES,
                object : OfflineManager.FileSourceCallback {
                    override fun onSuccess() = Unit
                    override fun onError(message: String) { android.util.Log.w(TAG, "Map cache: $message") }
                },
            )
        }
        // Without a texture the map lies in a window of its own, which a car surface does not have.
        shown = MapView(context, MapLibreMapOptions.createFromAttributes(context).textureMode(true).foregroundLoadColor(0xFF101114.toInt()).logoEnabled(false).pixelRatio(density))
        // Android would lay a pale film over the whole map when it has the focus of a keyboard.
        if (Build.VERSION.SDK_INT >= 26) shown.defaultFocusHighlightEnabled = false
        shown.onCreate(null)
        shown.addView(mark, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        shown.onStart()
        shown.onResume()
        // For the walks of tools/walks, with the arrow below: each frame that MapLibre really drew.
        shown.addOnDidFinishRenderingFrameListener { _, _, _ -> if (logsArrow()) Log.v(ARROW_LOG, "frame ${SystemClock.uptimeMillis()}") }
        shown.addOnDidFailLoadingMapListener { loading = false; onNote("The map did not load: $it") }
        shown.addOnDidFinishLoadingMapListener { onNote(null) }
        shown.addOnDidFinishRenderingFrameListener { _, _, _ -> watch.rest(); if (info) MapFrames.phone++ else MapFrames.car++ }
        shown.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) shown.post { fitted?.let(::fit) } }
        listen()
        shown.getMapAsync { ready ->
            map = ready
            // It would lie on the clock of the phone, and the arrow of the car says the same.
            ready.uiSettings.isCompassEnabled = false
            ready.uiSettings.isAttributionEnabled = info
            ready.uiSettings.setAttributionTintColor(android.graphics.Color.GRAY)
            // MapLibre loads the tiles 4 zooms out as well, to show something while the right ones load: a z10 tile under the car at z14, one
            // of 700 KB at z2 under the overview of a long trip. They are no part of the picture, and on a road driven before the cache has the right ones.
            ready.prefetchZoomDelta = 0
            ready.addOnCameraMoveStartedListener { if (it == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) moved() }
            ready.addOnCameraIdleListener { if (logsArrow() && (scene.pins.any { it.list != null || it.other != null } || scene.otherIds.isNotEmpty())) logPins(ready) }
            ready.addOnMapClickListener { place ->
                val at = ready.projection.toScreenLocation(place)
                val box = 12 * density
                val hit = (ready.queryRenderedFeatures(PointF(at.x, at.y), "pins", "chargers").firstOrNull() ?: ready.queryRenderedFeatures(RectF(at.x - box, at.y - box, at.x + box, at.y + box), "dots").firstOrNull())
                    ?.getNumberProperty("i")
                // A finger is wider than the pale road of another plan.
                val road = if (hit != null) null else (14 * density).let { ready.queryRenderedFeatures(RectF(at.x - it, at.y - it, at.x + it, at.y + it), "others") }.firstOrNull()?.takeIf { it.hasProperty("i") }?.getNumberProperty("i")
                (hit ?: road)?.let { onTap?.invoke(it.toInt()) }
                hit != null || road != null
            }
            ready.addOnMapLongClickListener { place ->
                val at = ready.projection.toScreenLocation(place)
                val near = (24 * density).let { ready.queryRenderedFeatures(RectF(at.x - it, at.y - it, at.x + it, at.y + it), "road", "next", "others") }
                if (onDrag != null && near.isNotEmpty()) {
                    held = place.latitude to place.longitude
                    heldAt = PointF(at.x, at.y)
                    drawHeld(held)
                    shown.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                } else onLongPress?.invoke(place.latitude, place.longitude)
                true
            }
            style()
            fitted?.let(::fit)
        }
    }

    override val view: View get() = shown

    /** The finger holds the road. The map itself stays still, so it hears that its own gesture is over. */
    private fun drag(event: MotionEvent): Boolean {
        val map = map ?: return false
        val from = held ?: return false
        val to = map.projection.fromScreenLocation(PointF(event.x, event.y)).let { it.latitude to it.longitude }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                MotionEvent.obtain(event).run { action = MotionEvent.ACTION_CANCEL; shown.onTouchEvent(this); recycle() }
                drawHeld(to)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                held = null
                drawHeld(null)
                val far = hypot(event.x - heldAt.x, event.y - heldAt.y) > 24 * density
                if (event.actionMasked == MotionEvent.ACTION_UP) if (far) onDrag?.invoke(from, to) else onLongPress?.invoke(from.first, from.second)
            }
        }
        return true
    }

    private fun drawHeld(at: Pair<Double, Double>?) {
        source("held")?.setGeoJson(FeatureCollection.fromFeatures(listOfNotNull(at?.let { Feature.fromGeometry(Point.fromLngLat(it.second, it.first)) })))
    }

    /** [again] is the style that the map has already. The light one comes from the network, and there may be none now. */
    private fun style(again: String? = null) {
        val map = map ?: return
        val dark = dark ?: return
        // Two at once mix up their answers, and the map stays empty or in the old look.
        if (loading) return
        loading = true
        val look = if (dark) Style.Builder().fromJson(context.assets.open("map-night.json").bufferedReader().use { it.readText() }) else if (again != null) Style.Builder().fromJson(again) else Style.Builder().fromUri("https://tiles.openfreemap.org/styles/liberty")
        map.setStyle(look) { style ->
            loading = false
            dimmed = null
            carOnMap = Unit
            images.clear()
            if (this.dark != dark) return@setStyle style()
            val c = colours(dark)
            if (dark) style.addImage("shield", shield(), listOf(ImageStretches(6 * density, 18 * density)), listOf(ImageStretches(5 * density, 11 * density)), ImageContent(4 * density, 2 * density, 20 * density, 14 * density))
            val arrow = arrow(c)
            // The light style has an "arrow" of its own, for one-way roads.
            style.addImage("own-car", arrow)
            mark.setImageBitmap(arrow)
            // The mark of the car moves at once. What belongs to it must not come later, or the line hangs behind the car.
            val withCar = setOf("near", "ahead", "turn", "turn-head", "car")
            // Not simplified: with less data the map takes tiles of a lower level, and our lines must still lie on the road.
            for (name in listOf("others", "walk", "end", "rest", "road", "near", "ahead", "next", "failed", "sea", "turn", "turn-head", "held", "car", "dots", "chargers", "pins")) style.addSource(GeoJsonSource(name, GeoJsonOptions().withSynchronousUpdate(name in withCar).withTolerance(0f)))
            // Below the first label, so that the line never cuts a road sign.
            val labels = style.layers.firstOrNull { it is SymbolLayer }?.id
            fun add(layer: Layer) = if (labels != null) style.addLayerBelow(layer, labels) else style.addLayer(layer)
            // Wider than any road under it, at every zoom.
            fun wide(share: Float, more: Float) = Expression.interpolate(Expression.exponential(1.4f), Expression.zoom(), *listOf(5 to 6f, 10 to 8f, 14 to 15f, 16 to 24f, 18 to 42f).map { (zoom, wide) -> Expression.stop(zoom, wide * share + more) }.toTypedArray())
            fun line(id: String, source: String, color: Int, share: Float, more: Float = 0f) = LineLayer(id, source)
                .withProperties(lineColor(color), lineWidth(wide(share, more)), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND))
            add(line("others", "others", c.route.toArgb(), 0.7f).apply { setProperties(lineOpacity(0.45f)) })
            add(line("rest-edge", "rest", c.routeEdge.toArgb(), 1f, 4f))
            add(line("rest", "rest", c.muted.toArgb(), 1f))
            add(line("road-edge", "road", c.routeEdge.toArgb(), 1f, 4f))
            add(line("near-edge", "near", c.routeEdge.toArgb(), 1f, 4f))
            add(line("ahead-edge", "ahead", c.routeEdge.toArgb(), 1f, 4f))
            add(line("next-edge", "next", c.routeEdge.toArgb(), 1f, 4f))
            add(line("next", "next", c.routeNext.toArgb(), 1f))
            add(line("road", "road", c.route.toArgb(), 1f))
            add(line("near", "near", c.route.toArgb(), 1f))
            add(line("ahead", "ahead", c.route.toArgb(), 1f))
            add(line("failed", "failed", c.bad.toArgb(), 1f))
            add(line("sea-edge", "sea", c.routeEdge.toArgb(), 0.6f, 4f))
            add(line("sea", "sea", c.route.toArgb(), 0.5f).apply { setProperties(lineDasharray(arrayOf(0.1f, 2.5f))) })
            add(line("walk", "walk", c.routeEdge.toArgb(), 0.3f).apply { setProperties(lineDasharray(arrayOf(0.1f, 2f))) })
            add(CircleLayer("end", "end").withProperties(circleRadius(11f), circleColor(c.route.toArgb()), circleStrokeColor(c.routeEdge.toArgb()), circleStrokeWidth(4f), circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP)))
            add(line("turn", "turn", android.graphics.Color.WHITE, 0.42f))
            style.addImage("turn-head", turnHead())
            add(SymbolLayer("turn-head", "turn-head").withProperties(iconImage("turn-head"), iconRotate(Expression.get("heading")), iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP), iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_MAP), iconAllowOverlap(true), iconIgnorePlacement(true)))
            style.addLayer(CircleLayer("held", "held").withProperties(circleRadius(12f), circleColor(c.accent.toArgb()), circleStrokeColor(c.routeEdge.toArgb()), circleStrokeWidth(3f)))
            style.addLayer(SymbolLayer("car", "car").withProperties(iconImage("own-car"), iconRotate(Expression.get("heading")), iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP), iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_MAP), iconAllowOverlap(true), iconIgnorePlacement(true)))
            // Every charger of a list is a dot. Its pin shows where it covers no stronger one, so zooming in shows more of them.
            style.addLayer(CircleLayer("dots", "dots").withProperties(circleRadius(DOT - 1), circleColor(Expression.toColor(Expression.get("color"))), circleStrokeColor(c.panel.toArgb()), circleStrokeWidth(2f)))
            style.addLayer(
                SymbolLayer("chargers", "chargers").withProperties(
                    iconImage("{image}"), iconAnchor(Property.ICON_ANCHOR_BOTTOM), iconAllowOverlap(false), iconIgnorePlacement(false), symbolSortKey(Expression.get("rank")),
                ),
            )
            style.addLayer(
                SymbolLayer("pins", "pins").withProperties(
                    iconImage("{image}"), iconOffset(Expression.get("offset")), iconAnchor(Property.ICON_ANCHOR_BOTTOM), iconAllowOverlap(true), iconIgnorePlacement(true), symbolSortKey(Expression.get("i")),
                ),
            )
            fill()
        }
    }

    private fun source(name: String) = map?.style?.takeIf { it.isFullyLoaded }?.getSourceAs<GeoJsonSource>(name)

    private fun point(place: Pair<Double, Double>) = Point.fromLngLat(place.second, place.first)

    private fun fill() {
        val style = map?.style?.takeIf { it.isFullyLoaded } ?: return
        source("others")?.setGeoJson(FeatureCollection.fromFeatures(scene.others.withIndex().filter { it.value.size > 1 }.map { (i, road) -> Feature.fromGeometry(LineString.fromLngLats(road.map(::point))).apply { if (i in scene.otherIds.indices) addNumberProperty("i", scene.pins.size + i) } }))
        source("rest")?.setGeoJson(lines(listOf(scene.rest)))
        // An estimate is no road, so it is dashed like a crossing.
        scene.road.splitAt(NEAR_ROAD_M).let { (first, rest) -> near = first; far = rest }
        glide.road(if (scene.driving && !scene.estimate) near else emptyList())
        val parts = scene.parts.ifEmpty { listOf((if (scene.driving) far else scene.road).takeUnless { scene.estimate }.orEmpty()) }
        source("near")?.setGeoJson(lines(listOf(near.takeIf { scene.driving && !scene.estimate }.orEmpty())))
        source("ahead")?.setGeoJson(lines(emptyList()))
        cut.reset()
        nearDrawnAt = 0
        source("road")?.setGeoJson(lines(parts.filterIndexed { i, _ -> i % 2 == 0 }))
        source("next")?.setGeoJson(lines(parts.filterIndexed { i, _ -> i % 2 == 1 }))
        // Where two parts lie on each other, the thinner one leaves the edges of the other to see.
        style.getLayer("road")?.setProperties(lineWidth(Expression.interpolate(Expression.exponential(1.4f), Expression.zoom(), *listOf(5 to 6f, 10 to 8f, 14 to 15f, 16 to 24f, 18 to 42f).map { (zoom, wide) -> Expression.stop(zoom, if (scene.parts.isEmpty()) wide else wide * 0.5f) }.toTypedArray())))
        source("turn")?.setGeoJson(lines(listOf(scene.turn)))
        source("turn-head")?.setGeoJson(FeatureCollection.fromFeatures(listOfNotNull(scene.turn.takeIf { it.size > 1 }?.let { way ->
            val (a, b) = way[way.lastIndex - 1].let { LatLon(it.first, it.second) } to way.last().let { LatLon(it.first, it.second) }
            Feature.fromGeometry(point(way.last())).apply { addNumberProperty("heading", Math.toDegrees(atan2(eastM(a, b), northM(a, b)))) }
        })))
        dim(style, scene.driving)
        source("walk")?.setGeoJson(lines(listOf(scene.walk)))
        source("end")?.setGeoJson(FeatureCollection.fromFeatures(listOfNotNull(scene.end?.let { Feature.fromGeometry(point(it)) })))
        source("failed")?.setGeoJson(lines(scene.failed))
        source("sea")?.setGeoJson(lines(scene.crossings.map { it.line } + listOf(scene.road.takeIf { scene.estimate }.orEmpty())))
        val c = colours(dark == true)
        val names = images.show(scene.pins, dark == true, { name, pin -> style.addImage(name, pinBitmap(context, density, pin, c).apply { density = (160 * this@LibreMap.density).toInt() }) }, style::removeImage)
        // A charger of a list that is not chosen gives way to a stronger one. The others always show.
        fun listed(pin: Pin) = pin.list != null && !pin.chosen
        val features = scene.pins.mapIndexed { i, pin ->
            Feature.fromGeometry(point(pin.lat to pin.lon)).apply {
                addStringProperty("image", names[i]); addNumberProperty("i", i); addNumberProperty("rank", -pin.rank)
                addProperty("offset", JsonArray().apply { add(if (pin.beside) 46 else 0); add(if (pin.beside) 22 else 0) })
            }
        }
        source("pins")?.setGeoJson(FeatureCollection.fromFeatures(features.filterIndexed { i, _ -> !listed(scene.pins[i]) }))
        source("chargers")?.setGeoJson(FeatureCollection.fromFeatures(features.filterIndexed { i, _ -> listed(scene.pins[i]) }))
        source("dots")?.setGeoJson(FeatureCollection.fromFeatures(scene.pins.mapIndexedNotNull { i, pin ->
            if (!listed(pin)) null else Feature.fromGeometry(point(pin.lat to pin.lon)).apply { addNumberProperty("i", i); addStringProperty("color", "#%06x".format((if (pin.failed) c.bad else c.charge).toArgb() and 0xffffff)) }
        }))
        drawCar()
        if (scene.pins.any { it.list != null || it.other != null } || scene.otherIds.isNotEmpty()) map?.takeIf { logsArrow() }?.let { ready -> shown.post { logPins(ready) } }
    }

    /** For the walks: where the pins of a list stand on the screen now, which are pins and which dots, the chosen one, and the labels and pale roads of other plans. */
    private fun logPins(ready: MapLibreMap) {
        fun at(features: List<Feature>) = features.mapNotNull { f ->
            val i = f.getNumberProperty("i")?.toInt() ?: return@mapNotNull null
            val p = (f.geometry() as? Point)?.let { ready.projection.toScreenLocation(LatLng(it.latitude(), it.longitude())) } ?: return@mapNotNull null
            "$i:${p.x.toInt()}:${p.y.toInt()}"
        }.distinct().joinToString(" ")
        val all = RectF(0f, 0f, shown.width.toFloat(), shown.height.toFloat())
        val now = SystemClock.uptimeMillis()
        Log.v(ARROW_LOG, "pins $now ${at(ready.queryRenderedFeatures(all, "chargers"))}")
        Log.v(ARROW_LOG, "dots $now ${at(ready.queryRenderedFeatures(all, "dots"))}")
        val chosen = scene.pins.indexOfFirst { it.list != null && it.chosen }
        Log.v(ARROW_LOG, "chosen $now $chosen zoom ${"%.2f".format(java.util.Locale.ROOT, ready.cameraPosition.zoom)} ${scene.pins.getOrNull(chosen)?.name.orEmpty()}")
        // The labels and the pale roads of other plans, each with the plan that a tap on it shows.
        val labels = ready.queryRenderedFeatures(all, "pins").mapNotNull { f ->
            val i = f.getNumberProperty("i")?.toInt() ?: return@mapNotNull null
            val plan = scene.pins.getOrNull(i)?.other ?: return@mapNotNull null
            val p = (f.geometry() as? Point)?.let { ready.projection.toScreenLocation(LatLng(it.latitude(), it.longitude())) } ?: return@mapNotNull null
            "$i:${p.x.toInt()}:${p.y.toInt()}:$plan"
        }
        Log.v(ARROW_LOG, "labels $now ${labels.distinct().joinToString(" ")}")
        val roads = scene.otherIds.indices.mapNotNull { n ->
            // The middle of the part of the road that is on the screen.
            val seen = scene.others.getOrNull(n).orEmpty().map { ready.projection.toScreenLocation(LatLng(it.first, it.second)) }.filter { all.contains(it.x, it.y) }
            seen.getOrNull(seen.size / 2)?.let { "${scene.pins.size + n}:${it.x.toInt()}:${it.y.toInt()}:${scene.otherIds[n]}" }
        }
        Log.v(ARROW_LOG, "roads $now ${roads.joinToString(" ")}")
    }

    private val images = PinImages()
    private val watch = FrameWatch()

    /** The car as a part of the map, null while the camera follows it. Set only when it changes, because each change costs a frame. */
    private var carOnMap: Any? = Unit

    /** With the camera behind the car, or as a part of the map. [zoomMs] is the time that the zoom moves on. */
    private fun drawCar(zoomMs: Double = FRAME_STEP_MS) {
        // For the walks of tools/walks: in a debug build `adb shell setprop log.tag.yabrpArrow VERBOSE` logs where each frame draws the arrow, each position (car), each frame MapLibre drew and when the map is seen.
        if (logsArrow()) drawn?.let { Log.v(ARROW_LOG, "arrow ${SystemClock.uptimeMillis()} ${it.first} ${it.second}") }
        drawNear()
        val leads = look(zoomMs)
        mark.visibility = if (leads) View.VISIBLE else View.GONE
        val onMap = drawn?.takeUnless { leads }?.let { it to drawnHeading }
        if (onMap == carOnMap) return
        val source = source("car") ?: return
        carOnMap = onMap
        source.setGeoJson(FeatureCollection.fromFeatures(listOfNotNull(onMap?.let { (at, heading) -> Feature.fromGeometry(Point.fromLngLat(at.second, at.first)).apply { addNumberProperty("heading", heading) } })))
    }

    private var dimmed: Boolean? = null

    /** While driving the main roads step back, so that the route is the brightest line. */
    private fun dim(style: Style, on: Boolean) {
        if (dimmed == on) return
        dimmed = on
        for ((name, normal, dim) in if (dark == true) NIGHT_ROADS else return) {
            for (id in listOf(name, "$name-tunnel")) style.getLayer(id)?.setProperties(lineColor((if (on) dim else normal).toInt()))
        }
    }

    /** The head of the arrow on the road at the next turn. */
    private fun turnHead() = (34 * density).toInt().let { size ->
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { picture ->
            picture.density = (160 * density).toInt()
            val path = Path().apply { moveTo(size / 2f, size * 0.05f); lineTo(size * 0.95f, size * 0.8f); lineTo(size * 0.05f, size * 0.8f); close() }
            Canvas(picture).drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; setShadowLayer(2 * density, 0f, 0f, 0x99000000.toInt()) })
        }
    }

    /** The plate behind a road number. It stretches. */
    private fun shield() = Bitmap.createBitmap((24 * density).toInt(), (16 * density).toInt(), Bitmap.Config.ARGB_8888).also {
        it.density = (160 * density).toInt()
        Canvas(it).drawRoundRect(0f, 0f, it.width.toFloat(), it.height.toFloat(), 4 * density, 4 * density, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1F5E46.toInt() })
    }

    private fun arrow(c: Colours) = (44 * density).toInt().let { size ->
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { picture ->
            picture.density = (160 * density).toInt()
            val canvas = Canvas(picture)
            val half = size / 2f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = c.card.toArgb(); setShadowLayer(3 * density, 0f, density, 0x66000000) }
            canvas.drawCircle(half, half, half - 4 * density, paint)
            paint.clearShadowLayer()
            paint.color = c.charge.toArgb()
            canvas.drawPath(Path().apply { moveTo(half, half * 0.42f); lineTo(half * 1.5f, half * 1.5f); lineTo(half, half * 1.25f); lineTo(half * 0.5f, half * 1.5f); close() }, paint)
        }
    }

    override fun show(scene: Scene, dark: Boolean) {
        this.scene = scene
        wanted = dark
        if (!seen) return
        if (this.dark == dark) return fill()
        this.dark = dark
        style()
    }

    override fun cover(sides: Rect) {
        this.sides = sides
        if (seen) drawCar()
        // The credits stay in the free part.
        map?.uiSettings?.setAttributionMargins(sides.left + 12, 0, 0, sides.bottom + 12)
    }

    override fun fit(points: List<Pair<Double, Double>>) = fit(points, ease = true)

    private fun fit(points: List<Pair<Double, Double>>, ease: Boolean) {
        fitted = points
        if (!seen) {
            missed = true
            return
        }
        if (points.isEmpty() || shown.width == 0) return
        val map = map ?: return
        val room = min((44 * density).toInt(), min(shown.width - sides.left - sides.right, shown.height - sides.top - sides.bottom) / 4)
        val goal = if (points.distinct().size == 1) CameraUpdateFactory.newLatLngZoom(LatLng(points[0].first, points[0].second), if (scene.driving) 16.0 else 11.0)
        else CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().apply { points.forEach { include(LatLng(it.first, it.second)) } }.build(), 0.0, 0.0, sides.left + room, sides.top + room, sides.right + room, sides.bottom + room)
        // An animation over several zooms loads the tiles of each one it passes, for a moment that nobody can read.
        if (ease && abs((goal.getCameraPosition(map)?.zoom ?: 0.0) - map.cameraPosition.zoom) <= 1) map.easeCamera(goal) else map.moveCamera(goal)
    }

    private fun flat() = map?.moveCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().tilt(0.0).bearing(0.0).padding(0.0, 0.0, 0.0, 0.0).build()))

    override fun car(position: Fix?, follow: Boolean) {
        if (following && !follow) {
            if (seen) flat() else missed = true
        }
        val began = follow && !following
        following = follow
        val now = SystemClock.uptimeMillis()
        if (position == null) {
            car = null
            glide.clear()
            drawn = null
            return if (seen) drawCar() else Unit
        }
        if (position !== car) {
            if (logsArrow()) Log.v(ARROW_LOG, "fix $now ${position.lat} ${position.lon} ${position.speedMps}")
            val far = car?.let { distanceM(LatLon(it.lat, it.lon), LatLon(position.lat, position.lon)) > JUMP_M } ?: true
            car = position
            if (position.track == null) glide.fix(now, position)
            if (far) glide.snap(now)
            // Nobody sees it glide. It is at the car when it is seen again.
            if (!seen) return
            if (position.track == null && glide.still && !began) return
        }
        if (began) glide.snap(now)
        if (drawn == null || began) {
            arrowAt(now)?.let { (at, heading) -> drawn = at.lat to at.lon; drawnHeading = heading }
            frameAt = now
            zoomAt = now
            drawCar()
        }
        loop.start()
    }

    /** One refresh of the screen: a frame when the picture moves by a pixel, at most one in [FRAME_MS]. False when nothing moves any more. */
    private fun frame(now: Long): Boolean {
        val (at, heading) = arrowAt(now) ?: return false
        val place = at.lat to at.lon
        val from = drawn ?: place
        val corner = hypot(shown.width.toDouble(), shown.height.toDouble()) / 2
        val turned = (heading - drawnHeading + 540).mod(360.0) - 180
        val zoomBy = if (following && goal == null) ease(closeness, zoomGoal(), (now - zoomAt).toDouble()) - closeness else 0.0
        val settled = (track?.still ?: glide.still) && abs(zoomBy) < 0.001
        val frameMs = if (MapThrift.calmFrames && calm(pace?.second, turned)) CALM_FRAME_MS else FRAME_MS
        if (drawsFrame(now - frameAt, shiftPx(from, place, closeness, turned, zoomBy, density, corner), settled, frameMs, stands = track == null && glide.stands)) {
            drawn = place
            drawnHeading = heading
            drawCar((now - zoomAt).toDouble())
            frameAt = now
            zoomAt = now
            // Only a camera that moves needs a frame. The driver can have moved the map away from the car.
            if (loading || map?.style == null || mark.visibility != View.VISIBLE) watch.rest()
            else if (watch.stuck(now)) {
                android.util.Log.w(TAG, "The map drew nothing for ${STUCK_MS / 1000} s while the car moved. Its style loads again.")
                style(map?.style?.json)
            }
        }
        return !settled
    }

    /** Tiles one level lower at speed, see [MapThrift.lessData]. */
    private var lessNow = false
    private var tileShift = 0.0

    private fun thrift(map: MapLibreMap) {
        lessNow = MapThrift.lessData && following && scene.driving && lessData(pace?.first ?: 0.0, lessNow)
        val shift = tileShift(lessNow, closeness)
        if (shift == tileShift) return
        tileShift = shift
        map.tileLodZoomShift = shift
    }

    /** Puts the camera behind the car: the car low in the free part, the road ahead above it. False when the camera is elsewhere. */
    private fun look(zoomMs: Double): Boolean {
        val (lat, lon) = drawn ?: return false
        val map = map ?: return false
        thrift(map)
        // The driver moved the map. It stays there for a while.
        if (!following || shown.height == 0 || userAt > 0 && SystemClock.uptimeMillis() - userAt < 8_000) return false
        mark.translationX = (sides.left + shown.width - sides.right - mark.width) / 2f
        val bearing = if (northUp) 0.0 else drawnHeading
        // The arrow points up when the map turns with the car.
        mark.rotation = if (northUp) drawnHeading.toFloat() else 0f
        val goal = goal
        if (goal != null) {
            // The charger can be on any side, so the car moves over the map, and the map shows both with the road between them.
            val frame = frame(LatLon(lat, lon), (near + goal).map { LatLon(it.first, it.second) }, bearing, (shown.width - sides.left - sides.right) / density.toDouble(), (shown.height - sides.top - sides.bottom) / density.toDouble())
            mark.translationX += (frame.rightDp * density).toFloat()
            mark.translationY = sides.top + (shown.height - sides.top - sides.bottom) / 2f + (frame.downDp * density).toFloat() - mark.height / 2f
            closeness = frame.zoom
            camera(map, frame.middle.lat, frame.middle.lon, frame.zoom, 0.0, bearing, sides.top.toDouble())
            return true
        }
        mark.translationY = sides.top + (shown.height - sides.top - sides.bottom) * (if (northUp) 0.5f else CAR_AT.toFloat()) - mark.height / 2f
        val top = sides.top + if (northUp) 0.0 else (shown.height - sides.top - sides.bottom) * (2 * CAR_AT - 1)
        closeness = ease(closeness, zoomGoal(), zoomMs)
        tilt = ease(tilt, if (northUp) 0.0 else followTilt(band, (shown.height - sides.top - sides.bottom) * CAR_AT, shown.height.toDouble()), zoomMs)
        camera(map, lat, lon, closeness, tilt, bearing, top)
        return true
    }

    private fun camera(map: MapLibreMap, lat: Double, lon: Double, zoom: Double, tilt: Double, bearing: Double, top: Double) = map.moveCamera(
        CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(LatLng(lat, lon)).zoom(zoom).tilt(tilt).bearing(bearing).padding(sides.left.toDouble(), top, sides.right.toDouble(), sides.bottom.toDouble()).build()),
    )

    /** The first part of the road. It is drawn from the car on, again with every step. The rest is drawn once. */
    private var near = emptyList<Pair<Double, Double>>()
    private var nearDrawnAt = 0L
    private var nearFrom: LatLon? = null
    private val cut = NearCut()

    private var far = emptyList<Pair<Double, Double>>()

    /** The line starts at the car and never behind it. */
    private fun drawNear() {
        val now = SystemClock.uptimeMillis()
        val at = drawn?.let { LatLon(it.first, it.second) } ?: return
        if (!scene.driving || near.size < 2 || !nearAgain(now - nearDrawnAt, nearFrom, at)) return
        nearDrawnAt = now
        nearFrom = at
        // Once for both: the line from the arrow and the road that is left.
        val on = near.from(at, anywhere = rushes)
        val (head, ahead) = cut.step(if (scene.estimate) emptyList() else near.under(at, car?.let { LatLon(it.lat, it.lon) } ?: at, anywhere = rushes, on = on))
        // Both in the same frame, so that no piece is missing between them.
        if (ahead != null) source("ahead")?.setGeoJson(lines(listOf(ahead)))
        source("near")?.setGeoJson(lines(listOf(head)))
        // The next scene can be far away, so the line gets shorter here. Only what is next to the car counts, or a car park would cut it at a later corner.
        // A fast demo is some hundred metres further than the last position.
        near = on ?: near
        if (scene.turn.size > 1) source("turn")?.setGeoJson(lines(listOf(scene.turn.from(at, anywhere = false) ?: scene.turn)))
    }

    private fun moved() {
        userAt = SystemClock.uptimeMillis()
        onMove()
        drawCar()
    }

    override fun pan(dx: Float, dy: Float) {
        moved()
        map?.scrollBy(dx, dy)
    }

    override fun zoom(factor: Float, x: Float, y: Float) {
        moved()
        val by = ln(factor.toDouble()) / ln(2.0)
        map?.moveCamera(if (x >= 0 && y >= 0) CameraUpdateFactory.zoomBy(by, android.graphics.Point(x.toInt(), y.toInt())) else CameraUpdateFactory.zoomBy(by))
    }

    override fun tap(x: Float, y: Float) = Unit

    override fun seen(on: Boolean) {
        if (seen == on) return
        seen = on
        if (logsArrow()) Log.v(ARROW_LOG, "seen ${SystemClock.uptimeMillis()} $on")
        loop.seen = on
        watch.rest()
        if (!on) {
            // Stops the drawing, and the downloads when no other map is seen. The car has a map of its own.
            shown.onPause()
            shown.onStop()
            return
        }
        shown.onStart()
        shown.onResume()
        val now = SystemClock.uptimeMillis()
        glide.snap(now)
        arrowAt(now)?.let { (at, heading) -> drawn = at.lat to at.lon; drawnHeading = heading }
        closeness = zoomGoal()
        if (missed && !following) {
            flat()
            fitted?.let { fit(it, ease = false) }
        }
        missed = false
        wanted?.let { show(scene, it) }
        drawCar()
        if (following) loop.start()
    }

    override fun close() {
        if (logsArrow()) Log.v(ARROW_LOG, "seen ${SystemClock.uptimeMillis()} false")
        loop.seen = false
        map = null
        if (seen) {
            shown.onPause()
            shown.onStop()
        }
        shown.onDestroy()
    }

    private companion object {
        /** The car is this far down in the free part of the map, so that most of it is the road ahead. */
        const val CAR_AT = 0.82
        const val FOLLOW_ZOOM = 15.5

        /** A step this long is no drive. */
        const val JUMP_M = 3_000.0

        /** The tiles, styles and letters that the phone and the car share. MapLibre keeps 50 MB without it. */
        const val CACHE_BYTES = 200_000_000L
        var cacheSet = false
    }
}

/**
 * The images of the labels in the style. A name says all that its image shows, so another image never comes under a name that is in use:
 * MapLibre 13.8 copies an image that is added again to the place that it had in the last layout. With another size since then each frame
 * fails, the new layout never comes, and the map stands still (maplibre-native#4968).
 */
internal class PinImages(private val most: Int = 60) {
    // The last used at the end.
    private val names = LinkedHashSet<String>()

    /** The name for each of the [pins]. A new image is added once. Old ones stay for a while, because the map can still draw the scene before. */
    fun show(pins: List<Pin>, dark: Boolean, add: (String, Pin) -> Unit, remove: (String) -> Unit): List<String> {
        val used = pins.map { "$dark ${it.look}" }
        for ((name, pin) in used.zip(pins)) {
            if (!names.remove(name)) add(name, pin)
            names += name
        }
        names.take((names.size - maxOf(most, used.toSet().size)).coerceAtLeast(0)).forEach { names -= it; remove(it) }
        return used
    }

    /** A new style has none of them. */
    fun clear() = names.clear()
}

/** Without a frame for so long, although each step asks for one, the map is stuck. */
internal const val STUCK_MS = 5_000L

/** The style loads again at most once in this time, also when that did not help. */
internal const val RELOAD_MS = 60_000L

/** Looks whether the map draws while the camera follows the car. */
internal class FrameWatch {
    private var since: Long? = null
    private var steppedAt = 0L
    private var reloadedAt: Long? = null

    /** A frame came, or the map has no reason for one. */
    fun rest() { since = null }

    /** The camera made a step at [now]. True when no frame came in [STUCK_MS] of steps. */
    fun stuck(now: Long): Boolean {
        // The car stood in between.
        if (now - steppedAt > 1_000) since = null
        steppedAt = now
        val from = since ?: now.also { since = it }
        if (now - from < STUCK_MS || reloadedAt.let { it != null && now - it < RELOAD_MS }) return false
        reloadedAt = now
        return true
    }
}

/** Calls [frame] at each refresh of the screen, as long as it says that something moves, and never while nobody sees the map. */
internal class FrameLoop(
    private val post: (Choreographer.FrameCallback) -> Unit = { Choreographer.getInstance().postFrameCallback(it) },
    private val remove: (Choreographer.FrameCallback) -> Unit = { Choreographer.getInstance().removeFrameCallback(it) },
    private val frame: (Long) -> Boolean,
) {
    private var waits = false
    private val callback = Choreographer.FrameCallback {
        waits = false
        if (seen && frame(it / 1_000_000)) start()
    }

    var seen = true
        set(on) {
            field = on
            if (on) return
            remove(callback)
            waits = false
        }

    fun start() {
        if (waits || !seen) return
        waits = true
        post(callback)
    }
}

private const val GROUND_M = 40_075_017.0
private const val ARROW_LOG = "yabrpArrow"

/** The frames that the maps of the phone and the car drew, for the meter of debug builds (docs/measuring.md). Main thread only. */
object MapFrames {
    var phone = 0L
    var car = 0L
}

/** At most one frame in this time while the camera follows the car: 30 frames a second. */
internal const val FRAME_MS = 30L
internal const val FRAME_STEP_MS = 1000 / 30.0

/** Less movement on the screen than this is no frame. */
internal const val MIN_SHIFT_PX = 1.0

/** One step of the car on the map, from [from] to [to], turning by [turn] degrees from [start]. [place] and [heading] at a [part] of it. */
internal class Step(val from: Pair<Double, Double>, val to: Pair<Double, Double>, val start: Double, val turn: Double) {
    fun place(part: Double) = from.first + (to.first - from.first) * part to from.second + (to.second - from.second) * part

    // A turn is over sooner than the way, or the map would swing late.
    fun heading(part: Double) = (start + turn * min(1.0, part * 1.5)).mod(360.0)
}

/** The zoom goes to [goal] by 4% of the way in each 33 ms: the 4% a frame that it had at 30 frames a second, also when frames are left out. */
internal fun ease(zoom: Double, goal: Double, ms: Double) = goal + (zoom - goal) * 0.96.pow(ms / FRAME_STEP_MS)

/**
 * How far the picture moves on the screen, in pixels, when the camera goes from [a] to [b] at [zoom], turns by [turnDeg] and zooms by
 * [zoomBy]: at the car for the way, and at [cornerPx] from it for the turn and the zoom.
 */
internal fun shiftPx(a: Pair<Double, Double>, b: Pair<Double, Double>, zoom: Double, turnDeg: Double, zoomBy: Double, density: Float, cornerPx: Double): Double {
    val metresPerPx = cos(Math.toRadians(a.first)) * GROUND_M / (512 * 2.0.pow(zoom)) / density
    return distanceM(LatLon(a.first, a.second), LatLon(b.first, b.second)) / metresPerPx + cornerPx * (abs(Math.toRadians(turnDeg)) + abs(2.0.pow(zoomBy) - 1))
}

/** A frame when the picture has moved by a pixel, at most one in [FRAME_MS], and the last one of a movement when it moves at all. */
internal fun drawsFrame(sinceMs: Long, shiftPx: Double, last: Boolean, frameMs: Long = FRAME_MS, stands: Boolean = false) =
    if (last) shiftPx >= (if (stands) LAST_SHIFT_PX else 0.0) && shiftPx > 0 else sinceMs >= frameMs && shiftPx >= MIN_SHIFT_PX

/**
 * While the car stands, the last frame of a movement only for a shift that the eye can see. A car that stands more than 12 m beside the
 * road, at a charger for one, gets a position each second, and the arrow turns and moves by a fraction of a pixel each time: each such
 * frame cost MapLibre some frames more, 8 a second in the walk "maps".
 */
internal const val LAST_SHIFT_PX = 0.5

/** At most one frame in this time on a straight road without a turn near, when [MapThrift.calmFrames] is on: 20 frames a second. */
internal const val CALM_FRAME_MS = 50L

/** A straight road: no turn within 500 m, and the arrow does not turn. */
internal fun calm(turnM: Double?, turnedDeg: Double) = (turnM ?: Double.MAX_VALUE) > 500 && abs(turnedDeg) < 0.5

/** What the map may leave out to save battery and data. The battery test compares them on a phone. Main thread only. */
object MapThrift {
    /** Map tiles one level lower at speed: a quarter of the map data, without the names of small roads and some houses. */
    var lessData = false

    /** 20 frames a second instead of 30 on a straight road. */
    var calmFrames = false
}

/** Less data from above 85 km/h until below 75 km/h, so that a speed around 80 does not switch it back and forth. */
internal fun lessData(kmh: Double, was: Boolean) = if (was) kmh >= 75 else kmh > 85

/**
 * The shift that brings the road zooms of speed (14.1 and 14.8) just below 14: MapLibre takes the tiles of floor(zoom + shift), so z13.
 * Not when the map comes close for a turn, where the small roads and exits count.
 */
internal fun tileShift(on: Boolean, zoom: Double) = if (!on || zoom >= 15.0 || zoom < 14.0) 0.0 else kotlin.math.floor((13.95 - zoom) * 20) / 20

/** What a flat map shows: its [middle], and where the car is on it, in dp from there. */
internal class Frame(val middle: LatLon, val zoom: Double, val rightDp: Double, val downDp: Double)

/** The closest look with the [car] and all of [places] on a free part of [wide] times [high] dp, with [bearing] at the top. */
internal fun frame(car: LatLon, places: List<LatLon>, bearing: Double, wide: Double, high: Double): Frame {
    val turn = Math.toRadians(bearing)
    val spots = places.map { place -> (eastM(car, place) to northM(car, place)).let { (east, north) -> east * cos(turn) - north * sin(turn) to north * cos(turn) + east * sin(turn) } } + (0.0 to 0.0)
    val (left, right) = spots.minOf { it.first } to spots.maxOf { it.first }
    val (low, up) = spots.minOf { it.second } to spots.maxOf { it.second }
    // The large label of the charger stands above its place.
    val (side, above, below) = Triple(75.0, 90.0, 45.0)
    val metresPerDp = maxOf((right - left) / (wide - 2 * side).coerceAtLeast(60.0), (up - low) / (high - above - below).coerceAtLeast(60.0), cos(Math.toRadians(car.lat)) * GROUND_M / (512 * 2.0.pow(17.3)))
    val x = (left + right) / 2
    val y = (low + up) / 2 + (above - below) / 2 * metresPerDp
    val north = y * cos(turn) - x * sin(turn)
    val east = y * sin(turn) + x * cos(turn)
    val metresPerLat = GROUND_M / 360
    return Frame(
        LatLon(car.lat + north / metresPerLat, car.lon + east / (metresPerLat * cos(Math.toRadians(car.lat)))),
        ln(cos(Math.toRadians(car.lat)) * GROUND_M / (512 * metresPerDp)) / ln(2.0), -x / metresPerDp, y / metresPerDp,
    )
}

/** The first [metres] of a road and the rest. Both have the point between them. */
internal fun List<Pair<Double, Double>>.splitAt(metres: Double): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>> {
    var passed = 0.0
    val end = (1 until size).firstOrNull { i -> passed += distanceM(LatLon(this[i - 1].first, this[i - 1].second), LatLon(this[i].first, this[i].second)); passed > metres } ?: return this to emptyList()
    return take(end + 1) to drop(end)
}

/**
 * The road from the [car] on. The same road can come twice, in and out of a charger, so the first pass next to the car counts and not the
 * nearest one. Null when the car is beside the road. With [anywhere] the car can also be further along than the counted metres say.
 */
internal fun List<Pair<Double, Double>>.from(car: LatLon, anywhere: Boolean = true): List<Pair<Double, Double>>? {
    // Only the first 300 m count below, so a road of some kilometres is not measured whole at each frame.
    val at = arrayListOf(0.0)
    while (at.size < size && at.last() <= 300.0) at += at.last() + distanceM(LatLon(this[at.size - 1].first, this[at.size - 1].second), LatLon(this[at.size].first, this[at.size].second))
    val line = subList(0, at.size).map { LatLon(it.first, it.second) }
    // Far along the road counts like far beside it, because the car glides straight over a bend and can come close to a later piece there.
    fun first(within: Double) = (0 until line.lastIndex).takeWhile { at[it] <= within }.map { i -> line.nearest(car, i, i + 1).let { Spot(i, it.part, it.distanceM) } }
        .filter { it.distanceM < 30 }.minByOrNull { it.distanceM + 0.25 * (at[it.index] + it.part * (at[it.index + 1] - at[it.index])) }
    val spot = first(60.0) ?: first(300.0) ?: (if (anywhere) map { LatLon(it.first, it.second) }.nearest(car).takeIf { it.distanceM < 80 } else null) ?: return null
    val (a, b) = this[spot.index] to this[minOf(spot.index + 1, lastIndex)]
    return listOf(a.first + (b.first - a.first) * spot.part to a.second + (b.second - a.second) * spot.part) + drop(spot.index + 1)
}

/**
 * The road under the [drawn] car. It glides to its [newest] place, where this road begins, so until then it is behind the first point.
 * The nearest piece can then be a much later one, around the corner of a car park.
 */
internal fun List<Pair<Double, Double>>.under(drawn: LatLon, newest: LatLon, anywhere: Boolean = false, on: List<Pair<Double, Double>>? = from(drawn, anywhere)): List<Pair<Double, Double>> {
    // On the road the line begins exactly at the arrow, also when the arrow is a few metres beside the line or cuts a corner.
    if (on != null && on.first() != first() && distanceM(drawn, LatLon(on.first().first, on.first().second)) in 0.5..ON_LINE_M) return listOf(drawn.lat to drawn.lon) + on
    val rest = on ?: this
    // Further away it would be a line across the map and no road.
    return if (rest.first() == first() && distanceM(drawn, newest) > 1 && distanceM(drawn, LatLon(first().first, first().second)) < LAG_M) listOf(drawn.lat to drawn.lon) + rest else rest
}

internal fun lines(lines: List<List<Pair<Double, Double>>>): FeatureCollection = FeatureCollection.fromFeatures(lines.filter { it.size > 1 }.map { line -> Feature.fromGeometry(LineString.fromLngLats(line.map { Point.fromLngLat(it.second, it.first) })) })

/**
 * The line from the arrow in two pieces: a short head that is drawn again with each step of the arrow, and the road after it, drawn again only
 * when the car has passed where it begins. Each drawing costs the main thread by the points of the line.
 */
internal class NearCut {
    private var from: Pair<Double, Double>? = null
    private var cleared = false

    fun reset() {
        from = null
        cleared = false
    }

    /** The head of [line], and the rest of it when the rest is new. Both share the point between them. */
    fun step(line: List<Pair<Double, Double>>): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>?> {
        val at = from?.let(line::indexOf) ?: -1
        if (at >= 1) return line.subList(0, at + 1) to null
        if (line.size < 2) {
            from = null
            return line to (if (cleared) null else emptyList<Pair<Double, Double>>().also { cleared = true })
        }
        fun metres(i: Int) = distanceM(LatLon(line[i - 1].first, line[i - 1].second), LatLon(line[i].first, line[i].second))
        var end = 1
        var passed = metres(1)
        while (end < line.lastIndex && passed < HEAD_M) passed += metres(++end)
        from = line[end]
        cleared = false
        return line.subList(0, end + 1) to line.subList(end, line.size)
    }

    private companion object {
        const val HEAD_M = 300.0
    }
}

/** The line is drawn from the arrow again once it moved by a metre, and at least every 80 ms. */
internal fun nearAgain(sinceMs: Long, from: LatLon?, at: LatLon) = sinceMs >= 80 || from == null || distanceM(from, at) >= 1.0

/** What a fast car drives between two positions, and some more. */
private const val LAG_M = 60.0

/** The arrow is on the line, a bit beside it at most. */
private const val ON_LINE_M = 15.0

/** So much of the road ahead is drawn again with every step of the car. */
private const val NEAR_ROAD_M = 3_000.0

private val NIGHT_ROADS = listOf(Triple("motorway", 0xFFC3C7CF, 0xFF6B717D), Triple("trunk", 0xFFA5AAB4, 0xFF646A75), Triple("primary", 0xFF868B95, 0xFF5B606A), Triple("secondary", 0xFF666B75, 0xFF50555E), Triple("ramp", 0xFF7B7F88, 0xFF575C66))

/**
 * Far ahead when the car is fast, and close at a turn, so that the driver sees which way. In steps: a zoom that moves all the time loads the
 * same place again at each level of the tiles. [band] is the step of the speed, see [speedBand].
 */
internal fun followZoom(pace: Pair<Double, Double?>?, band: Int = speedBand(pace?.first ?: 0.0)): Double {
    val turn = (pace ?: return 15.5).second
    val road = ROAD_ZOOMS[band]
    return if (turn == null || turn > 700) road else maxOf(road, if (turn > 300) 16.0 else 16.6)
}

/** The road goes by a few times faster on the screen than on a real drive, and not [times] as fast. */
internal fun demoZoom(times: Int) = 15.0 - 0.6 * ln(times.toDouble()) / ln(2.0)

private val ROAD_ZOOMS = listOf(16.2, 15.5, 14.8, 14.1)

/** More of the road ahead at speed. */
private val TILTS = listOf(50.0, 52.0, 54.0, 55.0)

/** MapLibre's field of view, from top to bottom of the map. */
private const val VIEW_DEG = 36.87

/** The top of the free part stays this far below the horizon, so the map loads no tiles far away that nobody can read. */
private const val BELOW_HORIZON_DEG = 15.0

/** The tilt for the step [band] of the speed, with the car [abovePx] below the top of the free part of a map [highPx] high. */
internal fun followTilt(band: Int, abovePx: Double, highPx: Double): Double {
    val distance = highPx / 2 / kotlin.math.tan(Math.toRadians(VIEW_DEG / 2))
    return min(TILTS[band], 90 - BELOW_HORIZON_DEG - Math.toDegrees(kotlin.math.atan(abovePx / distance)))
}
private val BAND_KMH = listOf(45.0, 75.0, 100.0)

/** The step of the speed. It changes from the one [before] only when the speed is clearly in another, so a steady speed keeps its zoom. */
internal fun speedBand(kmh: Double, before: Int? = null): Int {
    val plain = BAND_KMH.count { kmh >= it }
    if (before == null || plain == before) return plain
    // Some km/h past the edge, or the zoom would go back and forth at 75 km/h.
    return if (plain > before && kmh >= BAND_KMH[plain - 1] + 6 || plain < before && kmh < BAND_KMH[plain] - 6) plain else before
}
