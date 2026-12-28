package yabrp.android

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.compose.ui.graphics.toArgb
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
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.iconAllowOverlap
import org.maplibre.android.style.layers.PropertyFactory.iconAnchor
import org.maplibre.android.style.layers.PropertyFactory.iconIgnorePlacement
import org.maplibre.android.style.layers.PropertyFactory.iconImage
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
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.eastM
import yabrp.shared.geo.northM
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sin

/** PROTOTYPE. Vector maps from OpenStreetMap, drawn by MapLibre. OpenFreeMap serves them without a key, and anybody can host them. */
class LibreMap(private val context: Context, private val density: Float, private val info: Boolean = true) : KeylessMap {
    override var onNote: (String?) -> Unit = {}
    override var onMove: () -> Unit = {}
    override var northUp = false
        set(value) {
            if (field == value) return
            field = value
            drawCar()
        }
    override var pace: Pair<Double, Double?>? = null

    /** Goes to its goal bit by bit, so the map does not jump. */
    private var closeness = FOLLOW_ZOOM
    override var onDrag: ((Pair<Double, Double>, Pair<Double, Double>) -> Unit)? = null

    /** The place on the road that the finger holds. */
    private var held: Pair<Double, Double>? = null
    private var heldAt = PointF()
    override var onTap: ((Int) -> Unit)? = null
    override var onLongPress: ((Double, Double) -> Unit)? = null
    private var map: MapLibreMap? = null
    private var scene = Scene()
    private var dark: Boolean? = null
    private var loading = false
    private var sides = Rect()
    private var car: Pair<Double, Double>? = null
    private var heading = 0.0

