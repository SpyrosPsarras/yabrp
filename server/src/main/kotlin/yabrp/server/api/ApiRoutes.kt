package yabrp.server.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import org.slf4j.LoggerFactory
import yabrp.server.AccessCode
import yabrp.server.Guesses
import yabrp.server.Metrics
import yabrp.server.VERSION
import yabrp.server.chargers.ChargerStore
import yabrp.server.chargers.RoadChargers
import yabrp.server.google.MAX_PLACES
import yabrp.server.google.PlaceSearch
import yabrp.server.google.SOURCE_UNAVAILABLE
import yabrp.server.google.withoutMessage
import yabrp.server.places.Amenities
import yabrp.server.places.SpeedCameras
import yabrp.server.planner.ChargerSource
import yabrp.server.planner.LatLon
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.SourceException
import yabrp.server.planner.along
import yabrp.server.planner.otherRoad
import yabrp.server.planner.shown
import yabrp.server.plans.CarSettingsStore
import yabrp.server.plans.History
import yabrp.server.plans.NoLiveTrip
import yabrp.server.plans.Plans
import yabrp.server.plans.SavedKind
import yabrp.server.plans.SavedPlaces
import yabrp.server.plans.Telemetry
import yabrp.server.share.LinkStore
import yabrp.server.share.nameOf
import yabrp.server.share.shared
import yabrp.server.tag
import yabrp.server.vehicles.CarProblem
import yabrp.server.vehicles.OwnCars
import yabrp.server.vehicles.carKinds
import yabrp.server.vehicles.catalogue
import yabrp.server.vehicles.details
import yabrp.server.vehicles.numbers
import yabrp.server.visitor
import yabrp.shared.api.ApiError
import yabrp.shared.api.CarNumbers
import yabrp.shared.api.ChargerSearch
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.Position
import yabrp.shared.api.PlanWhy
import yabrp.shared.api.ReplanRequest
import yabrp.shared.api.RoadReply
import yabrp.shared.api.RoadRequest
import yabrp.shared.api.SavedItem
import yabrp.shared.api.SavedSync
import yabrp.shared.api.SearchRequest
import yabrp.shared.api.SearchResult
import yabrp.shared.api.ShareRequest
import yabrp.shared.api.ShownAverage
import yabrp.shared.api.Status
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarSettings
import yabrp.shared.car.CarValues
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.facts
import yabrp.shared.plan.VehicleProfile
import yabrp.shared.plan.with
import java.io.IOException
import java.time.Instant
import java.util.zip.GZIPInputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val MAX_BODY_BYTES = 100_000L

/** A body in gzip may grow to this, and not to a bomb. */
private const val MAX_UNZIPPED_BYTES = 1_000_000
private const val MAX_SEARCH_TEXT = 200
private const val MAX_AHEAD_MS = 86_400_000L
private const val MAX_CHARGERS = 300

/** A search takes well under a second. It can wait 20 s for the chargers of a new country. */
private val SEARCH_LIMIT = 30.seconds

/** The app sends a point every 200 m, so this is a road of 4,000 km. Points closer than [SAME_PLACE_M] count as one. */
private const val MAX_LINE_POINTS = 20_000
private const val SAME_PLACE_M = 50.0

private class RequestException(val status: HttpStatusCode, val error: ApiError) : Exception(error.message)

/** Times that the clocks of the planner can count with. A year far away broke them with an error of the server. */
private val TIMES = kotlin.time.Instant.parse("1970-01-01T00:00:00Z")..kotlin.time.Instant.parse("9999-12-31T23:59:59Z")

private fun badRequest(message: String) = RequestException(HttpStatusCode.BadRequest, ApiError("BAD_REQUEST", message))

private fun notFound(what: String) = RequestException(HttpStatusCode.NotFound, ApiError("NOT_FOUND", "$what does not exist"))

private fun summary(car: VehicleProfile, own: Boolean) = VehicleSummary(car.id, car.name, car.facts, car.numbers(), own, carKinds[car.id])

