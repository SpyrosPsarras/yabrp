package yabrp.android

import android.content.Context
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import androidx.compose.ui.graphics.toArgb
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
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
import org.maplibre.android.style.layers.PropertyFactory.lineCap
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineDasharray
import org.maplibre.android.style.layers.PropertyFactory.lineJoin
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
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min

/** PROTOTYPE. Vector maps from OpenStreetMap, drawn by MapLibre. OpenFreeMap serves them without a key, and anybody can host them. */
class LibreMap(private val context: Context, private val density: Float) : KeylessMap {
    override var onNote: (String?) -> Unit = {}
    override var onTap: ((Int) -> Unit)? = null
    private var map: MapLibreMap? = null
    private var scene = Scene()
    private var dark: Boolean? = null
    private var loading = false
    private var sides = Rect()
    private var car: Pair<Double, Double>? = null
    private var heading = 0.0
    private var following = false
    private var userAt = 0L
    private var fitted: List<Pair<Double, Double>>? = null

    private val shown: MapView

    init {
        MapLibre.getInstance(context)
        // Without a texture the map lies in a window of its own, which a car surface does not have.
        shown = MapView(context, MapLibreMapOptions.createFromAttributes(context).textureMode(true).logoEnabled(false).pixelRatio(density))
        shown.onCreate(null)
        shown.onStart()
        shown.onResume()
        shown.addOnDidFailLoadingMapListener { loading = false; onNote("The map did not load: $it") }
        shown.addOnDidFinishLoadingMapListener { onNote(null) }
        shown.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) shown.post { fitted?.let(::fit) } }
        shown.getMapAsync { ready ->
            map = ready
            ready.addOnCameraMoveStartedListener { if (it == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) userAt = SystemClock.uptimeMillis() }
            ready.addOnMapClickListener { place ->
                val at = ready.projection.toScreenLocation(place)
                val hit = ready.queryRenderedFeatures(PointF(at.x, at.y), "pins").firstOrNull()?.getNumberProperty("i")
                hit?.let { onTap?.invoke(it.toInt()) }
                hit != null
            }
            style()
            fitted?.let(::fit)
        }
    }

    override val view: View get() = shown

    private fun style() {
        val map = map ?: return
        val dark = dark ?: return
        // Two at once mix up their answers, and the map stays empty or in the old look.
        if (loading) return
        loading = true
        map.setStyle(Style.Builder().fromUri("https://tiles.openfreemap.org/styles/" + if (dark) "fiord" else "liberty")) { style ->
            loading = false
            if (this.dark != dark) return@setStyle style()
            val c = colours(dark)
            for (name in listOf("road", "failed", "sea", "car", "pins")) style.addSource(GeoJsonSource(name))
            fun line(id: String, source: String, color: Int, wide: Float) = LineLayer(id, source)
                .withProperties(lineColor(color), lineWidth(wide), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND))
            style.addLayer(line("road-edge", "road", c.panel.toArgb(), 10f))
            style.addLayer(line("road", "road", c.accent.toArgb(), 6f))
            style.addLayer(line("failed", "failed", c.bad.toArgb(), 6f))
            style.addLayer(line("sea-edge", "sea", c.panel.toArgb(), 8f))
            style.addLayer(line("sea", "sea", c.accent.toArgb(), 4f).apply { setProperties(lineDasharray(arrayOf(0.1f, 2.5f))) })
            style.addLayer(CircleLayer("car", "car").withProperties(circleRadius(8f), circleColor(c.charge.toArgb()), circleStrokeWidth(4f), circleStrokeColor(c.panel.toArgb())))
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
        source("road")?.setGeoJson(lines(listOf(scene.road)))
        source("failed")?.setGeoJson(lines(scene.failed))
        source("sea")?.setGeoJson(lines(scene.crossings.map { listOf(it.from, it.to) }))
        val pins = scene.pins.mapIndexed { i, pin ->
            style.addImage("pin$i", pinBitmap(context, density, pin, colours(dark == true)).apply { density = (160 * this@LibreMap.density).toInt() })
            Feature.fromGeometry(point(pin.lat to pin.lon)).apply { addStringProperty("image", "pin$i"); addNumberProperty("i", i) }
        }
        source("pins")?.setGeoJson(FeatureCollection.fromFeatures(pins))
        source("car")?.setGeoJson(FeatureCollection.fromFeatures(listOfNotNull(car?.let { Feature.fromGeometry(point(it)) })))
    }

    override fun show(scene: Scene, dark: Boolean) {
        this.scene = scene
        if (this.dark == dark) return fill()
        this.dark = dark
        style()
    }

    override fun cover(sides: Rect) {
        this.sides = sides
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
        source("car")?.setGeoJson(FeatureCollection.fromFeatures(listOfNotNull(position?.let { Feature.fromGeometry(Point.fromLngLat(it.second, it.first)) })))
        if (following && !follow) map?.easeCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().tilt(0.0).bearing(0.0).build()))
        following = follow
        // The driver moved the map. It stays there for a while.
        if (!follow || position == null || SystemClock.uptimeMillis() - userAt < 8_000) return
        if (before != null) {
            val (a, b) = LatLon(before.first, before.second) to LatLon(position.first, position.second)
            if (hypot(eastM(a, b), northM(a, b)) > 3) heading = Math.toDegrees(atan2(eastM(a, b), northM(a, b)))
        }
        val top = sides.top + (shown.height - sides.top - sides.bottom) * 0.35
        val camera = CameraPosition.Builder().target(LatLng(position.first, position.second)).zoom(15.5).tilt(50.0).bearing(heading)
            .padding(sides.left.toDouble(), top, sides.right.toDouble(), sides.bottom.toDouble()).build()
        map?.easeCamera(CameraUpdateFactory.newCameraPosition(camera), 1_000, false)
    }

    override fun pan(dx: Float, dy: Float) {
        userAt = SystemClock.uptimeMillis()
        map?.scrollBy(dx, dy)
    }

    override fun zoom(factor: Float, x: Float, y: Float) {
        userAt = SystemClock.uptimeMillis()
        val by = ln(factor.toDouble()) / ln(2.0)
        map?.moveCamera(if (x >= 0 && y >= 0) CameraUpdateFactory.zoomBy(by, android.graphics.Point(x.toInt(), y.toInt())) else CameraUpdateFactory.zoomBy(by))
    }

    override fun tap(x: Float, y: Float) = Unit

    override fun close() {
        map = null
        shown.onPause()
        shown.onStop()
        shown.onDestroy()
    }
}