    /** Where the car is drawn. It glides from one position to the next, and the camera with it, so the car never leaves its place on the screen. */
    private var drawn: Pair<Double, Double>? = null
    private var drawnHeading = 0.0
    private var movedAt = 0L
    private var glide: ValueAnimator? = null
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
        // Without a texture the map lies in a window of its own, which a car surface does not have.
        shown = MapView(context, MapLibreMapOptions.createFromAttributes(context).textureMode(true).foregroundLoadColor(0xFF101114.toInt()).logoEnabled(false).pixelRatio(density))
        // Android would lay a pale film over the whole map when it has the focus of a keyboard.
        if (Build.VERSION.SDK_INT >= 26) shown.defaultFocusHighlightEnabled = false
        shown.onCreate(null)
        shown.addView(mark, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        shown.onStart()
        shown.onResume()
        shown.addOnDidFailLoadingMapListener { loading = false; onNote("The map did not load: $it") }
        shown.addOnDidFinishLoadingMapListener { onNote(null) }
        shown.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) shown.post { fitted?.let(::fit) } }
        listen()
        shown.getMapAsync { ready ->
            map = ready
            // It would lie on the clock of the phone, and the arrow of the car says the same.
            ready.uiSettings.isCompassEnabled = false
            ready.uiSettings.isAttributionEnabled = info
            ready.uiSettings.setAttributionTintColor(android.graphics.Color.GRAY)
            ready.addOnCameraMoveStartedListener { if (it == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) moved() }
            ready.addOnMapClickListener { place ->
                val at = ready.projection.toScreenLocation(place)
                val hit = ready.queryRenderedFeatures(PointF(at.x, at.y), "pins").firstOrNull()?.getNumberProperty("i")
                hit?.let { onTap?.invoke(it.toInt()) }
                hit != null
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

    private fun style() {
        val map = map ?: return
        val dark = dark ?: return
        // Two at once mix up their answers, and the map stays empty or in the old look.
        if (loading) return
        loading = true
        val look = if (dark) Style.Builder().fromJson(context.assets.open("map-night.json").bufferedReader().use { it.readText() }) else Style.Builder().fromUri("https://tiles.openfreemap.org/styles/liberty")
        map.setStyle(look) { style ->
            loading = false
            dimmed = null
            if (this.dark != dark) return@setStyle style()
            val c = colours(dark)
            if (dark) style.addImage("shield", shield(), listOf(ImageStretches(6 * density, 18 * density)), listOf(ImageStretches(5 * density, 11 * density)), ImageContent(4 * density, 2 * density, 20 * density, 14 * density))
            val arrow = arrow(c)
            style.addImage("arrow", arrow)
            mark.setImageBitmap(arrow)
            for (name in listOf("others", "later", "rest", "road", "next", "failed", "sea", "turn", "turn-head", "held", "car", "pins")) style.addSource(GeoJsonSource(name))
            // Below the first label, so that the line never cuts a road sign.
            val labels = style.layers.firstOrNull { it is SymbolLayer }?.id
            fun add(layer: Layer) = if (labels != null) style.addLayerBelow(layer, labels) else style.addLayer(layer)
            // Wider than any road under it, at every zoom.
            fun wide(share: Float, more: Float) = Expression.interpolate(Expression.exponential(1.4f), Expression.zoom(), *listOf(5 to 6f, 10 to 8f, 14 to 15f, 16 to 24f, 18 to 42f).map { (zoom, wide) -> Expression.stop(zoom, wide * share + more) }.toTypedArray())
            fun line(id: String, source: String, color: Int, share: Float, more: Float = 0f) = LineLayer(id, source)
                .withProperties(lineColor(color), lineWidth(wide(share, more)), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND))
            add(line("others", "others", c.route.toArgb(), 0.7f).apply { setProperties(lineOpacity(0.45f)) })
            add(line("later", "later", c.route.toArgb(), 0.4f).apply { setProperties(lineOpacity(0.5f)) })
            add(line("rest-edge", "rest", c.routeEdge.toArgb(), 1f, 4f))
            add(line("rest", "rest", c.muted.toArgb(), 1f))
            add(line("road-edge", "road", c.routeEdge.toArgb(), 1f, 4f))
            add(line("next-edge", "next", c.routeEdge.toArgb(), 1f, 4f))
            add(line("next", "next", c.routeNext.toArgb(), 1f))
            add(line("road", "road", c.route.toArgb(), 1f))
            add(line("failed", "failed", c.bad.toArgb(), 1f))
            add(line("sea-edge", "sea", c.routeEdge.toArgb(), 0.6f, 4f))
            add(line("sea", "sea", c.route.toArgb(), 0.5f).apply { setProperties(lineDasharray(arrayOf(0.1f, 2.5f))) })
            add(line("turn", "turn", android.graphics.Color.WHITE, 0.42f))
            style.addImage("turn-head", turnHead())
            style.addLayer(SymbolLayer("turn-head", "turn-head").withProperties(iconImage("turn-head"), iconRotate(Expression.get("heading")), iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP), iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_MAP), iconAllowOverlap(true), iconIgnorePlacement(true)))
            style.addLayer(CircleLayer("held", "held").withProperties(circleRadius(12f), circleColor(c.accent.toArgb()), circleStrokeColor(c.routeEdge.toArgb()), circleStrokeWidth(3f)))
            style.addLayer(SymbolLayer("car", "car").withProperties(iconImage("arrow"), iconRotate(Expression.get("heading")), iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP), iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_MAP), iconAllowOverlap(true), iconIgnorePlacement(true)))
            style.addLayer(
                SymbolLayer("pins", "pins").withProperties(
                    iconImage("{image}"), iconAnchor(Property.ICON_ANCHOR_BOTTOM), iconAllowOverlap(true), iconIgnorePlacement(true), symbolSortKey(Expression.get("i")),
                ),
            )
            fill()
        }
    }

    private fun source(name: String) = map?.style?.takeIf { it.isFullyLoaded }?.getSourceAs<GeoJsonSource>(name)

    private fun fill() {
        fun point(place: Pair<Double, Double>) = Point.fromLngLat(place.second, place.first)
        fun lines(lines: List<List<Pair<Double, Double>>>) = FeatureCollection.fromFeatures(lines.filter { it.size > 1 }.map { Feature.fromGeometry(LineString.fromLngLats(it.map(::point))) })
        val style = map?.style?.takeIf { it.isFullyLoaded } ?: return
        source("others")?.setGeoJson(lines(scene.others))
        source("rest")?.setGeoJson(lines(listOf(scene.rest)))
        // An estimate is no road, so it is dashed like a crossing.
        val parts = scene.parts.ifEmpty { listOf(scene.road.takeUnless { scene.estimate }.orEmpty()) }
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
        source("later")?.setGeoJson(lines(listOf(scene.later)))
        source("failed")?.setGeoJson(lines(scene.failed))
        source("sea")?.setGeoJson(lines(scene.crossings.map { it.line } + listOf(scene.road.takeIf { scene.estimate }.orEmpty())))
        val pins = scene.pins.mapIndexed { i, pin ->
            style.addImage("pin$i", pinBitmap(context, density, pin, colours(dark == true)).apply { density = (160 * this@LibreMap.density).toInt() })
            Feature.fromGeometry(point(pin.lat to pin.lon)).apply { addStringProperty("image", "pin$i"); addNumberProperty("i", i) }
        }
        source("pins")?.setGeoJson(FeatureCollection.fromFeatures(pins))
        drawCar()
    }

    /** With the camera behind the car, or as a part of the map. */
    private fun drawCar() {
        val leads = look()
        mark.visibility = if (leads) View.VISIBLE else View.GONE
        source("car")?.setGeoJson(FeatureCollection.fromFeatures(listOfNotNull(drawn?.takeUnless { leads }?.let { (lat, lon) -> Feature.fromGeometry(Point.fromLngLat(lon, lat)).apply { addNumberProperty("heading", drawnHeading) } })))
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
        if (this.dark == dark) return fill()
        this.dark = dark
        style()
    }

    override fun cover(sides: Rect) {
        this.sides = sides
        drawCar()
        // The credits stay in the free part.
        map?.uiSettings?.setAttributionMargins(sides.left + 12, 0, 0, sides.bottom + 12)
    }

    override fun fit(points: List<Pair<Double, Double>>) {
        fitted = points
        if (points.isEmpty() || shown.width == 0) return
        val map = map ?: return
        val room = min((44 * density).toInt(), min(shown.width - sides.left - sides.right, shown.height - sides.top - sides.bottom) / 4)
        if (points.distinct().size == 1) return map.easeCamera(CameraUpdateFactory.newLatLngZoom(LatLng(points[0].first, points[0].second), 11.0))
        val box = LatLngBounds.Builder().apply { points.forEach { include(LatLng(it.first, it.second)) } }.build()
        map.easeCamera(CameraUpdateFactory.newLatLngBounds(box, 0.0, 0.0, sides.left + room, sides.top + room, sides.right + room, sides.bottom + room))
    }

    override fun car(position: Pair<Double, Double>?, follow: Boolean) {
        val before = car
        car = position
        if (following && !follow) map?.moveCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().tilt(0.0).bearing(0.0).padding(0.0, 0.0, 0.0, 0.0).build()))
        val began = follow && !following
        following = follow
        glide?.cancel()
        val from = drawn
        if (position == null || from == null || before == null) {
            drawn = position
            return drawCar()
        }
        val metres = LatLon(before.first, before.second) to LatLon(position.first, position.second)
        val (east, north) = eastM(metres.first, metres.second) to northM(metres.first, metres.second)
        if (hypot(east, north) > 3) heading = Math.toDegrees(atan2(east, north))
        val now = SystemClock.uptimeMillis()
        // As long as the last step took, so the next one starts where this one ends.
        val time = (now - movedAt).coerceIn(100, 1_000)
        movedAt = now
        if (began || hypot(east, north) > JUMP_M) {
            drawn = position
            drawnHeading = heading
            return drawCar()
        }
        val turn = (heading - drawnHeading + 540).mod(360.0) - 180
        val start = drawnHeading
        var frameAt = 0L
        glide = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = time
            interpolator = LinearInterpolator()
            addUpdateListener {
                val part = it.animatedFraction.toDouble()
                val at = SystemClock.uptimeMillis()
                if (part < 1 && at - frameAt < FRAME_MS) return@addUpdateListener
                frameAt = at
                drawn = from.first + (position.first - from.first) * part to from.second + (position.second - from.second) * part
                // A turn is over sooner than the way, or the map would swing late.
                drawnHeading = (start + turn * min(1.0, part * 1.5)).mod(360.0)
                drawCar()
            }
            start()
        }
    }

    /** Puts the camera behind the car: the car low in the free part, the road ahead above it. False when the camera is elsewhere. */
    private fun look(): Boolean {
        val (lat, lon) = drawn ?: return false
        val map = map ?: return false
        // The driver moved the map. It stays there for a while.
        if (!following || shown.height == 0 || userAt > 0 && SystemClock.uptimeMillis() - userAt < 8_000) return false
        mark.translationX = (sides.left + shown.width - sides.right - mark.width) / 2f
        val goal = scene.goal
        // With the charger near, the car stands in the middle, because the charger can be on any side of it.
        val middle = northUp || goal != null
        mark.translationY = sides.top + (shown.height - sides.top - sides.bottom) * (if (middle) 0.5f else CAR_AT.toFloat()) - mark.height / 2f
        // The arrow points up when the map turns with the car.
        mark.rotation = if (northUp) drawnHeading.toFloat() else 0f
        val top = sides.top + if (middle) 0.0 else (shown.height - sides.top - sides.bottom) * (2 * CAR_AT - 1)
        map.moveCamera(
            CameraUpdateFactory.newCameraPosition(
                CameraPosition.Builder().target(LatLng(lat, lon)).zoom(if (goal == null) glide(followZoom(pace)) else zoomFor(lat to lon, goal, if (northUp) 0.0 else drawnHeading)).tilt(if (middle) 0.0 else 50.0).bearing(if (northUp) 0.0 else drawnHeading).padding(sides.left.toDouble(), top, sides.right.toDouble(), sides.bottom.toDouble()).build(),
            ),
        )
        return true
    }

    /** As close as both fit, with room for the label of the charger. */
    private fun zoomFor(car: Pair<Double, Double>, goal: Pair<Double, Double>, bearing: Double) = zoomFor(
        LatLon(car.first, car.second), LatLon(goal.first, goal.second), bearing, (shown.width - sides.left - sides.right) / density.toDouble(), (shown.height - sides.top - sides.bottom) / density.toDouble(),
    )

    private fun glide(to: Double): Double {
        closeness += (to - closeness) * 0.04
        return closeness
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

    override fun close() {
        glide?.cancel()
        map = null
        shown.onPause()
        shown.onStop()
        shown.onDestroy()
    }

    private companion object {
        /** The car is this far down in the free part of the map. */
        const val CAR_AT = 0.72
        const val FOLLOW_ZOOM = 15.5
        const val FRAME_MS = 30L

        /** A step this long is no drive. */
        const val JUMP_M = 3_000.0
    }
}