/** Every failed request answers with an [ApiError], and never with the inside of the server. */
fun Application.installErrorReplies() {
    val log = LoggerFactory.getLogger("yabrp.server.api")
    install(StatusPages) {
        exception<RequestException> { call, e -> call.respond(e.status, e.error) }
        exception<SourceException> { call, e -> call.respond(HttpStatusCode.BadGateway, ApiError(e.code, e.message.orEmpty())) }
        exception<CarProblem> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError("BAD_REQUEST", e.message.orEmpty())) }
        exception<NoLiveTrip> { call, e -> call.respond(HttpStatusCode.Conflict, ApiError("NO_LIVE", e.message.orEmpty())) }
        exception<PayloadTooLargeException> { call, _ ->
            call.respond(HttpStatusCode.PayloadTooLarge, ApiError("BAD_REQUEST", "The request is too large"))
        }
        // The page is gone, so there is nobody to answer.
        exception<CancellationException> { _, _ -> }
        exception<Throwable> { call, e ->
            log.error("A request failed", e.withoutMessage())
            call.respond(HttpStatusCode.InternalServerError, ApiError("INTERNAL", "Something went wrong on the server. Its log says more"))
        }
        status(HttpStatusCode.NotFound) { call, status -> call.respond(status, ApiError("NOT_FOUND", "This address does not exist")) }
        status(HttpStatusCode.MethodNotAllowed) { call, status -> call.respond(status, ApiError("BAD_REQUEST", "This address needs another method")) }
    }
}

