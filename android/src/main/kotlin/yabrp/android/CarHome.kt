package yabrp.android

import android.Manifest
import android.location.LocationManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.ParkedOnlyOnClickListener
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MapController
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import yabrp.android.drive.LOCATION_ASK
import yabrp.android.drive.driving
import yabrp.shared.api.ChargerSearch
import yabrp.shared.api.FoundCharger
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.encodePolyline
import kotlin.math.roundToInt

/** Google's rule VI-1 for everything that sends the driver to the phone. */
const val LOOK_LATER = "Look at your phone only when you are parked."

private const val NEAR_M = 30_000.0
private const val FAST_KW = 50.0

fun row(title: String, vararg texts: String?): Row.Builder = Row.Builder().setTitle(title.ifBlank { "yabrp" }).also { row -> texts.filterNotNull().filter { it.isNotBlank() }.take(2).forEach { row.addText(it) } }

private fun Row.Builder.icon(car: CarContext, icon: Int) = setImage(CarIcon.Builder(IconCompat.createWithResource(car, icon)).build(), Row.IMAGE_TYPE_ICON)

fun CarContext.rowLimit() = getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)

/** A list, beside the map where the car can do that. */
fun CarContext.withMap(list: ListTemplate.Builder, map: CarMap, actions: ActionStrip?): Template {
    // Older hosts cannot show a map beside a list.
    if (carAppApiLevel < 7) return list.apply { actions?.let(::setActionStrip) }.build()
    val template = MapWithContentTemplate.Builder().setContentTemplate(list.build())
    actions?.let(template::setActionStrip)
    val state = model.state.value
    if (state.mapKey == MapKey.READY || state.map != MapKind.GOOGLE) template.setMapController(MapController.Builder().setMapActionStrip(mapActions(this, map)).build())
    return template.build()
}

/** A car lets nobody go deeper than five steps, and closes the app after that. So the last pages of a long list are only on the phone. */
val Screen.mayGoDeeper get() = screenManager.stackSize < 4

/** One line in a list of the car, and what a tap does. */
class CarRow(val title: String, val text: String?, val icon: Int, val tap: () -> Unit)

/** Where a trip starts in the car: the plan of the phone, Home and Work, chargers near the car, saved trips and the last places. */
class HomeScreen(carContext: CarContext, private val map: CarMap) : Screen(carContext) {
    private val model = carContext.model

    init {
        lifecycleScope.launch { model.state.map { listOf(it.connected, it.vehicle, it.plan?.id, it.places, it.trips, it.recent, it.battery) }.distinctUntilChanged().drop(1).collect { invalidate() } }
        lifecycleScope.launch { carContext.driving.keptTo.drop(1).collect { invalidate() } }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = map.follow(false)
        })
    }

    override fun onGetTemplate(): Template {
        val state = model.state.value
        if (!state.connected || state.vehicle == null) {
            val text = if (state.connected) "Choose your car in yabrp on your phone first." else "Connect your yabrp server on the phone first."
            return MessageTemplate.Builder("$text $LOOK_LATER").setHeader(Header.Builder().setTitle("Set up yabrp").setStartHeaderAction(Action.APP_ICON).build())
                .addAction(button("Check again") { invalidate() }).build()
        }
        val limit = carContext.rowLimit()
        val all = rows(state)
        val shown = if (all.size <= limit) all else all.take(limit - 1) + CarRow("More places and trips", null, R.drawable.ic_ellipsis_vertical) { screenManager.push(PlacesScreen(carContext, map, all.drop(limit - 1))) }
        val actions = ActionStrip.Builder().addAction(
            Action.Builder().setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_search)).build()).setOnClickListener { screenManager.push(SearchScreen(carContext, map)) }.build(),
        ).build()
        return carContext.withMap(carList(carContext, shown).setHeader(Header.Builder().setTitle("Where to?").setStartHeaderAction(Action.APP_ICON).build()), map, actions)
    }

    private fun rows(state: AppState): List<CarRow> = buildList {
        // A drive that Android ended a while ago. Another trip is a No.
        carContext.driving.keptTo.value?.let { to -> add(CarRow("Go on to ${to.substringBefore(',')}", null, R.drawable.ic_route) { carContext.driving.goOnWithKept(true) }) }
        // A new trip that got no plan leaves the one before in reach.
        val plan = (state.plan ?: state.before?.plan)?.plan
        if (plan != null && plan.stops.isNotEmpty()) add(
            CarRow(title(plan) ?: "Your plan", problem(plan)?.first ?: plan.totals?.let { "Planned: ${duration(it.totalMinutes)}, ${kilometres(it.distanceM)}" }, R.drawable.ic_route) {
                // First the page: the car opens one by itself for a new plan while the first screen is on top.
                screenManager.push(PlanScreen(carContext, map))
                if (state.plan == null) model.openBefore()
            },
        )
        for ((name, icon) in listOf("Home" to R.drawable.ic_house, "Work" to R.drawable.ic_briefcase)) state.places[name]?.let { place -> add(go(place, name, icon)) }
        add(CarRow("Chargers nearby", "The closest fast chargers", R.drawable.ic_zap) { screenManager.push(ChargersScreen(carContext, map)) })
        add(CarRow("Battery ${state.battery}%", "Tap to change it", R.drawable.ic_battery_medium) { screenManager.push(BatteryScreen(carContext)) })
        if (state.places["Home"] == null && state.places["Work"] == null) add(
            CarRow("Add Home and Work", "Then a trip there is one tap", R.drawable.ic_house) { screenManager.push(NoteScreen(carContext, "In yabrp on your phone, press long on the map at your home, then tap Home. The same for Work. $LOOK_LATER", "Home and Work")) },
        )
        state.trips.forEach { trip -> add(CarRow(trip.name, "Saved trip", R.drawable.ic_bookmark) { model.planTrip(trip.stops, early = true); screenManager.push(PlanScreen(carContext, map)) }) }
        state.places.filterKeys { it != "Home" && it != "Work" }.forEach { (name, place) -> add(go(place, name, R.drawable.ic_bookmark)) }
        state.recent.filter { it.lat != null && it !in state.places.values }.forEach { add(go(it, it.label.substringBefore(','), R.drawable.ic_history)) }
    }

    private fun go(place: Place, name: String, icon: Int) = CarRow(name, place.label.takeIf { it != name }, icon) {
        // Google's position is too old, so the driver chooses it again from a search for its name.
        if (place.lost) screenManager.push(SearchScreen(carContext, map, place.label)) else goTo(place, map)
    }
}

