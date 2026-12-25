# yabrp design

Status: draft for owner approval. Nothing gets built before approval.
Date: 2026-12-25. Revised the same day: search, storage, free-tier caps, price tier, LAN admin login, ABRP parity, telemetry format, Play name, dongle findings, proposed answers to open questions.

## How to read this

- `D1`..`D8` are the owner's decisions. This document does not reopen them.
- `P1`..`Pn` are proposed choices made by the design author. Each has one line of reasoning. Reject any of them by code.
- `F1`..`Fn` are findings from re-checking sources on 2026-12-25.
- `R1`..`Rn` are risks. Each has the test that settles it.
- `I1`..`In` are proposed GitHub issues. `S0`..`S9` are delivery stages.
- `Q1`..`Qn` are questions for the owner. Most now carry a proposed answer he can reject.

Nothing here is legal advice. Where Google's terms matter, the text quotes them and links them. The owner must read those clauses himself.

## 1. Intent

### 1.1 Why

ABRP plans EV trips with charge stops. Its best parts sit behind a subscription: Android Auto, live traffic, weather, live car data, live charger status and trip history. yabrp gives a self-hoster those parts for free, on their own server, with their own Google key paying for their own route calls (D1, D5).

### 1.2 Goals

1. Plan a trip with charge stops that a driver trusts. Arrival battery % at each stop is close to reality.
2. Show the plan on a Google map on the phone and in Android Auto (D2, D3).
3. Take a destination or a route from the Google Maps app with the share button (D4).
4. Use live battery % from the car to correct the plan while driving (D7).
5. Self-hosting takes one container and a short list of steps (D1).
6. One Play app works with any yabrp server (D5).
7. Every plan is traceable after the fact: inputs, data versions, Google calls, decisions, result (owner's request in the brief).

### 1.3 Non-goals

1. Turn-by-turn navigation in the first version. Google Maps does it (D6). It waits in S9 (section 15).
2. A routing engine or map data on the server (D5).
3. iOS, CarPlay, Apple Watch.
4. Android Automotive OS apps built into cars. See F4.
5. A hosted service run by the project for the public. The demo server in S7 exists only for Play review.
6. ABRP's 1,400+ measured vehicle models and paid car-maker cloud links. Section 4 gives the reason for each.

### 1.4 Anti-goals

These would make yabrp a failure even if the code works:

1. A technical self-hoster needs more than about 30 minutes from zero to a first plan on the phone.
2. A household pays Google money in any month. The caps in 6.2 and 6.7 keep every API under its free monthly amount (F13).
3. The owner pays for other people's route calls because a server key or quota leaked into the app.
4. A driver arrives at a charger below the planned minimum battery % because the plan was wrong and nothing warned them.
5. Location history leaks, or goes anywhere except the user's own server.
6. Android Auto needs a workaround on any install.
7. Google suspends the map key or Play removes the app because the design broke a term or policy.
8. The dongle reader sets off the car alarm or drains the 12 V battery (R15).

## 2. Approaches

D5 was chosen over two alternatives. They are recorded here so nobody re-proposes them without new facts.

| Code | Approach | Gain | Why not |
|---|---|---|---|
| O1 (chosen, D5) | One Play app. Each self-hoster's server uses that self-hoster's Google key. We write the charge-stop planner. | Android Auto works out of the box. Google map and live traffic. No routing engine to host. | The owner owns the Play listing and probably the app's map key. Public release needs Google's car review. |
| O2 | Every self-hoster builds and signs their own app. | Nothing to publish. Every key belongs to the user. | Android Auto runs Car App Library apps only from a trusted source such as Google Play. The "unknown sources" developer setting does not apply to them ([testing docs](https://developer.android.com/training/cars/testing), re-checked). Every install needs its own Play internal test track or a workaround. |
| O3 | Open maps with an open routing engine such as OSRM or Valhalla. | No Google account. | No Google map and no live traffic. The server has to host routing data, which needs much more disk and RAM. Breaks D2. |

## 3. Constraints

### 3.1 Google Maps Platform terms

The design follows the stricter EEA rules for every self-hoster (P1: one rule set is simpler than branching on billing address, and nothing in the global terms is stricter on these points as far as checked).

- Places API, EEA: "Other than latitude, longitude, and place_id, Customer must not use Google Maps Content from the Places API With any Map." Places lat/lng may be cached for 30 days. ([EEA service terms §15](https://cloud.google.com/terms/maps-platform/eea/maps-service-terms), re-checked.) So charger data must come from open sources, and place names from Google must not appear on our map. yabrp does not use the Places API (F10, P44).
- Geocoding API, EEA: "Other than latitude, longitude, and place_id, Customer may not use Google Maps Content from the Geocoding API With any Map." Lat/lng may be cached for 30 days. (§6, re-checked.) See F11.
- Routes API, EEA: "Customer may not use description or steps from the Routes API With any Map." "Customer may temporarily cache latitude and longitude values from the Routes API for up to 30 consecutive calendar days." (§20, re-checked.) So the app never shows Google's turn text, and only the route line may be stored (F12).
- Global terms, "No Use With Non-Google Maps" and "No Use in Embedded Vehicle Systems ... embedded in an in-dashboard automotive infotainment system". ([Maps Platform terms §3.2.3](https://cloud.google.com/maps-platform/terms), re-checked.) Android Auto runs on the phone and Google documents Maps SDK maps in Android Auto, so the design treats it as allowed. See R4.
- Global terms forbid combining "data from the Directions API, Geolocation API, and Maps SDK for Android to create real-time navigation functionality substantially similar to" Google Maps. (Same page, re-checked.) This rules out building our own turn-by-turn from Routes data.
- place_id may be cached without a time limit ([service terms, Google ID caching](https://cloud.google.com/maps-platform/terms/maps-service-terms), re-checked).
- Whoever owns the billing account is the customer bound by the terms. For route, geocoding and elevation calls, that is each self-hoster. For the map in the app, that is probably the owner (D6).

Findings from the re-check:

- **F1.** The Elevation API has no caching permission in the service terms, and the general terms say "Customer will not cache Google Maps Content except as expressly permitted". The general terms also forbid building "terrain models based on elevation values from the Elevation API". So yabrp must not store elevation values on disk. It may hold them in memory while it plans. See R4.
- **F2.** The general terms say a customer "will not obtain or cache any End User's location except with the End User's express, prior, revocable consent". yabrp needs a consent step before it stores location.
- **F3.** EEA terms say "Customer will not use Pre-GA Offerings in connection with any Customer Application or device embedded in a vehicle". The Navigation SDK for Android Auto is "in Preview (pre-GA)" ([Navigation SDK Android Auto](https://developers.google.com/maps/documentation/navigation/android-sdk/android-auto), re-checked). Built-in navigation in the car is blocked until it reaches general availability. See R10.
- **F4.** Android Automotive OS apps run in the car's own system, not on the phone. That matches the "embedded in a vehicle" ban, so yabrp does not target them.
- **F5.** Routes API billing: "Essentials: Billed for requests that use only basic features with a maximum of 10 intermediate waypoints. Pro: Billed for requests that use an advanced feature, such as the TRAFFIC_AWARE or TRAFFIC_AWARE_OPTIMAL route modifiers." Maximum 25 intermediate waypoints per request. ([Routes usage and billing](https://developers.google.com/maps/documentation/routes/usage-and-billing), re-checked.) Traffic-aware plans use the Pro SKU.
- **F10.** The [EEA Places permitted uses](https://cloud.google.com/terms/maps-platform/eea-places-api-permitted-uses) are a closed list: EEA customers "may only use the Google Maps Content from the Places API within Customer Applications to" nine purposes. The first is "(1) facilitate address lookup and autocompletion functionalities". None names route planning. Use (1) plausibly covers typing a destination address. It does not say whether searching for a business name counts. Lat/lng and place_id are outside the list (§15.2). The Places UI Kit is exempt from both §15.1 and §15.2 (§15.3), but it runs in the app on an app-side key.
- **F11.** The Geocoding API has no permitted-use list in the EEA terms. Besides the 30-day lat/lng rule, §6.2.2 allows keeping "latitude (lat), longitude (lng), formatted_address, and the structured address values ... solely to support the direct, End User facing functionality", per end user. Google's own advice: "Use the Geocoding API for complete, unambiguous addresses and the Places API Place Autocomplete service for ambiguous addresses or latency-sensitive applications" ([geocoding best practices](https://developers.google.com/maps/documentation/geocoding/best-practices)). So Geocoding is weaker for business names. Share-in and long-press cover those (P44, R16).
- **F12.** For Routes, only lat/lng may be cached, and the general terms add "Customer will not cache Google Maps Content except as expressly permitted" and forbid to "pre-fetch, index, store, reshare, or rehost Google Maps Content outside the services" (§3.2.3(a), (b)). Durations, distances, steps and maneuvers from Routes may not be stored. "Google Maps Content" includes "traffic data". yabrp stores the route line (30 days) and its own computed numbers, never Google's values (P46, 9.1).
- **F13.** [Price list](https://developers.google.com/maps/billing-and-pricing/pricing), last updated 2026-12-16, re-checked: "10,000 events per month for Essentials SKUs, 5,000 for Pro SKUs, and 1,000 for Enterprise SKUs" free, per SKU. First paid tier per 1,000 events: Compute Routes Essentials 5 USD, Compute Routes Pro 10 USD, Compute Routes Enterprise 15 USD, Elevation (Pro) 5 USD, Geocoding (Essentials) 5 USD, Dynamic Maps (Essentials) 7 USD. Maps SDK: unlimited at no cost.
- **F14.** [Routes SKU details](https://developers.google.com/maps/billing-and-pricing/sku-details/routes), re-checked. Pro triggers: "Use between 11 and 25 intermediate waypoints", `optimizeWaypointOrder`, TRAFFIC_AWARE or TRAFFIC_AWARE_OPTIMAL, and the side-of-road, heading and vehicle-stopover modifiers. Enterprise triggers: "Two-wheeled vehicle routing", "Toll calculation", "Traffic information on polylines", "Large vehicle routing". Traffic on polylines also gives only categories: "speed information (NORMAL, SLOW, TRAFFIC_JAM) along route intervals" ([traffic on polylines](https://developers.google.com/maps/documentation/routes/traffic_on_polylines)), not km/h.
- **F15.** In the [computeRoutes reference](https://developers.google.com/maps/documentation/routes/reference/rest/v2/TopLevel/computeRoutes), a step has `distanceMeters` and `staticDuration`, "the duration of travel through this step without taking traffic conditions into consideration". A leg has both `duration`, which takes traffic into account when TRAFFIC_AWARE is set, and `staticDuration`. Steps carry a maneuver, including `FERRY` and `FERRY_TRAIN`.

### 3.2 Android Auto

- Car App Library apps must come from a trusted source such as Google Play, and Internal App Sharing or an internal test track avoids Play review ([testing docs](https://developer.android.com/training/cars/testing), re-checked).
- The Maps SDK for Android can render maps in `MapWithContentTemplate` and `NavigationTemplate`, using `VirtualDisplay` and `Presentation` ([draw maps](https://developer.android.com/training/cars/apps/library/draw-maps), re-checked).
- POI apps can use `MapWithContentTemplate` with the `androidx.car.app.MAP_TEMPLATES` permission ([POI apps](https://developer.android.com/training/cars/apps/poi), re-checked).
- **F6.** "Beginning with Car App Library version 1.3, the androidx.car.app.category.PARKING and androidx.car.app.category.CHARGING car app categories are deprecated. Use the androidx.car.app.category.POI category instead." (Same page.) yabrp declares POI.
- **F7.** Car App Library 1.8.0 is the latest stable release on the [releases page](https://developer.android.com/jetpack/androidx/releases/car-app). 1.9.0-alpha04 also exists.
- `NavigationTemplate` belongs to the navigation category, which brings turn-by-turn duties. yabrp v1 is not a navigation app.
- `ACTION_NAVIGATE` from the car carries one destination, so yabrp hands off one charger at a time (earlier research, not re-checked).

### 3.3 Google Play

Reported by earlier research, not re-checked: internal testing has no car review and allows up to 100 testers. Closed testing review does not block. Open testing and production reviews block. New personal developer accounts need 12 testers for 14 days before production. Reviewers need a working login.

- **F16.** Play's [impersonation policy](https://support.google.com/googleplay/android-developer/answer/9888374?hl=en) forbids "App titles and icons that are so similar to those of existing products or services that users may be misled" and says "Don't imply that your app is related to or authorized by someone that it isn't." The [intellectual property policy](https://support.google.com/googleplay/android-developer/answer/9888072?hl=en) says "If your app uses another party's trademarks in a way that is likely to cause confusion, your app may be suspended." A search result lists a US trademark application "A BETTER ROUTEPLANNER" by Iternio Planning AB for travel-planning and charger-locating software ([Justia listing](https://trademarks.justia.com/981/68/a-better-98168672.html); the page refused direct fetch, so its status is not checked). "yabrp" contains "abrp". See R14 and Q7.

### 3.4 Other sources

- Open-Meteo free API is for non-commercial use with "Less than 10'000 API calls per day, 5'000 per hour and 600 per minute" ([terms](https://open-meteo.com/en/terms), re-checked). Data is CC BY 4.0 (earlier research).
- **F8.** open-ev-data v1.24.0 is the latest release (re-checked). Its source tree has Volkswagen ID models but no e-Golf. The first car needs a hand-made profile.
- **F9.** ABRP's charge-stop help page now lists three settings: Optimal, Fewer, Fewest ([charge stops](https://abrp.featurebase.app/help/articles/4023913-charge-stops), re-checked). The brief said five. yabrp copies the current three.
- ABRP reference consumption is "measured at a constant speed of 110 km/h (or 65 mph) in near-perfect conditions" and the planner adds elevation, temperature and speed on top ([reference consumption](https://abrp.featurebase.app/help/articles/3305478-reference-consumption), re-checked).
- ABRP's planning API returns `invalid` plans with the failing leg marked, so the user sees where the trip breaks ([Iternio planning API](https://documenter.getpostman.com/view/7396339/SWTK3YsN), re-checked). yabrp copies that idea.
- **F17.** ABRP's [telemetry API](https://abetterrouteplanner.com/resources/api/telemetry) (OpenAPI 3.0.3, server `https://api.iternio.com/1`), re-checked. `/tlm/send` takes `token` and `tlm` (one point as JSON). "All endpoints accept HTTP GET or POST. Parameters are URL-encoded, in the query string (GET) or the body (POST), or sent as a JSON body." The app key goes in `api_key` or in an `Authorization` header with the `APIKEY` scheme. `/tlm/bulk` takes `{"data":[{"token":..., "tlm_list":[...]}]}`. "Nothing is strictly required". The first nine fields "are high priority": `utc` (seconds), `soc` ("The value shown on the dashboard is preferred"), `power` ("Positive is output, negative is input (charging)"), `speed` (km/h), `lat`, `lon`, `is_charging`, `is_dcfc`, `is_parked`. Others include `voltage`, `current` ("Positive is output, negative is input"), `odometer`, `soh`, `batt_temp`, `ext_temp`, `elevation`, `heading`, `capacity`, `car_model`. "The ideal rate is one point every 5 seconds." Consumption calibration "needs at least `speed`, `power` and `is_charging` every 10 seconds or faster". Replies are HTTP 200 with `status` and optional `errors`; HTTP codes signal only serious errors.
- **F18.** Open geocoders. The public Nominatim server allows "an absolute maximum of 1 request per second" summed over all users of one application, and bans "Auto-complete search" ([usage policy](https://operations.osmfoundation.org/policies/nominatim/)). Every yabrp server would count as one application. Running Nominatim yourself needs "a minimum of 2GB of RAM" and a planet import needs "at least 1TB" of disk ([installation](https://nominatim.org/release-docs/latest/admin/Installation/)). The main Overpass server says use in apps that only read OSM data "is strongly discouraged" ([Overpass API wiki](https://wiki.openstreetmap.org/wiki/Overpass_API)). Geofabrik country extracts on 2026-12-25: Norway 1.3 GB, Greece 328 MB, Germany 4.6 GB ([Geofabrik Europe](https://download.geofabrik.de/europe.html)).
- **F19.** OpenStreetMap tags fixed speed cameras as `highway=speed_camera` ([wiki](https://wiki.openstreetmap.org/wiki/Tag:highway%3Dspeed_camera)). German law §23(1c) StVO: a driver must not operate a device meant to show traffic enforcement, and on multi-purpose devices "dürfen die entsprechenden Gerätefunktionen nicht verwendet werden" ([gesetze-im-internet.de](https://www.gesetze-im-internet.de/stvo_2013/__23.html)). Other countries have their own rules, not checked here.

## 4. Features against ABRP

ABRP's [premium page](https://abetterrouteplanner.com/premium) lists the features below. It does not say plainly which are premium-only. From its layout I read these as premium: live traffic, weather, live availability in plans, advanced charger filters, Android Auto, CarPlay, speed cameras, multiple vehicles, vehicle sharing, drive and charge history. Its header also names premium vehicle live data.

D1 asks for ABRP's current functionality. A row is cut only for one of three reasons: no data, forbidden by terms, or no iOS app. Every other row has a stage.

| ABRP feature | yabrp | Reason |
|---|---|---|
| Route with charge stops | v1 | The core. |
| Routing preferences: min arrival %, max charge %, charge-stop setting, speed, avoid tolls, highways, ferries | v1 | Planner inputs. Avoid options are Routes API modifiers, not toll calculation (F14). |
| Reference consumption, default per model | v1 | Model input. |
| Adaptive consumption from real driving | S6 | Needs live data first. |
| 1,400+ data-driven models | Not planned: no data | No openly licensed source of measured consumption and charge curves for many models. open-ev-data gives specs only. Users can add their own profile, and S6 learns from their car. |
| Save plans | v1 | Inputs and yabrp's own numbers are kept. The Google route line is kept 30 days (9.1). |
| Share plans with family | S8, I24 | Users on the same server. A read-only link with an expiry, because it shows locations. |
| Vehicle live data | S5 | e-Golf via OBD dongle, other cars via HTTP endpoints. |
| Automatic route adaptation | S5 prompt, S6 automatic | S5 asks before it replans (P2). An automatic setting follows in S6 (I18) once traces show the call counts. |
| Turn-by-turn on the phone | S9, blocked by terms and cost | Terms forbid building it from Routes data (3.1). The Navigation SDK is pre-GA in vehicles (F3) and would bill the owner's key (R10). Hand-off to Google Maps covers it now. |
| Android Automotive app | Not planned: terms | Embedded-vehicle ban, F4. |
| Charger search and filters: network, plug, power | v1 | From open charger data. |
| Live charger availability | S8, I21 | NOBIL real-time data for Norway, OCPI feeds where licensed. No open live source found for other countries. |
| Charger details, photos, prices | v1 partial, S8 more | v1 shows Open Charge Map and NOBIL fields. Open Charge Map has user photos and comments on its [map](https://map.openchargemap.io/); I26 adds them if its API exports them. Prices only as free text where the source has it. |
| Amenities near chargers | S8, I23 | OpenStreetMap amenities around each charger, from a country extract (P51). |
| Community ratings | S8, I26 | Open Charge Map comments and ratings, plus ratings by users of the same server. ABRP's own ratings are not open. |
| Trailer-friendly, dog-friendly | S8, I26 | No open data field found. Users of a server can tag chargers themselves. |
| Live traffic | v1 | Routes API traffic-aware routing, Pro SKU. Traffic layer on the map, part of the free Maps SDK (F13). |
| Weather | v1 | Open-Meteo, no key, one call per plan. |
| Live availability inside plans | S8, I21 | Uses the availability sources above. |
| Android Auto | v1, partial | Plan, battery and hand-off to Google Maps. Built-in navigation waits in S9. |
| CarPlay, Apple Watch | Not planned: no iOS app | Non-goal 3. |
| Speed cameras | S8, I23 | OSM `highway=speed_camera` (F19). Off by default. The setting warns that using it while driving is illegal in some countries, for example Germany (P52). |
| Multiple vehicles | v1 | Cheap to add. |
| Share vehicle with family | S8, I24 | Users on the same server. |
| Drive and charge history | S6 | Comes from live data. |
| Web planner | S6, I22 | Proposed answer to Q3: after Android Auto, before public release. Its map loads bill the self-hoster's browser key: 10,000 free a month (F13). |
| Ferries and car trains | v1 basic, S8 full (I25) | Routes marks ferry steps (F15). v1 gives those segments no driving energy (8.2). I25 adds crossing times and waits. |
| Car-maker cloud live data | Not planned: no data | Needs car-maker APIs with paid or closed access. The HTTP endpoints accept data from community bridges. |

Honest gaps at v1: no live charger status, no measured charge curves, no turn-by-turn, no ratings, one car with live data, typed search weaker for business names (R16).

## 5. What the user sees

### 5.1 First-time setup, self-hoster

Detailed steps are in section 6.2. In short:

1. Create a Google Cloud project, enable 3 APIs, make one server key, set daily quotas.
2. Put the key in `.env` and run `docker compose up -d`.
3. Open the setup link that the log prints, from a browser on the home network. Create the admin account.
4. The setup page checks the key and starts the charger import.

```
yabrp setup                                     server v0.3.0
--------------------------------------------------------------
Admin account            [ admin       ] [ ******** ]  [Create]

Google server key
  Routes API             OK
  Elevation API          FAILED  "API not enabled in this project"
                         -> Enable it: Cloud console > APIs > Elevation API
  Geocoding API          OK
Monthly guard            Routes Pro 0 / 4500   Elevation 0 / 4500
                         Geocoding 0 / 9000

Charger data
  Open Charge Map        importing NO, SE ... 41%
  NOBIL                  waiting for key
Public address           https://yabrp.example.net   reachable: not tested
--------------------------------------------------------------
[Add a user]  -> shows a QR code with server address + invite code
```

### 5.2 First-time setup, phone

```
+--------------------------------------+
| Welcome to yabrp                     |
|                                      |
| yabrp needs your own yabrp server.   |
| No server? See the setup guide.      |
|                                      |
| [ Scan invite QR ]                   |
| or type it:                          |
| Server  [ https://               ]   |
| Invite  [                        ]   |
|                     [ Connect ]      |
+--------------------------------------+
```

Then:

1. Pick a username and password, or log in.
2. Location consent screen (F2): what is stored, where, for how long, with a link to delete it.
3. Pick a car from the catalogue. Set battery health % and reference consumption, or keep defaults.
4. Optional: pair the OBD dongle.

Error example, shown in plain words with the fix:

```
Can't plan right now.
Your server's Google key was rejected: "Elevation API is not enabled".
Ask your server admin to enable it.            [Details] [Retry]
```

### 5.3 Plan on the phone

The user opens the app, picks a destination by search, long-press on the map or share from Google Maps, and taps Plan.

```
+--------------------------------------+
| Home -> Lake cabin          [Replan] |
|--------------------------------------|
|                                      |
|          Google map                  |
|   route line, charger pins,          |
|   numbered stops 1 and 2             |
|                                      |
|--------------------------------------|
| 4 h 35 min   412 km   2 stops        |
| Start 92%               Arrive 18%   |
|--------------------------------------|
| 1  Charger A   50 kW CCS   +2 km     |
|    arrive 14%  charge 28 min -> 71%  |
| 2  Charger B   40 kW CCS             |
|    arrive 12%  charge 22 min -> 58%  |
| D  Lake cabin  arrive 18%            |
|--------------------------------------|
| [Alternatives 2] [Open in Maps]      |
| [Start drive]                        |
| Plan 01JF7Q...  traffic + weather on |
+--------------------------------------+
```

- Search runs on its own full-screen list with no map (P42). The phone sends the typed text to its server. The server asks the Geocoding API (P44) and returns up to 5 results with Google's formatted address. When the user picks one, only its lat/lng and place_id go on to the map screen. The stop is labelled with the text the user typed, which they can edit (F11: no Geocoding text on the map).
- Business names often geocode badly (F11). The search screen offers "Share from Google Maps" and "Pick on map" as the other two ways (R16).
- The distance on screen is computed by yabrp from the route line. Times and battery numbers are yabrp's own results (P46).
- The plan ID is visible so any plan can be traced (section 12).
- "Open in Maps" opens Google Maps with up to 3 waypoints on mobile browsers and 9 elsewhere ([Maps URLs](https://developers.google.com/maps/documentation/urls/get-started), re-checked). Longer plans open in parts.
- A failed plan still shows, with the broken leg in red and a reason, as ABRP does.

### 5.4 Edit a stop

Tap a stop:

```
+--------------------------------------+
| Stop 1: Charger A                    |
| 50 kW CCS, 2 stalls, Network X       |
| Data: Open Charge Map, CC BY 4.0     |
|--------------------------------------|
| Charge to    [-----o----]  71%       |
|              28 min                  |
|--------------------------------------|
| Swap for:                            |
|   Charger C  150 kW   total +4 min   |
|   Charger D   50 kW   total +9 min   |
|--------------------------------------|
| [Lock stop] [Remove stop] [Add stop] |
+--------------------------------------+
```

- "Lock" keeps the stop when the planner reruns.
- "Remove" reruns the planner. If the next leg fails, the plan shows it in red.
- "Swap" options come from the same planner run, so they cost no extra Google calls.

### 5.5 Share from Google Maps

1. In Google Maps the user taps Share on a place or on directions, then picks yabrp.
2. yabrp opens with the destination, or with all stops, filled in.
3. If it cannot read all stops, it says so and shows what it found: "Found 1 of 3 stops. Add the rest."

What Google Maps sends is undocumented. The spike (I1) records real examples. See R3. If the shared text has coordinates, the server uses them. If it has only an address line, the server geocodes it (one Geocoding call). The place name from the shared text becomes the label, and the user can edit it.

### 5.6 Car screen

```
+-----------------------------+------------------+
|                             | Battery 64%      |
|                             | live, 1 min ago  |
|        Google map           |------------------|
|   route line, next charger  | Next: Charger A  |
|                             | 48 km  35 min    |
|                             | arrive ~21%      |
|                             |------------------|
|                             | [Navigate]       |
|                             | [Stops] [Replan] |
+-----------------------------+------------------+
```

- `MapWithContentTemplate` with our own Maps SDK map (POI category, F6).
- "Navigate" sends the next charger to Google Maps with `ACTION_NAVIGATE`. After the stop, the driver comes back to yabrp and taps Navigate again for the next one.
- "Battery 64%" says where the number comes from: live, estimate, or typed in. If live data is old it says "estimate, live data lost 6 min ago".
- Replan uses current position and battery.

### 5.7 Drive and replan

1. The driver taps "Start drive" on the phone or opens yabrp in the car. This starts an active trip on the server and on the phone.
2. The phone keeps the active plan locally until the trip ends, so the car screen works without signal. It keeps only what 9.1 allows: the route line, the chargers, and yabrp's own numbers. No Google durations or step data reach the phone. The route line is deleted 30 days after the Google call at the latest. Without signal, distance and time to the next stop come from GPS along the stored line and yabrp's planned speeds. The map may show grey where tiles are not cached, but the line, pins and numbers stay.
3. yabrp shows predicted and live battery %.
4. If the next stop now looks unreachable with margin, yabrp shows "Arrive Charger A at 6%, below your 10%. Replan?" and replans after one tap. Automatic replans stay off until S6 (P2: avoids surprise Google calls and surprise screen changes while driving).

## 6. Self-hosting

### 6.1 What runs

One container: `yabrp`, from `ghcr.io/<owner>/yabrp` (P3: GitHub's registry fits a GitHub project and is free for public images). Images for amd64 and arm64, so it runs on a Raspberry Pi 4 or 5.

Inside it: the API server, the planner, the admin pages, the charger importer on a timer, and SQLite in `/data`.

No database container, no Redis, no queue (P4: one household has one writer; SQLite with a nightly snapshot covers it).

An optional second container, Caddy, is only for self-hosters who choose the Caddy recipe (6.4). It is in the same compose file behind a profile.

### 6.2 Steps for a new self-hoster

You need a machine with Docker and about 1 GB of free RAM (P5: estimate for a JVM server with SQLite; measure in I7), and a Google account with billing enabled.

1. Google Cloud console:
   1. Create a project `yabrp`.
   2. Enable **Routes API**, **Elevation API** and **Geocoding API**.
   3. Create an API key. Restrict it to those three APIs. If your server has a fixed public IP, restrict it to that IP too.
   4. Under Google Maps Platform > Quotas, set daily caps: Routes 150, Elevation 150, Geocoding 300 (P6). Even in a 31-day month with every call billed, that is 150 × 31 = 4,650 under the 5,000 free Pro calls, and 300 × 31 = 9,300 under the 10,000 free Essentials calls (F13). The server's key checks, 4 a day per API, count inside these caps. If the console offers no daily cap for an API, the server's own daily guard (6.7) still holds the same numbers.
   5. Set a budget alert at 1 USD.
2. Optional: register at Open Charge Map and copy your API key (whether it is required is unconfirmed, R11). For Norway, request a NOBIL API key ([NOBIL API](https://info.nobil.no/api)).
3. On the server:
   ```sh
   mkdir yabrp && cd yabrp
   curl -LO https://github.com/<owner>/yabrp/releases/latest/download/compose.yaml
   curl -LO https://github.com/<owner>/yabrp/releases/latest/download/env.example
   cp env.example .env
   # edit .env: YABRP_GOOGLE_SERVER_KEY, YABRP_PUBLIC_URL, YABRP_CHARGER_COUNTRIES
   docker compose up -d
   docker compose logs yabrp | grep "Setup link"
   ```
4. Open the setup link from a browser on your home network. It looks like `http://<server LAN address>:8081/setup?token=...` and works once. Create the admin account. Port 8081 is the LAN admin port (10.2). Never forward it on your router.
5. Read the key check (5.1). Fix anything marked FAILED.
6. Pick a remote access recipe (6.4).
7. On the admin page, tap "Add user" for each person. Each gets a QR code.
8. On each phone: install yabrp from Google Play, scan the QR code.

Kubernetes users run the same image with a volume on `/data`. The project ships no Helm chart (P7: the owner's cluster runs the first instance, but the project must not depend on it, D8; an example manifest can come later on request).

Sketch of the intended `compose.yaml`, for shape only:

```yaml
services:
  yabrp:
    image: ghcr.io/<owner>/yabrp:1
    env_file: .env
    volumes: ["./data:/data"]
    ports:
      - "8080:8080"   # app API and admin over HTTPS through Tailscale or Caddy
      - "8081:8081"   # LAN admin over plain http, never forward this port
    restart: unless-stopped
  caddy:
    profiles: ["caddy"]
    image: caddy:2
    # reverse proxy to yabrp:8080 with automatic HTTPS
```

### 6.3 Updates and backups

- Updates: `docker compose pull && docker compose up -d`. Tag `:1` follows the latest 1.x release (P8: major tags let self-hosters update without surprise breaking changes).
- Before it applies database migrations, the server writes a snapshot to `/data/backups/`. Migrations are numbered SQL files tracked with SQLite `PRAGMA user_version` (P9: no migration library needed for one file).
- Nightly, the server writes `VACUUM INTO /data/backups/yabrp-YYYY-MM-DD.db` and keeps 7 (P10: built into SQLite, safe while running).
- The self-hoster's own backup is: copy `./data`. Restore is: stop, replace `./data`, start.
- Backups contain location history. The guide says so.
- The nightly job also deletes route lines older than 30 days (9.1). A restored old backup gets the same clean-up at startup.

### 6.4 HTTPS and access from outside the home

The phone must reach the server from mobile data while driving. The app refuses plain `http://` except to private LAN addresses (P11: tokens and locations must not cross the internet unencrypted).

Two recipes in the guide, Tailscale first (P12, proposed answer to Q2: it opens no ports). Anything else that terminates TLS also works.

1. **Tailscale.** Install Tailscale on the server and the phone. Use `tailscale serve` for HTTPS to port 8080. No open ports. The phone needs the Tailscale VPN on while driving. Do not use Tailscale Funnel, which would publish the server to the internet; use the Caddy recipe for that.
2. **Public domain with Caddy.** Point a domain at your home IP, forward ports 80 and 443, run `docker compose --profile caddy up -d`. Caddy gets a Let's Encrypt certificate itself and proxies to port 8080 only. Exposes yabrp to the internet, so section 10 applies in full.

### 6.5 Charger data refresh

- First import at setup for the countries in `YABRP_CHARGER_COUNTRIES`.
- Then daily at 03:00 local time, fetching only changes since the last run if the source supports it (Open Charge Map's change filter is unverified, R11).
- The admin page shows source, row count, last success and last error. A metric exposes data age (section 12).
- Sources at v1: Open Charge Map everywhere, plus NOBIL for Norway and Sweden when a NOBIL key is set (P13, following the proposed answer to Q5). When both list the same charger, NOBIL wins in Norway (P13).
- If an import fails, yabrp keeps the old data and shows "Charger data is 4 days old".

### 6.6 Keys and how the user learns a key is wrong

| Key | Where | Who pays | Reaches the app? |
|---|---|---|---|
| Google server key: Routes, Elevation, Geocoding | `.env` on the server | Self-hoster | Never |
| Google Android map key | Built into the Play app, restricted to the app's package and signing certificate | Owner (D6). Maps SDK is free on the price list (F13) | Yes, by design |
| Open Charge Map key | `.env`, optional | Free | Never |
| NOBIL key | `.env`, for Norway and Sweden | Free | Never |
| Google browser key, web planner only (S6) | `.env`, restricted to the server's address | Self-hoster, 10,000 free map loads a month | Only to the web planner page |

- At startup and every 6 hours, the server makes one small call per Google API and records the result: OK, key invalid, API not enabled, billing disabled, quota exceeded, IP not allowed. It stores the time of the last check, so restarts do not add checks: at most 4 a day per API, 124 in a 31-day month (P53). The Routes check is a two-point route without traffic, so it bills Essentials, not Pro. Each check counts in the guard and the daily quota.
- The admin page shows each result with a fix line.
- The app's server status screen shows a plain summary. A failed plan names the exact cause.
- Startup logs never print key values. A test checks this (section 13).

### 6.7 Spending guard

The server counts calls per Google SKU per day and per calendar month in SQLite. It stops before the free amount (P14: a hard stop beats a surprise bill; the admin can raise any limit).

| SKU | Daily guard | Monthly guard | Free a month (F13) | Key checks in a 31-day month |
|---|---|---|---|---|
| Routes Pro (plans) | 146 | 4,500 | 5,000 | 0 |
| Routes Essentials (key checks) | 4 | 9,000 | 10,000 | 124 |
| Elevation | 146 for plans, 4 for key checks | 4,500 | 5,000 | 124 |
| Geocoding | 296 for searches, 4 for key checks | 9,000 | 10,000 | 124 |

The daily numbers add up to the Cloud quotas of step 1.4: 150 Routes calls of any SKU, 150 Elevation, 300 Geocoding.

When a count reaches its limit, planning or search stops with "Daily Google limit reached on this server" or "Monthly Google limit reached on this server". Key checks still run, because the daily guard keeps 4 calls a day for them.

Each user also has a rate limit of 30 plans an hour (P15: stops a stolen account from burning the free tier).

The Google Cloud quotas from step 1.4 are the real backstop. The guard is the readable one.

## 7. Architecture

### 7.1 Parts

```
 Phone (Play app)                         Self-hoster's server (1 container)
 +------------------------+   HTTPS JSON  +------------------------------+
 | Compose UI + Maps SDK  | <-----------> | Ktor API  /api/v1  :8080     |
 | Car App Library screen |               | LAN admin  :8081             |
 | Share-in parser        |               | Planner                      |
 | Live data: dongle, GPS |               | Google client + guard        |---> Routes, Elevation,
 +-----------+------------+               | Weather client               |     Geocoding (server key)
             |                            | Charger importer             |---> Open-Meteo
             | Bluetooth Classic          | Admin pages (HTML)           |---> Open Charge Map, NOBIL
     OBD dongle in car                    | SQLite /data                 |
                                          +--------------^---------------+
                                                         | HTTP telemetry, native and ABRP format
                                                 other tools, e.g. bridges
```

The phone talks only to its own yabrp server and to Google's map tiles through the Maps SDK. It never calls Routes, Elevation or Geocoding itself.

### 7.2 Languages and frameworks

| Part | Choice | Reason |
|---|---|---|
| Android app | Kotlin, Jetpack Compose, [Maps Compose](https://github.com/googlemaps/android-maps-compose) | Android Auto requires an Android app. Kotlin and Compose are Google's default. Maps Compose is Google's own library. |
| Car screen | Car App Library 1.8.0, `MapWithContentTemplate`, Maps SDK `MapView` in a `Presentation` | The only documented way to draw a Google map in Android Auto as a non-navigation app (3.2). |
| Server | Kotlin on the JVM with Ktor (P16) | Same language as the app. The API types and the share-link parser live in one shared module. Ktor is mature and small. Go would give a smaller image, but the API types and parser would be written twice. |
| Shared module | Kotlin with kotlinx.serialization (P17) | API types compile into both server and app, so they cannot drift. No OpenAPI generator. |
| Database | SQLite via sqlite-jdbc, plain SQL, R*Tree index for chargers (P18) | One file, easy backup. R*Tree is built into SQLite and answers "chargers near this line" fast. No ORM. |
| Admin pages | Server-rendered HTML with Ktor's HTML builder, no JavaScript framework (P19) | Five pages of forms and tables. No build step. |
| Metrics | Micrometer with Prometheus format (P20) | Mature, built into Ktor plugins, readable by any Prometheus. |
| Password hashing | Argon2id from Bouncy Castle (P21) | Current OWASP recommendation, pure Java, mature. |
| Build | One Gradle project with modules `shared`, `server`, `android`. GitHub Actions. (P22) | One build for agents to learn. |

### 7.3 API shape

Versioned under `/api/v1`. Main calls:

- `POST /auth/login`, `POST /auth/invite/accept`, `DELETE /auth/device` (log out a device)
- `GET /status`: server version, key checks, charger data age, guard usage
- `GET /vehicles/catalogue`, `GET|POST|PUT /vehicles/mine`
- `POST /plans`: inputs in, plan out. `GET /plans/{id}`, `GET /plans/{id}/trace`
- `POST /plans/{id}/replan`: current position and battery in
- `GET /chargers?bbox=` and `GET /chargers/{id}`
- `POST /destinations/search`: typed text in, up to 5 Geocoding results out, each with formatted address, lat/lng and place_id, for the map-free list only
- `POST /destinations/resolve`: shared text or URL from Google Maps in, stops with lat/lng and a label out
- `POST /telemetry`: a list of live samples (11.2), device or tool token

Outside `/api/v1`, for tools built for ABRP (P54, F17):

- `GET|POST /abrp/1/tlm/send` and `POST /abrp/1/tlm/bulk`, same parameters and replies as ABRP's. The self-hoster gives the tool `https://<server>/abrp/1` as its base URL.

The plan response looks like ABRP's `plan` output: steps with arrival %, departure %, charge time, drive time, distance, `is_valid_step`, and a path with SoC along it (P23: a proven shape, and the old prototype used it). All values in it are yabrp's own results (P46).

### 7.4 Map key on the phone

D6 says the owner probably owns the app's map key. The docs show the key in the manifest at build time only. Setting it at runtime is unproven. I1 tests it.

- If runtime keys work: still ship the owner's key as default. Optionally let a self-hoster's server hand out its own Android key later.
- If not: the owner's key stays in the build, restricted to package name and Play signing certificate. The Maps SDK is free on the price list (F13), so the cost to the owner is 0.

## 8. The planner

### 8.1 Inputs

- Ordered stops: origin, user stops, destination. Each has lat/lng, optional place_id, the user's label, and an optional "charge here" flag for destination chargers.
- Departure time. Default now.
- Start battery %: live, typed, or the last known value with its age.
- Vehicle: usable battery kWh, battery health %, reference consumption Wh/km at 110 km/h, charge curve, plug types, max AC and DC kW, mass.
- Load: extra mass for passengers, cargo, trailer.
- Preferences: minimum arrival % at chargers (default 10%), at destination (default 15%), maximum charge % (default 80%), charge-stop setting Optimal, Fewer or Fewest, minimum charger power, plug filter, preferred and avoided networks, overhead per stop (default 5 min), speed factor (default 100% of traffic speed), max speed, avoid tolls, highways, ferries. (P24: defaults are close to ABRP's published ideas and easy to change.)
- Locked stops from editing.

### 8.2 Consumption model

Per route segment of about 200 m:

```
E = d * ( (F_aero + F_roll + F_grade) / eta_drive )   when the sum is positive
E = d * (F_aero + F_roll + F_grade) * eta_regen        when negative
  + P_aux(T) * t
F_aero  = 0.5 * rho(T) * CdA * v_air^2
F_roll  = Crr * m * g * f_rain
F_grade = m * g * slope
```

- `v` is the segment speed from 8.4 step 1, capped by max speed and scaled by the speed factor. `v_air` adds the head wind from weather.
- `CdA` and `Crr` are fitted so that flat, 20 °C, no wind, 110 km/h gives exactly the reference consumption. A default 60/40 split between air and rolling loss at 110 km/h sets the second degree of freedom (P25: a physical model needs few inputs and extrapolates to other speeds better than a lookup table; the split is a tunable guess until data exists). So the model needs no drag coefficient or frontal area.
- `P_aux(T)` is heating or cooling power from a small temperature table per vehicle.
- `eta_drive`, `eta_regen`, `f_rain`, the aux table and the split live in the vehicle profile file, so S6 can fit them.
- Battery health % scales usable kWh.
- Ferry and car-train segments (maneuver `FERRY` or `FERRY_TRAIN`, F15) use only `P_aux` while the car waits, no driving energy. Full ferry handling, with crossing times and waits, is I25.

### 8.3 Charge curve

- A curve is a list of (battery %, kW) points.
- Default shape when nothing is measured (P26): flat at peak DC kW up to a knee, 60% of peak at knee + 5 points, then a straight line down to 5% of peak at 100%. The generic knee is 60%. The old default (taper from 50%, 30% of peak at 100%) started too early for a 40 kW car and gave far too much power near full. This shape is still a guess until learned data replaces it in S6. Plans rarely charge above 80%, so the top end matters less.
- Charge time between two % values = sum over 1% steps of energy / min(curve kW, charger kW, plug limit), divided by a charging efficiency of 0.92 (P27: typical DC loss; tunable).
- AC charging at destinations uses a flat line at min(car AC kW, charger kW).
- Cold battery slowdown: S6 (I18), once trips have recorded charges in cold weather.

e-Golf 2019 profile: hand-made file `vehicles/vw-e-golf-2019.json` in the repo (F8). Its numbers come from published specifications and our own rounded estimates. Data from sites without a clear licence is used only to cross-check, never copied into the file (P50). The owner's measurements replace the estimates (I15, I18).

| Value | Profile start | Kind | Cross-check |
|---|---|---|---|
| Gross battery | 35.8 kWh | Specification | |
| Usable battery | 32 kWh | Estimate | ev-database marks 32.0 kWh as estimated. One owner read 31.75 kWh from gateway DID 2AB2 ([egolf-battery-report](https://github.com/cheshirekow/egolf-battery-report), single report) |
| AC charging | 7.2 kW, Type 2 | Specification | |
| DC charging | CCS2, 40 kW peak | Specification | |
| Mass | 1,615 kg unladen | Specification | |
| Drag coefficient | Not used | 0.27 from reviews only; frontal area not found | The model fits CdA from reference consumption (8.2) |
| Heat pump | Owner sets it | Optional in Europe, "varies by country" on ev-database | |
| Reference consumption at 110 km/h | 190 Wh/km | Our rounded estimate | ev-database estimates 188 Wh/km in mild weather and 237 at -10 °C ([ev-database](https://ev-database.org/car/1087/Volkswagen-e-Golf), no licence stated) |
| Aux table | Generic default | Estimate | Compare winter drives with the 237 Wh/km cold estimate |
| Charge curve | Default shape, knee 75%, peak 40 kW | Our rounded estimate | The published curve shows 40 to 43 kW up to 74%, 24 kW at 80%, 16 kW at 90%, 2 kW at 99% ([evkx](https://evkx.net/models/volkswagen/golf/e-golf_35.8_kwh/chargingcurve/), no licence or data source stated) |
| Plausible pack voltage and current | 200 to 400 V, -200 to 200 A | From ev-obd-pids (Apache-2.0) | ev-database lists 325 V nominal |

### 8.4 Stop selection

1. **Base route.** One Routes call from origin to destination through the user's stops, TRAFFIC_AWARE (Pro SKU, F5). The field mask asks only for the route polyline, each leg's `distanceMeters`, `duration` and `staticDuration`, and each step's `distanceMeters`, `staticDuration`, `polyline` and maneuver. It never asks for tolls or traffic on polylines, which bill Enterprise (F14). A test checks the field mask. Segment speed comes from the steps (P47): step distance / step `staticDuration`, scaled by the leg's `staticDuration` / `duration` so traffic slows the whole leg. What this loses against per-interval traffic: a jam is spread over its whole leg instead of sitting where it is, and speed changes inside a long motorway step are averaged. Leg times stay right. Energy is slightly off, because air drag grows with the square of speed. R8 measures how much.
2. **Elevation.** Elevation API with path sampling along the polyline, up to 512 samples per call, one call per 400 km or so. Kept in memory only (F1).
3. **Weather.** One Open-Meteo call with up to 20 points along the route at the forecast hour of passing.
4. **Energy profile.** Run the model over the whole route. Gives battery % along the route with no charging.
5. **Candidates.** Query SQLite for chargers within 5 km of the polyline that pass the filters (P28: 5 km keeps detours short and the candidate list small; configurable). For each, record distance along the route and straight-line offset.
6. **Detour estimate, no Google calls.** Extra distance = 2 × offset × 1.4. Extra time at 50 km/h (P29: cheap estimate; step 8 checks the chosen ones with real routing).
7. **Search.** A shortest-time search over states (charger, arrival % in 1% steps). From each state, try departure % values in 5% steps up to max charge, and every later candidate that can be reached above the minimum arrival %. Cost = drive time + detour time + charge time + overhead + setting penalty. Network preferences multiply charge time, as ABRP does. Setting penalty per stop: Optimal 0, Fewer 15 min, Fewest 45 min (P30: ABRP's three settings as a per-stop cost; tunable). Locked stops are forced.
8. **Verify.** One Routes call through the chosen chargers as intermediate waypoints, at most 25 (F5), with the same field mask as step 1. Recompute energy with the real detours. If a leg now fails or any arrival drops more than 3 points below estimate, mark that charger as bad, search again, verify again. At most 2 retries.
9. **Alternatives.** The search keeps the best 3 solutions that differ in at least one stop. Their numbers use estimated detours and say so. Choosing one triggers its verify call.
10. **Swap options** in stop editing come from step 7 states, no calls.

### 8.5 Google calls per plan

| Call | SKU | Count |
|---|---|---|
| Routes, base | Pro | 1 |
| Elevation | Pro | 1 to 3 |
| Routes, verify | Pro | 1, plus up to 2 retries |
| Geocoding, only when searching or resolving a shared address | Essentials | 1 per search |

Typical plan: 2 to 4 Routes calls and 1 to 3 Elevation calls. 30 trips a month with a plan and 2 replans each is 90 plans: about 180 to 360 Routes calls and 90 to 270 Elevation calls. Both stay far under the 5,000 free Pro calls (F13) and under the guard (6.7).

The server holds an active trip in memory: route geometry, Google's leg and step values, elevation, weather and the search state. A server restart drops it, and the next replan starts from step 1. If the driver is still on the route, a replan runs steps 4 to 9 from the current position with zero base calls and one verify call. Nothing from Google except the route line is written to disk (F12). Whether in-memory reuse for a few hours counts as caching is part of R4.

### 8.6 Errors and no-route cases

Plan status follows ABRP's idea:

| Status | Meaning | User sees |
|---|---|---|
| `ok` | All legs valid | The plan |
| `invalid` | Best found plan fails on a leg | Plan with the failing leg in red and why: "No charger within range between km 210 and 340" |
| `notfound` | Nothing close to a plan | Reason and a hint, for example "Start battery 4% is below your minimum 10%" |
| `error` | External failure | The exact cause: `GOOGLE_KEY_REJECTED`, `GOOGLE_API_DISABLED`, `GOOGLE_GUARD_LIMIT`, `GOOGLE_NO_ROUTE`, `CHARGER_DATA_EMPTY` for an unimported country, `WEATHER_UNAVAILABLE` |

Weather failure is not fatal. The plan runs with 15 °C and no wind and says "weather not included".

### 8.7 How accuracy is checked

1. Unit tests: energy model at the reference point gives exactly the reference consumption. Charge time integrates correctly on simple curves. The search finds the known best answer on hand-built graphs.
2. Golden plans: about 10 synthetic trips with fixed fake Google responses. Any change in their output fails CI until a person accepts the new output.
3. ABRP comparison: the owner plans the same trips in ABRP and in yabrp and notes stop choices and arrival % in a private note. Nothing from ABRP goes into the repo.
4. Real drives: each trip records predicted against actual battery % at each stop. The metric is arrival error in percentage points. Target after calibration: within 5 points at the first stop on trips under 300 km (P31: a number to aim for, to be revised after the first 10 trips).

## 9. Data

### 9.1 What is stored

All in SQLite in `/data` on the self-hoster's server. Nothing goes to the project or the owner. The rule (P46): store the route line for 30 days and yabrp's own numbers as long as the user wants. Never store Google's durations, distances, steps, maneuvers or raw responses.

| Data | Contents | Kept | Notes |
|---|---|---|---|
| Users, devices | Name, password hash, hashed device tokens | Until deleted | |
| Vehicles | Catalogue from open-ev-data plus hand-made profiles. User vehicles with learned values | Until deleted | |
| Plan inputs | Stops with coordinates, place_id, the user's labels, preferences, locked stops | Until the user deletes | User data. place_id has no limit. Coordinates from long-press or a Google Maps share are the user's own input. Coordinates from search are Geocoding lat/lng: dropped after 30 days, and the stop keeps its place_id and label. Reopening the plan looks the place_id up again (1 Geocoding call) |
| Plan route line | Polyline lat/lng from Routes | 30 days from the Google call, then deleted | §20.2 (F12). Opening an older plan shows the stops and numbers, and "Replan to show the route" |
| Plan results | Chosen chargers (open data IDs), arrival and departure %, charge minutes, energy per leg, distances yabrp computed from the route line, planned arrival times | Until the user deletes | yabrp's own results. R4 covers whether numbers derived from Google durations count as Google content |
| Google values | Durations, step data, maneuvers, raw responses | Never on disk | Memory only, during a plan or active trip (F12) |
| Plan traces | See section 12. No Google content | 1 year | P32 |
| Elevation | Never on disk | Memory during a plan or active trip | F1 |
| Chargers | Source, source ID, licence, attribution, position, plugs, power, network, updated time | Replaced on import | |
| OSM extras, S8 | Amenities near chargers, speed cameras | Replaced on import | ODbL, P51 |
| Telemetry samples | The fields of 11.2 | 30 days, configurable | P33: long enough to learn, short enough to limit exposure |
| Trip and charge summaries | Distance, energy, start and end %, curve points, no route trace | Until deleted | Feeds S6 learning without keeping where you drove |
| Google usage counts | Per SKU per day and month | 2 years | Spending guard |

On the phone, the active plan holds the route line, the chargers and the plan results, until the trip ends. The route line follows the same 30-day limit.

Users can delete their own plans, trips and telemetry in the app. Deleting a user deletes all their rows.

### 9.2 Licences and attribution

| Source | Licence | What yabrp does |
|---|---|---|
| Google Maps SDK, Routes, Elevation, Geocoding | Google terms | SDK shows Google's attribution. No Google step text or Geocoding text on our map |
| Open Charge Map | Own contributions CC BY 4.0. Imported data keeps its provider's licence | Show "Open Charge Map" and the data provider for each charger in the details sheet |
| NOBIL | CC BY 4.0 (earlier research, not re-checked) | Same, attribution in charger details |
| OpenStreetMap, S8 | ODbL | Attribution. Data stays on the self-hoster's server. No dumps in the repo |
| Greek official registry | Licence not found | Not used until a licence is found (Q5) |
| open-ev-data | CDLA-Permissive-2.0 | Bundle the derived catalogue with the licence text and a notice |
| Open-Meteo | Data CC BY 4.0, free API non-commercial | Attribution in plan details. yabrp is non-commercial |
| ev-database, evkx | No licence stated | Cross-check only. Nothing bundled (P50) |

An "About and data sources" screen in the app and on the admin page lists all of them.

## 10. Accounts, access and security

### 10.1 Accounts

- One household plus a few people its admin invites. No public sign-up (proposed answer to Q1).
- Users and an admin role. The first user, created through the one-time setup link, is admin.
- New users join with an invite code from the admin page, as a QR code holding server address and code. Codes expire after 7 days and work once.
- Login gives a device token: 256 random bits, stored hashed on the server, stored by the app in encrypted storage backed by Android Keystore. Tokens do not expire on their own. Users and the admin can revoke them (P34: a car app must not ask for a password while driving).
- The admin sees usage counts per user, not other users' trips (P35: household privacy; whoever runs the server can still read the database, and the guide says so).

### 10.2 Exposed to the internet

- HTTPS only, outside the LAN (6.4).
- Login rate limit: 5 failures per 15 minutes per username and per IP, then a delay.
- Admin login has two doors (P45), because browsers refuse a `Secure` cookie over plain http: "Insecure sites (http:) cannot set cookies with the Secure attribute" ([MDN Set-Cookie](https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Set-Cookie), F20).
  - Port 8080, the only port Tailscale or Caddy proxies to: session cookie `__Host-yabrp_admin` with `Secure`, `HttpOnly`, `SameSite=Strict`, `Path=/`. If the login does not stick because the browser is on plain http, the page says "Use your https address, or the LAN admin port on your home network".
  - Port 8081, LAN admin over plain http: the setup link and admin pages only, no app API. Session cookie `yabrp_admin_lan` with `HttpOnly` and `SameSite=Strict`, without `Secure`. It expires after 1 hour idle and is bound to the client address. The server accepts only loopback and private client addresses there. With Docker port mapping that check is weak, so the real guard is that the port is never forwarded or proxied. The guide says so, and the admin page can switch port 8081 off.
  - CSRF tokens on all admin forms on both ports.
- Telemetry tokens can only write telemetry for one vehicle.
- The container runs as non-root with a read-only root filesystem. Only `/data` is writable.
- Security headers on all HTML pages.
- Dependabot for Gradle and the base image.
- No endpoint returns, logs or traces a Google key. A test greps all responses, logs and traces from the integration suite for the key value.
- `/metrics` and the health checks need no login, but `/metrics` binds to a separate port that compose does not publish (P36: Prometheus scrapes inside the network; nothing sensitive leaks to the internet).

### 10.3 Location history

- Consent screen before the first upload (F2). It can be withdrawn. Withdrawal stops uploads and offers deletion.
- Retention from 9.1.
- The app sends location only to the user's own server.
- No third-party crash or analytics SDK (P37: no Firebase Crashlytics or similar; Play Console vitals report crashes without location).

## 11. Live data

### 11.1 Sources

| Source | Path | Stage |
|---|---|---|
| OBD dongle (Vgate vLinker MC+) | Car -> Bluetooth Classic -> phone -> server | S5 |
| HTTP endpoint for other tools | Tool -> `POST /api/v1/telemetry` | S5 |
| ABRP-format endpoint | Tool -> `/abrp/1/tlm/send` or `/abrp/1/tlm/bulk` | S5. Needs a tool whose base URL can be changed (I19) |
| Typed by the user | Phone | v1 |

### 11.2 Data boundary

Every source produces the same sample. Protocol details stay inside the dongle reader. The sample uses ABRP's telemetry names, units and signs (P48, F17), so the ABRP endpoint needs no conversion and our own power sign matches theirs.

```
LiveSample {             ABRP names, units and signs, plus 3 yabrp fields
  utc          s since epoch. Missing: the server's receive time
  soc          battery % as the dashboard shows it. Missing: the sample does not change the battery
  soc_raw      yabrp: gross battery % when the source has it (e-Golf 22 028C)
  power        kW, positive out of the battery, negative while charging
  speed        km/h
  lat, lon     degrees, from phone GPS for the dongle
  is_charging, is_dcfc, is_parked   0 or 1
  voltage      V
  current      A, positive out of the battery
  odometer     km
  soh          %
  batt_temp    °C
  ext_temp     °C
  elevation, heading   optional
  source       yabrp: "obd" | "http" | "abrp" | "manual"
  vehicle      yabrp: taken from the token, never from the body
}
```

Nothing is required, as in ABRP. The server ignores fields it does not know and counts them in the log. Samples with impossible values are dropped and counted (11.7).

The ABRP-format endpoint (P54):

- Accepts GET or POST, with parameters in the query, a form body, or a JSON body, like ABRP.
- `token` is a yabrp telemetry token for one vehicle. An app key in `api_key` or in an `Authorization` header is accepted and ignored.
- Replies HTTP 200 with `{"status":"ok"}` or `{"status":"error","errors":[...]}`. A bad token gets HTTP 401.
- Processes points at once. ABRP waits 60 seconds to merge sources; yabrp does not need that.
- One point every 5 seconds is the expected rate.

### 11.3 On the phone

- The dongle reader runs as a foreground service with a visible notification, only inside the gates of 11.7. One round reads battery %, voltage, current and charging state every 5 seconds. Temperatures and odometer are read every 60 seconds, capacity once per drive (P38: matches ABRP's ideal rate and its 10-second need for calibration; OVMS polls voltage, current and speed about once a second on the e-Up, and EVNotify sends 8 requests then pauses 3 seconds, so 5 seconds is gentler than both).
- Power is computed as voltage × current.
- The phone uses samples at once for the car screen, and uploads them in batches every 30 seconds. If offline, it queues them and sends later.
- Android permissions: Bluetooth connect, location while in use, foreground service types for connected device and location. Play policy review of these is R5.

### 11.4 How it corrects the plan

1. For the active trip, the server compares live % with the plan's predicted % at the same distance along the route.
2. It keeps a trip correction factor on consumption, smoothed over the last 20 km (P39: reacts to real drift without jumping on short hills).
3. It projects arrival % at the next stop and the destination with the factor.
4. If projected arrival at the next stop falls below minimum plus 3 points, the car and phone show the replan prompt (5.7).
5. Leaving the route by more than 1 km, from GPS, also triggers the prompt.

### 11.5 When live data stops

- The battery % switches to "estimate" and shows the age of the last live value.
- The estimate continues from the last live % using the plan's consumption with the trip factor.
- The reader tries to reconnect every 30 seconds, still inside the gates of 11.7. Nothing blocks the plan or the car screen.
- After 10 minutes without data, the phone shows one notification, not repeated.

### 11.6 e-Golf 2019 over the dongle

Verdict: probably works. One owner read battery %, pack voltage and current from a parked 2019 e-Golf with a vLinker USB adapter ([egolf-battery-report](https://github.com/cheshirekow/egolf-battery-report), no licence, reference only). EVNotify reads the same values over a Bluetooth ELM327 dongle. Nobody was found using the vLinker MC+ on this car, and no confirmed reading from a moving 2019 car was found. R7 and I15 settle it.

- Link: Bluetooth Classic, serial port profile. BLE identifiers are unconfirmed. Assume one app at a time, so ABRP's own app cannot use the dongle at the same time.
- Protocol `ATSP6` (11-bit, 500 kbit/s). Battery controller: send to `7E5`, reply from `7ED`. In the formulas, A is the first byte after the identifier, then B, C, D.

| Request | Value | Formula | Confidence |
|---|---|---|---|
| `22 028C` | Gross battery % | A / 2.5 | High, 4 sources |
| from `028C` | Dashboard % | Sources disagree: (A/2.5 - 8) / 0.88, or A/2.5 × 51/46 - 6.4, or (A - 16) / 2.24. At A = 25 (gross 10%) they give 2.3, 4.7 and 4.0. Calibrate in the car. On the related e-Up, `22 1DD0` sent to `765` gives the dashboard value; test that too | Low until calibrated |
| `22 1E3B` | Pack voltage | (A × 256 + B) / 4 V | High, 4 sources |
| `22 1E3D` | Pack current | (A × 256 + B - 2044) / 4 A, charging positive. The reader flips the sign for 11.2 | High on 2044, 3 of 4 sources |
| `22 1E0E`, `22 1E0F` | Max and min battery temperature | signed 16-bit / 64 °C | Medium, 2 sources |
| `22 7448` | Charging state | 6 = DC. Sources differ on the AC values. OVMS comments 0 standby, 1 HV active, 2 balancing, 3 and 4 external charging | Medium |
| `22 74CB` | Capacity | first 16 bits × 0.01 Ah, against 111 Ah new | Medium, 1 source |
| `22 02BD` | Odometer | B × 65536 + C × 256 + D km | High, 3 sources |

- Speed and outside temperature are unconfirmed on the e-Golf. The reader uses phone GPS for speed and the weather service for outside temperature.
- **F21.** Iternio's ev-obd-pids file for the e-Golf uses different addressing: `ATSP7` (29-bit) with header `FC007B`, a current offset of 2048 with the sign flipped, and `A/2.5*51/46-6.4` for dashboard % ([eGolf.json](https://github.com/Iternio-Planning-AB/ev-obd-pids)). The reader tries the 11-bit addressing first. If the battery controller does not answer, I15 tests the 29-bit one.
- Sources: OVMS `vehicle_vwegolf` and `vehicle_vweup` (MIT headers) in [Open-Vehicle-Monitoring-System-3](https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3), [ev-obd-pids](https://github.com/Iternio-Planning-AB/ev-obd-pids) (Apache-2.0), WiCAN [wican-fw](https://github.com/meatpiHQ/wican-fw) (GPL-3.0, copy nothing), [EVNotify](https://github.com/EVNotify/EVNotify). **F22.** EVNotify's licence is CC BY-NC 4.0 with extra rules ("you aren't allowed to use any of the code (even modified code) for commercial use"). That does not fit an MIT project, so copy nothing from it.
- With every request, the reader records which formula produced the value, so calibration changes stay traceable.

### 11.7 Dongle safety

One owner's alarm went off while a dongle polled with the car locked and AC charging ([EVNotify issue 224](https://github.com/EVNotify/EVNotify/issues/224)). The 12 V battery charges only while the high-voltage system is active. With the ignition off, the car reported -6%. So the reader follows these gates (P49):

1. It starts polling only when Android Auto is connected, or when the driver taps "Start drive" and confirms the car is switched on. Android Auto runs only while the car is on.
2. Every round reads `22 7448` first. If the battery controller does not report HV active without charging, the reader stops. It does not start again until gate 1 happens again: Android Auto reconnects or a new "Start drive".
3. If the battery controller does not answer 3 rounds in a row, the reader stops. It never keeps knocking on a car that may be asleep.
4. It never polls when the car is off, or locked and AC charging. DC charging is not polled in v1 either, until the I15 owner tests show it is safe.
5. It rejects impossible values: battery % outside 0 to 100, voltage outside the profile range, current beyond the profile limit, or a battery % jump of more than 5 points between rounds.
6. It lets go of the Bluetooth link when it stops, so the dongle can sleep.

Because charging is not polled, S6 learns the charge curve from the battery % read before and after each charge and the charge time, not from a live curve. If I15 shows that polling with the car on during DC charging is safe, the reader can log the real curve.

## 12. Logs, metrics and health

### 12.1 Every plan is traceable

Each plan and replan gets a time-ordered ID (ULID). The app shows it in plan details. The server stores a trace. It holds no Google content (F12):

- Inputs, including start % and its source.
- Server version and git commit, planner settings, vehicle profile version.
- Charger data import time per source.
- Each external call: API, SKU class, field mask, HTTP status, latency, response size, number of legs and steps, whether it counted against the guard. Never the key, never the values.
- Candidate count, search time, chosen stops, best 3 alternatives with their costs, verify results and retries.
- yabrp's own results per leg: energy, arrival and departure %, charge minutes.
- Final status and reason.

The route line is stored with the plan (9.1), not in the trace. The admin page lists traces and shows one per page. "Download trace" gives JSON. A trace explains every decision. It cannot recompute a plan bit for bit after the fact, because Google's values are not kept.

### 12.2 Logs

JSON lines to stdout, one per request and one per plan, each with the plan ID when there is one. Levels: info by default. Logs carry no coordinates at info level (P40: logs often end up in places with weaker protection than the database).

### 12.3 Metrics

On the private metrics port:

- `yabrp_plans_total{status}`, `yabrp_plan_duration_seconds`
- `yabrp_google_calls_total{api,sku,result}`, `yabrp_google_guard_remaining{sku,period}`
- `yabrp_charger_data_age_seconds{source}`, `yabrp_chargers{source}`
- `yabrp_telemetry_samples_total{source}`, `yabrp_telemetry_rejected_total{source,reason}`, `yabrp_live_sessions`
- `yabrp_arrival_error_points` histogram, from real trips

### 12.4 Health

- `/healthz`: the process is up.
- `/readyz`: the database is writable and migrations are done.
- `/api/v1/status`: key checks, data age, guard use. The app and the admin page both read it.

## 13. Testing

### 13.1 What agents can test without a car, phone or Google key

- Planner, model and search: plain JVM unit tests.
- Server end to end: `YABRP_GOOGLE_FAKE=1` makes the server answer Routes, Elevation and Geocoding from synthetic fixtures. Fixtures are made-up lines with made-up elevation, generated by a script in the repo. Real Google responses never go into the repo (caching terms). Open-Meteo, Open Charge Map and NOBIL get the same fake mode.
- Storage test: the fixtures carry marker values in durations, steps and elevation. After the golden runs, a test scans the SQLite file and the traces for those markers and fails if any is found (F12).
- Field mask test: no Routes request asks for tolls or traffic on polylines (F14).
- Golden plans in CI (8.7).
- Security tests: key never in output, auth required where it should be, rate limits, admin cookies on both ports (10.2).
- ABRP endpoint tests: the example requests from ABRP's spec (GET query, form POST, JSON body, bulk) give the same stored samples (F17).
- Android: JVM unit tests for view models and the share parser. Car screens with `androidx.car.app:app-testing`, which runs screens without a car host. Compose UI tests on an emulator if a runner can host one. Heavy builds go to the offload runners.
- Dongle reader: parser and gate tests against recorded responses from the owner's car, including the -6% ignition-off case. Recordings must not contain positions.
- Share-in parser: tests built from the examples I1 records, with public places, not anyone's home.

### 13.2 What only the owner can test

- Android Auto in the real car, installed from Play internal testing.
- The dongle with the car (I15 checklist).
- Sharing from the Google Maps app on his phone.
- Play Console setup, signing, internal and closed testing.
- His own Google Cloud keys, quotas and billing.
- Real trip accuracy.

Each issue that needs him lists his steps as a checklist, so he can run them in one sitting.

## 14. Risks

| Code | Risk | What changes if it hits | Test that settles it |
|---|---|---|---|
| R1 | A POI app cannot draw a Maps SDK map in `MapWithContentTemplate` in a real car, or internal testing install does not show it | Car screen falls back to `PlaceListMapTemplate` with the host's map and our pins | I1: hello-world car app on internal testing, in the car and in the Desktop Head Unit |
| R2 | The Android map key cannot be set at runtime | Owner's key stays in the build (7.4). No change for users | I1: try every documented way, record the result |
| R3 | Google Maps share text does not carry all stops, or the short link cannot be expanded | Share-in takes only the destination, user adds stops | I1: share 5 cases, record text and expanded URL |
| R4 | Reading of Google terms is wrong on any of: storing yabrp's own numbers derived from Google durations (9.1); holding Google values and elevation in memory during an active trip (8.5); using step data in calculations while a map is on screen (EEA §20.1 bans using "steps ... With any Map"); Android Auto as "embedded" | Store or show less: drop planned times, or replan on each open | Owner reads the quoted clauses. If unsure, ask Google Maps Platform support in writing, quoting 9.1 and 8.4 step 1 |
| R5 | Play rejects the foreground service or location declarations for the dongle reader | Live data only while the app is open | Submit to closed testing with declarations before S5 ends |
| R6 | Car review rejects the app, or needs more than a demo login | Public release slips. Internal testing still works | Submit a closed testing build early in S7 |
| R7 | e-Golf battery % cannot be read reliably over the vLinker MC+, or the dashboard conversion stays off by more than 2 points | Live data for e-Golf drops to typed values. HTTP endpoints still work | I15 owner tests: read in the car at about 10%, 50% and 90% and compare with the dashboard; 10 minutes while driving |
| R8 | Planner with estimated curve, hand-made profile and step-derived speeds (P47) is too far off | More weight on S6 learning before trusting plans | 5 real trips, arrival error per stop (8.7). Compare arrival error on legs with and without traffic delay |
| R9 | Calls per plan or Pro SKU price make households pay | Cut traffic-aware calls, or make traffic optional | Read call counts from traces after 2 weeks of use. Re-check the price list |
| R10 | Built-in navigation never becomes possible or affordable: Nav SDK Pre-GA in vehicles (F3), and its cost would fall on the app's key | Hand-off to Google Maps stays permanent | Re-check when Nav SDK for Android Auto reaches GA. Check Nav SDK pricing then (S9) |
| R11 | Open Charge Map needs a key, rate-limits imports, or has poor coverage in target countries | Lean more on NOBIL in Norway, add OSM charge points elsewhere | I4: full import for Norway, Sweden and Greece, count chargers, compare with NOBIL and with what the owner knows |
| R12 | Self-hosters cannot get HTTPS working | Self-hosting fails anti-goal 1 | Someone who has not seen the project follows the guide on a clean machine |
| R13 | New personal Play account needs 12 testers for 14 days | Production release waits | Only matters for S7. Internal testing does not need it |
| R14 | The name "yabrp", or any wording close to "A Better Routeplanner", breaks Play's impersonation or trademark rules (F16) | Listing rejected or app suspended. Renaming after release loses the listing name but not the app ID | Before creating the Play app: search the EUIPO and USPTO registers for marks containing "ABRP" or "Better Routeplanner". Choose the listing name (Q7) and app ID (Q4) after that. Submit the listing to closed testing and read the review result. The description may mention ABRP only to state the telemetry compatibility, with "not affiliated with ABRP or Iternio" |
| R15 | Polling sets off the car alarm or drains the 12 V battery | Dongle reading stays manual until the gates are fixed | I15 owner tests: locked and AC charging, car off, and a night with the dongle plugged in |
| R16 | Geocoding finds too few destinations from typed business names (F11) | Add the Places UI Kit, which is exempt from the Places limits (§15.3). It returns only a place ID and runs on an app-side key, so each self-hoster would add an Android key that the server hands to the app. Cost 10 USD per 1,000 sessions after 10,000 free (F13) | I11: type 20 public queries, 10 addresses and 10 business names, and count how often the right place is in the top 3. Below 8 of 10 business names, open an issue for the UI Kit |

## 15. Delivery

### 15.1 Stages

Each stage is useful on its own.

| Stage | Result | Issues |
|---|---|---|
| S0 | Risks R1 to R3 settled | I1 |
| S1 | A plan from `curl` against a server with fake or real Google | I2, I3, I4, I5, I6, I9 |
| S2 | A self-hosted server with setup, admin, users, metrics | I7, I8, I17 |
| S3 | Plans on the phone, search, share-in, open in Google Maps | I10, I11, I12 |
| S4 | Plan and battery in Android Auto, hand-off to Google Maps | I13 |
| S5 | Live battery from the dongle and from HTTP, correction and replan prompts | I14, I15, I16, I19 |
| S6 | Learned consumption and charge curve, trip history, optional automatic replan, web planner | I18, I22 |
| S7 | Public Play release | I20 |
| S8 | ABRP parity extras: live availability, amenities, speed cameras, sharing, ferries, charger community data. Runs in parallel with S4 to S7 once S3 is done | I21, I23, I24, I25, I26 |
| S9 | Built-in navigation, blocked by terms (F3) and cost (R10). Starts only when the Navigation SDK for Android Auto is GA and its price is known | I27 |

### 15.2 Proposed issues

| Issue | Title | Depends on | Owner action |
|---|---|---|---|
| I1 | Spike, throwaway: car map, runtime map key, Google Maps share | none | Yes: Play internal track, car test, share tests |
| I2 | Gradle project with `shared`, `server`, `android`, CI, licence notices | design approval | |
| I3 | Planner core: model, charge time, search, golden tests, no I/O | I2 | |
| I4 | Charger import from Open Charge Map and NOBIL into SQLite with corridor query | I2 | Yes: request NOBIL key |
| I5 | Google and weather clients with fake mode, field mask, call counting per SKU, daily and monthly guard, key checks | I2 | |
| I6 | Plan API with traces and the storage rules of 9.1, wiring I3, I4, I5 | I3, I4, I5 | |
| I7 | Container image, compose, setup link, admin pages on both ports, migrations, backups, self-hosting guide | I2 | |
| I8 | Accounts, invites with QR, device tokens, rate limits, security tests | I2 | |
| I9 | Vehicle catalogue from open-ev-data, e-Golf 2019 profile (8.3), user vehicles | I2 | Yes: confirm heat pump and trim |
| I10 | Android app shell: connect by QR, login, consent, pick car, server status | I8, I1 | |
| I11 | Phone plan screen: map, search list, stops, edit, alternatives, open in Google Maps | I6, I10 | Yes: the R16 search test |
| I12 | Share-in from Google Maps | I1, I10 | Yes: phone test |
| I13 | Android Auto car screen and next-charger hand-off | I11, I1 | Yes: car test |
| I14 | Telemetry endpoint with the 11.2 sample, device tokens for tools, retention | I8 | |
| I15 | Dongle reader for e-Golf 2019 with the gates of 11.7 | I10, I14 | Yes: car tests below |
| I16 | Live correction and replan prompts | I6, I13, I14 | Yes: drive test |
| I17 | Metrics, health checks, trace viewer | I6, I7 | |
| I18 | Learning: consumption, charge curve, trip history, optional automatic replan | I14, I16 | Yes: drives |
| I19 | ABRP-format telemetry endpoint `/abrp/1/tlm/send` and `/bulk` | I14 | Needs someone with a tool whose base URL can be changed |
| I20 | Public release: listing name, privacy policy, demo server, reviewer login, closed then production testing | I13, I16, I22, R14 settled | Yes: Play Console, Q4, Q7 |
| I21 | Live charger availability: NOBIL real-time, OCPI feeds where licensed | I4 | |
| I22 | Web planner, with a self-hoster browser key | I6, I8, I13 | Yes: browser key |
| I23 | OSM extras from country extracts: amenities near chargers, speed cameras off by default | I4 | |
| I24 | Share plans and vehicles between users of one server, read-only plan link with expiry | I8, I11 | |
| I25 | Ferries and car trains: crossing time, wait, no driving energy | I6 | |
| I26 | Charger community data: Open Charge Map photos and comments, ratings and tags by users of the server | I4, I11 | |
| I27 | Built-in navigation spike, when S9 unblocks | I13, R10 settled | Yes: car test |

Each issue gets one agent thread (D8). Each issue states its acceptance checks, the test command an agent runs, and the owner's checklist if it needs one.

I1 acceptance checks:

1. A hello-world POI car app with `MAP_TEMPLATES` draws a Maps SDK map in `MapWithContentTemplate` with one polyline and 3 markers. It installs from the Play internal test track and runs in the owner's car and in the Desktop Head Unit. Settles R1.
2. Every documented way to set the Maps API key at runtime is tried. The result is "works" with the method, or "not supported". Settles R2.
3. Five Google Maps shares go into the app: one place, a dropped pin, directions with no stops, directions with 3 stops, a saved list. The app logs the received text and the expanded URL. Use public landmarks only. Settles R3.
4. A car-screen button sends one destination to Google Maps with `ACTION_NAVIGATE` and Google Maps starts guidance.

I15 owner checklist (settles R7 and R15):

1. Pair the dongle over Bluetooth Classic. With the car on, send each request in 11.6 and save the replies. Remove positions before sharing a recording.
2. If `7E5` does not answer, try the 29-bit addressing from F21.
3. Repeat every 5 seconds for 10 minutes while driving. A passenger runs the phone and watches the dashboard for warnings. Stop at the first warning.
4. Compare `028C` with the dashboard at about 10%, 50% and 90%. Note all three conversion results and the e-Up request `22 1DD0` to `765`. Pick the formula, or fit a line, that matches.
5. **Warning: the next test may set off the car alarm. Do it at home, with the key at hand, at a time it will not disturb anyone.** Lock the car while it AC charges, with the reader started. Check that the reader stops without sending requests. Then switch the car off and check the same.
6. **Warning: this test may flatten the 12 V battery. Do it only when a flat battery is not a problem, for example with a jump starter at hand.** Leave the dongle plugged in for one night with the phone nearby. Next morning check that the car starts normally, and that the dongle went to sleep.
7. Optional, only after 5 and 6 pass: with the car switched on during a DC charge, check whether polling causes any warning. The result decides whether the reader may log live charge curves (11.7).

### 15.3 What runs in parallel

- I1 runs alongside all of S1 and S2. It needs the owner, not the server.
- After I2: I3, I4, I5, I7, I8 and I9 touch different modules and can run in parallel, one agent each.
- I10 can start once I8's API types exist, in parallel with I6.
- I14 can run in parallel with all of S3 and S4. I15 starts once I10 and I14 exist.
- S8 issues start after S3 and run in parallel with S4 to S7. They do not block the public release.

I1 is throwaway. Its code lives on a branch that is never merged. Its findings go into `docs/spikes/2026-xx-car-map-key-share.md` without personal places.

## 16. Project licence

- The repo has an MIT licence (`LICENSE`). Keep it (P41: permissive, matches the existing file, lets anyone self-host or fork).
- open-ev-data (CDLA-Permissive-2.0) may be bundled with its licence text and a notice.
- EVMap is MIT. Code taken from it keeps its copyright notice in a `NOTICE` file.
- OVMS vehicle modules carry MIT headers and ev-obd-pids is Apache-2.0. Code or tables taken from them keep their notices in `NOTICE`.
- evnav and egolf-battery-report have no licence. Read them for ideas only. Copy nothing.
- Pumperly is AGPL-3.0 and WiCAN is GPL-3.0. Do not copy their code into this MIT project.
- EVNotify is CC BY-NC 4.0 (F22). Copy nothing.
- Charger and map data stay outside the repo. Self-hosters' servers download them, and the licences in 9.2 apply there.
- An MIT licence allows anyone to publish a copy of the app. The owner's Play listing and map key are his alone. Forks must use their own.

## 17. Left to the builder

- Exact module and package layout inside each Gradle module.
- Exact Android min SDK, chosen against Car App Library 1.8.0 and Bluetooth permission needs.
- Exact SQL schema, following 9.1.
- UI details beyond the sketches, following Material 3.
- Tuning constants marked P in section 8, within the issue that owns them, recorded in the trace.
- Units: km and kWh first, miles as a setting if cheap. English only at v1 (P43: translations wait until someone asks).

## 18. Proposed choices index

| Code | Choice |
|---|---|
| P1 | Follow EEA rules for everyone |
| P2 | No automatic replans before S6, prompt only |
| P3 | Image on ghcr.io |
| P4 | One container, SQLite, no other services |
| P5 | About 1 GB RAM needed, to measure |
| P6 | Daily Google quotas in the guide: Routes 150, Elevation 150, Geocoding 300 |
| P7 | No Helm chart |
| P8 | Major version image tag |
| P9 | Plain numbered SQL migrations |
| P10 | Nightly `VACUUM INTO`, keep 7 |
| P11 | App refuses `http://` outside the LAN |
| P12 | Two HTTPS recipes: Tailscale first, then Caddy |
| P13 | Open Charge Map plus NOBIL at v1; NOBIL wins in Norway |
| P14 | Hard daily and monthly Google guard per SKU, under the free amounts |
| P15 | 30 plans an hour per user |
| P16 | Kotlin and Ktor on the server |
| P17 | Shared Kotlin API types |
| P18 | SQLite, plain SQL, R*Tree |
| P19 | Server-rendered admin pages |
| P20 | Micrometer, Prometheus format |
| P21 | Argon2id |
| P22 | One Gradle project, GitHub Actions |
| P23 | ABRP-like plan response shape |
| P24 | Planner defaults |
| P25 | Physics consumption model with 60/40 split |
| P26 | Default charge curve: flat to a knee (generic 60%, e-Golf 75%), 60% of peak 5 points later, 5% of peak at 100% |
| P27 | Charging efficiency 0.92 |
| P28 | 5 km charger corridor |
| P29 | Detour estimate 2 x offset x 1.4 at 50 km/h |
| P30 | Per-stop penalties 0, 15, 45 min |
| P31 | Accuracy target within 5 points |
| P32 | Traces kept 1 year, with no Google content |
| P33 | Telemetry 30 days |
| P34 | Device tokens without expiry, revocable |
| P35 | Admin cannot see other users' trips in the UI |
| P36 | Metrics on a private port |
| P37 | No third-party crash or analytics SDK |
| P38 | Dongle round every 5 s, slow values every 60 s |
| P39 | Trip correction over 20 km |
| P40 | No coordinates in info logs |
| P41 | Keep MIT |
| P42 | Search results on a map-free screen |
| P43 | English only at v1 |
| P44 | Typed search through the Geocoding API on the server; no Places API |
| P45 | Admin login: Secure cookie on 8080, plain-http LAN admin on 8081 |
| P46 | Store the route line 30 days and yabrp's own numbers; never Google's values |
| P47 | Segment speed from step distance and static duration, scaled per leg; no Enterprise fields |
| P48 | Live sample uses ABRP's names, units and signs |
| P49 | Dongle polls only inside the safety gates of 11.7 |
| P50 | e-Golf profile from specifications and our rounded estimates; unlicensed data only to cross-check |
| P51 | OSM extras from Geofabrik country extracts, opt-in per server |
| P52 | Speed cameras off by default, with a legal warning |
| P53 | Key checks at most every 6 hours, also across restarts |
| P54 | ABRP-compatible telemetry at `/abrp/1/tlm/*` |

P51 detail: the server downloads the country extract weekly, keeps only amenities within 300 m of a charger and `highway=speed_camera` nodes, and deletes the download. Norway is 1.3 GB, Germany 4.6 GB (F18), so it is opt-in. The public Overpass server is not an option (F18). I23 checks Geofabrik's download terms.

## 19. Questions for the owner

Ordered by how much the answer changes what gets built. "Proposed" answers are defaults the design already follows. Reject any by code.

- **Q1.** Who uses one server? Proposed: one household plus a few people its admin invites. No public sign-up (10.1).
- **Q2.** Which remote access recipe should the guide lead with? Proposed: Tailscale, because it opens no ports. Caddy with a domain is second (6.4, P12).
- **Q3.** When does the web planner come? Proposed: after Android Auto and before the public Play release, in S6 (I22). Its map loads bill the self-hoster's browser key, 10,000 free a month.
- **Q4.** Open. Play developer account: personal or organisation, and what app ID? The app ID can never change after release. A personal account brings the 12-tester rule (R13). Proposed ID: `io.github.<owner>.evplan`. Reasons: `<owner>.github.io` is a domain the owner already controls, so no domain purchase; it matches `ghcr.io/<owner>`; and it is neutral, so a forced rename under R14 does not leave "abrp" in a permanent ID. Decide it after R14 and Q7.
- **Q5.** Which countries first? Proposed: Norway, so NOBIL joins Open Charge Map in the first charger work (I4, P13). Greece is next, once the licence of its official charger registry is known.
- **Q6.** Closed. D6 already keeps built-in navigation for later. It waits in S9 because of terms (F3: Navigation SDK pre-GA in vehicles) and cost (R10: it would bill the owner's app key for every user).
- **Q7.** New. What name does the Play listing use? Proposed: a new public name without "ABRP" or "Better Route Planner". The repository can stay `yabrp`. R14 gives the check to run first.