fun Route.apiRoutes(plans: Plans, cars: CarSettingsStore, own: OwnCars, telemetry: Telemetry, history: History, places: PlaceSearch, chargers: ChargerStore, near: ChargerSource, roads: RouteSource, sourcesName: String, androidKey: String?, code: AccessCode?, behindProxy: Boolean, metrics: Metrics, timeLimit: Duration, links: LinkStore?, clock: () -> Instant, saved: SavedPlaces, amenities: Amenities? = null, speedCameras: SpeedCameras? = null) {
    suspend fun find(id: String?) = id?.let { withContext(Dispatchers.IO) { own.find(it) } }
    suspend fun RoutingContext.car() = find(call.parameters["id"]) ?: throw notFound("This car")

    // Outside of the code: only what is behind one link.
    get("/shared/plan") {
        val secret = call.request.headers["Authorization"].orEmpty().removePrefix("Bearer ")
        val plan = withContext(Dispatchers.IO) { links?.find(secret, clock().toEpochMilli()) }
        call.response.header("Cache-Control", "no-store")
        if (plan == null) call.respond(HttpStatusCode.Gone, ApiError("NO_LINK", "This link has ended, or its owner took it back")) else call.respond(plan)
    }
    route("/api/v1") {
        if (code != null) {
            val guesses = Guesses()
            install(createRouteScopedPlugin("Code") {
                onCall { call ->
                    val given = call.request.headers["Authorization"].orEmpty()
                    // The right code always works. Others can share the address of the owner, and must not lock him out.
                    if (!given.startsWith("Bearer ") || !code.matches(given.removePrefix("Bearer "))) {
                        // The page asks once without a code. That is no guess.
                        if (given.isNotEmpty()) {
                            val visitor = call.visitor(behindProxy)
                            metrics.add("yabrp_wrong_codes_total")
                            if (guesses.tooMany(visitor)) {
                                throw RequestException(HttpStatusCode.TooManyRequests, ApiError("TOO_MANY_TRIES", "Too many wrong access codes came from here. The right one still works"))
                            }
                            guesses.wrong(visitor, given)
                        }
                        throw RequestException(HttpStatusCode.Unauthorized, ApiError("UNAUTHORIZED", "The server needs its access code"))
                    }
                }
            })
        }
        install(RequestBodyLimit) { bodyLimit { MAX_BODY_BYTES } }

        get("/status") {
            val (count, imported) = chargers.summary()
            val age = imported?.let { (Instant.now().epochSecond - it.epochSecond).coerceAtLeast(0) }
            val head = withContext(Dispatchers.IO) { saved.head() }
            call.respond(Status(VERSION, sourcesName, count, age, androidKey, (near as? RoadChargers)?.loading().orEmpty(), speedCameras?.any() == true, api = 14, savedHead = head))
        }
        // The own cars come first.
        get("/vehicles/catalogue") { tagged(withContext(Dispatchers.IO) { own.all() }.map { summary(it, true) } + catalogue.map { summary(it, false) }) }
        post("/vehicles") {
            val numbers = read<CarNumbers>()
            call.respond(summary(withContext(Dispatchers.IO) { own.add(numbers) }, true))
        }
        put("/vehicles/{id}") {
            val numbers = read<CarNumbers>()
            call.respond(summary(withContext(Dispatchers.IO) { own.change(call.parameters["id"]!!, numbers) } ?: throw notFound("This own car"), true))
        }
        delete("/vehicles/{id}") {
            if (!withContext(Dispatchers.IO) { own.delete(call.parameters["id"]!!) }) throw notFound("This own car")
            call.respond(HttpStatusCode.NoContent)
        }
        get("/vehicles/{id}") { tagged(details(car())) }
        get("/vehicles/{id}/settings") { call.respond(cars.get(car().id)) }
        put("/vehicles/{id}/settings") {
            val car = car()
            val body = json()
            val settings = decode<CarSettings>(body)
            for (values in listOf(CarValues(settings.referenceWhPerKm, settings.usableKwh), settings.values())) car.facts.problem(values)?.let { throw badRequest(it) }
            // A clock that is far ahead must not lock everybody out.
            if (settings.changedMs > System.currentTimeMillis() + MAX_AHEAD_MS) throw badRequest("The clock of this device is wrong")
            call.respond(cars.put(car.id, settings, knowsCharge = "charge" in (body as JsonObject)))
        }
        post("/vehicles/{id}/shown") {
            val average = read<ShownAverage>()
            if (average.whPerKm !in 50.0..500.0) throw badRequest("The average must be 5 to 50 kWh/100 km")
            if ((average.averageKmh ?: 60.0) !in 5.0..150.0) throw badRequest("The average speed must be 5 to 150 km/h")
            if ((average.temperatureC ?: 0.0) !in -50.0..60.0) throw badRequest("The temperature must be -50 to 60 °C")
            if ((average.overKm ?: 1.0) !in 1.0..1_000_000.0) throw badRequest("The distance must be 1 to 1,000,000 km")
            call.respond(shown(average, car()))
        }
        post("/destinations/search") {
            val text = read<SearchRequest>().text.trim()
            if (text.isEmpty() || text.length > MAX_SEARCH_TEXT) throw badRequest("The search text must have 1 to $MAX_SEARCH_TEXT characters")
            val found = places.search(text).take(MAX_PLACES)
            // A new server starts to load where its user searches first. Later the road says it better.
            if (near is RoadChargers && found.isNotEmpty() && chargers.countries().isEmpty() && near.loading().isEmpty()) near.prepare(listOf(found.first().position))
            call.respond(found.map { SearchResult(it.address, it.position.lat, it.position.lon, it.placeId, it.kind) })
        }
        post("/plans") {
            val request = read<PlanRequest>()
            if (listOfNotNull(request.departure, request.arriveBy).any { it !in TIMES }) throw badRequest("The time must be in the years 1970 to 9999")
            val vehicle = find(request.vehicleId) ?: throw badRequest("The server does not know this car")
            vehicle.facts.problem(request.car)?.let { throw badRequest(it) }
            call.respond(plans.create(request, vehicle.with(request.car), why = why()))
        }
        post("/places/at") {
            val here = read<Position>()
            val place = places.at(LatLon(here.lat, here.lon)) ?: throw notFound("A name for this place")
            call.respond(SearchResult(place.address, here.lat, here.lon, place.placeId))
        }
        post("/road") {
            val ask = read<RoadRequest>()
            // The first step of a plan asks for the same road. At Google every question costs, also for a trip that nobody plans.
            if (sourcesName == "google") throw badRequest("This server shows the road only with a plan, because Google counts every road")
            val route = roads.route(ask.places.map { LatLon(it.lat, it.lon) }, RouteOptions(avoidTolls = ask.avoidTolls, avoidHighways = ask.avoidHighways, avoidFerries = ask.avoidFerries))
            // The plan comes next, and it needs them.
            (near as? RoadChargers)?.prepare(route.points)
            // Without them the first road is still good.
            val others = if (!ask.others || ask.places.size != 2) emptyList() else try {
                roads.others(LatLon(ask.places[0].lat, ask.places[0].lon), LatLon(ask.places[1].lat, ask.places[1].lon)).mapNotNull { otherRoad(route, it) }
            } catch (_: SourceException) {
                emptyList()
            }
            call.respond(RoadReply(encodePolyline(route.points), route.legs.sumOf { it.distanceM }, route.legs.sumOf { it.durationS } / 60, others))
        }
        post("/chargers") {
            val search = read<ChargerSearch>()
            val vehicle = find(search.vehicleId) ?: throw badRequest("The server does not know this car")
            val line = line(search.line)
            val found = withTimeoutOrNull(minOf(timeLimit, SEARCH_LIMIT)) {
                val chargers = near.near(line, search.withinM)
                withContext(Dispatchers.Default) {
                    // In parts, so that it can stop between them.
                    chargers.chunked(200).flatMap { ensureActive(); vehicle.along(line, it, search.minKw, MAX_CHARGERS, search.unknownPower) }
                }
            } ?: throw SourceException(SOURCE_UNAVAILABLE, "The search took too long. Search along a shorter road")
            val shown = found.sortedBy { it.besideM }.take(MAX_CHARGERS).sortedWith(compareBy({ it.alongM }, { it.besideM }))
            call.respond(amenities?.addTo(shown) ?: shown)
        }
        get("/networks") { tagged(chargers.networks()) }
        get("/plans/{id}") { call.respond(plans.find(call.parameters["id"]!!) ?: throw notFound("This plan")) }
        get("/plans/{id}/trace") { call.respond(plans.trace(call.parameters["id"]!!) ?: throw notFound("This plan")) }
        get("/plans/{id}/plugs") {
            val plan = plans.find(call.parameters["id"]!!)?.plan ?: throw notFound("This plan")
            val wanted = plan.stops.mapNotNull { it.charger }
            val here = chargers.find(wanted.map { it.id }.toSet()).let { (near as? RoadChargers)?.now(it) ?: it }.associateBy { it.id }
            // The answer has only the stops where somebody knows it.
            call.respond(
                wanted.mapNotNull { stop -> here[stop.id]?.connectors?.find { it.plug.name == stop.plug.name && it.powerKw == stop.powerKw }?.now?.let { stop.id to it } }.toMap(),
            )
        }
        post("/plans/{id}/links") {
            val wish = read<ShareRequest>()
            val (plan, start) = plans.shareable(call.parameters["id"]!!) ?: throw notFound("This plan")
            if (links == null) throw badRequest("This server may not keep a plan, because Google gives its roads")
            if (plan.status != PlanStatus.OK) throw badRequest("Only a plan that works can be shared")
            val now = clock().toEpochMilli()
            val copy = shared(plan, nameOf(plan, wish.exactStart), start.toEpochMilli(), now + wish.days * 86_400_000L, wish.exactStart)
            call.respond(withContext(Dispatchers.IO) { links.add(copy, now) } ?: throw badRequest("There are too many links. Take some back first"))
        }
        get("/links") { call.respond(withContext(Dispatchers.IO) { links?.all(clock().toEpochMilli()) }.orEmpty()) }
        delete("/links/{id}") {
            if (withContext(Dispatchers.IO) { links?.remove(call.parameters["id"]!!) } != true) throw notFound("This link")
            call.respond(HttpStatusCode.NoContent)
        }
        post("/plans/{id}/live") {
            val body = json()
            val request = decode<LiveRequest>(body)
            telemetry.add(request.samples, unknownFields((body as? JsonObject)?.get("samples")))
            call.respond(plans.live(call.parameters["id"]!!, request) ?: throw notFound("This plan"))
        }
        post("/plans/{id}/replan") {
            call.respond(plans.replan(call.parameters["id"]!!, read<ReplanRequest>(), why()) ?: throw notFound("This plan"))
        }
        post("/telemetry") {
            val body = json()
            call.respond(telemetry.add(decode<List<LiveSample>>(body), unknownFields(body)))
        }
        // Nothing yet is no error. A browser shows each 404 as one.
        get("/telemetry/latest") { telemetry.latest()?.let { call.respond(it) } ?: call.respond(HttpStatusCode.NoContent) }
        get("/drives") { call.respond(withContext(Dispatchers.IO) { history.drives() }) }
        get("/drives/{id}") { call.respond(withContext(Dispatchers.IO) { history.drive(call.parameters["id"]!!) } ?: throw notFound("This drive")) }
        delete("/drives/{id}") {
            if (!withContext(Dispatchers.IO) { history.forget(call.parameters["id"]!!) }) throw notFound("This drive")
            call.respond(HttpStatusCode.NoContent)
        }
        // Every drive and every live sample.
        delete("/drives") {
            withContext(Dispatchers.IO) { history.forgetAll() }
            call.respond(HttpStatusCode.NoContent)
        }
        get("/saved") { call.respond(withContext(Dispatchers.IO) { saved.all() }) }
        post("/saved/sync") {
            val sync = read<SavedSync>()
            call.respond(withContext(Dispatchers.IO) { saved.sync(sync) })
        }
        fun RoutingContext.kind() = SavedKind.entries.find { it.name.lowercase() == call.parameters["kind"] } ?: throw notFound("This kind")
        put("/saved/{kind}") {
            val item = read<SavedItem>()
            withContext(Dispatchers.IO) { saved.put(kind(), item) }?.let { throw badRequest(it) }
            call.respond(HttpStatusCode.NoContent)
        }
        delete("/saved/{kind}") {
            val name = call.request.queryParameters["name"] ?: throw badRequest("The name is missing")
            if (!withContext(Dispatchers.IO) { saved.forget(kind(), name) }) throw notFound("This saved place or trip")
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

private fun line(text: String): List<LatLon> {
    val points = try {
        decodePolyline(text)
    } catch (_: IndexOutOfBoundsException) {
        throw badRequest("The line stops in the middle of a point")
    }
    if (points.isEmpty()) throw badRequest("The line has no points")
    if (points.any { it.lat !in -90.0..90.0 || it.lon !in -180.0..180.0 }) throw badRequest("The line has a point that is not on the earth")
    val line = mutableListOf(points.first())
    for (point in points) if (distanceM(line.last(), point) >= SAME_PLACE_M) line += point
    if (line.last() != points.last()) line += points.last()
    if (line.size > MAX_LINE_POINTS) throw badRequest("The line has too many points, more than $MAX_LINE_POINTS")
    return line
}

/** Other tools send more than yabrp knows. */
private val lenient = Json { ignoreUnknownKeys = true }
private val sampleFields = LiveSample.serializer().descriptor.elementNames.toSet()

private fun unknownFields(samples: JsonElement?) = (samples as? JsonArray).orEmpty().sumOf { sample -> (sample as? JsonObject)?.keys.orEmpty().count { it !in sampleFields } }

/** Anything else counts as not said, so that nothing foreign gets into the log. */
/** Apps up to 9.1 say "no_turns", which is misleading: the car was beside the road, and the plan had its turns. */
private fun RoutingContext.why() = call.request.queryParameters["why"]?.let { said -> if (said == "no_turns") PlanWhy.BESIDE_ROAD else PlanWhy.entries.find { it.name.lowercase() == said } }

private suspend inline fun <reified T> RoutingContext.read(): T = decode(json(), Json)

private val everyField = Json { encodeDefaults = true }

/** For lists that seldom change. A browser that has the answer asks with its tag and hears only "not modified". */
private suspend inline fun <reified T> RoutingContext.tagged(value: T) {
    val text = everyField.encodeToString(value)
    call.response.header(HttpHeaders.ETag, "W/\"${tag(text.toByteArray())}\"")
    call.respondText(text, ContentType.Application.Json)
}

private suspend fun RoutingContext.json(): JsonElement {
    // A web page of someone else can post plain text to this machine, but the browser stops JSON.
    if (!call.request.contentType().match(ContentType.Application.Json)) throw badRequest("The request must be application/json")
    val body = call.receive<ByteArray>()
    val text = if (call.request.headers[HttpHeaders.ContentEncoding].equals("gzip", ignoreCase = true)) unzip(body) else body.decodeToString()
    return try {
        Json.parseToJsonElement(text)
    } catch (_: SerializationException) {
        throw badRequest("The request is not the JSON that this call needs")
    }
}

private fun unzip(body: ByteArray): String {
    val text = try {
        GZIPInputStream(body.inputStream()).use { it.readNBytes(MAX_UNZIPPED_BYTES + 1) }
    } catch (_: IOException) {
        throw badRequest("The request is not the gzip that it says")
    }
    if (text.size > MAX_UNZIPPED_BYTES) throw RequestException(HttpStatusCode.PayloadTooLarge, ApiError("BAD_REQUEST", "The request is too large"))
    return text.decodeToString()
}

private inline fun <reified T> decode(body: JsonElement, json: Json = lenient): T {
    return try {
        json.decodeFromJsonElement<T>(body)
    } catch (_: SerializationException) {
        throw badRequest("The request is not the JSON that this call needs")
    } catch (e: IllegalArgumentException) {
        // The checks of the request classes, written for the user.
        throw badRequest(e.message.orEmpty())
    }
}