/** Plans the way there from here, and shows it. */
fun Screen.goTo(place: Place, map: CarMap, start: Boolean = false) {
    carContext.model.planTo(place, early = true)
    screenManager.push(PlanScreen(carContext, map, start = start))
}

private fun carList(car: CarContext, rows: List<CarRow>) = ListTemplate.Builder().setSingleList(
    ItemList.Builder().apply { rows.forEach { addItem(row(it.title, it.text).icon(car, it.icon).setOnClickListener(it.tap).build()) } }.build(),
)

/** What did not fit on the first screen. */
class PlacesScreen(carContext: CarContext, private val map: CarMap, private val all: List<CarRow>) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val limit = carContext.rowLimit()
        val shown = if (all.size <= limit || !mayGoDeeper) all.take(limit) else all.take(limit - 1) + CarRow("More", null, R.drawable.ic_ellipsis_vertical) { screenManager.push(PlacesScreen(carContext, map, all.drop(limit - 1))) }
        return carContext.withMap(carList(carContext, shown).setHeader(Header.Builder().setTitle("Places and trips").setStartHeaderAction(Action.BACK).build()), map, null)
    }
}

/** The battery at the start. The titles stay the same, so a tap counts as a refresh and not as another screen. */
class BatteryScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val now = carContext.model.state.value.battery
        fun step(by: Int) = row(if (by > 0) "$by% more" else "${-by}% less").setOnClickListener { carContext.model.setBattery(now + by); invalidate() }.build()
        val rows = listOf(row("Battery when you leave", "$now%").build(), step(5), step(-5), step(1), step(-1)).take(carContext.rowLimit())
        return ListTemplate.Builder().setSingleList(ItemList.Builder().apply { rows.forEach(::addItem) }.build())
            .setHeader(Header.Builder().setTitle("Battery").setStartHeaderAction(Action.BACK).build()).build()
    }
}

/** A search by voice or by the keyboard of the car, which the car locks while driving. */
class SearchScreen(carContext: CarContext, private val map: CarMap, private var words: String = "", private val pick: (Screen, Place) -> Unit = { screen, place -> screen.goTo(place, map) }) : Screen(carContext) {
    private var found: List<Place>? = null
    private var problem: String? = null
    private var busy = false
    private var asking: Job? = null

    init { if (words.isNotBlank()) look() }

    /** Another text. What was found for the old one goes at once, or a tap would take it. */
    private fun type(text: String) {
        if (text == words) return
        words = text
        asking?.cancel()
        val shown = busy || found != null || problem != null
        found = null
        problem = null
        busy = false
        if (shown) invalidate()
        if (text.length < LEAST_LETTERS || !carContext.model.state.value.searchesTyping) return
        asking = lifecycleScope.launch {
            delay(TYPING_MS)
            lifecycle.withStarted { look() }
        }
    }

    private fun look() {
        if (words.isBlank() || busy || found != null) return
        val asked = words
        busy = true
        problem = null
        asking?.cancel()
        asking = lifecycleScope.launch {
            val all = try {
                carContext.model.client().search(asked).map(carContext.model::found)
            } catch (e: ServerException) {
                problem = e.message
                null
            }
            if (asked != words) return@launch
            found = all
            busy = false
            invalidate()
        }
        invalidate()
    }