private const val GROUND_M = 40_075_017.0

/** The zoom of a flat map with the [car] in the middle and [bearing] at the top, on a free part of [wide] times [high] dp, so that the [goal] is on it too. */
internal fun zoomFor(car: LatLon, goal: LatLon, bearing: Double, wide: Double, high: Double): Double {
    val turn = Math.toRadians(bearing)
    val (east, north) = eastM(car, goal) to northM(car, goal)
    val up = abs(north * cos(turn) + east * sin(turn))
    val side = abs(east * cos(turn) - north * sin(turn))
    // The large label stands above its place, and the card and the buttons cover some of the edge.
    val metresPerDp = maxOf(side / (wide / 2 - 70).coerceAtLeast(40.0), up / (high / 2 - 110).coerceAtLeast(40.0), 0.01)
    return (ln(cos(Math.toRadians(car.lat)) * GROUND_M / (512 * metresPerDp)) / ln(2.0)).coerceIn(12.0, 17.5)
}

private val NIGHT_ROADS = listOf(Triple("motorway", 0xFFC3C7CF, 0xFF6B717D), Triple("trunk", 0xFFA5AAB4, 0xFF646A75), Triple("primary", 0xFF868B95, 0xFF5B606A), Triple("secondary", 0xFF666B75, 0xFF50555E), Triple("ramp", 0xFF7B7F88, 0xFF575C66))

/** Far ahead when the car is fast, and close at a turn, so that the driver sees which way. */
internal fun followZoom(pace: Pair<Double, Double?>?): Double {
    val (kmh, turn) = pace ?: return 15.5
    val road = 16.2 - (kmh.coerceIn(30.0, 110.0) - 30) / 80 * 2.0
    if (turn == null || turn > 700) return road
    return maxOf(road, 15.4 + (1 - turn / 700) * 1.6)
}
