# yabrp design

Status: approved by the owner on 2026-12-26.
Date: 2026-12-25. Revised the same day: search, storage, free-tier caps, price tier, LAN admin login, ABRP parity, telemetry format, Play name, dongle findings, proposed answers to open questions. Second review: battery walk with bounded regeneration, user stops in the search, verify with real elevation, expiry of Google data, billing account limits, dongle stop rules, car notifications, trace privacy, throwaway spike app, power units, fallbacks for R4. Third revision, 2026-12-26, after two owner decisions: the dongle check starts when the app opens, and R4 is accepted, so Q8 is closed. Fourth revision, 2026-12-26: directions run inside yabrp (D9). Turn-by-turn on the phone and in Android Auto moves from S9 into S3 and S4. Section 3.6 settles the navigation questions N1 to N7.

## How to read this

- `D1`..`D10` are the owner's decisions. This document does not reopen them. D9 and D10 are new, see below.
- `N1`..`N7` are the navigation questions settled in 3.6.
- `P1`..`Pn` are proposed choices made by the design author. Each has one line of reasoning. Reject any of them by code.
- `F1`..`Fn` are findings from re-checking sources on 2026-12-25 and 2026-12-26.
- `R1`..`Rn` are risks. Each has the test that settles it.
- `I1`..`In` are proposed GitHub issues. `S0`..`S8` are delivery stages. S9 is retired (D9).
- `Q1`..`Qn` are questions for the owner. Most now carry a proposed answer he can reject.
- `G1`..`G4` are fallback designs in case Google later objects to a reading of its terms (3.5). The owner accepted that risk (R4).

D9, 2026-12-26, in the owner's words: "i want only one app to be open in my phone and on the android auto". Directions run inside yabrp, on the phone and in Android Auto. Driving never depends on the Google Maps app being open. D9 replaces the part of D6 that sent directions to Google Maps.

D10, 2026-12-26, in the owner's words: "do it like holyarrs. i dont want to be charged, so whoever is using the mobile app only without self hosting, wont work, but whoever wants to self host and does not want to create nobil keys or any other keys we might add in the future i want to have the same experience as holyarrs and serve them on their behalf on our servers." So a self-hosted server gets its charger data from the project's shared data server, with no key and no sign-up. An own key or an own data server can replace it. The phone app never talks to the shared server, and does not work without a yabrp server. Google stays out of it: every self-hoster keeps their own Google key. Section 6.8 has the design.

Nothing here is legal advice. Where Google's terms matter, the text quotes them and links them. The owner must read those clauses himself.

## Short version

yabrp plans EV trips with charge stops on a Google map and navigates them turn by turn, on the phone and in Android Auto, in one app (D9). Each household runs its own server with its own Google keys. One Play app works with every server.

What the user gets:

- S0: nothing yet. The owner tests Google's Navigation SDK on the car screen, the key set at runtime, route tokens and sharing in a throwaway Play app (I1).
- S1, S2: a self-hosted server that plans from `curl`, with setup page, users, metrics and traces. Charger data comes from the project's shared data server, without a key (D10).
- S3: plans and turn-by-turn on the phone. Search, share from Google Maps, edit stops, then Navigate.
- S4: the same in Android Auto. Plan view, then turn-by-turn on the car screen with the plan's charge stops and battery %. One app.
- S5: live battery from the e-Golf dongle as soon as the app opens, or from HTTP tools. Warnings show inside yabrp's navigation screen when a stop looks unreachable.
- S6: learned consumption and charge curve, trip history, optional automatic replan, web planner.
- S7: public Play release. S8: ABRP extras.

How navigation works (3.6): Google's Navigation SDK runs inside yabrp. The server plans the trip and hands the app a route token, so guidance follows yabrp's route and charge stops (N3). The app uses the self-hoster's own Android key, set at runtime, so each household pays its own navigation, inside 1,000 free destinations a month (N2). In the car, Navigation SDK support is pre-GA. Google's EEA terms ban pre-GA offerings in apps "embedded in a vehicle". An Android Auto app runs on the phone, so this is probably allowed, but Google has not confirmed it (F3). If Google objects, G4 switches the car screen to GA parts of the same SDK, still inside yabrp.

What it does not do, and why:

- No navigation engine of our own. Building guidance from Routes data is banned next to a map (3.1), so guidance comes from the Navigation SDK (N1).
- No Android Automotive app (terms, F4), no iOS, no 1,400 measured car models (no open data), no live charger status outside Norway (no open source).
- After 29 days a plan loses its route line, and stops from search or share lose their coordinates. Google allows 30 days of caching (9.1).
- The dongle never reads in the background on its own. It sends one check when yabrp opens on the phone or in the car, reads only while the car is on and not charging, and stops at the first sign of off. An Android Auto connection alone starts nothing (11.7).

A self-hoster needs a machine with Docker and about 1 GB RAM, a Google Cloud billing account with one server key and one Android key, and Tailscale or a domain for HTTPS. Google's are the only keys they need (D10). Google costs nothing only if no other project on the same billing account uses Routes, Elevation, Geocoding or the Navigation SDK (F23).

Choices most worth your attention:

- P46, P58, P65: what is stored, Google data in a separate file that expires after 29 days and is never backed up.
- P47: speed from Google step data. G1 in 3.5 is the fallback.
- P55, P57: battery walked point by point along each leg, and no `ok` plan without a passed verify.
- P49, P61: dongle checks once when the app opens, reads only while the car is on, stops at the first sign of off. The new risk is that check near a locked car (R15).
- P14, P59: hard spending guard on Google's Pacific-time day and month, now also for navigation destinations (P69).
- P66 to P68: Navigation SDK inside yabrp, the self-hoster's Android key set at runtime, route tokens from the server.
- P70, P72: the car app becomes a navigation app. Battery and warnings show inside its navigation screen.
- P2: replan only after a tap until S6. P63: I1 uses a throwaway Play app.
- P76 to P80: the shared data server serves whole countries only, logs no requests, and is never trusted blindly.

Open questions: Q4 (app ID, after R14), Q7 (public name, after R14), Q10 (public release on the pre-GA car SDK, before S7), Q12 (where the shared data server runs), Q13 (tell NOBIL about it). Q1 to Q3 and Q5 follow the proposed answers. Q6, Q8, Q9 and Q11 are closed.

What you must do, and when:

1. Before I1: create the throwaway Play app, a Google Cloud project that plays the self-hoster, and its keys (I1 owner steps).
2. During S1: request a NOBIL key (I4), confirm e-Golf heat pump and trim (I9).
3. Before the public Play app: run the R14 check, then answer Q4 (app ID), Q7 and Q10.
4. S3 to S5: phone, car and dongle checklists in I11, I12, I13, I15, I16, I28, I29. Navigation drive tests need a passenger to run the phone. The I15 alarm and 12 V tests need a safe time and place. They include opening yabrp next to the locked car.
5. S7: Play Console release, privacy policy, demo server (I20).
6. Before others self-host: choose where the shared data server runs and its address (Q12), then keep it running (I31).

## 1. Intent

### 1.1 Why

ABRP plans EV trips with charge stops. Its best parts sit behind a subscription: Android Auto, live traffic, weather, live car data, live charger status and trip history. yabrp gives a self-hoster those parts for free, on their own server, with their own Google key paying for their own route calls (D1, D5).

### 1.2 Goals