    override fun onGetTemplate(): Template {
        val template = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) = type(searchText.trim())
            override fun onSearchSubmitted(searchText: String) { type(searchText.trim()); look() }
        }).setHeaderAction(Action.BACK).setShowKeyboardByDefault(words.isBlank()).setSearchHint("A city, address or place").setInitialSearchText(words)
        if (busy) return template.setLoading(true).build()
        val rows = found.orEmpty().take(carContext.rowLimit()).map { place ->
            row(place.label.substringBefore(','), place.label.substringAfter(", ", "")).setOnClickListener { pick(this, place) }.build()
        }
        val list = ItemList.Builder().apply { rows.forEach(::addItem) }
        list.setNoItemsMessage(problem ?: if (found == null) "Say or type where you want to go." else "Nothing found for \"$words\". Try it with the city.")
        return template.setItemList(list.build()).build()
    }
}

/** The closest chargers for this car. A tap plans the way there, also when the battery is below the usual minimum. */
class ChargersScreen(carContext: CarContext, private val map: CarMap) : Screen(carContext) {
    private var found: List<FoundCharger>? = null
    private var problem: String? = null

    init {
        look()
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = map.only(scene())
            override fun onStop(owner: LifecycleOwner) = map.only(null)
        })
    }

    private fun scene() = found?.let { all -> Scene(all.map { Pin(it.lat, it.lon, R.drawable.ic_zap, "${it.charger.powerKw.roundToInt()}", it.charger.name, charge = true) }) }

    private fun look() {
        problem = null
        lifecycleScope.launch {
            try {
                val model = carContext.model
                val (lat, lon) = model.here() ?: throw ServerException("NO_POSITION", if (LocationManagerCompat.isLocationEnabled(carContext.getSystemService(LocationManager::class.java))) "No GPS signal yet. Try again under the open sky." else "Location is off on the phone. $LOOK_LATER")
                val line = encodePolyline(listOf(LatLon(lat, lon)))
                suspend fun near(kw: Double) = model.client().chargers(ChargerSearch(model.state.value.vehicle!!.id, line, NEAR_M, kw)).sortedBy { it.besideM }
                found = near(FAST_KW).ifEmpty { near(0.0) }.take(carContext.rowLimit())
                map.only(scene())
            } catch (e: ServerException) {
                problem = e.message
            }
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val header = Header.Builder().setTitle("Chargers nearby").setStartHeaderAction(Action.BACK).build()
        if (!(carContext.applicationContext as App).mayLocate) return askLocation { look(); invalidate() }
        problem?.let { return MessageTemplate.Builder(it).setHeader(header).addAction(button("Try again") { look(); found = null; invalidate() }).build() }
        val all = found ?: return carContext.withMap(ListTemplate.Builder().setLoading(true).setHeader(header), map, null)
        if (all.isEmpty()) return MessageTemplate.Builder("No charger for your car within ${kilometres(NEAR_M)}.").setHeader(header).addAction(button("Back") { finish() }).build()
        return carContext.withMap(carList(carContext, all.map { one ->
            CarRow(one.charger.name, listOfNotNull("${one.charger.powerKw.roundToInt()} kW", plugs(one.charger.plugs), "${kilometres(one.besideM)} away").joinToString(" · "), R.drawable.ic_zap) {
                goTo(Place(one.charger.name, one.lat, one.lon, charger = one.charger), map)
            }
        }).setHeader(header), map, null)
    }
}

/** Something that the driver has to read. */
class NoteScreen(carContext: CarContext, private val text: String, private val title: String = "yabrp") : Screen(carContext) {
    override fun onGetTemplate(): Template = MessageTemplate.Builder(text)
        .setHeader(Header.Builder().setTitle(title).setStartHeaderAction(Action.BACK).build())
        .addAction(button("OK") { finish() }).build()
}

/** Android asks on the phone, so the car only lets a parked driver tap this. [then] runs when yabrp got what it needs. */
fun Screen.askLocation(then: () -> Unit): Template {
    val model = carContext.model
    val agreed = model.state.value.location == true
    return MessageTemplate.Builder(if (agreed) "Your phone asks for the precise location. $LOOK_LATER" else "$LOCATION_ASK $LOOK_LATER")
        .setHeader(Header.Builder().setTitle("Your location").setStartHeaderAction(Action.BACK).build())
        .apply { if (!agreed) addAction(button("No") { model.setLocation(false); finish() }) }
        .addAction(
            Action.Builder().setTitle(if (agreed) "Ask on the phone" else "Allow").setOnClickListener(ParkedOnlyOnClickListener.create {
                model.setLocation(true)
                carContext.requestPermissions(listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) { granted, _ ->
                    if (Manifest.permission.ACCESS_FINE_LOCATION in granted) then()
                    else CarToast.makeText(carContext, "Without the precise location there is no drive.", CarToast.LENGTH_LONG).show()
                }
            }).build(),
        ).build()
}

class LocationScreen(carContext: CarContext, private val then: () -> Unit) : Screen(carContext) {
    override fun onGetTemplate() = askLocation { finish(); then() }
}