1. Plan a trip with charge stops that a driver trusts. Arrival battery % at each stop is close to reality.
2. Show the plan on a Google map and navigate it turn by turn inside yabrp, on the phone and in Android Auto (D2, D3, D9).
3. Take a destination or a route from the Google Maps app with the share button (D4).
4. Use live battery % from the car to correct the plan while driving (D7).
5. Self-hosting takes one container and a short list of steps (D1).
6. One Play app works with any yabrp server (D5).
7. Every plan is traceable after the fact: inputs, data versions, Google calls, decisions, result (owner's request in the brief).
8. One app open during the whole drive, on the phone and in the car. Guidance follows yabrp's route and charge stops (D9).

### 1.3 Non-goals

1. A navigation engine of our own. Guidance comes from Google's Navigation SDK inside yabrp (D9, P66). Sending directions to the Google Maps app is not part of driving.
2. A routing engine or map data on the server (D5).
3. iOS, CarPlay, Apple Watch.
4. Android Automotive OS apps built into cars. See F4.
5. A hosted yabrp for people who do not self-host. The demo server in S7 exists only for Play review. The shared data server (D10) gives charger data to self-hosted servers. It plans nothing and has no users.
6. ABRP's 1,400+ measured vehicle models and paid car-maker cloud links. Section 4 gives the reason for each.

### 1.4 Anti-goals

These would make yabrp a failure even if the code works:

1. A technical self-hoster needs more than about 30 minutes from zero to a first plan on the phone.
2. A household pays Google money in any month. The caps in 6.2 and 6.7 keep yabrp's own use of every API, navigation destinations included, under its free monthly amount (F13, F28). This holds only if no other project on the same billing account uses the same SKUs. Google counts the free amount across the whole billing account, and the server cannot see the other projects (F23, 6.2 step 1.5).
3. The owner pays for other people's route calls or navigation, because a key of his is in the app or a server key leaked into it (N2).
4. A driver arrives at a charger below the planned minimum battery % because the plan was wrong and nothing warned them.
5. Location history leaks, or goes anywhere except the user's own server. One exception comes with D9: during guidance the Navigation SDK routes from the phone's position, so Google receives it under the navigation terms the user accepts (N5, Q11).
6. Android Auto needs a workaround on any install.
7. Google suspends a self-hoster's key or Play removes the app because the design broke a term or policy.
8. The dongle reader sets off the car alarm or drains the 12 V battery (R15).
9. The driver has to open another app to get directions (D9).

## 2. Approaches

D5 was chosen over two alternatives. They are recorded here so nobody re-proposes them without new facts.

| Code | Approach | Gain | Why not |
|---|---|---|---|
| O1 (chosen, D5) | One Play app. Each self-hoster's server uses that self-hoster's Google keys. We write the charge-stop planner. | Android Auto works out of the box. Google map, live traffic and Google guidance. No routing engine to host. | The owner owns the Play listing. The app gets each self-hoster's Android key at login (P67). Public release needs Google's car review for navigation apps. |
| O2 | Every self-hoster builds and signs their own app. | Nothing to publish. Every key belongs to the user. | Android Auto runs Car App Library apps only from a trusted source such as Google Play. The "unknown sources" developer setting does not apply to them ([testing docs](https://developer.android.com/training/cars/testing), re-checked). Every install needs its own Play internal test track or a workaround. |
| O3 | Open maps with an open routing engine such as OSRM or Valhalla. | No Google account. | No Google map and no live traffic. The server has to host routing data, which needs much more disk and RAM. Breaks D2. |

## 3. Constraints

### 3.1 Google Maps Platform terms

The design follows the stricter EEA rules for every self-hoster (P1: one rule set is simpler than branching on billing address, and nothing in the global terms is stricter on these points as far as checked).

- Places API, EEA: "Other than latitude, longitude, and place_id, Customer must not use Google Maps Content from the Places API With any Map." Places lat/lng may be cached for 30 days. ([EEA service terms §15](https://cloud.google.com/terms/maps-platform/eea/maps-service-terms), re-checked.) So charger data must come from open sources, and place names from Google must not appear on our map. yabrp does not use the Places API (F10, P44).
- Geocoding API, EEA: "Other than latitude, longitude, and place_id, Customer may not use Google Maps Content from the Geocoding API With any Map." Lat/lng may be cached for 30 days. (§6, re-checked.) See F11.
- Routes API, EEA: "Customer may not use description or steps from the Routes API With any Map." "Customer may temporarily cache latitude and longitude values from the Routes API for up to 30 consecutive calendar days." (§20, re-checked.) So the app never shows turn text from the Routes API, and only the route line may be stored (F12). Turn text comes only from the Navigation SDK (N1).
- Global terms, "No Use With Non-Google Maps" and "No Use in Embedded Vehicle Systems ... embedded in an in-dashboard automotive infotainment system". ([Maps Platform terms §3.2.3](https://cloud.google.com/maps-platform/terms), re-checked.) Android Auto runs on the phone and Google documents Maps SDK maps in Android Auto, so the design treats it as allowed. See R4.
- Global terms forbid combining "data from the Directions API, Geolocation API, and Maps SDK for Android to create real-time navigation functionality substantially similar to" Google Maps, and forbid to "use Google Maps Content with text-to-speech services" (§3.2.3(d)(iv) and (a)(iv), re-checked 2026-12-26). The [EEA terms](https://cloud.google.com/terms/maps-platform/eea) §3.3.2 drop both, but keep the Routes steps ban above. Together this rules out our own turn-by-turn from Routes data (N1).
- place_id may be cached without a time limit ([service terms, Google ID caching](https://cloud.google.com/maps-platform/terms/maps-service-terms), re-checked).
- Real-time driving apps must follow Google's [Safety Requirements](https://cloud.google.com/terms/maps-platform/eea-safety-requirements) (EEA service terms §4.1). yabrp is such an app with or without navigation. See F34.
- Whoever owns the billing account is the customer bound by the terms. For route, geocoding and elevation calls, that is each self-hoster. For the map and navigation in the app, that is also each self-hoster, because the app uses their Android key (P67).

Findings from the re-check:

- **F1.** The Elevation API has no caching permission in the service terms, and the general terms say "Customer will not cache Google Maps Content except as expressly permitted". The general terms also forbid building "terrain models based on elevation values from the Elevation API". So yabrp must not store elevation values on disk. It may hold them in memory while it plans. See R4.
- **F2.** The general terms say a customer "will not obtain or cache any End User's location except with the End User's express, prior, revocable consent". yabrp needs a consent step before it stores location.
- **F3.** EEA service terms §6.5(c): "Customer will not use Pre-GA Offerings in connection with any Customer Application or device embedded in a vehicle." ([EEA service terms](https://cloud.google.com/terms/maps-platform/eea/maps-service-terms), re-checked 2026-12-26.) The global service terms' pre-GA section (§5.1 to §5.4) has no such clause. Navigation SDK support for Android Auto is "in Preview (pre-GA)", and Google's own guide documents it for Android Auto apps through `NavigationViewForAuto` and `NavigationTemplate` ([Navigation SDK Android Auto](https://developers.google.com/maps/documentation/navigation/android-sdk/android-auto), re-checked 2026-12-26). An Android Auto app runs on the phone and only projects to the car screen. Reading: probably allowed for a phone app projected by Android Auto, not confirmed by Google. Remaining risk: Google reads "embedded" more widely and objects. Fallback: G4 (3.5). See R10.
- **F4.** Android Automotive OS apps run in the car's own system, not on the phone. That matches the "embedded in a vehicle" ban, so yabrp does not target them.
- **F5.** Routes API billing: "Essentials: Billed for requests that use only basic features with a maximum of 10 intermediate waypoints. Pro: Billed for requests that use an advanced feature, such as the TRAFFIC_AWARE or TRAFFIC_AWARE_OPTIMAL route modifiers." Maximum 25 intermediate waypoints per request. ([Routes usage and billing](https://developers.google.com/maps/documentation/routes/usage-and-billing), re-checked.) Traffic-aware plans use the Pro SKU.
- **F10.** The [EEA Places permitted uses](https://cloud.google.com/terms/maps-platform/eea-places-api-permitted-uses) are a closed list: EEA customers "may only use the Google Maps Content from the Places API within Customer Applications to" nine purposes. The first is "(1) facilitate address lookup and autocompletion functionalities". None names route planning. Use (1) plausibly covers typing a destination address. It does not say whether searching for a business name counts. Lat/lng and place_id are outside the list (§15.2). The Places UI Kit is exempt from both §15.1 and §15.2 (§15.3), but it runs in the app on an app-side key.
- **F11.** The Geocoding API has no permitted-use list in the EEA terms. Besides the 30-day lat/lng rule, §6.2.2 allows keeping "latitude (lat), longitude (lng), formatted_address, and the structured address values ... solely to support the direct, End User facing functionality", per end user. Google's own advice: "Use the Geocoding API for complete, unambiguous addresses and the Places API Place Autocomplete service for ambiguous addresses or latency-sensitive applications" ([geocoding best practices](https://developers.google.com/maps/documentation/geocoding/best-practices)). So Geocoding is weaker for business names. Share-in and long-press cover those (P44, R16).
- **F12.** For Routes, only lat/lng may be cached, and the general terms add "Customer will not cache Google Maps Content except as expressly permitted" and forbid to "pre-fetch, index, store, reshare, or rehost Google Maps Content outside the services" (§3.2.3(a), (b)). Durations, distances, steps and maneuvers from Routes may not be stored. "Google Maps Content" includes "traffic data". yabrp stores the route line (29 days, P58) and its own computed numbers, never Google's values (P46, 9.1).
- **F13.** [Price list](https://developers.google.com/maps/billing-and-pricing/pricing), last updated 2026-12-16, re-checked: "10,000 events per month for Essentials SKUs, 5,000 for Pro SKUs, and 1,000 for Enterprise SKUs" free, per SKU. First paid tier per 1,000 events: Compute Routes Essentials 5 USD, Compute Routes Pro 10 USD, Compute Routes Enterprise 15 USD, Elevation (Pro) 5 USD, Geocoding (Essentials) 5 USD, Dynamic Maps (Essentials) 7 USD. Maps SDK: unlimited at no cost, when used without a map ID (F23).
- **F14.** [Routes SKU details](https://developers.google.com/maps/billing-and-pricing/sku-details/routes), re-checked. Pro triggers: "Use between 11 and 25 intermediate waypoints", `optimizeWaypointOrder`, TRAFFIC_AWARE or TRAFFIC_AWARE_OPTIMAL, and the side-of-road, heading and vehicle-stopover modifiers. Enterprise triggers: "Two-wheeled vehicle routing", "Toll calculation", "Traffic information on polylines", "Large vehicle routing". Traffic on polylines also gives only categories: "speed information (NORMAL, SLOW, TRAFFIC_JAM) along route intervals" ([traffic on polylines](https://developers.google.com/maps/documentation/routes/traffic_on_polylines)), not km/h.
- **F15.** In the [computeRoutes reference](https://developers.google.com/maps/documentation/routes/reference/rest/v2/TopLevel/computeRoutes), a step has `distanceMeters` and `staticDuration`, "the duration of travel through this step without taking traffic conditions into consideration". A leg has both `duration`, which takes traffic into account when TRAFFIC_AWARE is set, and `staticDuration`. Steps carry a maneuver, including `FERRY` and `FERRY_TRAIN`.
- **F23.** [Pricing overview](https://developers.google.com/maps/billing-and-pricing/overview), re-checked 2026-12-25: "Each SKU's cap is counted independently across all projects linked to your billing account", and the free usage "resets on the first day of each month at midnight Pacific US time". "Maps SDK for Android and iOS without a map ID" has "unlimited usage at no cost". Daily quotas "are refreshed daily at midnight Pacific time" ([Geocoding usage and billing](https://developers.google.com/maps/documentation/geocoding/usage-and-billing)).
- **F26.** Elevation API: "There is a 512 point limit" for `locations` and for `path`, and URLs "are limited to 16384 characters" ([Elevation requests](https://developers.google.com/maps/documentation/elevation/requests-elevation)). Routes API: each intermediate waypoint that is not `via` adds a leg; a `via` waypoint does not ([Waypoint](https://developers.google.com/maps/documentation/routes/reference/rest/v2/Waypoint)).

### 3.2 Android Auto

- Car App Library apps must come from a trusted source such as Google Play, and Internal App Sharing or an internal test track avoids Play review ([testing docs](https://developer.android.com/training/cars/testing), re-checked).
- The Maps SDK for Android can render maps in `MapWithContentTemplate` and `NavigationTemplate`, using `VirtualDisplay` and `Presentation` ([draw maps](https://developer.android.com/training/cars/apps/library/draw-maps), re-checked).
- Navigation apps can use `NavigationTemplate` and `MapWithContentTemplate` with the `androidx.car.app.NAVIGATION_TEMPLATES` permission ([build a navigation app](https://developer.android.com/training/cars/apps/navigation), re-checked 2026-12-26). POI apps get only `MapWithContentTemplate` ([POI apps](https://developer.android.com/training/cars/apps/poi)).
- **F6.** "Beginning with Car App Library version 1.3, the androidx.car.app.category.PARKING and androidx.car.app.category.CHARGING car app categories are deprecated. Use the androidx.car.app.category.POI category instead." ([POI apps](https://developer.android.com/training/cars/apps/poi).) Before D9 yabrp declared POI. It now declares NAVIGATION (N4, P70).
- **F7.** Car App Library 1.8.0 is the latest stable release on the [releases page](https://developer.android.com/jetpack/androidx/releases/car-app). 1.9.0-alpha04 also exists.
- `NavigationTemplate` belongs to the navigation category, which brings turn-by-turn duties. yabrp takes them on (N4).
- **F24.** [CarAppExtender](https://developer.android.com/reference/androidx/car/app/notification/CarAppExtender): "notifications only show up in the car screen if it is extended with CarAppExtender", and are posted with `CarNotificationManager.notify`. "A heads-up-notification (HUN) will show if the importance is set to IMPORTANCE_HIGH". `setOnlyAlertOnce(true)` alerts once. `CarAppExtender.Builder.setContentIntent` sets what a tap in the car does, and `CarPendingIntent.getCarApp` makes an intent that starts the car app. The page does not say whether the car app must be open. yabrp needs this only when another car app is in front (5.7). I1 tests it (R17).
- **F25.** [Background start rules](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start), re-checked 2026-12-26: apps targeting Android 12 or later "can't start foreground services while the app is running in the background", with exceptions. Two of them: "Your app transitions from a user-visible state, such as an activity", and a user action on "a bubble, notification, widget, or activity". A service that needs a while-in-use permission must be started "while your app has a visible activity", unless a second list applies, for example "The service starts by interacting with a notification". The page names body sensor, camera, microphone and location as while-in-use permissions, not Bluetooth. The page does not mention Android Auto car screens.
- **F27.** [Foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types), re-checked 2026-12-26: type `connectedDevice` needs the `FOREGROUND_SERVICE_CONNECTED_DEVICE` permission and a granted runtime permission such as `BLUETOOTH_CONNECT`. So a dongle-only service needs no location permission, and only the first rule of F25 applies to it. Opening yabrp on the phone gives a visible activity, so the phone may start that service. Whether an open car screen counts as a user-visible state is not documented. I1 tests it.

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
- **F19.** OpenStreetMap tags fixed speed cameras as `highway=speed_camera` ([wiki](https://wiki.openstreetmap.org/wiki/Tag:highway%3Dspeed_camera)). German law §23(1c) StVO: a driver must not operate a device meant to show traffic enforcement, and on multi-purpose devices "dürfen die entsprechenden Gerätefunktionen nicht verwendet werden" ([gesetze-im-internet.de](https://www.gesetze-im-internet.de/stvo_2013/__23.html)). Other countries have their own rules: [speed-cameras.md](../../speed-cameras.md) has those checked for I23.
- **F36.** NOBIL's API terms ([documentation, revision 2026-08-16](https://info.nobil.no/images/API_NOBIL_Documentation_v3_20260816.pdf), page 2): the API "is intended for internal use only and for integration into systems where the data undergoes further processing". "End users must not have direct access to API calls, responses, or keys." "Data from the API must be processed, cached, or wrapped in an intermediate service before being made available to end users." "Violation of these terms may result in immediate termination of API access." The full export is `datadump.php` with `countrycode` and an optional `fromdate`. Replies name "Creative Commons 4.0 Unported License" as the rights. A station can carry `Contact_info`, `User_comment` and the names of the people who edited it.
- **F37.** Open Charge Map's [reference data](https://github.com/openchargemap/ocm-export/blob/main/data/referencedata.json), read 2026-12-26, has a licence text and an `IsOpenDataLicensed` flag per data provider. The flag alone is not safe: it is set for a provider under "Attribution-NonCommercial-ShareAlike 3.0", and for two with only "Public Data redistributed by agreement" and "General public data".
- **F38.** [ODbL 1.0](https://opendatacommons.org/licenses/odbl/1-0/) for whoever publishes a database made from OpenStreetMap: keep it under ODbL (4.4), include the licence or its address and keep the notices (4.2), and offer the whole derived database in a machine readable form, free of charge on the internet (4.6). A collection of separate databases does not have to be ODbL as a whole (4.5a).
- **F39.** [HolyArrs](https://github.com/HolyArrs/HolyArrs) gives each install its own metadata server by default, with no key. `HOLYARRS_METADATA_MODE` switches to own keys, `HOLYARRS_METADATA_URL` to another server, and a page lists what the install sends ([metadata](https://github.com/HolyArrs/HolyArrs/blob/main/docs/library/metadata.md)). yabrp copies this behaviour, without the install token and the install count. HolyArrs is AGPL-3.0, so yabrp copies no code or text.

### 3.5 If Google objects later (R4)

The owner accepted R4 on 2026-12-26. yabrp builds on the readings below and asks Google nothing. G4 was added with D9 on the same terms: the owner does not want to worry about unclear terms, and nothing goes to Google support. If Google ever objects to one of them, that item switches to its fallback, and only the named issues change. I3 and I5 keep step data behind one function that returns segment speeds, so G1 stays a small change.

| Code | Reading yabrp builds on | Fallback if Google objects | Issues |
|---|---|---|---|
| G1 | Step `distanceMeters` and `staticDuration` feed the energy model while a Google map shows yabrp's results (EEA §20.1 bans using "steps ... With any Map") | Drop steps from the field mask. Speed = leg distance / leg `duration`. Raise the default minimum arrival % by 5 points until R8 measures the error. Ferry segments get driving energy | I3, I5, I25 |
| G2 | The server holds Google's leg and step values and elevation in memory for one active trip, at most 24 hours (8.5) | Drop all Google values when a plan request ends. Every replan is a full plan: 2 to 4 Routes and 2 to 6 Elevation calls, still under the guard (6.7) | I6, I16 |
| G3 | yabrp's own numbers computed from Google durations and distances are kept as long as the user wants (P46) | Per-leg times, distances, energy and battery % move into the Google cache and expire after 29 days (P58). Old plans show stops with "Replan to see times and battery" | I6, I11, I17, I18 |
| G4 | The pre-GA Navigation SDK support for Android Auto (`NavigationViewForAuto`) may run in a phone app projected to the car (F3) | The car screen keeps `NavigationTemplate`, but fills it from the Navigation SDK's turn-by-turn data feed, and draws a plain Google map with yabrp's route line on the car surface, as Google documents for Maps SDK maps in Android Auto (3.2). Guidance still runs in yabrp on the phone. I1 check 2 tests this path too. The feed is not free of preview status: the [Navigator reference](https://developers.google.com/maps/documentation/navigation/android-sdk/reference/com/google/android/libraries/navigation/Navigator) marks `registerServiceForNavUpdates` "Preview feature", while the feed's guide page has no such mark. So G4 avoids the preview car view, not every preview part | I29 |

This covers only these four points. Everything else stays as strict as before: the 29-day expiry (P58), no Routes step text next to a map, the spending guard (6.7), and shared coordinates treated as Google content (P65).

### 3.6 Navigation inside yabrp (D9)

All sources re-checked 2026-12-26.

- **F28.** Navigation SDK billing ([usage and billing](https://developers.google.com/maps/documentation/navigation/android-sdk/pricing), [price list](https://developers.google.com/maps/billing-and-pricing/pricing), [SKU details](https://developers.google.com/maps/billing-and-pricing/sku-details/routes)). SKU "Navigation Request", Enterprise. 1,000 free a month, then 25 USD per 1,000 up to 100,000. Billable event: "Each destination included in the request". "API calls can include one or more destinations, also referred to as waypoints." "There are no additional charges to start turn-by-turn guidance for a route. There are also no additional charges for route changes after a destination has already been fetched," for example after traffic, closed roads or leaving the route. `NO_ROUTE_FOUND` and `ROUTE_CANCELED` are billed. At most 25 destinations per call. The trigger list names `setDestination(s)` and the deprecated token methods, but not `setDestinationsWithToken` or `continueToNextDestination`. yabrp assumes the first is billed per destination and the second is not. I1 check 6 reads the real counts (R19).
- **F29.** Key at runtime. `NavigationApi.setApiKey`: "Provides a programmatic alternative for specifying your API key. This method takes precedence over keys defined in the AndroidManifest.xml. Ensure this is called prior to any SDK initialization ... This method may only be called once during the application lifecycle." ([NavigationApi](https://developers.google.com/maps/documentation/navigation/android-sdk/reference/com/google/android/libraries/navigation/NavigationApi).) The Navigation SDK "already bundles Maps SDK" ([project setup](https://developers.google.com/maps/documentation/navigation/android-sdk/android-studio-setup)). The docs do not say in words that the runtime key also covers map tiles. I1 check 4 tests it. The Maps SDK alone documents only the manifest key ([Maps SDK setup](https://developers.google.com/maps/documentation/android-sdk/get-api-key)).
- **F30.** Route tokens ([get a route token](https://developers.google.com/maps/documentation/routes/route_token), [plan a route](https://developers.google.com/maps/documentation/navigation/android-sdk/customize-route)). Compute Routes returns `routes.routeToken` when the travel mode is DRIVE, the routing preference is TRAFFIC_AWARE or TRAFFIC_AWARE_OPTIMAL, and no waypoint is `via`. Google says to "use the token within minutes of token generation". `Navigator.setDestinationsWithToken` takes the destinations from the token, overrides earlier destinations, and "starts navigation on your planned route, even if a faster route is available". After leaving the route, a traffic change or a closure, it "calculates a new route that follows the route objectives and routing options set in your route token". `RouteTokenExecutionDetails` reports `TOKEN_SUCCESSFULLY_APPLIED`, or a mismatch, for example when the phone is more than 25 m from the token's origin. At most 25 waypoints. The docs do not say whether a token from one Cloud project works with another project's key.
- **F31.** App requirements ([overview](https://developers.google.com/maps/documentation/navigation/android-sdk/setup-overview), [release notes](https://developers.google.com/maps/documentation/navigation/android-sdk/release-notes), [Maps Compose](https://github.com/googlemaps/android-maps-compose)). Target Android 16 (API 36), minimum Android 7 (API 24), Google Play services, 2 GB RAM, OpenGL ES 2.0, Google's attribution texts in the app. "You cannot use the Navigation SDK and Maps SDK in the same app, as the Navigation SDK replaces the Maps SDK's functionalities." "The default user interface and functionality of the Navigation SDK are deemed fully compliant with the EEA Safety Requirements." Version 8.2.0 (2026-12-16) turns on Bluetooth beacon snapping by default and merges `BLUETOOTH_SCAN` into the manifest. 8.1.0: "If the device loses its connection, the Navigation SDK can still reroute and display the map along the route." Maps Compose works with the Navigation SDK when `play-services-maps` is excluded. Hosting `NavigationView` inside its `GoogleMap` composable is experimental. App size is not documented. One release note cut it "by up to 4.8 MB". Users accept Google's navigation terms in a dialog: `NavigationApi.showTermsAndConditionsDialog`, checked with `areTermsAccepted`.
- **F32.** Car app duties for navigation apps ([car app quality](https://developer.android.com/docs/quality-guidelines/car-app-quality), updated 2026-12-11; [build a navigation app](https://developer.android.com/training/cars/apps/navigation), updated 2026-12-23). Tier 2 is required on Play for apps used while driving: NF-1 turn-by-turn; NF-2 only map content on the surface, with turn text, lanes and ETA in the template; NF-3 navigation notifications; NF-4 next turn to the cluster; NF-5 no notifications, voice or cluster output "when another navigation app is providing turn-by-turn instructions"; NF-6 handle navigation intents; NF-7 a test drive mode; VC-1 Assistant and Gemini voice commands; DD-1 the navigation audio channel only for navigation instructions; MR-1 light and dark map. NF-9, drawing on the cluster screen, is Tier 1 and optional. "In Android Auto, the default navigation car app corresponds to the last navigation app that the user launched." `Alert` shows a prompt with up to two actions inside `NavigationTemplate`. 10 seconds is the recommended duration.
- **F33.** What `NavigationTemplate` shows ([NavigationTemplate.Builder](https://developer.android.com/reference/androidx/car/app/navigation/model/NavigationTemplate.Builder), [TravelEstimate.Builder](https://developer.android.com/reference/androidx/car/app/navigation/model/TravelEstimate.Builder), [Alert](https://developer.android.com/reference/androidx/car/app/model/Alert)). Navigation info (turn card or message), one travel estimate, an action strip of up to 4 actions, a map action strip, and the map surface. `TravelEstimate.setTripText` needs car API level 5 and is meant for extra trip information, "such as drop off/pick up information, and battery level". `Alert` also needs car API level 5. NF-2 allows "Additional information relevant to the drive" in the safe area of the map.
- **F34.** Terms for navigation ([EEA service terms](https://cloud.google.com/terms/maps-platform/eea/maps-service-terms), [global service terms](https://cloud.google.com/maps-platform/terms/maps-service-terms), [Safety Requirements](https://cloud.google.com/terms/maps-platform/eea-safety-requirements)). Navigation SDK lat/lng may be cached for 30 days (EEA §13.1, global §13.3). Its content may be used without a Google map, but not with a non-Google map (global §13.1, §13.2). The Safety Requirements apply to every app "intended to be used during real-time driving": glanceable screens, complex input locked or simplified while moving, a clear sign when GPS accuracy drops, and an active route that stands out. A third-party route on a Google map needs "Routing provided by ..." (EEA §4.3), a line within 10 m of the road centre on the map, and a new route request at least every 15 seconds (Safety Requirements §3.1). Pre-GA limits (EEA §6.5): (a) no product "substantially similar to" a Google product, and it "must contain substantial, independent value and features beyond the Google product or service"; (b) not "with or near a non-Google Map"; (c) the vehicle clause in F3.
- **F35.** Ferrostar ([repository](https://github.com/stadiamaps/ferrostar), [guide](https://stadiamaps.github.io/ferrostar/)). BSD licence ("No funky strings; just BSD"), version 0.61.0 of 2026-12-08, so not yet 1.0. Its car app module draws with MapLibre (`ui-maplibre-car-app`). Ferrostar is "not ... a routing engine" and needs one, such as Valhalla.

**N1. Navigation engine.**

| | (a) Google Navigation SDK | (b1) Own guidance from Routes data on a Google map | (b2) Ferrostar with an OSM routing engine on a Google map |
|---|---|---|---|
| Global terms | Allowed. It is Google's product for in-app navigation | Banned: navigation "substantially similar" to Google Maps, and text-to-speech of Google content (3.1) | Allowed, with the Safety Requirements for third-party routes (F34) |
| EEA terms | Allowed on the phone. Car part pre-GA: probably allowed (F3) | Banned: "steps from the Routes API With any Map" (§20) | "Routing provided by ...", 10 m alignment, a new route every 15 s (F34) |
| Voice, lanes, rerouting, traffic | All built in, with Google traffic | Banned | Voice from Android text-to-speech, lanes only if the engine sends them, rerouting yes, no Google traffic |
| Follows yabrp's plan | Yes, with a route token (N3) | Not applicable | Only if the engine picks the same roads. The plan uses Google roads, guidance OSM roads |
| Work | Medium: wire the SDK, car templates, quality duties (N4) | Not applicable | Large: our own Google-map car screen, plus a routing engine to host or buy |
| Maturity | Phone part GA, version 8.2.0. Car part pre-GA | Not applicable | 0.61, car screen on MapLibre only |
| Licence and cost | Proprietary, Google terms. 1,000 destinations free a month, then 25 USD per 1,000 (F28) | Not applicable | BSD. The routing engine breaks D5, or needs a paid vendor |

Decision P66: (a), the Navigation SDK. (b1) is banned. (b2) breaks D5 and mixes two road networks. If the car part fails in I1 check 1, I1 check 2 tests G4: guidance from the same SDK, with `NavigationTemplate` in the car filled from its turn-by-turn data feed and a plain Google map. Both paths stay inside yabrp.

How yabrp meets §6.5(a). The Navigation SDK only guides. yabrp's own value is the EV trip plan: charge stops picked from open charger data, battery predicted along every leg, live battery from the car, arrival % per stop, replans when the battery drifts, and a self-hosted server. None of that comes from Google. The global terms have the same "substantial, independent value" rule for all services (§3.2.3(d)), so the answer is the same there. §6.5(b) holds because yabrp shows only Google maps. Each self-hoster is the customer bound by these clauses, because their key runs the SDK (P67).

**N2. Who pays.**

- `NavigationApi.setApiKey` sets the key at runtime (F29). So the app ships with no Google key. At login the server hands the app the self-hoster's Android key, and the app sets it before the first map (P67). Each household pays its own navigation and map. Anti-goal 3 holds.
- One household, 30 trips a month with 2 charge stops each. Each navigation start sends 3 destinations: 90 a month. Each accepted replan that changes stops sends the remaining ones again, about 2. With 2 such replans per trip: 90 + 120 = 210. Reroutes after the start are free (F28). A busy month with restarts stays near 300. All under the 1,000 free: 0 USD. Routes adds at most 1 Pro call per navigation start (8.5).
- If the owner's key were in the app instead, every user's destinations would bill him. Above 1,000 a month in total, each household adds 90 to 300 destinations: 2.25 to 7.50 USD a month. 50 households: 87.50 to 350 USD a month.
- If I1 shows that the runtime key does not work, the honest options are: (1) the owner's key in the build, with a daily Cloud quota on the Navigation SDK that keeps it inside 1,000 free a month, so navigation works for 3 to 11 households in total and stops for everyone once spent; (2) self-hosters who need navigation build and sign their own copy and install it from their own Play internal test track (O2). The owner then chooses (R2).

**N3. The route stays ours (P68).**

- When the driver taps Navigate, the server runs one Compute Routes call from the phone's position through the remaining user stops and chargers, with `routes.routeToken` in the field mask. The call also verifies the plan (8.4 step 8). The app passes the token to `setDestinationsWithToken`. A token from a verify younger than 5 minutes is used as is, with no new call.
- Waypoints are normal stops, never `via` (F30), so each charger is a destination. After charging, the app calls `continueToNextDestination`. Above 25 waypoints, navigation runs in parts.
- Reroute: the Navigation SDK reroutes by itself, free, to the same stops with the token's options (F30). yabrp listens for reroutes. If the new road leaves yabrp's line by more than 1 km, it offers a replan, because energy on the new road is unknown (11.4).
- Live battery and the planned arrival % are yabrp data. They go into yabrp's own panels on both screens, not into the SDK (N6). A changed charge stop is a replan: new plan, new token, `setDestinationsWithToken` again, billed for the remaining destinations. Guidance goes on.
- The app reports whether the token was applied to the server, for the trace (12.1). If not, the SDK still goes to the right stops, maybe on other roads, and yabrp offers a replan (R18).

**N4. The car app becomes a navigation app (P70).**

- Manifest: category `androidx.car.app.category.NAVIGATION`, permissions `NAVIGATION_TEMPLATES` and `ACCESS_SURFACE`. The POI category goes. The navigation guide lists `MapWithContentTemplate` among the templates that `NAVIGATION_TEMPLATES` opens, so `MAP_TEMPLATES` should not be needed. I1 check 3 confirms it.
- One app shows both views: `MapWithContentTemplate` for the plan, with a list of stops, and `NavigationTemplate` while navigating (F32). The same Google map draws on both.
- How yabrp meets the duties of F32:
  - NF-1, NF-2: the SDK in `NavigationTemplate`.
  - NF-3: a navigation notification built from the SDK's turn-by-turn feed, with `CATEGORY_NAVIGATION`, `setOngoing` and `CarAppExtender`.
  - NF-4: `NavigationManager.updateTrip` with the next step.
  - NF-5: on `onStopNavigation`, yabrp stops guidance, voice, cluster data and the navigation notification. It keeps the plan.
  - NF-6, VC-1: `geo:` intents from the Assistant. yabrp plans to that place with charge stops and starts guidance when the plan is `ok`. Otherwise it shows the plan view.
  - NF-7: `onAutoDriveEnabled` runs the SDK's simulator along the current route.
  - DD-1: only the SDK's turn instructions use the navigation audio channel. yabrp's warnings are silent.
  - MR-1: the SDK's day and night map follows the car.
- What replaces what: POI becomes NAVIGATION. `MapWithContentTemplate` stays, now as the plan view of a navigation app. The Navigate button starts guidance in yabrp, not in another app.

**N5. One SDK, Compose, first run.**

- The Navigation SDK replaces the Maps SDK. Both cannot be in one app (F31). Every map in yabrp comes from the Navigation SDK's bundled Maps SDK. Maps Compose draws the plan map, with `play-services-maps` excluded. The navigation screen hosts `NavigationView` through `AndroidView`, not through the experimental delegate.
- Minimum Android 7 (API 24), target API 36, 2 GB RAM, Play services. App size is not documented. I1 check 11 records the spike's download size.
- The SDK's manifest adds `BLUETOOTH_SCAN`, `ACCESS_BACKGROUND_LOCATION` and `RECEIVE_BOOT_COMPLETED`. yabrp removes all three, to keep Play's permission review small (R5). Background location would need a Play declaration, and yabrp uses location only while in use. yabrp also turns off Bluetooth beacon snapping. If tunnels need it, `BLUETOOTH_SCAN` can come back.
- First run adds Google's navigation terms dialog (`showTermsAndConditionsDialog`), after login and before the first navigation (5.2, P71). A user who declines can plan but not navigate.

**N6. Battery and chargers on both screens (P72).**

- Car, `NavigationTemplate`: the SDK's turn card. The travel estimate points to the next stop, with trip text such as "Charger A, arrive 21%, now 64%". The action strip holds Stops, Replan and End. Charger markers and the planned line are map content, drawn on the SDK's map. Warnings show as an `Alert` with Replan and Ignore. Sketches in 5.6.
- Phone: the SDK's `NavigationView` with a yabrp panel in a custom control slot: battery now, arrival % at the next stop, its charger. Sketch in 5.7.

**N7. Storage still holds.**

- Sections 3.1, 8.5 and 9.1 stay valid. The Navigation SDK allows lat/lng caching for 30 days (F34). yabrp stores nothing from the SDK. It holds the SDK's times and distances in memory only while it shows them.
- Route tokens are Google content with no caching permission. The server and the app hold them in memory and drop them after use (9.1).
- Trip positions sent to the server come from Android's location API, never from the SDK's road-snapped positions (P73). So telemetry stays outside the SDK's caching rule.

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
| Save plans | v1 | Inputs and yabrp's own numbers are kept. The Google route line is kept 29 days (9.1). |
| Share plans with family | S8, I24 | Users on the same server. A read-only link with an expiry, because it shows locations. |
| Vehicle live data | S5 | e-Golf via OBD dongle, other cars via HTTP endpoints. |
| Automatic route adaptation | S5 prompt, S6 automatic | S5 asks before it replans (P2). An automatic setting follows in S6 (I18) once traces show the call counts. |
| Turn-by-turn on the phone | S3 | Google Navigation SDK inside yabrp, following yabrp's route and charge stops (D9, N1, N3). The self-hoster's key pays, 1,000 destinations free a month (N2). |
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
| Android Auto | v1, S4 | Plan view, turn-by-turn, battery and warnings in one car app (N4, N6). The car part of the SDK is pre-GA, with G4 as fallback (F3). |
| CarPlay, Apple Watch | Not planned: no iOS app | Non-goal 3. |
| Speed cameras | S8, I23 | OSM `highway=speed_camera` (F19). Off by default. The setting warns that using it while driving is illegal in some countries, for example Germany (P52). |
| Multiple vehicles | v1 | Cheap to add. |
| Share vehicle with family | S8, I24 | Users on the same server. |
| Drive and charge history | S6 | Comes from live data. |
| Web planner | S6, I22 | Proposed answer to Q3: after Android Auto, before public release. Its map loads bill the self-hoster's browser key: 10,000 free a month (F13). |
| Ferries and car trains | v1 basic, S8 full (I25) | Routes marks ferry steps (F15). v1 gives those segments no driving energy (8.2). I25 adds crossing times and waits. |
| Car-maker cloud live data | Not planned: no data | Needs car-maker APIs with paid or closed access. The HTTP endpoints accept data from community bridges. |

Honest gaps at v1: no live charger status, no measured charge curves, no ratings, one car with live data, typed search weaker for business names (R16). Navigation in the car rests on a pre-GA part of Google's SDK (F3, G4).

## 5. What the user sees

### 5.1 First-time setup, self-hoster

Detailed steps are in section 6.2. In short:

1. Create a Google Cloud project, enable 5 APIs, make one server key and one Android key, set daily quotas.
2. Put both keys in `.env` and run `docker compose up -d`.
3. Open the setup link that the log prints, from a browser on the home network. Create the admin account.
4. The setup page checks the server key and starts the charger import from the shared data server. That needs no key (D10). The app checks the Android key at its first start and reports back (6.6).

```
yabrp setup                                     server v0.3.0
--------------------------------------------------------------
Admin account            [ admin       ] [ ******** ]  [Create]

Google server key
  Routes API             OK
  Elevation API          FAILED  "API not enabled in this project"
                         -> Enable it: Cloud console > APIs > Elevation API
  Geocoding API          OK
Google Android key       set. Last app report: OK (map and navigation)
Monthly guard            Routes Pro 0 / 4500   Elevation 0 / 4500
                         Geocoding 0 / 9000    Navigation 0 / 900

Charger data
  Shared data server     NO 2831 stations, SE importing ...
  Own keys               none, not needed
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

1. Pick a username and password, or log in. The reply carries the server's Android key. The app stores it encrypted and sets it with `NavigationApi.setApiKey` before the first map (P67). The welcome screens show no map, so no SDK starts before this. Switching to another server restarts the app, because the key can be set once per app run (F29).
2. Location consent screen (F2): what is stored, where, for how long, with a link to delete it. It also says that Google receives the phone's position while yabrp navigates (Q11).
3. Google's navigation terms dialog (`showTermsAndConditionsDialog`, P71). Declining keeps planning and turns off Navigate, which then offers the dialog again.
4. Pick a car from the catalogue. Set battery health % and reference consumption, or keep defaults.
5. Optional: pair the OBD dongle. From then on, opening yabrp checks the car once (11.7).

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
| Home -> Lake cabin   [Replan] [Menu] |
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
| [Alternatives 2]                     |
| [Navigate]                           |
| Plan 01JF7Q...  traffic + weather on |
+--------------------------------------+
```

- Search runs on its own full-screen list with no map (P42). The phone sends the typed text to its server. The server asks the Geocoding API (P44) and returns up to 5 results with Google's formatted address. When the user picks one, only its lat/lng and place_id go on to the map screen. The stop is labelled with the text the user typed, which they can edit (F11: no Geocoding text on the map).
- Business names often geocode badly (F11). The search screen offers "Share from Google Maps" and "Pick on map" as the other two ways (R16).
- The distance on screen is computed by yabrp from the route line. Times and battery numbers are yabrp's own results (P46).
- "Start 92%" is the live battery % when the dongle reads (11.7). Otherwise it is typed in, or the last known value with its age.
- The plan ID is visible so any plan can be traced (section 12).
- "Navigate" starts turn-by-turn inside yabrp (5.7).
- The menu has "Export to Google Maps", an optional export that costs nothing: a Maps URL with up to 3 waypoints on mobile browsers and 9 elsewhere, no key and no billing ([Maps URLs](https://developers.google.com/maps/documentation/urls/get-started), re-checked). Longer plans export in parts. It plays no part in driving (P74).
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
- "Swap" options come from the same planner run, so showing them costs no Google calls. Choosing one runs the verify step (8.4 step 8), like any other change.

### 5.5 Share from Google Maps

1. In Google Maps the user taps Share on a place or on directions, then picks yabrp.
2. yabrp opens with the destination, or with all stops, filled in.
3. If it cannot read all stops, it says so and shows what it found: "Found 1 of 3 stops. Add the rest."

What Google Maps sends is undocumented. The spike (I1) records real examples. See R3. If the shared text has coordinates, the server uses them and stores them as Google-origin data that expires after 29 days (P65). If it has only an address line, the server geocodes it (one Geocoding call). The place name from the shared text becomes the label, and the user can edit it.

### 5.6 Car screen

yabrp is a navigation app in Android Auto (P70). It has two views on the same Google map, and both stay inside yabrp.

Plan view, `MapWithContentTemplate` with a list:

```
+-----------------------------+------------------+
|                             | Home -> Cabin    |
|                             | Battery 64%      |
|        Google map           | live, 1 min ago  |
|   route line, charger pins, |------------------|
|   numbered stops            | 1 Charger A      |
|                             |   arrive 21%     |
|                             | 2 Charger B      |
|                             |   arrive 12%     |
|                             |------------------|
|                             | [Navigate]       |
+-----------------------------+------------------+
```

Navigation view, `NavigationTemplate`:

```
+-------------------------+----------------------+
| [->] 300 m              |   [Stops] [Replan]   |
| Turn right onto E6      |   [End]              |
| then keep left          |                      |
+-------------------------+                      |
|                                                |
|     Google map with the route line             |
|     and charger pins A and B                   |
|                                                |
+-------------------------+                      |
| 48 km  35 min  14:52    |              [+] [-] |
| Charger A, arrive 21%,  |                      |
| now 64%                 |                      |
+-------------------------+----------------------+
```

- Navigate asks the server for a route token (N3) and starts guidance in yabrp.
- The turn card, lanes and voice come from the Navigation SDK. The travel estimate points to the next stop, not the end of the trip, so the driver always sees the next charger. Its trip text holds yabrp's numbers (F33).
- "now 64%" says where the number comes from: live, estimate, or typed in. If live data is old it says "est. 61%, live lost 6 min".
- Warnings show as an `Alert` on this screen (5.7).
- Opening yabrp's car screen starts the dongle check, the same as opening the phone app (11.7). If the check stops it, the plan view says why, as in 11.7 rule 2, with [Retry].
- Replan uses current position and battery.
- If another navigation app starts guidance, Android Auto tells yabrp to stop (NF-5). yabrp stops guidance and voice and keeps the plan. Navigate starts guidance again.
- Trip text and `Alert` need car API level 5 (F33), so the app declares that as its minimum car API level (17). `MapWithContentTemplate` needs level 7 (`@RequiresCarApi(7)` in Car App Library 1.8.0). On a host with level 5 or 6 the plan view is the same list without a map.

### 5.7 Drive and replan

1. The driver taps Navigate on the phone or on yabrp's car screen. The server returns a route token from the current position (N3). The app starts guidance and the trip in one step. The trip adds GPS, warnings and replan prompts to the live service on the phone (11.3). Opening yabrp starts the dongle check (11.7), not a trip. Without a trip, yabrp does not record or upload location.
2. The phone shows the SDK's navigation view with a yabrp panel:

   ```
   +--------------------------------------+
   | [->] 300 m  Turn right onto E6       |
   |      then keep left                  |
   |--------------------------------------|
   |                                      |
   |      Google map, route line,         |
   |      charger pins A and B            |
   |                                      |
   |--------------------------------------|
   | Battery 64% live   Next: Charger A   |
   | arrive 21%, charge to 71%            |
   | [Stops]     [Replan]     [End]       |
   |--------------------------------------|
   | 48 km   35 min   14:52               |
   +--------------------------------------+
   ```

   With Android Auto connected, both screens show the same guidance (one navigator in the SDK). The phone can also stay on the plan screen.
3. The phone keeps the active plan locally until the trip ends, so yabrp's numbers work without signal. It keeps only what 9.1 allows: the route line, the stops, the chargers, and yabrp's own numbers. No Google durations or step data are stored. The phone deletes the route line and Google-origin stop coordinates 29 days after the Google call (P58). Without signal, the Navigation SDK can still reroute and show the map along the route (F31). yabrp's distance to the next stop then comes from GPS along the stored line.
4. yabrp shows predicted and live battery %.
5. If the next stop now looks unreachable with margin, yabrp shows "Arrive Charger A at 6%, below your 10%. Replan?" and replans after one tap. The new plan replaces the destinations in the running guidance (N3). Automatic replans stay off until S6 (P2: avoids surprise Google calls and surprise screen changes while driving).
6. Where the driver sees a warning (P72). The live service on the phone (11.3), during a trip, checks each live sample and GPS fix, so warnings also work without signal.
   - yabrp's navigation view in front: an `Alert` in the car for 10 seconds with [Replan] [Ignore], and a banner in the phone's yabrp panel. Warnings are silent (DD-1).
   - Android Auto running with another car app in front, for example music: a heads-up car notification posted with `CarAppExtender` on a high-importance channel (F24). It alerts once per problem. Tapping it opens yabrp's navigation view with the prompt. Guidance keeps running meanwhile, with its own navigation notification (NF-3).
   - No Android Auto, and the phone shows another app: the same text as a heads-up phone notification. Tapping it opens yabrp with the prompt.
   - Messages that need no action now, such as "live data lost" (11.5), show in yabrp's battery panel. Outside yabrp they use a default-importance channel: a badge in the notification list, no heads-up.
7. While navigating and moving, the phone offers only the navigation view, the battery panel and big buttons. Search and stop editing wait until the car stands still (Safety Requirements, F34, P75). The car screen follows the limits of the car templates.
8. At a charger the stop ends and the panel shows the charge target and time. After charging, one tap on Continue calls `continueToNextDestination` (N3).
9. The trip ends when the driver taps End, or 30 minutes after the car arrives within 200 m of the destination. Guidance ends on arrival at the destination.

## 6. Self-hosting

### 6.1 What runs

One container: `yabrp`, from `ghcr.io/<owner>/yabrp` (P3: GitHub's registry fits a GitHub project and is free for public images). Images for amd64 and arm64, so it runs on a Raspberry Pi 4 or 5.

Inside it: the API server, the planner, the admin pages, the charger importer on a timer, and SQLite in `/data`. The same image runs the shared data server when it is started with `data-server` (6.8). A self-hoster does not need that.

No database container, no Redis, no queue (P4: one household has one writer; SQLite with a nightly snapshot covers it).

An optional second container, Caddy, is only for self-hosters who choose the Caddy recipe (6.4). It is in the same compose file behind a profile.

### 6.2 Steps for a new self-hoster

You need a machine with Docker and about 1 GB of free RAM (P5: estimate for a JVM server with SQLite; measure in I7), and a Google account with billing enabled.

1. Google Cloud console:
   1. Create a project `yabrp`.
   2. Enable **Routes API**, **Elevation API**, **Geocoding API**, **Navigation SDK** and **Maps SDK for Android**. I1 check 4 shows whether the map needs the last one, or whether the Navigation SDK covers it.
   3. Create two API keys. The server key: restrict it to Routes, Elevation and Geocoding. If your server has a fixed public IP, restrict it to that IP too. The Android key: restrict it to Android apps, with the yabrp package name and the Play signing SHA-1 fingerprint that the guide publishes, and to the Navigation SDK and Maps SDK for Android. Both values are public. The app gets this key at login (P67).
   4. Under Google Maps Platform > Quotas, set daily caps: Routes 150, Elevation 150, Geocoding 300, Navigation SDK 30 (P6). Even in a 31-day month with every call billed, that is 150 × 31 = 4,650 under the 5,000 free Pro calls, and 300 × 31 = 9,300 under the 10,000 free Essentials calls (F13), and 30 × 31 = 930 under the 1,000 free navigation destinations (F28). The server's key checks, 4 a day per API, count inside these caps. If the console offers no daily cap for an API, the server's own daily guard (6.7) still holds the same numbers. Google refreshes daily quotas at midnight Pacific time (F23). For the Navigation SDK the docs do not say whether the quota counts requests or destinations. If it counts requests, 30 a day is a loose backstop, and the server guard (6.7) is the tight one.
   5. Google counts the free amounts per billing account, across all its projects (F23). If another project on the same billing account already uses Routes, Elevation, Geocoding or the Navigation SDK, lower these caps and the server's monthly guards (6.7) by that use. The server cannot see other projects. Without that, the zero-cost promise does not hold.
   6. Set a budget alert at 1 USD. It covers the whole billing account.
2. Charger data needs nothing. It comes from the shared data server (D10, 6.8). Optional: use your own Open Charge Map or NOBIL key instead ([NOBIL API](https://info.nobil.no/api)).
3. On the server:
   ```sh
   mkdir yabrp && cd yabrp
   curl -LO https://github.com/<owner>/yabrp/releases/latest/download/compose.yaml
   curl -LO https://github.com/<owner>/yabrp/releases/latest/download/env.example
   cp env.example .env
   # edit .env: YABRP_GOOGLE_SERVER_KEY, YABRP_GOOGLE_ANDROID_KEY, YABRP_PUBLIC_URL, YABRP_CHARGER_COUNTRIES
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
- Google-origin data, meaning route lines and coordinates from search or share, lives in its own file `/data/google-cache.db`. The server deletes each row 29 days after its Google call and never backs up or snapshots this file (9.1, P58).
- Before it applies database migrations, the server writes a snapshot of the main database to `/data/backups/`. Migrations are numbered SQL files tracked with SQLite `PRAGMA user_version` (P9: no migration library needed for one file). A change to the Google cache schema drops and recreates that file instead.
- Nightly, the server writes `VACUUM INTO /data/backups/yabrp-YYYY-MM-DD.db` and keeps 7 (P10: built into SQLite, safe while running). It copies only the main database.
- The self-hoster's own backup is: copy `./data` without `google-cache.db`. Copying all of `./data` copies Google content too. The guide says to exclude that file, or to delete such copies within 1 day. Restore is: stop, replace `./data`, start.
- A restored backup has no route lines and no coordinates from search or share. Stops keep their label and place_id. Opening such a plan looks each place_id up again (1 Geocoding call), asks the user to pick shared stops again when they have no place_id, and shows the route after a replan.
- Backups contain location history. The guide says so.

### 6.4 HTTPS and access from outside the home

The phone must reach the server from mobile data while driving. The app refuses plain `http://` except to private LAN addresses (P11: tokens and locations must not cross the internet unencrypted).

Two recipes in the guide, Tailscale first (P12, proposed answer to Q2: it opens no ports). Anything else that terminates TLS also works.

1. **Tailscale.** Install Tailscale on the server and the phone. Use `tailscale serve` for HTTPS to port 8080. No open ports. The phone needs the Tailscale VPN on while driving. Do not use Tailscale Funnel, which would publish the server to the internet; use the Caddy recipe for that.
2. **Public domain with Caddy.** Point a domain at your home IP, forward ports 80 and 443, run `docker compose --profile caddy up -d`. Caddy gets a Let's Encrypt certificate itself and proxies to port 8080 only. Exposes yabrp to the internet, so section 10 applies in full.

### 6.5 Charger data refresh

- A trip loads the countries on its road that are missing, so nobody has to know about a setting. The borders are a small file of Natural Earth. The plan waits up to 20 seconds, and otherwise says which country it has no data for. `YABRP_CHARGER_COUNTRIES` can load countries before the first trip.
- Then all loaded countries once a day, counted from the start of the server plus up to an hour at random, so that all households do not ask at the same moment. After a failure it tries again within 1 to 2 hours.
- The admin page shows source, row count, last success and last error. A metric exposes data age (section 12).
- Sources at v1: the shared data server for every country, or a source with an own key. A NOBIL key covers Norway and Sweden, an Open Charge Map key every country. When both are set, NOBIL wins in its two countries (P13). A country always has one source, so no charger is listed twice.
- `YABRP_CHARGER_SOURCE` forces a choice: `shared`, `own` (the shared server is never asked) or `osm`. `YABRP_DATA_URL` points to another data server. All settings are in [docs/data-server.md](../../data-server.md).
- If an import fails, yabrp keeps the old data and shows "Charger data is 4 days old".

### 6.6 Keys and how the user learns a key is wrong

| Key | Where | Who pays | Reaches the app? |
|---|---|---|---|
| Google server key: Routes, Elevation, Geocoding | `.env` on the server | Self-hoster | Never |
| Google Android key: Navigation SDK, Maps SDK for Android | `.env` on the server, restricted to the yabrp package, the Play signing certificate and those two APIs. Sent to the app at login (P67) | Self-hoster. 1,000 navigation destinations free a month (F28). Maps without a map ID are free (F13, F23) | Yes, by design. Android restrictions limit it to the yabrp app |
| Open Charge Map key | `.env`, optional. Not needed with the shared data server | Free | Never |
| NOBIL key | `.env`, optional, for Norway and Sweden. Not needed with the shared data server | Free | Never |
| The project's own NOBIL and Open Charge Map keys | Only on the shared data server. No self-hoster and no app ever gets them (D10) | Free. The project pays for the server | Never |
| Google browser key, web planner only (S6) | `.env`, restricted to the server's address | Self-hoster, 10,000 free map loads a month | Only to the web planner page |

- At startup and every 6 hours, the server makes one small call per Google API and records the result: OK, key invalid, API not enabled, billing disabled, quota exceeded, IP not allowed. It stores the time of the last check, so restarts do not add checks: at most 4 a day per API, 124 in a 31-day month (P53). The Routes check is a two-point route without traffic, so it bills Essentials, not Pro. Each check counts in the guard and the daily quota.
- The Play app ships with no Google key. Without an Android key from its server, it shows no map and cannot navigate (Q9).
- The server cannot test the Android key, because Google accepts it only from the yabrp app. The app reports its first SDK start and any key error (for example "not authorized") to `/status`, and the admin page shows the last report.
- The admin page shows each result with a fix line.
- The app's server status screen shows a plain summary. A failed plan names the exact cause.
- Startup logs never print key values. A test checks this (section 13).

### 6.7 Spending guard

The server counts calls per Google SKU per day and per month in SQLite. Days and months start at midnight US Pacific time (`America/Los_Angeles`), as Google's free amounts and daily quotas do (F23, P59). It stops before the free amount (P14: a hard stop beats a surprise bill; the admin can raise or lower any limit). The guard sees only this server's calls. When other projects share the billing account, the admin lowers the limits (6.2 step 1.5).

| SKU | Daily guard | Monthly guard | Free a month (F13) | Key checks in a 31-day month |
|---|---|---|---|---|
| Routes Pro (plans) | 146 | 4,500 | 5,000 | 0 |
| Routes Essentials (key checks) | 4 | 9,000 | 10,000 | 124 |
| Elevation | 146 for plans, 4 for key checks | 4,500 | 5,000 | 124 |
| Geocoding | 296 for searches, 4 for key checks | 9,000 | 10,000 | 124 |
| Navigation Request (app, Android key) | 30 destinations | 900 destinations | 1,000 (F28) | 0 |

The daily numbers add up to the Cloud quotas of step 1.4: 150 Routes calls of any SKU, 150 Elevation, 300 Geocoding, 30 for the Navigation SDK.

Navigation calls run in the app, on the Android key, so the server cannot see them directly. It counts them when it hands out route tokens (P69). Each token counts its destinations. The app starts guidance only with a token from the server, so every billed call passes the guard. Reroutes and `continueToNextDestination` are not counted, because Google does not bill them (F28). I1 check 6 confirms this.

When a count reaches its limit, planning, search or a new navigation start stops with "Daily Google limit reached on this server" or "Monthly Google limit reached on this server". Guidance that is already running goes on. Key checks still run, because the daily guard keeps 4 calls a day for them.

Each user also has a rate limit of 30 plans an hour (P15: stops a stolen account from burning the free tier).

The Google Cloud quotas from step 1.4 are the real backstop. The guard is the readable one.

### 6.8 The shared data server (D10)

The project runs one data server on the internet. It holds the keys, imports each source once a day and serves the result to every yabrp server. Settings, a compose example and the addresses are in [docs/data-server.md](../../data-server.md).

```
 NOBIL, Open Charge Map, OpenStreetMap
        | once a day, with the project's keys
 +------v-------------------+   HTTPS, whole countries   +---------------------+         +-------+
 | Shared data server       | -------------------------> | Self-hoster's yabrp | <-----> | Phone |
 | import, clean, 1 file    |   list + NO.json.gz ...    | check, then SQLite  |         +-------+
 | per country              |                            +---------------------+
 +--------------------------+
```

How it works:

- It is the yabrp server program with the argument `data-server` (P76). It uses no database.
- `/v1/files.json` lists the files with kind, country, source, licence, credit, age, number of entries, size and SHA-256. `/v1/chargers/NO.json.gz` is one of them. Nothing else can be asked for (P77). So the server cannot learn where someone drives.
- A yabrp server reads the list once a day. It downloads a country only when its SHA-256 changed. Other clients can use the `ETag`.
- The data is in yabrp's own format: ID, name, position, network, plugs, power, number of plugs, time of the last change and credit. Contact fields, comments, editor names and addresses are never read into it. A name or network text with an email address or 8 or more digits in a row, such as a phone number, is dropped (P78). A person's name in the owner field of a station cannot be recognised. Look for it in the first real NOBIL import (I30).
- If an import fails, the last good file stays, also after a restart. An import with less than half of the stations of the day before counts as failed.
- The yabrp server trusts nothing (P79). It limits the size before and after unpacking. It checks the SHA-256, format version, country, every number, text and ID, and the number of stations. Only then it replaces the country, in one transaction. Otherwise the old chargers stay. The SHA-256 comes from the same server as the file, so it finds damage, not an attacker. HTTPS protects the way. Someone who takes over the data server could send plausible wrong chargers, but no code and nothing outside the charger table.
- A new keyed source is one importer and one entry in `Sources.kt`. Both programs read that list.

Which source a country gets on the data server: NOBIL for Norway and Sweden, then Open Charge Map, each only when the project has its key. Otherwise OpenStreetMap (P80). OpenStreetMap is worth serving: it works today without a key, and one import a day replaces one per household on a free Overpass server. It is a stopgap for small countries. Norway and Sweden work. Germany timed out after 3 minutes on 2026-12-26. Large countries need Open Charge Map or country extracts (P51).

What the shared server sees: the public IP address of the yabrp server, the time, the countries it asks for, and the program name and version. It sees no account, no install ID, no position, no route and no car. It logs only its own imports. For the rate limit it keeps addresses in memory for some minutes. The reverse proxy in front of it sees the same, so its access log must be off or short. The countries can hint at a holiday abroad. A self-hoster who does not want that uses own keys or an own data server.

Protection: 30 MB per address in 10 minutes and 60 requests at most, 100 MB a minute for everyone together, then HTTP 429. No input except the country and the version. The container runs as non-root, read-only except `/data`. Metrics are on a separate port that is not published.

Traffic, measured on 2026-12-26 with OpenStreetMap data: Norway 2,831 stations, 89 kB. Sweden 3,731 stations, 104 kB. The list for both is under 1 kB. If both files change every day, 1,000 installs with both countries take 0.2 GB a day and 6 GB a month, in 3,000 requests a day. Real NOBIL files can be larger. The server used under 300 MB of memory with `-Xmx384m`. A full NOBIL export was not tested, because there is no key yet.

What a self-hoster notices when it goes wrong:

| Case | What happens | What the self-hoster notices |
|---|---|---|
| The shared server is down | The old chargers stay. The yabrp server tries again every 1 to 2 hours | Plans work as before. The log says so, and the data gets older on the admin page (I7). A new install has no chargers and says "There are no chargers yet" |
| Someone abuses it | The address limit stops one visitor, the total limit protects the line | Nothing, or HTTP 429 and a later try |
| NOBIL ends the access | The last good file stays while the project looks for a solution. Without the key, Norway and Sweden switch to Open Charge Map or OpenStreetMap at the next import | Old data, then other stations, and other credit in the charger details. An own NOBIL key brings NOBIL back |
| The project stops running it | Like down, but for good | The chargers get old. An own key, `YABRP_CHARGER_SOURCE=osm` or an own data server fixes it with one setting |

A gap for I7: the yabrp server knows when it last asked, but does not store how old the data on the shared server is. The list has that time as `imported`. The status and admin page must show it, or a source that stopped stays hidden.

Live charger status (I21) is there since 28 December 2026, a bit different from what follows. [docs/data-server.md](../../data-server.md#free-plugs) has how it works. What was planned: The design would stay the same. The data server keeps one connection to NOBIL's real-time stream, which sends `nobilId`, `evseUId` and `status` for each change, and holds the latest status in memory. It serves one small file per country, for example `/v1/status/NO.json.gz`, made new every minute or so. The yabrp server asks for the whole country, never for the stations on a route. It must ask on a fixed schedule and not only during a trip, because otherwise the server learns when someone drives. That is far more traffic than one file a day, so it is a setting that is off by default. The charger file then needs the `evseUId` of each connector. Check the terms of the real-time product first. They are separate from F36.

## 7. Architecture

### 7.1 Parts

```
 Phone (Play app)                         Self-hoster's server (1 container)
 +------------------------+   HTTPS JSON  +------------------------------+
 | Compose UI + Nav SDK   | <-----------> | Ktor API  /api/v1  :8080     |
 | Car App Library, NAV   |               | LAN admin  :8081             |
 | Share-in parser        |               | Planner                      |
 | Live data: dongle, GPS |               | Google client + guard        |---> Routes, Elevation,
 +-----------+------------+               | Weather client               |     Geocoding (server key)
             |                            | Charger importer             |---> Open-Meteo
             | Bluetooth Classic          | Admin pages (HTML)           |---> Shared data server (6.8), or
     OBD dongle in car                    | SQLite /data                 |     own keys: Open Charge Map, NOBIL
                                          +--------------^---------------+
                                                         | HTTP telemetry, native and ABRP format
                                                 other tools, e.g. bridges
```

The phone talks to its own yabrp server, and to Google only through the Navigation SDK, for map tiles and guidance, with the self-hoster's Android key. It never calls Routes, Elevation or Geocoding itself.

### 7.2 Languages and frameworks

| Part | Choice | Reason |
|---|---|---|
| Android app | Kotlin, Jetpack Compose, Google Navigation SDK for Android 8.x (bundles the Maps SDK), [Maps Compose](https://github.com/googlemaps/android-maps-compose) with `play-services-maps` excluded, `NavigationView` through `AndroidView` | Android Auto requires an Android app. Kotlin and Compose are Google's default. The Navigation SDK is the only allowed way to guide on a Google map (N1). It replaces the Maps SDK (F31). |
| Car screen | Car App Library 1.8.0, category NAVIGATION, `MapWithContentTemplate` for the plan view, `NavigationTemplate` with `NavigationViewForAuto` while navigating (G4 as fallback) | Google's documented way to show Navigation SDK guidance in Android Auto (F3, N4). |
| Server | Kotlin on the JVM with Ktor (P16) | Same language as the app. The API types and the share-link parser live in one shared module. Ktor is mature and small. Go would give a smaller image, but the API types and parser would be written twice. |
| Shared module | Kotlin with kotlinx.serialization (P17) | API types compile into both server and app, so they cannot drift. No OpenAPI generator. |
| Database | SQLite via sqlite-jdbc, plain SQL, R*Tree index for chargers (P18) | One file, easy backup. R*Tree is built into SQLite and answers "chargers near this line" fast. No ORM. |
| Admin pages | Server-rendered HTML with Ktor's HTML builder, no JavaScript framework (P19) | Five pages of forms and tables. No build step. |
| Metrics | Micrometer with Prometheus format (P20) | Mature, built into Ktor plugins, readable by any Prometheus. |
| Password hashing | Argon2id from Bouncy Castle (P21) | Current OWASP recommendation, pure Java, mature. |
| Build | One Gradle project with modules `shared`, `server`, `android`. GitHub Actions. (P22) | One build for agents to learn. |

### 7.3 API shape

Versioned under `/api/v1`. Main calls:

- `POST /auth/login`, `POST /auth/invite/accept`: device token and the server's Android key out (P67). `DELETE /auth/device` (log out a device)
- `GET /status`: server version, key checks, the app's last Android key report, charger data age, guard usage. For logged-in devices also the current Android key
- `GET /vehicles/catalogue`, `GET|POST|PUT /vehicles/mine`
- `POST /plans`: inputs in, plan out. `GET /plans/{id}`, `GET /plans/{id}/trace` (full for the plan's owner, without locations for an admin, 12.1)
- `POST /plans/{id}/replan`: current position and battery in
- `POST /plans/{id}/navigate`: current position in, route token and remaining stops out. Counts destinations in the guard (N3, P69)
- `POST /plans/{id}/navigation-report`: token status, SDK errors and Android key errors from the app, for the trace and `/status`
- `GET /chargers?bbox=` and `GET /chargers/{id}`
- `POST /destinations/search`: typed text in, up to 5 Geocoding results out, each with formatted address, lat/lng and place_id, for the map-free list only
- `POST /destinations/resolve`: shared text or URL from Google Maps in, stops with lat/lng and a label out
- `POST /telemetry`: a list of live samples (11.2), device or tool token

Outside `/api/v1`, for tools built for ABRP (P54, F17):

- `GET|POST /abrp/1/tlm/send` and `POST /abrp/1/tlm/bulk`, same parameters and replies as ABRP's. The self-hoster gives the tool `https://<server>/abrp/1` as its base URL.

The plan response looks like ABRP's `plan` output: steps with arrival %, departure %, charge time, drive time, distance, `is_valid_step`, and a path with SoC along it (P23: a proven shape, and the old prototype used it). All values in it are yabrp's own results (P46).

### 7.4 Android key on the phone

D6 said the owner probably owns the app's map key. Navigation changes that: a key of the owner's in the app would bill him for every user's destinations (N2). The Navigation SDK documents `NavigationApi.setApiKey`, which overrides the manifest key (F29). So (P67):

- The Play app ships with no Google key.
- The server hands the self-hoster's Android key to the app at login. The app keeps it in encrypted storage backed by Android Keystore and calls `setApiKey` in `Application.onCreate`, before any map or navigator starts. On the very first login it calls it right away, because no SDK has started yet. Changing server restarts the app. If the admin changes the Android key, `/status` returns the new one, and the app asks for a restart when no guidance is running.
- Expected: this key covers both the map and navigation, because the Navigation SDK bundles the Maps SDK. I1 check 4 confirms it. If the map does not follow the runtime key, see R2.
- The app uses no map ID. Google lists maps as unlimited at no cost only without one (F23).

## 8. The planner

### 8.1 Inputs

- Ordered stops: origin, up to 25 user stops, destination. Each has lat/lng with its origin (9.1), optional place_id, the user's label, and an optional "charge here" flag. The flag is offered only when the stop is a charger from yabrp's data, picked from its pin or matched to it.
- Departure time. Default now.
- Start battery %: live, typed, or the last known value with its age.
- Vehicle: usable battery kWh, battery health %, reference consumption Wh/km at 110 km/h, charge curve, plug types, max AC and DC kW, mass.
- Load: extra mass for passengers, cargo, trailer.
- Preferences: minimum arrival % at chargers (default 10%), at destination (default 10%), maximum charge % (default 100%), charge-stop setting Optimal, Fewer or Fewest, minimum charger power, plug filter, preferred and avoided networks, overhead per stop (default 5 min), speed factor (default 100% of traffic speed), max speed, avoid tolls, highways, ferries. (P24: the battery limits are ABRP's own defaults, read on its website 8.0.5 on 2026-12-26, because yabrp should feel like ABRP.)
- Locked stops from editing.

### 8.2 Consumption model

Per route segment of about 200 m:

```
F       = F_aero + F_roll + F_grade
E_move  = d * F / eta_drive                               when F > 0
E_move  = max( d * F * eta_regen, -P_regen_max * t )      when F < 0
E       = E_move + P_aux(T) * t
F_aero  = 0.5 * rho(T) * CdA * v_air^2
F_roll  = Crr * m * g * f_rain
F_grade = m * g * slope
```

- `v` is the segment speed from 8.4 step 1, capped by max speed and scaled by the speed factor. `v_air` adds the head wind from weather.
- `CdA` and `Crr` are fitted so that flat, 20 °C, no wind, 110 km/h gives exactly the reference consumption. A default 60/40 split between air and rolling loss at 110 km/h sets the second degree of freedom (P25: a physical model needs few inputs and extrapolates to other speeds better than a lookup table; the split is a tunable guess until data exists). So the model needs no drag coefficient or frontal area.
- `P_aux(T)` is heating or cooling power from a small temperature table per vehicle.
- `eta_drive`, `eta_regen`, `f_rain`, the aux table and the split live in the vehicle profile file, so S6 can fit them.
- Battery health % scales usable kWh.
- `P_regen_max` caps regeneration power. It lives in the vehicle profile. Default: the car's peak DC charge power, 40 kW for the e-Golf (P55: less regeneration means lower predicted battery, so a low guess errs on the safe side until S6 learns the real value).
- Ferry and car-train segments (maneuver `FERRY` or `FERRY_TRAIN`, F15) use no energy, because the car is off on board. Full ferry handling, with crossing times and waits, is I25.

Battery walk (P55). The planner tests every leg by walking its segments in order:

1. Start at the departure %. After each segment, battery % = previous % - E / usable kWh x 100.
2. Battery % never goes above 100%. Regeneration beyond that is lost to the brakes.
3. A leg passes only if every point stays at or above the floor and the end meets its own minimum arrival % (charger, user stop or destination). The floor is the minimum arrival % at chargers, default 10%. A climb that empties the battery fails the leg, even when a later descent would restore it.
4. Fast path, because the search tests many legs. With prefix sums of `E` along the route, the highest and lowest battery % inside a leg come from range-maximum and range-minimum lookups. If the highest point stays at or below 100%, nothing is clamped and the lowest point decides the leg. Otherwise the planner walks the leg segment by segment. A test checks the fast path against the full walk on random profiles.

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
| Plausible pack voltage and current | 200 to 400 V, -400 to 400 A | Voltage from ev-obd-pids (Apache-2.0). Current is our estimate: its limit of 200 A would drop real values, because the 100 kW motor takes over 300 A at 325 V | ev-database lists 325 V nominal |

### 8.4 Stop selection

0. **Ferry or road.** When a ferry can be on the way, steps 1 to 9 run twice, with and without it. The faster whole trip wins, charging and boarding included, and the other one is the alternative "Without ferry" or "With the ferry ...". A ferry is a step of its own with its ports, crossing and boarding time. The plan does not know timetables and says so. Google puts ferries into its route by itself, so there the second run only asks for the way without. The test road server leaves most ferries out, so `OsrmRoutes.kt` has a short list of lines that run. "Avoid ferries" skips all this.
1. **Base route.** One Routes call from origin to destination through the user's stops, TRAFFIC_AWARE (Pro SKU, F5). User stops are normal waypoints, so each ends a leg (F26). At most 25 user stops fit one call, and the app accepts no more. The field mask asks only for the route polyline, each leg's `distanceMeters`, `duration` and `staticDuration`, and each step's `distanceMeters`, `staticDuration`, `polyline` and maneuver. It never asks for tolls or traffic on polylines, which bill Enterprise (F14). A test checks the field mask. Segment speed comes from the steps (P47): step distance / step `staticDuration`, scaled by the leg's `staticDuration` / `duration` so traffic slows the whole leg. What this loses against per-interval traffic: a jam is spread over its whole leg instead of sitting where it is, and speed changes inside a long motorway step are averaged. Leg times stay right. Energy is slightly off, because air drag grows with the square of speed. R8 measures how much.
2. **Elevation.** Elevation API with path sampling along the polyline, up to 512 samples per call, one call per 400 km or so. Kept in memory only (F1).
3. **Weather.** One Open-Meteo call with up to 20 points along the route at the forecast hour of passing, with a guess for the charging before it.
4. **Energy profile.** Run the model over the whole route. Gives energy per segment, which the battery walk (8.2) uses.
5. **Candidates.** Query SQLite for chargers within 5 km of the polyline that pass the filters (P28: 5 km keeps detours short and the candidate list small; configurable). For each, record distance along the route, straight-line offset, and the section it sits in. A section is the part of the route between two user stops.
6. **Detour estimate, no Google calls.** Extra distance = 2 × offset × 1.4. Extra time at 50 km/h, extra energy from the model at 50 km/h on flat road (P29: cheap estimate; step 8 checks the chosen ones with real routing).
7. **Search (P56).** A car that can charge fast uses AC sockets only when it gets nowhere without them. The search looks only as far as the battery reaches. A shortest-time search over states (node, arrival % in 1% steps). Nodes are the origin, candidate chargers, user stops and the destination.
   - From a node in section k, the search may go to a later candidate in section k or to the user stop or destination that ends section k, never past it. So every user stop is visited, in the user's order.
   - A user stop with "charge here" is a forced charger node. Any other user stop adds no charge, and the battery carries over.
   - From each charger state, try departure % values in 5% steps up to max charge.
   - A move is allowed only if its leg passes the battery walk (8.2).
   - Cost = drive time + detour time + charge time + overhead + setting penalty. Network preferences multiply charge time, as ABRP does. Setting penalty per stop: Optimal 0, Fewer 15 min, Fewest 45 min (P30: ABRP's three settings as a per-stop cost; tunable). Locked stops are forced.
8. **Verify (P57).**
   1. Waypoints are the user stops and the chosen chargers, ordered along the route, so the user stops keep their order. They count together against Google's 25 intermediate waypoints (F5). Each ends a leg (F26). Above 25, verify uses consecutive Routes calls of at most 25 intermediates each, and each call starts at the last waypoint of the one before. Same field mask as step 1, plus `routes.routeToken` during a trip, so a replan can go straight into guidance (N3). Asking for the token adds no SKU trigger (F14, F30).
   2. Parts of the new polyline more than 50 m from the base route are new road. The server samples them every 200 m and fetches elevation for those points only, up to 512 per Elevation call (F26). Memory only (F1).
   3. The legs that changed are walked again (8.2) with real distances, speeds and elevation.
   4. If every leg passes and no arrival dropped more than 3 points below its estimate, the plan is `ok`.
   5. Otherwise the real values replace the estimates for the verified legs and the search runs again. It can raise the departure % at the stop before a failing leg and keep that charger. It drops a charger only when no departure % up to max charge makes its legs pass. Then verify runs again.
   6. Each verify also corrects the guesses for all other chargers, because the search picks what looks best and so its guesses are mostly too kind. The next search prefers the checked legs. When another plan then looks more than a minute faster than a valid one, it is verified too.
   7. At most 2 retries, 7 on a trip over 600 km. Of the ways with and without a ferry, one that is 10% behind stops with its first valid plan. The best valid plan of all verifies counts, also when the time limit ends the planning. If there is none and any leg fails after the last verify, the plan is `invalid`, with that leg marked and the real numbers. yabrp never returns `ok` for a plan that no verify has passed.
9. **Alternatives.** The search keeps the best 3 solutions that differ in at least one stop. Their numbers use estimated detours and say so. One that looks more than a minute faster than the checked plan is left out, because nobody knows whether it is. Choosing one runs step 8 for it.
10. **Swap options** in stop editing come from step 7 states. Showing them costs no calls. Choosing one runs step 8.

### 8.5 Google calls per plan

| Call | SKU | Count |
|---|---|---|
| Routes, base | Pro | 1 |
| Elevation, base route | Pro | 1 to 3 |
| Routes, verify | Pro | 1 to 3: 1, plus up to 2 retries, or up to 8 over 600 km. Each verify needs one more call for every further 25 waypoints |
| Elevation, new road in verify | Pro | 0 to 3: usually 1 per verify |
| Geocoding, only when searching or resolving a shared address | Essentials | 1 per search |
| Routes, navigation start (N3) | Pro | 0 or 1: none when a token from a verify younger than 5 minutes exists |
| Navigation Request, in the app (F28) | Enterprise | 1 per destination in the token: user stops, chargers and the destination |

A trip with a ferry is planned twice (8.4 step 0), so it takes up to twice these calls. Typical plan: 2 Routes calls and 2 Elevation calls. Worst case with at most 25 waypoints: 4 Routes and 6 Elevation calls. A trip of 1,600 km has 2,000 height samples, so 4 Elevation calls for the base route, and with a ferry the second run adds as many. A trip of 1,100 km with a ferry and 1,600 km without made 12 Routes calls and would make 12 Elevation calls, measured on 2026-12-26 with the test servers. So the daily guard of 146 allows about 12 of them. The worst case is more than twice that, with 8 verifies each way and more than 25 stops. Open-Meteo counts 20 points a run, 40 with a ferry, for 1,600 km one point every 80 km, about one an hour. Its free 10,000 a day are enough for 250 such plans. A replan typically costs 2 Routes calls and 0 or 1 Elevation call, because it knows the heights of the old road. When no charger keeps the minimum, it verifies up to 3 times more, so its worst case under 600 km is 7 Routes and 9 Elevation calls. A trip that could use a ferry doubles that. 30 trips a month with a plan and 2 replans each is 90 plans. Even at the worst case without ferries that is 540 Routes and 720 Elevation calls, plus 30 navigation starts: 570 Routes calls, far under the monthly guard of 4,500 (6.7). The same month bills 90 to 300 navigation destinations, under the guard of 900 (N2). The daily guard of 146 allows about 36 worst-case plans a day on one server. One user at the rate limit of 30 plans an hour can reach it. Then the guard stops planning for the day; nothing is billed.

The server holds an active trip in memory: route geometry, Google's leg and step values, elevation, weather and the search state. It drops them when the trip ends, or 24 hours after the plan, whichever comes first. A server restart drops them too, and the next replan starts from step 1. A replan runs steps 1 to 9 from the current position: 1 base call, because the road from there can differ, and 1 to 6 verify calls. It asks for heights only where the road is new. Nothing from Google except the route line and Google-origin stop coordinates is written to disk, and those expire (F12, P58). Route tokens stay in memory and are dropped once the app has used them (N7). Whether in-memory reuse counts as caching is part of R4. G2 in 3.5 is the fallback.

### 8.6 Errors and no-route cases

Plan status follows ABRP's idea:

| Status | Meaning | User sees |
|---|---|---|
| `ok` | All legs valid | The plan |
| `invalid` | Best found plan fails on a leg, including after the last verify (8.4 step 8) | Plan with the failing leg in red and why: "No charger within range between km 210 and 340" |
| `notfound` | Nothing close to a plan | Reason and a hint, for example "Start battery 4% is below your minimum 10%" |
| `error` | External failure | The exact cause: `GOOGLE_KEY_REJECTED`, `GOOGLE_API_DISABLED`, `GOOGLE_GUARD_LIMIT`, `GOOGLE_NO_ROUTE`, `WEATHER_UNAVAILABLE` |

Weather failure is not fatal. The plan runs with a cold day for the place and the month, 3 °C under the mean of 1991 to 2020, and a head wind of 1.5 m/s at the car. That covers about four days in five. A note says so.

### 8.7 How accuracy is checked

1. Unit tests: energy model at the reference point gives exactly the reference consumption. Charge time integrates correctly on simple curves. The search finds the known best answer on hand-built graphs. The battery walk and the search have the tests listed in 13.1.
2. Golden plans: about 10 synthetic trips with fixed fake Google responses. Any change in their output fails CI until a person accepts the new output.
3. ABRP comparison: the owner plans the same trips in ABRP and in yabrp and notes stop choices and arrival % in a private note. Nothing from ABRP goes into the repo.
4. Real drives: each trip records predicted against actual battery % at each stop. The metric is arrival error in percentage points. Target after calibration: within 5 points at the first stop on trips under 300 km (P31: a number to aim for, to be revised after the first 10 trips).

## 9. Data

### 9.1 What is stored

All in SQLite in `/data` on the self-hoster's server. None of it goes to the project or the owner. The shared data server sees only which countries an IP address downloads (6.8). The rule (P46): store the route line for 29 days and yabrp's own numbers as long as the user wants. Never store Google's durations, distances, steps, maneuvers or raw responses.

| Data | Contents | Kept | Notes |
|---|---|---|---|
| Users, devices | Name, password hash, hashed device tokens | Until deleted | |
| Vehicles | Catalogue from open-ev-data plus hand-made profiles. User vehicles with learned values | Until deleted | |
| Plan inputs | Stops with coordinates and their origin, place_id, the user's labels, preferences, locked stops | Until the user deletes | User data. place_id has no limit. Coordinates from long-press are the user's own input. Coordinates from search (Geocoding) or a Google Maps share sit in the Google cache and expire (P58, P65). The stop keeps its place_id and label. Reopening the plan looks the place_id up again (1 Geocoding call) |
| Plan route line | Polyline lat/lng from Routes | In the Google cache, 29 days from the Google call, then deleted | §20.2 (F12). Opening an older plan shows the stops and numbers, and "Replan to show the route" |
| Plan results | Chosen chargers (open data IDs), arrival and departure %, charge minutes, energy per leg, distances yabrp computed from the route line, planned arrival times | Until the user deletes | yabrp's own results. R4 covers whether numbers derived from Google durations count as Google content. G3 in 3.5 is the fallback |
| Google values | Durations, step data, maneuvers, raw responses | Never on disk | Memory only, during a plan or active trip (F12) |
| Plan traces | See section 12. No Google content. Google-origin stops appear only as references to cache rows, so their coordinates expire with the cache | 1 year | P32 |
| Elevation | Never on disk | Memory during a plan or active trip | F1 |
| Route tokens | Never on disk, on the server or the phone | Memory until the app has started guidance with them | No caching permission (N7) |
| Navigation SDK data | Times, distances, steps, road-snapped positions | Never stored. Memory while shown | The SDK allows 30 days for lat/lng (F34). yabrp needs none of it (P73) |
| Chargers | Source, source ID, licence, attribution, position, plugs, power, network, updated time | Replaced on import | The last downloaded file of each country stays in `/data/charger-cache`, so an unchanged country is not downloaded again |
| On the shared data server | One cleaned file per country. The last OpenStreetMap reply for a day | Replaced on import | No user data, no request log (6.8) |
| OSM extras, S8 | Amenities near chargers, speed cameras | Replaced on import | ODbL, P51 |
| Telemetry samples | The fields of 11.2. Positions come from Android's location API, not the Navigation SDK (P73). Samples read outside a trip have no position (11.3) | 30 days, configurable | P33: long enough to learn, short enough to limit exposure |
| Trip and charge summaries | Distance, energy, start and end %, curve points, no route trace | Until deleted | Feeds S6 learning without keeping where you drove |
| Google usage counts | Per SKU per day and month | 2 years | Spending guard |

Google cache (P58). Every stored coordinate carries its origin: `user_pick` (long-press on the map), `gps`, `open_data`, `google_routes`, `google_geocoding` or `google_share`. Route lines and Google-origin coordinates live in a second SQLite file, `/data/google-cache.db`, attached to the main database. Plans and traces refer to its rows by ID.

- Each row has `expires_at` = time of the Google call, or of the share, + 29 days. The server deletes expired rows at startup, before it serves requests, and every hour. The one-day margin covers missed runs while the server is up. A server that is switched off past the deadline deletes the rows when it starts.
- The main database, the nightly backups and the pre-migration snapshots never hold Google-origin rows (6.3).
- A storage test fails if a marker coordinate from the Google fixtures shows up in the main database, a backup, a snapshot or a trace (13.1).

On the phone, the active plan holds the route line, the stops, the chargers and the plan results, until the trip ends. Google-origin coordinates and the route line carry the same `expires_at`. The app deletes them when they expire, through a daily background job and at app start, and excludes them from Android backup with `dataExtractionRules`.

Users can delete their own plans, trips and telemetry in the app. Deleting a user deletes all their rows.

### 9.2 Licences and attribution

| Source | Licence | What yabrp does |
|---|---|---|
| Google Navigation SDK with its bundled Maps SDK, Routes, Elevation, Geocoding | Google terms | The SDK shows Google's attribution. Google's NOTICE and LICENSES texts sit in the app's legal screen (F31). No Routes step text or Geocoding text on our map |
| Open Charge Map | Own contributions CC BY 4.0. Imported data keeps its provider's licence | Show "Open Charge Map" and the data provider for each charger in the details sheet. The shared data server passes on only stations whose provider is marked as open data and names CC BY, CC0 or the Open Government Licence. Non-commercial, share-alike, no-derivatives and unclear ones stay out (F37). An own key gets all of them |
| NOBIL | CC BY 4.0 (F36: the replies say "Creative Commons 4.0 Unported License") | Same, attribution in charger details. The shared data server serves it cleaned, with credit, licence address and a note that yabrp changed it. That is the "intermediate service" of NOBIL's terms (F36, Q13) |
| OpenStreetMap, chargers on the shared data server | ODbL | The country file is a derived database. It stays under ODbL, names the licence and the credit inside the file, and anyone can download it whole (F38). One file never mixes OpenStreetMap with another source |
| OpenStreetMap, S8 | ODbL | Attribution. Data stays on the self-hoster's server. No dumps in the repo |
| Bundesnetzagentur, Ladesäulenregister (Germany) | CC BY 4.0, "Bundesnetzagentur.de" as the credit, read on [its page](https://www.bundesnetzagentur.de/DE/Fachthemen/ElektrizitaetundGas/E-Mobilitaet/Ladesaeulenkarte/start.html) on 2026-12-26 | Credit in charger details. Served on the shared data server |
| NDW, charging point locations (Netherlands) | CC0 1.0, from the search result of [its terms](https://docs.ndw.nu/algemeen/data-gebruiksvoorwaarden/). The page itself did not answer on 2026-12-26, so read it again before the data server serves it to others | Credit in charger details |
| Base nationale des IRVE, data.gouv.fr (France) | Licence Ouverte (`fr-lo` in the API of data.gouv.fr, 2026-12-26) | Credit in charger details. Contact fields are never read |
| Natural Earth, country borders | Public domain | Simplified, in the repo |
| NCEP/NCAR Reanalysis, NOAA PSL, mean temperatures | Public, asks for a credit | Rounded, in the repo. Credit in a plan that uses it |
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
- The admin sees usage counts per user. For other users' plans the admin sees only trace fields without locations (12.1, P62). Each user sees and downloads their own full traces (P35: household privacy; whoever runs the server can still read the database, and the guide says so).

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
- No endpoint returns the Google server key or the browser key outside the web planner page. Only login and `/status` return the Android key, and only to logged-in devices (P67). No log or trace holds any key. A test greps all responses, logs and traces from the integration suite for the key values.
- `/metrics` and the health checks need no login, but `/metrics` binds to a separate port that compose does not publish (P36: Prometheus scrapes inside the network; nothing sensitive leaks to the internet).

### 10.3 Location history

- Consent screen before the first upload (F2). It can be withdrawn. Withdrawal stops uploads and offers deletion.
- Retention from 9.1.
- yabrp sends location only to the user's own server. During guidance the Navigation SDK routes from the phone's position, so Google receives it, under the terms the user accepted in the navigation terms dialog (N5, Q11). The consent screen says so.
- No third-party crash or analytics SDK (P37: no Firebase Crashlytics or similar; Play Console vitals report crashes without location).

### 10.4 The shared data server

- It holds the project's NOBIL and Open Charge Map keys. The NOBIL key travels in the form body, the Open Charge Map key in a header, never in an address. Error messages leave out the key and the text of a reply. A test looks for the key and for contact details in the files, the log, the metrics and on the disk.
- It has no users, no login and no personal data. What it sees about its visitors is in 6.8.
- Limits, container settings and the checks on the receiving side are in 6.8.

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

- Live service (P60). One foreground service with a visible notification. It has two jobs, each with its own service type:
  - Dongle reading, type `connectedDevice` (F27). It starts when yabrp opens with a paired dongle and the check of 11.7 passes. It keeps running while the car reports on, also when the phone screen is off or another app is in front, and stops by the rules of 11.7. The notification shows the live battery % and a [Stop] button.
  - Trip, type `location`. Only a tap on Navigate, in the phone app or on yabrp's car screen, adds it. Trip and guidance start and end together (5.7). The trip reads GPS, holds the active plan and checks for warnings (11.4). Ending a trip does not stop the dongle reading.
  - Without a Google key the button says Start drive, and the trip runs alone. Then yabrp does not tell Android Auto that it navigates, so another app may give the turns.
- The Navigation SDK needs its own foreground service during guidance. yabrp shares one notification with it through the SDK's `ForegroundServiceManager`, which exists for this: "clients ... share a persistent notification by using a common notification id" ([ForegroundServiceManager](https://developers.google.com/maps/documentation/navigation/android-sdk/reference/com/google/android/libraries/navigation/ForegroundServiceManager)). So the driver sees one yabrp notification.
- What D9 simplifies: yabrp stays open through the drive, so "Start drive" and Navigate become one tap, and the special cases for Google Maps in front are gone. What it does not simplify: Android's background start rules are the same. The phone is often locked in the car, so the services still need a visible yabrp screen to start.
- Start rules (F25, F27). The service starts only from a visible yabrp screen: yabrp opened or brought to the front on the phone, yabrp's car screen opened, or a tap on either. Never at boot, from an Android Auto connection alone, from a server message or from a timer. On the phone this is allowed, because an open activity is a visible state. Location permission stays "while in use", and the location type is added only by a tap while a yabrp screen is visible.
- The car screen is not covered by the docs. I1 tests both service types from the car screen with the phone locked (R17). If the car screen cannot start the service, it says "Open yabrp on the phone once to start live battery and navigation". If I1 shows that Android Auto opens yabrp's car screen by itself when the phone connects, the car-screen check waits for the first touch on that screen, so a connection alone still sends nothing.
- Samples read outside a trip carry no position and no GPS speed. The phone shows them, uses the latest as the start battery % for a new plan, and uploads them like any other sample. The server keeps them 30 days (9.1). They give S6 the battery % before and after a charge. Warnings need an active plan, so these samples trigger none.
- The dongle reader runs inside the live service, only inside the gates of 11.7. One round reads battery %, voltage, current and charging state every 5 seconds. Temperatures and odometer are read every 60 seconds, capacity once per drive (P38: matches ABRP's ideal rate and its 10-second need for calibration; OVMS polls voltage, current and speed about once a second on the e-Up, and EVNotify sends 8 requests then pauses 3 seconds, so 5 seconds is gentler than both).
- Power in kW = voltage in V × current in A / 1000. With current positive out of the battery (11.2), driving gives positive power, regeneration gives negative power with `is_charging` 0, and charging gives negative power with `is_charging` 1. Tests cover all three signs from e-Golf raw replies (13.1).
- The phone uses samples at once for the car screen, and uploads them in batches every 30 seconds. If offline, it queues them and sends later.
- Android permissions: Bluetooth connect, location while in use, notifications, foreground service types for connected device and location. Location is used only during a trip. yabrp removes `BLUETOOTH_SCAN`, `ACCESS_BACKGROUND_LOCATION` and `RECEIVE_BOOT_COMPLETED`, which the Navigation SDK adds (N5). Play policy review of these is R5.

### 11.4 How it corrects the plan

The correction code lives in the `shared` module (P64). During a trip, the phone's live service runs it on every sample and GPS fix, so prompts work without signal. The server runs the same code on uploaded samples for the trace.

1. For the active trip, it compares live % with the plan's predicted % at the same distance along the route.
2. It keeps a trip correction factor on consumption, smoothed over the last 20 km (P39: reacts to real drift without jumping on short hills).
3. It projects arrival % at the next stop and the destination with the factor.
4. If projected arrival at the next stop falls below minimum plus 3 points, the driver gets the replan prompt, on the car screen or the phone as 5.7 describes.
5. Leaving the route by more than 1 km, from GPS, also triggers the prompt. The Navigation SDK reroutes by itself in the meantime, to the same stops (N3). yabrp's prompt is about energy on the new road, not about directions.

### 11.5 When live data stops

- The battery % switches to "estimate" and shows the age of the last live value.
- The estimate continues from the last live % using the plan's consumption with the trip factor.
- When the reader has stopped (11.7), it does not try again in the background. The car screen and the phone show why it stopped (11.7 rule 2) with [Retry]. Opening yabrp or bringing it to the front also tries again, within the limits of 11.7. During a trip, a tap on the "live data lost" notification below opens yabrp, which counts as opening. Nothing blocks the plan or the car screen.
- Without live values the driver can type what the dashboard shows. It counts at once, says "typed by you", and teaches the consumption like a value of the car. A typed value more than 10 points from the estimate only moves the battery. So a drive without a dongle also gets better on the way.
- yabrp asks for one permission at a time, each with its reason before Android's own question. Without the precise location there is no drive, because an approximate one is up to 3 km off. Without notifications a drive works, and only the warnings outside yabrp are missing.
- While the car charges on AC, nothing asks it (11.7). During a DC charge the dongle reads only after a tap on Read (rule 7). With "Read battery while charging" on, both are read by themselves (rule 7). Without live values the estimate rises at the planned charge speed, up to the planned battery %. After charging, a tap on Continue asks the dongle again. The first value of the car replaces the estimate.
- With live values during a charge, DC or AC, the rising battery counts as the charge. The charge page shows the battery % and the power in kW largest, then the time to the planned %, for example "18 min to 80%". The notification of the drive says the same in one line, "72% · 38 kW · 18 min", so it shows with another app in front and on the lock screen. Without a drive the dongle's card and the notification show "72% · 38 kW". A value older than 90 seconds shows its age, never an old kW. When the car cannot be read there, two or three words say why, with one button. Standing and charging teach nothing and warn about nothing (11.4).
- When the server cannot be reached, Replan says what the phone knows: how much slower to drive, or a charger of another way to charge that is on the road before the next stop.
- After 10 minutes without data, yabrp's battery panel says so. If another app is in front, the phone also shows one notification on the default-importance channel (5.7), not repeated.

### 11.6 e-Golf 2019 over the dongle

Verdict: probably works. One owner read battery %, pack voltage and current from a parked 2019 e-Golf with a vLinker USB adapter ([egolf-battery-report](https://github.com/cheshirekow/egolf-battery-report), no licence, reference only). EVNotify reads the same values over a Bluetooth ELM327 dongle. Nobody was found using the vLinker MC+ on this car, and no confirmed reading from a moving 2019 car was found. R7 and I15 settle it.

- Link: Bluetooth Classic, serial port profile. The dongle also speaks Low Energy: service `18F0`, notify `2AF0`, write `2AF1`. An ESP32 reads this car that way. Classic stays the choice on Android. Vgate says to pair `vLinker MC` or `vLinker MC-Android` there, with code 1234, and not `vLinker MC-IOS` ([Vgate](https://www.vgatemall.com/products-detail/i-5/)). A paired Classic device needs no scan, so yabrp needs no `BLUETOOTH_SCAN` (N5).
- Assume one connection at a time, over Classic and Low Energy together. The ESP32's notes say that a connected phone locks it out. Vgate does not document it, so I15 tests it. If both do get through, their commands mix. The reader stops at the first answer that it did not ask for.
- Protocol `ATSP6` (11-bit, 500 kbit/s). Battery controller: send to `7E5`, reply from `7ED`. In the formulas, A is the first byte after the identifier, then B, C, D.

| Request | Value | Formula | Confidence |
|---|---|---|---|
| `22 028C` | Gross battery % | A / 2.5 | High, 4 sources. The owner's car answered `B4` on 2026-11-15, 73.4% with the second formula below, while it showed 73 |
| from `028C` | Dashboard % | Sources disagree: (A/2.5 - 8) / 0.88, or A/2.5 × 51/46 - 6.4, or (A - 16) / 2.24. At A = 25 (gross 10%) they give 2.3, 4.7 and 4.0. The reader uses the second one until then, because it matched the owner's car once. Calibrate in the car. On the related e-Up, `22 1DD0` sent to `765` gives the dashboard value; test that too | Low until calibrated |
| `22 1E3B` | Pack voltage | (A × 256 + B) / 4 V | High, 4 sources |
| `22 1E3D` | Pack current | (A × 256 + B - 2044) / 4 A, charging positive. The reader flips the sign for 11.2 | High on 2044, 3 of 4 sources |
| `22 1E0E`, `22 1E0F` | Max and min battery temperature | signed 16-bit / 64 °C | Medium, 2 sources |
| `22 7448` | Charging state | 6 = DC. Sources differ on the AC values. OVMS names 0 standby, 1 HV active, 2 balancing, 3 and 4 external charging, 5 error, 6 DC charging, 7 initializing | Medium. On 2026-12-28 ABRP read the owner's car over the same dongle during a DC charge with the car on, while yabrp stopped at this state. Whether the car was locked is not known. No alarm was reported |
| `22 74CB` | Capacity | first 16 bits × 0.01 Ah, against 111 Ah new | Medium, 1 source |
| `22 02BD` | Odometer | B × 65536 + C × 256 + D km | High, 3 sources |

- Speed and outside temperature are unconfirmed on the e-Golf. The reader uses phone GPS for speed and the weather service for outside temperature.
- **F21.** Iternio's ev-obd-pids file for the e-Golf uses different addressing: `ATSP7` (29-bit) with header `FC007B`, a current offset of 2048 with the sign flipped, and `A/2.5*51/46-6.4` for dashboard % ([eGolf.json](https://github.com/Iternio-Planning-AB/ev-obd-pids)). The reader tries the 11-bit addressing first. If the battery controller does not answer, I15 tests the 29-bit one.
- Sources: OVMS `vehicle_vwegolf` and `vehicle_vweup` (MIT headers) in [Open-Vehicle-Monitoring-System-3](https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3), [ev-obd-pids](https://github.com/Iternio-Planning-AB/ev-obd-pids) (Apache-2.0), WiCAN [wican-fw](https://github.com/meatpiHQ/wican-fw) (GPL-3.0, copy nothing), [EVNotify](https://github.com/EVNotify/EVNotify). **F22.** EVNotify's licence is CC BY-NC 4.0 with extra rules ("you aren't allowed to use any of the code (even modified code) for commercial use"). That does not fit an MIT project, so copy nothing from it.
- With every request, the reader records which formula produced the value, so calibration changes stay traceable.

### 11.7 Dongle safety

One owner's alarm went off while a dongle polled with the car locked and AC charging ([EVNotify issue 224](https://github.com/EVNotify/EVNotify/issues/224)). The 12 V battery charges only while the high-voltage system is active. With the ignition off, the car reported -6%. So the reader follows these gates (P49, P61):

1. Start on open. With a paired dongle, the reader starts its check when yabrp opens or comes back to the front on the phone, when yabrp's car screen opens (11.3), or on a tap on [Retry]. Never from an Android Auto connection alone: a connection shows that the phone projects to the screen, not that the ignition is on or the car is unlocked. Never at boot, from a timer or from a server message. There is no background retry loop.
   One exception (owner, 2026-12-26): when the last check could not reach the dongle, or another device used it, the reader tries once more by itself after 1 km of driving during a trip. That is 1 km in a straight line from the place of the failed check, with the last 6 fixes good to 30 m, each with a driving speed that fits the way between them. GPS next to a parked car wanders, and its steps must never add up to a request (review of 2026-12-27, F1). Reason: a sensor at home or another phone can hold the dongle, and it lets go when the car has left. A driver must not tap a phone while driving, and a car that has driven 1 km is on, unlocked and not charging, so the alarm and the 12 V battery are not at risk. If that try fails, there is no other one until the dongle worked again, yabrp is opened, or the driver taps [Retry].
2. Check first. The reader connects over Bluetooth and sets up the dongle with AT commands. These go to the dongle, not to the car. It sets the protocol by hand (`ATSP6`, or the 29-bit one of F21), never by automatic search, because the search sends frames to the car. Every set-up command must get its `OK`, or the reader stops. Then it asks the dongle for the car's 12 V with `ATRV`. The dongle measures that itself, so the car gets nothing. At 12.8 V or less the car is off, and the reader stops without any request. The owner's car gives 12.2 to 12.7 V when it is off, and 13.0 to 15.0 V when it is on or charging. `ATRV` cannot replace the next step, because a car that charges also has a high 12 V. Above 12.8 V the reader sends one request, `22 7448`, with no retry. If the battery controller reports HV active without charging, reading starts at once and the live battery % shows after the first round. Any other reply, or none, stops the reader. It lets go of Bluetooth and says why, with [Retry]: "The car is off" for a low 12 V or state 0, "AC charging. No live battery." for states 3 and 4, shown as a charge icon, "AC" and the switch of rule 7, the question of rule 7 for state 6, and "Car off or charging. No live battery." for any other reply or none. The screens show it short, with an icon; screen readers get the whole sentence.
3. Hold-off. After a check that found the car off, charging or silent, also by its 12 V, opening yabrp or bringing it to the front sends no new check for 2 minutes. [Retry] always sends one. So switching apps next to a locked car sends at most one request every 2 minutes, plus one per Retry tap.
4. Every round reads `22 7448` first. The reader stops at the first of these:
   - `22 7448` does not report HV active without charging;
   - a request gets no answer, after one retry, with at most one retry in two rounds;
   - the dongle gives an answer that yabrp did not ask for, reports a protocol search, or stops answering. Then another device uses it or it lost its settings, and there is no retry;
   - the Bluetooth link drops;
   - Android Auto disconnects, when it was connected when the reader started;
   - the user taps [Stop] in the notification.
   After a stop, only rule 1 starts it again.
5. Standing still slows the reader, it does not stop it. After 10 minutes without movement, it reads one round every 60 seconds instead of every 5. It goes back to 5 seconds as soon as movement starts. During a trip, movement comes from GPS. Outside a trip yabrp uses no location, so 10 minutes with an unchanged battery % count as standing still. Each slow round still starts with `22 7448`, so a car switched off in a queue or on a ferry stops the reader at once. A driver who keeps the car on needs no tap. After a ferry with the car off, opening yabrp or tapping the "live data lost" notification starts it again (11.5).
6. Bound. A full round is at most 8 requests (4 fast values, and on the slow round 2 temperatures, odometer and capacity). Once the car switches off, the reader sends at most the rest of the current round, one more `22 7448` and its retry: at most 9 requests, within about 10 seconds, or about 60 seconds when standing still. A check sends no request while the car is off with 12.8 V or less, and 1 request while it charges. Reading takes 51 requests a minute, 7 a minute when standing still, 12 a minute during a DC charge and 6 during an AC charge (rule 7). A test with a fake dongle checks these bounds (13.1).
7. AC charging is never polled. The check and every round stop the reader when `22 7448` reports 3 or 4. DC charging, state 6 exactly, is polled only after a tap (owner, 2026-12-28):
   - On state 6 the reader stops as for any other state. The drive screen and the car page then show a charge icon, "Car on, unlocked" and [Read]. Screen readers get "Fast charging. Read the battery? Keep the car on and unlocked."
   - A tap on Read starts the reader like Retry, and allows state 6 until the charge ends. Then it reads one round every 30 seconds: `22 7448` first, then battery %, voltage, current and both temperatures. So a car that switches off still gets at most 9 requests (rule 6), within about 40 seconds.
   - When `22 7448` goes back to 1 in the same connection, normal reading goes on without a tap. A new state 6 needs a new tap. Any other state, no answer, or the end of the connection stops the reader as before, and also ends the permission.
   - A tap in state 3 or 4 sends the one check and stops. The hold-off, the 12 V check and the bounds of rule 6 stay as they are.
   - Reason: on 2026-12-28 ABRP read the owner's car over the same dongle during a DC charge with the car on. Whether the car was locked is not known. No alarm was reported. The known alarm case was a locked car on AC.
   - After a tap on Read the drive and charge page offer "Always" once, small, while that reading lasts. It turns the switch below on.
   - The switch "Read battery while charging" on the dongle's card, with the charge icon and the line "Can set off a car alarm." Off by default: everything above. On (owner, 2026-12-28: a car without an active alarm, dongle always plugged in, no problem known (one car)):
     - DC charging, state 6, is read by itself, one round every 30 seconds, also when yabrp opens during the charge. There is no Read.
     - AC charging, states 3 and 4, the same, one round every 60 seconds, with the same values. Its samples carry `is_charging` 1 and `is_dcfc` 0, so the drive counts it as a charge and the charge curve learns nothing from it (`chargeSeen`). The charge page shows battery, kW and minutes as for DC.
     - No reminder to unplug the dongle and no "Car on, unlocked".
     - Rules 1 to 6 stay: no start from the background, a timer, a boot or an Android Auto connection alone; the 12 V check, the hold-off, the bounds, one repeat in two rounds and the stop on foreign answers. States 0, 2, 5, 7, unknown or silence stop as before. A charge that ends with state 0 stops at that round. A car switched off during an AC charge gets at most 9 requests within about 70 seconds.
     - Turned on while the reader stopped at a charge, it counts as a tap and reads at once. Turned off during the reading of a charge, it stops at once, except a DC charge allowed with a tap on Read.
     - `readWhileCharging` in `Dongle.kt` keeps it over a restart.
8. It rejects impossible values: battery % outside 0 to 100, voltage outside the profile range, current beyond the profile limit, or a battery % jump of more than 5 points between rounds. A car that was just switched off can answer `028C` with a placeholder: `00` is -6% and `FE` is 106%. A rejected value is left out of the sample. The other values stay.
9. It lets go of the Bluetooth link when it stops, so the dongle can sleep.

Added risk. Before the third revision, a request reached the car only after a tap to start a trip. Now anyone who opens yabrp near the locked car while it charges sends one request to it. Near a car that is off, the 12 V check prevents that. The hold-off keeps that to one request every 2 minutes, plus one per Retry tap. I15 step 5 tests exactly this case. If it sets off the alarm, the check goes back to a Retry tap only (R15).

Not guaranteed until I15 tests it in the car: that `22 7448` reports the HV state correctly on the 2019 e-Golf; that the single check sent to a locked or charging car does not set off the alarm; that the AT setup with a fixed protocol sends nothing to the car; that the 12 V stays above 12.8 V whenever the car is on; that 1 to 9 requests to a car that has just been switched off or locked do not set off the alarm or keep the car awake; that the dongle sleeps once the reader lets go. The slow rounds of rule 5 rely on `22 7448` being right, because no time limit stops them while the car reports on. The dongle stays powered from the OBD port even when yabrp sends nothing. Until I15 steps 5 and 6 pass, the pairing screen and the guide say: unplug the dongle before you leave the car locked and charging. With the switch of rule 7 on, they do not.

Without a tap on Read or the switch, S6 learns the charge curve from the battery % read before and after each charge and the charge time. With them, the samples of a DC charge carry the time, battery % and power every 30 seconds, and the server keeps them like any other sample, so a later step can learn the real curve from them.

## 12. Logs, metrics and health

### 12.1 Every plan is traceable

Each plan and replan gets a time-ordered ID (ULID). The app shows it in plan details. The server stores a trace. It holds no Google content (F12):

- Inputs, including start % and its source. Google-origin stops appear only as references to Google cache rows (9.1), so their coordinates expire after 29 days.
- Server version and git commit, planner settings, vehicle profile version.
- Charger data import time per source.
- Each external call: API, SKU class, field mask, HTTP status, latency, response size, number of legs and steps, whether it counted against the guard. Never the key, never the values.
- Candidate count, search time, chosen stops, best 3 alternatives with their costs, verify results and retries.
- Navigation: each route token handed out, with its number of destinations and whether it counted against the guard, and the app's report: token applied or not, SDK and key errors, reroutes. Never the token itself.
- yabrp's own results per leg: energy, arrival and departure %, charge minutes.
- Final status and reason.

The route line is stored with the plan (9.1), not in the trace. A trace explains every decision.

Who sees what (P62):

- A user sees and downloads the full traces of their own plans: "Trace" in the app's plan details, and `GET /plans/{id}/trace`. The download is JSON.
- The admin page lists traces. It shows the admin's own traces in full. For other users it shows only fields without locations: plan ID, user, time, status and reason code, server and data versions, vehicle profile version, the list of external calls, candidate count, search time and retries. It hides stops, labels, coordinates, place_ids, chargers, alternatives, per-leg numbers and the route line. The admin's download and the API give the same reduced view.
- A test checks that the reduced view holds no field from the hidden list.

A trace cannot recompute a plan bit for bit after the fact, because Google's values are not kept.

### 12.2 Logs

JSON lines to stdout, one per request and one per plan, each with the plan ID when there is one. Levels: info by default. Logs carry no coordinates at info level (P40: logs often end up in places with weaker protection than the database).

### 12.3 Metrics

On the private metrics port:

- `yabrp_plans_total{status}`, `yabrp_plan_duration_seconds`
- `yabrp_google_calls_total{api,sku,result}`, `yabrp_google_guard_remaining{sku,period}`
- `yabrp_charger_data_age_seconds{source}`, `yabrp_chargers{source}`
- `yabrp_telemetry_samples_total{source}`, `yabrp_telemetry_rejected_total{source,reason}`, `yabrp_live_sessions`
- `yabrp_arrival_error_points` histogram, from real trips
- On the shared data server only: `yabrp_data_requests_total{status}`, `yabrp_data_sent_bytes_total`, `yabrp_data_import_failures_total`, `yabrp_data_stations{country,source}`, `yabrp_data_age_seconds{country,source}`. None has an address
- `yabrp_navigation_destinations_total`, `yabrp_route_token_status_total{status}`, `yabrp_android_key_errors_total{error}`

### 12.4 Health

- `/healthz`: the process is up.
- `/readyz`: the database is writable and migrations are done.
- `/api/v1/status`: key checks, data age, guard use. The app and the admin page both read it.

## 13. Testing

### 13.1 What agents can test without a car, phone or Google key

- Planner, model and search: plain JVM unit tests. They include:
  - a long descent from 95% never takes the battery above 100%, and regeneration never beats `P_regen_max`;
  - a leg whose climb dips below the floor fails, even when it ends above the minimum;
  - the fast path of the battery walk matches the full walk on random profiles;
  - the plan visits every user stop in order and never skips one; a "charge here" user stop charges;
  - more than 25 user stops and chargers split verify into several calls;
  - a verify that fails one leg raises the departure % before it drops the charger;
  - a plan that still fails after the last verify comes back `invalid`, never `ok`.
- Server end to end: `YABRP_GOOGLE_FAKE=1` makes the server answer Routes, Elevation and Geocoding from synthetic fixtures. Fixtures are made-up lines with made-up elevation, generated by a script in the repo. Real Google responses never go into the repo (caching terms). Open-Meteo, Open Charge Map and NOBIL get the same fake mode.
- Storage test: the fixtures carry marker values in durations, steps and elevation, and marker coordinates in Routes and Geocoding results. After the golden runs, a test scans the main database, a nightly backup, a pre-migration snapshot and the traces. It fails if any marker is found (F12, P58). A second test moves the clock past 29 days and checks that the Google cache is empty after startup and after the hourly job.
- Guard test: counters reset at midnight US Pacific time, also across daylight-saving changes (P59).
- Field mask test: no Routes request asks for tolls or traffic on polylines (F14). Requests during a trip ask for `routes.routeToken` and use no `via` waypoint (F30).
- Navigation guard test: each token handed out adds its destinations to the Navigation Request count. At the limit, `/navigate` refuses and running guidance is not touched (6.7). The app has no code path that calls `setDestinations` without a server token.
- Key test: the Android key goes only to logged-in devices, never into logs or traces.
- Golden plans in CI (8.7).
- Security tests: the server key never in output, the Android key only in the two allowed replies, auth required where it should be, rate limits, admin cookies on both ports (10.2). The admin's view of another user's trace holds no hidden field (12.1).
- ABRP endpoint tests: the example requests from ABRP's spec (GET query, form POST, JSON body, bulk) give the same stored samples (F17).
- Android: JVM unit tests for view models and the share parser. Car screens with `androidx.car.app:app-testing`, which runs screens without a car host: plan view, navigation view, `Alert`, the stop on `onStopNavigation` (NF-5), and test drive mode (NF-7). The Navigation SDK sits behind one small interface in the app, so these tests use a fake navigator. Compose UI tests on an emulator if a runner can host one. Heavy builds go to the offload runners.
- Dongle reader: parser and gate tests against recorded responses from the owner's car, including the -6% ignition-off case. Recordings must not contain positions. Power sign tests for driving, regeneration and charging (11.3), from recorded replies. The charging case uses a constructed reply until I15 step 7 records a real one. A fake dongle checks that no request goes out from an Android Auto connection alone, at boot or from a timer. It checks that opening the app sends nothing to a car with a low 12 V and exactly one `22 7448` otherwise, and that after a reply other than HV on nothing more goes out until a Retry tap, or an open after the 2-minute hold-off. It also checks that each stop rule of 11.7 stops the reader, that 10 minutes standing still slows rounds to 60 seconds without stopping them, and the request bounds after the car switches off. A test checks that samples read outside a trip carry no position (11.3).
- Share-in parser: tests built from the examples I1 records, with public places, not anyone's home.

### 13.2 What only the owner can test

- Android Auto in the real car, installed from Play internal testing: plan view, guidance with voice, battery in the travel estimate, warnings, and a car notification with another app in front.
- Navigation billing in his Cloud console (I1 check 6).
- The dongle with the car (I15 checklist).
- Sharing from the Google Maps app on his phone.
- Play Console setup, signing, internal and closed testing.
- His own Google Cloud keys, quotas and billing.
- Real trip accuracy.

Each issue that needs him lists his steps as a checklist, so he can run them in one sitting.

## 14. Risks

| Code | Risk | What changes if it hits | Test that settles it |
|---|---|---|---|
| R1 | The Navigation SDK car view (`NavigationViewForAuto` in `NavigationTemplate`) or the plan view in `MapWithContentTemplate` does not work in a real car under the NAVIGATION category, or the internal testing install does not show it | Navigation view: G4, `NavigationTemplate` filled from the turn-by-turn feed with a plain Google map. Plan view: a list template next to the navigation view | I1 checks 1 to 3, in the car and in the Desktop Head Unit |
| R2 | The Android key cannot be set at runtime, or the runtime key covers navigation but not the map (F29) | Navigation: the options in N2, either the owner's key with a cap that keeps it free, or self-hosters build their own app. The owner chooses. Map only: an owner's map key in the manifest for map tiles, which are free (F13), with the runtime key for navigation | I1 check 4 |
| R3 | Google Maps share text does not carry all stops, or the short link cannot be expanded | Share-in takes only the destination, user adds stops | I1 check 8: share 5 cases, record text and expanded URL |
| R4 | Reading of Google terms is wrong on any of: storing yabrp's own numbers derived from Google durations (9.1); holding Google values and elevation in memory during an active trip (8.5); using step data in calculations while a map is on screen (EEA §20.1 bans using "steps ... With any Map"). Separately: Android Auto as "embedded", and the pre-GA car part of the Navigation SDK (R10) | For the first three, the fallback for that item in 3.5 (G1 to G3). For the car SDK, G4. 3.5 has no fallback for Android Auto itself | Accepted by the owner on 2026-12-26. Nothing is sent to Google. If Google objects later, that item switches to its fallback. For Android Auto, Google documents Maps SDK maps and Navigation SDK guidance in Android Auto (3.2, F3), and the owner reads the quoted clauses |
| R5 | Play rejects the foreground service or location declarations for the dongle reader or for navigation | Live data only while the app is open. Navigation keeps the SDK's own service | Submit to closed testing with declarations before S5 ends |
| R6 | Car review rejects the app, or needs more than a demo login. Navigation apps must meet NF-1 to NF-7, VC-1, DD-1 and MR-1 (F32) | Public release slips. Internal testing still works | Run the F32 list as I29 acceptance checks. Submit a closed testing build early in S7 |
| R7 | e-Golf battery % cannot be read reliably over the vLinker MC+, or the dashboard conversion stays off by more than 2 points | Live data for e-Golf drops to typed values. HTTP endpoints still work | I15 owner tests: read in the car at about 10%, 50% and 90% and compare with the dashboard; 10 minutes while driving |
| R8 | Planner with estimated curve, hand-made profile and step-derived speeds (P47) is too far off | More weight on S6 learning before trusting plans | 5 real trips, arrival error per stop (8.7). Compare arrival error on legs with and without traffic delay |
| R9 | Calls per plan, navigation destinations or prices make households pay | Cut traffic-aware calls, or make traffic optional | Read call counts from traces after 2 weeks of use. Re-check the price list |
| R10 | Google objects to the pre-GA Navigation SDK in a car app projected from the phone (F3), or ends that preview | G4 (3.5): the car screen uses a plain map and the turn feed of the same SDK, still inside yabrp. The feed is marked preview too (3.5), so G4 may fall with it. If even G4 is refused, the car shows the plan view and guidance runs on the phone, still in yabrp | No test settles a reading of terms. Accepted on the same terms as R4: nothing goes to Google support. At each SDK upgrade, check whether the Android Auto page still says pre-GA |
| R11 | Open Charge Map needs a key, rate-limits imports, or has poor coverage in target countries | Lean more on NOBIL in Norway, add OSM charge points elsewhere | I4: full import for Norway, Sweden and Greece, count chargers, compare with NOBIL and with what the owner knows |
| R12 | Self-hosters cannot get HTTPS working | Self-hosting fails anti-goal 1 | Someone who has not seen the project follows the guide on a clean machine |
| R13 | New personal Play account needs 12 testers for 14 days | Production release waits | Only matters for S7. Internal testing does not need it |
| R14 | The name "yabrp", or any wording close to "A Better Routeplanner", breaks Play's impersonation or trademark rules (F16) | Listing rejected or app suspended. Renaming after release loses the listing name but not the app ID | Before creating the public Play app (I1's throwaway app is exempt, P63): search the EUIPO and USPTO registers for marks containing "ABRP" or "Better Routeplanner". Choose the listing name (Q7) and app ID (Q4) after that. Submit the listing to closed testing and read the review result. The description may mention ABRP only to state the telemetry compatibility, with "not affiliated with ABRP or Iternio" |
| R15 | Polling, or the one check sent when yabrp opens near a locked or charging car, sets off the car alarm or drains the 12 V battery | The check on open goes back to a Retry tap only. Dongle reading stays manual until the gates are fixed | I15 owner tests: open yabrp next to the car while it is locked and AC charging, and while it is off; switch off during a trip; a night with the dongle plugged in |
| R16 | Geocoding finds too few destinations from typed business names (F11) | Add the Places UI Kit, which is exempt from the Places limits (§15.3). It returns only a place ID and runs on an app-side key. The self-hoster's Android key that the server already hands to the app (P67) would add the Places API to its list. Cost 10 USD per 1,000 sessions after 10,000 free (F13) | I11: type 20 public queries, 10 addresses and 10 business names, and count how often the right place is in the top 3. Below 8 of 10 business names, open an issue for the UI Kit |
| R17 | A car heads-up notification does not show while another car app is in front, or opening yabrp's car screen cannot start the `connectedDevice` service, or a tap on Navigate there cannot start guidance with the location type (F24, F25, F27) | Warnings wait for yabrp's navigation view and show on the phone. The car screen asks the driver to open yabrp on the phone once, which starts the dongle reading and lets Navigate start the trip | I1 checks 9 and 10 |
| R18 | Route tokens from the server's project do not work with the Android key, or the SDK often reports the token as not applied (F30) | Guidance still goes to yabrp's stops, maybe on other roads, and yabrp offers a replan. If tokens fail completely, the app passes the ordered stops to `setDestinations` instead. Same billing, still counted by the server, but the roads may differ from the plan | I1 check 5. Token status in traces (12.1) |
| R19 | Navigation billing differs from the docs: `setDestinationsWithToken`, `continueToNextDestination` or reroutes bill differently, or the Cloud quota counts requests instead of destinations (F28) | The guard counts those calls too, and the limits in 6.2 and 6.7 change | I1 check 6: compare the next day's Cloud billing with the calls sent |
| R20 | The shared data server is down for long, or the owner stops running it | New installs have no chargers. Others keep old data. One setting switches to own keys, OpenStreetMap or an own data server (6.8) | Stop the server for a day and check a running and a new install (I31) |
| R21 | NOBIL ends the project's access, or reads its terms so that serving other people's servers is not allowed (F36) | Remove the key. Norway and Sweden switch to Open Charge Map or OpenStreetMap, with worse data. Self-hosters can use an own NOBIL key | Tell NOBIL what the key is for and keep the answer (Q13) |
| R22 | Abuse or success makes the shared server cost money | Lower the limits, or put a cache in front of it. The files allow caching for an hour | Watch `yabrp_data_sent_bytes_total` for a month (I31) |
| R23 | Someone takes over the shared data server and sends wrong chargers | The checks stop damaged and impossible data, not plausible lies. Sign the files with a key that is not on the server | No test. Look at it again when more than a few households depend on it |

## 15. Delivery

### 15.1 Stages

Each stage is useful on its own. The last column says what the owner's car and phone can do when the stage ends.

| Stage | Result | Issues | Owner's car after it |
|---|---|---|---|
| S0 | Risks R1 to R3, R17, R18 and R19 settled, and the technical side of R10 | I1 | Nothing new. He knows whether Navigation SDK guidance works on his car screen |
| S1 | A plan from `curl` with a user token, against a server with fake or real Google | I2, I3, I4, I5, I6, I8, I9 | Nothing new. Plans exist as JSON |
| S2 | A self-hosted server with setup, admin, metrics, trace viewer. The shared data server runs, so charger data needs no key | I7, I17, I30, I31 | Nothing new. The server runs at home |
| S3 | Plans and turn-by-turn on the phone: search, share-in, edit stops, navigate with the plan's charge stops. Battery typed in | I10, I11, I12, I28 | The phone in a holder plans and navigates the trip in one app. Android Auto does not show yabrp yet |
| S4 | Android Auto: plan view and turn-by-turn on the car screen, with charger pins and arrival %. Battery typed in or estimated | I13, I29 | The car screen plans and navigates in yabrp. One app on phone and car. First usable car product |
| S5 | Live battery from the dongle and from HTTP, correction, replan prompts and warnings in the navigation views | I14, I15, I16, I19 | Live battery % on the car screen, and a warning with Replan when a charger looks out of reach |
| S6 | Learned consumption and charge curve, trip history, optional automatic replan, web planner | I18, I22 | Plans learn from his drives. Replans can run without a tap |
| S7 | Public Play release | I20 | The same, installed from the public listing |
| S8 | ABRP parity extras: live availability, amenities, speed cameras, sharing, ferries, charger community data. Runs in parallel with S4 to S7 once S3 is done | I21, I23, I24, I25, I26 | Extras such as live availability in Norway and amenities near chargers |
| S9 | Retired with D9. Navigation moved into S3 and S4 | none | Not applicable |

### 15.2 Proposed issues

| Issue | Title | Depends on | Owner action |
|---|---|---|---|
| I1 | Spike, throwaway: Navigation SDK guidance on the car screen, runtime key, route token, navigation billing, terms dialog, Google Maps share, car notification, service start on open | none | Yes: I1 owner steps below |
| I2 | Gradle project with `shared`, `server`, `android`, CI, licence notices | design approval | |
| I3 | Planner core: model, battery walk, charge time, search with user stops, verify loop, golden tests, no I/O | I2 | |
| I4 | Charger import from Open Charge Map and NOBIL into SQLite with corridor query | I2 | Yes: request NOBIL key |
| I5 | Google and weather clients with fake mode, field mask, call counting per SKU including navigation destinations, daily and monthly guard on Pacific time, key checks | I2 | |
| I6 | Plan API with traces, the storage rules and Google cache of 9.1, wiring I3, I4, I5 | I3, I4, I5, I8, I9 | |
| I7 | Container image, compose, setup link, admin pages on both ports, migrations, backups without the Google cache, self-hosting guide with both keys | I4, I5, I8 | |
| I8 | Accounts, invites with QR, device tokens, rate limits, security tests | I2 | |
| I9 | Vehicle catalogue from open-ev-data, e-Golf 2019 profile (8.3), user vehicles | I2 | Yes: confirm heat pump and trim |
| I10 | Android app shell: connect by QR, login with the Android key set at runtime, consent, navigation terms dialog, pick car, server status | I1, I8, I9 | |
| I11 | Phone plan screen: map, search list, stops, edit, alternatives, own traces, optional export to Google Maps, Google data expiry on the phone | I6, I10 | Yes: the R16 search test |
| I12 | Share-in from Google Maps | I1, I6, I10 | Yes: phone test |
| I13 | Android Auto app in the NAVIGATION category: plan view in `MapWithContentTemplate`, stops list, Navigate button | I11, I1 | Yes: car test of the plan view |
| I14 | Telemetry endpoint with the 11.2 sample, device tokens for tools, retention | I8, I9 | |
| I15 | Live service (11.3) and dongle reader for e-Golf 2019 with the gates of 11.7 | I10, I14 | Yes: car tests below |
| I16 | Live correction in `shared`, replan prompts, warnings in the navigation views and as notifications (5.7) | I6, I15, I28, I29 | Yes: drive test, once with another car app in front |
| I17 | Metrics, health checks, admin trace viewer with the reduced view (12.1) | I6, I7 | |
| I18 | Learning: consumption, charge curve, trip history, optional automatic replan | I14, I16 | Yes: drives |
| I19 | ABRP-format telemetry endpoint `/abrp/1/tlm/send` and `/bulk` | I14 | Needs someone with a tool whose base URL can be changed |
| I20 | Public release: listing name, privacy policy, demo server, reviewer login, closed then production testing | I16, I22, I29, R14 settled | Yes: Play Console, Q4, Q7, Q10 |
| I21 | Live charger availability: NOBIL real-time, OCPI feeds where licensed | I4, I6 | |
| I22 | Web planner, with a self-hoster browser key | I6, I8, I13 | Yes: browser key |
| I23 | OSM extras from country extracts: amenities near chargers, speed cameras off by default | I4, I11 | |
| I24 | Share plans and vehicles between users of one server, read-only plan link with expiry | I8, I11 | |
| I25 | Ferries and car trains: crossing time, wait, no driving energy | I6 | |
| I26 | Charger community data: Open Charge Map photos and comments, ratings and tags by users of the server | I4, I11 | |
| I27 | Retired with S9 (D9). Its work is in I1, I28 and I29 | none | none |
| I28 | Phone navigation: Navigation SDK on the runtime Android key (P67), `/navigate` with route tokens (N3), yabrp panel on `NavigationView`, arrival and Continue at chargers, input lock while moving (P75), token and key reports | I1, I6, I10, I11 | Yes: I28 drive check below |
| I29 | Car navigation: `NavigationTemplate` with `NavigationViewForAuto`, or G4 if I1 says so; travel estimate with battery, `Alert`, the car duties of N4, `geo:` intents | I13, I28 | Yes: I29 car checklist below |
| I30 | Shared data server and the download on the yabrp server (6.8), then a check of the first real NOBIL and Open Charge Map imports: fields, size, memory, names of people | I4 | Yes: put the NOBIL key in the secret store |
| I31 | Run the shared data server: address in `SHARED_DATA_SERVER`, HTTPS, alerts on data age, the R20 test | I7, I30 | Yes: Q12, Q13 |

Each issue gets one agent thread (D8). Each issue states its acceptance checks, the test command an agent runs, and the owner's checklist if it needs one.

I1 acceptance checks. The riskiest part comes first.

1. Car navigation (R1, technical side of R10). A throwaway app in the NAVIGATION category, installed from the Play internal test track, guides with `NavigationViewForAuto` in `NavigationTemplate`, in the owner's car and in the Desktop Head Unit. The route goes through 2 public chargers to a public destination. On the car map the spike draws one custom polyline, the planned line in a second colour, and 3 charger markers. The travel estimate shows the trip text "Charger A, arrive 21%, now 64%". An `Alert` with two actions shows, and both actions work. Voice plays on the car speakers.
2. G4 path. The same route with `NavigationTemplate` filled from the turn-by-turn feed, and a plain map from the SDK's bundled Maps SDK on the car surface, with the same line, markers and trip text.
3. Plan view. The car app shows `MapWithContentTemplate` with a list of 3 stops on the same map, switches to `NavigationTemplate` on a tap, and back after End.
4. Runtime key (R2). The manifest holds no key. A debug screen takes a key pasted by the owner and keeps it in app storage, never in the build. `NavigationApi.setApiKey` runs before the first map. Record whether map tiles and navigation both work. Repeat once with the Maps SDK for Android removed from the key's API list, to see whether the map needs it. Record every error text.
5. Route token (R18). A `curl` call with the server key of the same project returns `routes.routeToken` for 2 chargers and a destination. The spike redeems it with `setDestinationsWithToken` within 5 minutes and records the `RouteTokenExecutionDetails` status. Optional: a token from a second project with the same Android key.
6. Billing (R19). The spike logs every navigation call with its number of destinations. Include one reroute, by leaving the route on purpose where it is safe, and one `continueToNextDestination`. Next day, compare the Navigation Request count in the Cloud console with the log, and note what the Navigation SDK quota counts.
7. Terms dialog. It shows before the first navigator. Declining blocks navigation, and the rest of the spike still works.
8. Five Google Maps shares go into the app: one place, a dropped pin, directions with no stops, directions with 3 stops, a saved list. The app logs the received text and the expanded URL. Use public landmarks only. Settles R3.
9. Service start on open (11.3). With the phone locked and the spike's phone app closed, opening the spike's car screen starts a foreground service of type `connectedDevice`, with no tap. Then a tap on Navigate on the car screen starts guidance, the SDK's foreground service and type `location` in one shared notification, and GPS fixes arrive. Repeat on the phone: opening the phone app starts the `connectedDevice` service, and it keeps running with another app in front. Then connect Android Auto with the spike as the last used app, and note whether Android Auto opens the spike's car screen by itself. Record any `ForegroundServiceStartNotAllowedException`, `SecurityException` or the Logcat line about restricted location access (F25). Settles part of R17.
10. Another app in front. During guidance, switch the car screen to a media app. The navigation notification shows in the car (NF-3). The spike posts a warning with `CarAppExtender` on a high-importance channel through `CarNotificationManager`. It shows as a heads-up, and a tap opens the spike's navigation view. Then start guidance in Google Maps: the spike gets `onStopNavigation` and goes silent (NF-5). Settles the rest of R17.
11. Size. Record the spike's download size from Play Console.

I1 owner steps (P63):

1. Choose the Play developer account type (Q4). I1 needs a developer account.
2. In Play Console, create a throwaway app with a neutral name without "abrp" and the package ID `io.github.<owner>.spike.carmap`. Keep it on internal testing. Never publish or promote it, and never reuse its package ID. The public app gets its own package ID after R14.
3. In Google Cloud, create a project that plays the self-hoster, with billing, Routes API, Navigation SDK and Maps SDK for Android enabled, a Navigation SDK quota of 30 a day and a budget alert at 1 USD. Create a server key restricted to Routes, and an Android key restricted to the spike's package, the Play app signing certificate from Play Console, and the two SDKs. Store both keys in the vault. The owner pastes the Android key into the spike's debug screen and uses the server key only in his own `curl` call. Neither key goes into the repo or the build.
4. Add yourself as internal tester, install from the opt-in link, and enable Android Auto developer settings for the Desktop Head Unit.
5. Run checks 1 to 11 in the car and in the Desktop Head Unit. A passenger runs the phone during every drive, or the check runs in the Desktop Head Unit. Use public places only. Share logs with personal places removed.

I28 owner drive check (phone, a passenger runs it):

1. Accept the terms dialog. Plan a trip with 2 charge stops to a public place and tap Navigate.
2. Guidance follows the plan's chargers. The yabrp panel shows battery and arrival %. At a charger, Continue starts the next leg.
3. Leave the route once where it is safe. The SDK reroutes. yabrp offers a replan only when the new road is more than 1 km from its line.
4. Accept a replan that changes a charger. Guidance goes on to the new charger.
5. Next day, compare the Navigation Request count in the Cloud console with the server's guard count.

I29 owner car checklist:

1. In the car: plan view, Navigate, guidance with voice on the car speakers, battery in the travel estimate, charger pins on the map.
2. Switch the car screen to a media app. The navigation notification shows, and a test warning shows as a heads-up.
3. Start guidance in Google Maps. yabrp stops voice and its navigation notification (NF-5).
4. With yabrp as the last navigation app, ask the Assistant to navigate to a public place. yabrp plans with charge stops and starts guidance (NF-6, VC-1).
5. Run test drive mode with `adb shell dumpsys activity service <CarAppService> AUTO_DRIVE` (NF-7).
6. In the Desktop Head Unit with cluster emulation, check the next turn on the cluster (NF-4).
7. After dark, the car map turns dark (MR-1).

I15 owner checklist (settles R7 and R15):

1. Pair the dongle over Bluetooth Classic. With the car on, open yabrp and check that the live battery % shows within about 10 seconds. Send each request in 11.6 and save the replies. Remove positions before sharing a recording.
2. If `7E5` does not answer, try the 29-bit addressing from F21.
3. Repeat every 5 seconds for 10 minutes while driving, including a downhill stretch. A passenger runs the phone and watches the dashboard for warnings. Stop at the first warning. Power must be positive while driving and negative while regenerating (11.3). Include a stop of 15 minutes with the car on, during a trip: rounds slow to one a minute and do not stop. When you drive on, they go back to every 5 seconds with no tap.
4. Compare `028C` with the dashboard at about 10%, 50% and 90%. Note all three conversion results and the e-Up request `22 1DD0` to `765`. Pick the formula, or fit a line, that matches.
5. With "Read battery while charging" on, this step does not apply. **Warning: the next test may set off the car alarm. Do it at home, with the key at hand, at a time it will not disturb anyone.** Check the car and dashboard for alarms and warnings after each part.
   1. Lock the car while it AC charges, with yabrp closed. Stand next to the car and open yabrp on the phone. The log must show exactly 1 request and "AC charging". Bring yabrp to the front 3 times within 2 minutes: no new request. Tap Retry once: 1 request.
   2. Repeat part 1 with the car off and locked, not charging. The log must show 0 requests and a 12 V of 12.8 or less.
   3. With the car on and the reader running, plug in the AC charger, then lock the car. Check that the reader stopped and sent at most 9 requests after the plug-in.
   4. Switch the car off during a trip and check the same.
   5. Connect Android Auto without opening yabrp on the phone or on the car screen. If Android Auto opens yabrp's car screen by itself, do not touch it. The log must show no requests.
6. **Warning: this test may flatten the 12 V battery. Do it only when a flat battery is not a problem, for example with a jump starter at hand.** Leave the dongle plugged in for one night with the phone nearby. Next morning check that the car starts normally, and that the dongle went to sleep. Until steps 5 and 6 pass, unplug the dongle whenever the car is left locked and charging (11.7). This step also applies with "Read battery while charging" on.
7. DC charge, after 5 and 6 pass. ABRP already read this car during a DC charge with the car on (2026-12-28); whether it was locked is not known, and no alarm was reported.
   1. Start a DC charge with the car on and unlocked, and open yabrp. It must show "Car on, unlocked" and Read, after exactly 1 request.
   2. Tap Read. The log must show one round every 30 seconds, each starting with `22 7448`, and power below zero. Watch the dashboard for warnings for 10 minutes. Stop at the first warning.
   3. End the charge with the car on: reading goes on every 5 seconds without a tap.
   4. Repeat 2, then switch the car off during the charge: at most 9 requests after it.
   5. Repeat 2, then lock the car. Note whether the car still answers state 6 and whether the alarm reacts. The result decides whether the switch "Read battery while charging" may be on for this car (11.7 rule 7).

### 15.3 What runs in parallel

- I1 runs alongside all of S1 and S2. It needs the owner, a Play developer account, its throwaway Play app (P63) and a Google Cloud project that plays the self-hoster. It needs neither the server nor the public name.
- After I2: I3, I4, I5, I8 and I9 touch different modules and run in parallel, one agent each.
- Then I6 (needs I3, I4, I5, I8, I9) and I7 (needs I4, I5, I8) run in parallel. I17 follows both.
- I10 needs I1, I8 and I9. It runs in parallel with I6 and I7. I11 and I12 follow once I6 and I10 are done.
- I28 needs I1, I6, I10 and I11. I13 needs I1 and I11, and runs in parallel with I28. I29 follows I13 and I28.
- I14 needs I8 and I9 and runs in parallel with all of S3 and S4.
- I15 needs I10 and I14. I16 needs I6, I15, I28 and I29. I19 needs only I14.
- I30 needs only I4. I31 needs I7 for the image, and must be done before anyone outside the household self-hosts.
- S8 issues start after S3 and run in parallel with S4 to S7. They do not block the public release.

I1 is throwaway. Its code lives on a branch that is never merged. Its findings go into `docs/spikes/2026-xx-car-navigation-key-share.md` without personal places.

## 16. Project licence

- The repo has an MIT licence (`LICENSE`). Keep it (P41: permissive, matches the existing file, lets anyone self-host or fork).
- open-ev-data (CDLA-Permissive-2.0) may be bundled with its licence text and a notice.
- EVMap is MIT. Code taken from it keeps its copyright notice in a `NOTICE` file.
- OVMS vehicle modules carry MIT headers and ev-obd-pids is Apache-2.0. Code or tables taken from them keep their notices in `NOTICE`.
- evnav and egolf-battery-report have no licence. Read them for ideas only. Copy nothing.
- Pumperly is AGPL-3.0 and WiCAN is GPL-3.0. Do not copy their code into this MIT project.
- EVNotify is CC BY-NC 4.0 (F22). Copy nothing.
- Charger and map data stay outside the repo. Self-hosters' servers download them, and the licences in 9.2 apply there.
- Google's Navigation SDK is proprietary and used under Google's terms. The app shows Google's NOTICE and LICENSES texts (F31). It is a dependency, not code in the repo.
- Ferrostar (BSD) is not used (N1).
- HolyArrs is AGPL-3.0 (F39). yabrp follows its idea of a default data server. Copy nothing.
- An MIT licence allows anyone to publish a copy of the app. The owner's Play listing is his alone. Self-hosters' Android keys are restricted to the yabrp package and its Play signing certificate, so a fork needs its own package name and its own keys.

## 17. Left to the builder

- Exact module and package layout inside each Gradle module.
- Exact Android min SDK, at least API 24 for the Navigation SDK (F31), chosen against Car App Library 1.8.0 and Bluetooth permission needs. Target API 36. Minimum car API level 5, for trip text and `Alert` (F33). The map in the plan view needs level 7 (5.6).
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
| P13 | Open Charge Map plus NOBIL at v1; NOBIL wins in Norway and Sweden. Both reach self-hosters through the shared data server unless they set an own key (D10) |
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
| P46 | Store the route line 29 days and yabrp's own numbers; never Google's values |
| P47 | Segment speed from step distance and static duration, scaled per leg; no Enterprise fields |
| P48 | Live sample uses ABRP's names, units and signs |
| P49 | Dongle polls only inside the safety gates of 11.7 |
| P50 | e-Golf profile from specifications and our rounded estimates; unlicensed data only to cross-check |
| P51 | OSM extras from Geofabrik country extracts, opt-in per server |
| P52 | Speed cameras off by default, with a legal warning |
| P53 | Key checks at most every 6 hours, also across restarts |
| P54 | ABRP-compatible telemetry at `/abrp/1/tlm/*` |
| P55 | Battery walked segment by segment along each leg; regeneration capped by power (default peak DC kW) and by 100%; every point at or above the charger minimum |
| P56 | User stops split the search into sections, visited in order; "charge here" user stops are forced chargers |
| P57 | Verify routes user stops and chargers together (splits above 25), fetches elevation only for new road, raises charge before dropping a charger, `invalid` if the last verify fails |
| P58 | Google-origin coordinates and route lines in `/data/google-cache.db`, deleted 29 days after the call, never in backups, snapshots or traces |
| P59 | Spending guard days and months on US Pacific time |
| P60 | One live service: dongle reading starts when yabrp opens, trip tracking and location only after a Navigate tap; one notification shared with the Navigation SDK; warnings in yabrp's navigation views, notifications only when another app is in front |
| P61 | Dongle sends one check when yabrp opens (at most one per 2 minutes, plus Retry), reads only while the car is on and not charging, slows instead of stopping when standing still, stops on the first sign of off, at most 9 requests after the car switches off |
| P62 | Admin sees other users' traces without location fields; users see and download their own full traces |
| P63 | I1 uses a throwaway Play app and package ID, never published or reused |
| P64 | Live correction code in `shared`, run on the phone and the server |
| P65 | Coordinates from a Google Maps share treated as Google content |
| P66 | Navigation engine: Google Navigation SDK inside yabrp; no own guidance, no Ferrostar |
| P67 | The app ships with no Google key; the server hands the self-hoster's Android key to the app at login, set with `NavigationApi.setApiKey` |
| P68 | Guidance follows yabrp's plan through route tokens from the server; a changed charge stop is a replan with a new token |
| P69 | The spending guard counts navigation destinations when the server hands out a token; the app never navigates without one |
| P70 | The car app declares the NAVIGATION category: plan view in `MapWithContentTemplate`, guidance in `NavigationTemplate` |
| P71 | Google's navigation terms dialog in the first-run flow, after login |
| P72 | Battery and arrival % in the car's travel estimate and the phone's yabrp panel; warnings as `Alert` in the car |
| P73 | Telemetry positions from Android's location API, never from the Navigation SDK; nothing from the SDK is stored |
| P74 | "Export to Google Maps" stays as an optional export in the plan menu, never part of driving |
| P75 | While navigating and moving, the phone offers only the navigation view and big buttons; search and editing wait for a stop |
| P76 | The shared data server is the same program and image, started with `data-server` |
| P77 | It serves whole countries only, logs no requests and has no install ID |
| P78 | Cleaned data in yabrp's own format; texts with an email address or phone number are dropped |
| P79 | The yabrp server checks size, SHA-256, format and every value before it replaces a country, and keeps the old data otherwise |
| P80 | OpenStreetMap is served for countries without a keyed source, in files of its own under ODbL |

P51 detail: the server downloads the country extract weekly, keeps only amenities within 300 m of a charger and `highway=speed_camera` nodes, and deletes the download. Norway is 1.3 GB, Germany 4.6 GB (F18), so it is opt-in. The public Overpass server is not an option (F18). I23 checks Geofabrik's download terms.

## 19. Questions for the owner

Ordered by how much the answer changes what gets built. "Proposed" answers are defaults the design already follows. Reject any by code.

- **Q1.** Who uses one server? Proposed: one household plus a few people its admin invites. No public sign-up (10.1).
- **Q2.** Which remote access recipe should the guide lead with? Proposed: Tailscale, because it opens no ports. Caddy with a domain is second (6.4, P12).
- **Q3.** When does the web planner come? Proposed: after Android Auto and before the public Play release, in S6 (I22). Its map loads bill the self-hoster's browser key, 10,000 free a month.
- **Q4.** The Play developer account exists since 2026-12-26. The app ID is still open. The account type is needed before I1, because the throwaway spike app (P63) lives in that account. The app ID can wait until R14. It can never change after release. A personal account brings the 12-tester rule (R13). Proposed ID: `io.github.<owner>.evplan`. Reasons: `<owner>.github.io` is a domain the owner already controls, so no domain purchase; it matches `ghcr.io/<owner>`; and it is neutral, so a forced rename under R14 does not leave "abrp" in a permanent ID. Decide it after R14 and Q7.
- **Q5.** Which countries first? Proposed: Norway, so NOBIL joins Open Charge Map in the first charger work (I4, P13). Greece is next, once the licence of its official charger registry is known.
- **Q6.** Closed by D9. Navigation runs inside yabrp from S3 on the phone and S4 in the car. Each self-hoster's key pays for it (N2). The pre-GA car part has the fallback G4 (R10).
- **Q7.** New. What name does the Play listing use? Proposed: a new public name without "ABRP" or "Better Route Planner". The repository can stay `yabrp`. R14 gives the check to run first.
- **Q8.** Closed. Nothing goes to Google support. The owner accepted R4 on 2026-12-26, and the design builds on the current readings. G1 to G4 in 3.5 stay as a note in case Google objects later.
- **Q9.** Closed: accepted by the owner on 2026-12-26. A server without an Android key gives the app no map and no navigation, because the app ships with no key (P67). Is that acceptable? Proposed: yes. The guide makes the Android key a required setup step. The other way, an owner's map key in the build, brings his key back into the app (anti-goal 3).
- **Q10.** New. Should the public Play release (S7) wait until Google marks Navigation SDK support for Android Auto as GA? Proposed: no. Release with the preview, keep G4 ready, and switch if Google objects (F3, R10).
- **Q11.** Closed: accepted by the owner on 2026-12-26. During guidance, Google receives the phone's position through the Navigation SDK (anti-goal 5). Do you accept that as part of D9? Proposed: yes. The consent screen and the privacy policy say so, and yabrp itself still sends location only to the user's server.
- **Q12.** New. Where does the shared data server run, and at which address? The code has a placeholder that never resolves. Proposed: a small server or cluster with a fixed address outside the home network, because every yabrp server in the world connects to it. It needs about 0.6 GB of memory and little traffic (6.8).
- **Q13.** New. Should the project tell NOBIL that its key feeds a data server for other people's yabrp servers? Proposed: yes, before I31. The terms ask for exactly such a service in between (F36), but NOBIL has not confirmed this reading, and it can end the access at once.
