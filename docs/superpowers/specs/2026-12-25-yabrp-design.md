# yabrp design

Status: draft for owner approval. Nothing gets built before approval.
Date: 2026-12-25.

## How to read this

- `D1`..`D8` are the owner's decisions. This document does not reopen them.
- `P1`..`Pn` are proposed choices made by the design author. Each has one line of reasoning. Reject any of them by code.
- `F1`..`Fn` are findings from re-checking sources on 2026-12-25.
- `R1`..`Rn` are risks. Each has the test that settles it.
- `I1`..`In` are proposed GitHub issues. `S0`..`S7` are delivery stages.
- `Q1`..`Qn` are open questions only the owner can answer.
- "Pending" marks parts that wait on other research.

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
7. Every plan is traceable after the fact: inputs, data versions, Google calls, result (owner's request in the brief).

### 1.3 Non-goals

1. Turn-by-turn navigation in the first version. Google Maps does it (D6).
2. A routing engine or map data on the server (D5).
3. iOS, CarPlay, Apple Watch.
4. Android Automotive OS apps built into cars. See F4.
5. A hosted service run by the project for the public. The demo server in S7 exists only for Play review.
6. ABRP's 1,400+ measured vehicle models, community ratings and paid car-cloud links.

### 1.4 Anti-goals

These would make yabrp a failure even if the code works:

1. A technical self-hoster needs more than about 30 minutes from zero to a first plan on the phone.
2. A household pays Google money in a normal month. The 2026-12-16 price list, as reported, gives 0 USD for about 30 trips a month.
3. The owner pays for other people's route calls because a server key or quota leaked into the app.
4. A driver arrives at a charger below the planned minimum battery % because the plan was wrong and nothing warned them.
5. Location history leaks, or goes anywhere except the user's own server.
6. Android Auto needs a workaround on any install.
7. Google suspends the map key or Play removes the app because the design broke a term or policy.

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

- Places API, EEA: "Other than latitude, longitude, and place_id, Customer must not use Google Maps Content from the Places API With any Map." Places lat/lng may be cached for 30 days. ([EEA service terms §15](https://cloud.google.com/terms/maps-platform/eea/maps-service-terms), re-checked.) So charger data must come from open sources, and place names from Google must not appear on our map.
- Routes API, EEA: "Customer may not use description or steps from the Routes API With any Map." Routes lat/lng may be cached for 30 days. (§20, re-checked.) So the app never shows Google's turn text. It shows our own numbers.
- Global terms, "No Use With Non-Google Maps" and "No Use in Embedded Vehicle Systems ... embedded in an in-dashboard automotive infotainment system". ([Maps Platform terms §3.2.3](https://cloud.google.com/maps-platform/terms), re-checked.) Android Auto runs on the phone and Google documents Maps SDK maps in Android Auto, so the design treats it as allowed. See R4.
- Global terms forbid combining "data from the Directions API, Geolocation API, and Maps SDK for Android to create real-time navigation functionality substantially similar to" Google Maps. (Same page, re-checked.) This rules out building our own turn-by-turn from Routes data.
- place_id may be cached without a time limit ([service terms, Google ID caching](https://cloud.google.com/maps-platform/terms/maps-service-terms), re-checked).
- Whoever owns the billing account is the customer bound by the terms. For route, traffic and elevation calls, that is each self-hoster. For the map in the app, that is probably the owner (D6).

New findings from the re-check:

- **F1.** The Elevation API has no caching permission in the service terms, and the general terms say "Customer will not cache Google Maps Content except as expressly permitted". The general terms also forbid building "terrain models based on elevation values from the Elevation API". So yabrp must not store elevation values on disk. It may hold them in memory while it plans. See R4.
- **F2.** The general terms say a customer "will not obtain or cache any End User's location except with the End User's express, prior, revocable consent". yabrp needs a consent step before it stores location.
- **F3.** EEA terms say "Customer will not use Pre-GA Offerings in connection with any Customer Application or device embedded in a vehicle". The Navigation SDK for Android Auto is "in Preview (pre-GA)" ([Navigation SDK Android Auto](https://developers.google.com/maps/documentation/navigation/android-sdk/android-auto), re-checked). Built-in navigation in the car is blocked until it reaches general availability. See R10.
- **F4.** Android Automotive OS apps run in the car's own system, not on the phone. That matches the "embedded in a vehicle" ban, so yabrp does not target them.
- **F5.** Routes API billing: "Essentials: Billed for requests that use only basic features with a maximum of 10 intermediate waypoints. Pro: Billed for requests that use an advanced feature, such as the TRAFFIC_AWARE or TRAFFIC_AWARE_OPTIMAL route modifiers." Maximum 25 intermediate waypoints per request. ([Routes usage and billing](https://developers.google.com/maps/documentation/routes/usage-and-billing), re-checked.) Traffic-aware plans use the Pro SKU.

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

### 3.4 Other sources

- Open-Meteo free API is for non-commercial use with "Less than 10'000 API calls per day, 5'000 per hour and 600 per minute" ([terms](https://open-meteo.com/en/terms), re-checked). Data is CC BY 4.0 (earlier research).
- **F8.** open-ev-data v1.24.0 is the latest release (re-checked). Its source tree has Volkswagen ID models but no e-Golf. The first car needs a hand-made profile.
- **F9.** ABRP's charge-stop help page now lists three settings: Optimal, Fewer, Fewest ([charge stops](https://abrp.featurebase.app/help/articles/4023913-charge-stops), re-checked). The brief said five. yabrp copies the current three.
- ABRP reference consumption is "measured at a constant speed of 110 km/h (or 65 mph) in near-perfect conditions" and the planner adds elevation, temperature and speed on top ([reference consumption](https://abrp.featurebase.app/help/articles/3305478-reference-consumption), re-checked).
- ABRP's planning API returns `invalid` plans with the failing leg marked, so the user sees where the trip breaks ([Iternio planning API](https://documenter.getpostman.com/view/7396339/SWTK3YsN), re-checked). yabrp copies that idea.

## 4. Features against ABRP

ABRP's [premium page](https://abetterrouteplanner.com/premium) lists the features below. It does not say plainly which are premium-only. From its layout I read these as premium: live traffic, weather, live availability in plans, advanced charger filters, Android Auto, CarPlay, speed cameras, multiple vehicles, vehicle sharing, drive and charge history. Its header also names premium vehicle live data.

| ABRP feature | yabrp | Reason |
|---|---|---|
| Route with charge stops | v1 | The core. |
| Routing preferences: min arrival %, max charge %, charge-stop setting, speed, avoid tolls, highways, ferries | v1 | Planner inputs. Avoid options are Routes API modifiers. |
| Reference consumption, default per model | v1 | Model input. |
| Adaptive consumption from real driving | S6 | Needs live data first. |
| 1,400+ data-driven models | Not planned | No source. open-ev-data gives specs without charge curves. yabrp learns from the owner's own car instead. |
| Save plans | v1 | Inputs stored. Results follow Google caching limits, see section 9. |
| Share plans with family | Later | Users on the same server can share. Public links need care with location. |
| Vehicle live data | S5 | e-Golf via OBD dongle, other cars via HTTP endpoint. |
| Automatic route adaptation | S5 | Replan on battery drift or leaving the route. |
| Turn-by-turn on the phone | Not v1, maybe never | Terms forbid building it from Routes data. The Navigation SDK has a Pre-GA ban in vehicles and likely costs, see R10. Google Maps does it now. |
| Android Automotive app | Not planned | Embedded-vehicle ban, F4. |
| Charger search and filters: network, plug, power | v1, basic | From open charger data. |
| Live charger availability | Later | NOBIL for Norway and Sweden, OCPI feeds where licensed. Patchy elsewhere. |
| Charger details, photos, prices, amenities | Partial | Whatever Open Charge Map has. No photos or prices at first. |
| Community ratings, trailer-friendly, dog-friendly | Not planned | No open data source. |
| Live traffic | v1 | Routes API traffic-aware routing, Pro SKU. Traffic layer on the map. |
| Weather | v1 | Open-Meteo, no key, one call per plan. |
| Live availability inside plans | Later | Depends on the availability sources above. |
| Android Auto | v1, partial | Plan, battery and hand-off to Google Maps. Built-in navigation later, see R10. |
| CarPlay, Apple Watch | Not planned | No iOS app. |
| Speed cameras | Not planned | Data licences unclear, and legality differs by country. |
| Multiple vehicles | v1 | Cheap to add. |
| Share vehicle with family | Later | Same-server users only. |
| Drive and charge history | S6 | Comes from live data. |
| Web planner | Later | Costs Dynamic Maps calls on the self-hoster's key. Phone and car come first. See Q3. |
| Ferries and car trains | Later | Needs special handling of legs with no driving energy. |

Honest gaps at v1: no live charger status, no measured charge curves, no turn-by-turn, no ratings, one car with live data.

## 5. What the user sees

### 5.1 First-time setup, self-hoster

Detailed steps are in section 6.2. In short:

1. Create a Google Cloud project, enable 3 APIs, make one server key, set daily quotas.
2. Put the key in `.env` and run `docker compose up -d`.
3. Open the setup link that the log prints. Create the admin account.
4. The setup page checks the key and starts the charger import.

```
yabrp setup                                     server v0.3.0
--------------------------------------------------------------
Admin account            [ admin       ] [ ******** ]  [Create]

Google server key
  Routes API             OK
  Elevation API          FAILED  "API not enabled in this project"
                         -> Enable it: Cloud console > APIs > Elevation API
  Places API (New)       OK
Monthly guard            Routes 0 / 5000   Elevation 0 / 5000

Charger data
  Open Charge Map        importing DE, FR ... 41%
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

- Search runs on its own full-screen list with no map. Only the chosen place_id and lat/lng go on to the map screen, labelled with the text the user typed or edited (P42: keeps Places names away from the map, 3.1).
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

What Google Maps sends is undocumented. The spike (I1) records real examples. See R3.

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

1. The driver taps "Start drive" on the phone or opens yabrp in the car. This starts an active trip on the server and on the phone. The phone keeps the active plan locally until the trip ends, so the car screen works without signal. It deletes the plan after 30 days at the latest.
2. yabrp shows predicted and live battery %.
3. If the next stop now looks unreachable with margin, yabrp shows "Arrive Charger A at 6%, below your 10%. Replan?" and replans after one tap. Automatic replans stay off in v1 (P2: avoids surprise Google calls and surprise screen changes while driving).

## 6. Self-hosting

### 6.1 What runs

One container: `yabrp`, from `ghcr.io/<owner>/yabrp` (P3: GitHub's registry fits a GitHub project and is free for public images). Images for amd64 and arm64, so it runs on a Raspberry Pi 4 or 5.

Inside it: the API server, the planner, the admin pages, the charger importer on a timer, and SQLite in `/data`.

No database container, no Redis, no queue (P4: one household has one writer; SQLite with a nightly snapshot covers it).

An optional second container, Caddy, is only for self-hosters who choose recipe A for HTTPS (6.4). It is in the same compose file behind a profile.

### 6.2 Steps for a new self-hoster

You need a machine with Docker and about 1 GB of free RAM (P5: estimate for a JVM server with SQLite; measure in I7), and a Google account with billing enabled.

1. Google Cloud console:
   1. Create a project `yabrp`.
   2. Enable **Routes API**, **Elevation API** and **Places API (New)**.
   3. Create an API key. Restrict it to those three APIs. If your server has a fixed public IP, restrict it to that IP too.
   4. Under Quotas, set a daily cap: Routes 200 a day, Elevation 200 a day, Places 100 a day (P6: well under the reported 5,000 free a month and enough for heavy days).
   5. Set a budget alert at 1 USD.
2. Optional: register at Open Charge Map and copy your API key (whether it is required is unconfirmed, R11).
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
4. Open the setup link in a browser on your network. It works once. Create the admin account.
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
    ports: ["8080:8080"]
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

### 6.4 HTTPS and access from outside the home

The phone must reach the server from mobile data while driving. The app refuses plain `http://` except to private LAN addresses (P11: tokens and locations must not cross the internet unencrypted).

Two recipes in the guide (P12: these cover most self-hosters with the least moving parts; anything else that terminates TLS also works):

- **A. Public domain with Caddy.** Point a domain at your home IP, forward ports 80 and 443, run `docker compose --profile caddy up -d`. Caddy gets a Let's Encrypt certificate itself. Exposes yabrp to the internet, so section 10 applies in full.
- **B. Tailscale.** Install Tailscale on the server and the phone. Use `tailscale serve` for HTTPS. No open ports. The phone needs the Tailscale VPN on while driving.

Which one the guide leads with is Q2.

### 6.5 Charger data refresh

- First import at setup for the countries in `YABRP_CHARGER_COUNTRIES`.
- Then daily at 03:00 local time, fetching only changes since the last run if the source supports it (Open Charge Map's change filter is unverified, R11).
- The admin page shows source, row count, last success and last error. A metric exposes data age (section 12).
- Sources at v1: Open Charge Map only (P13: one global source is enough to plan anywhere; NOBIL and others come with live availability in a later issue).
- If an import fails, yabrp keeps the old data and shows "Charger data is 4 days old".

### 6.6 Keys and how the user learns a key is wrong

| Key | Where | Who pays | Reaches the app? |
|---|---|---|---|
| Google server key: Routes, Elevation, Places | `.env` on the server | Self-hoster | Never |
| Google Android map key | Built into the Play app, restricted to the app's package and signing certificate | Owner (D6), display is free per the reported price list | Yes, by design |
| Open Charge Map key | `.env`, optional | Free | Never |
| NOBIL key, later | `.env` | Free | Never |

- At startup and every 6 hours, the server makes one cheap call per Google API and records the result: OK, key invalid, API not enabled, billing disabled, quota exceeded, IP not allowed.
- The admin page shows each result with a fix line.
- The app's server status screen shows a plain summary. A failed plan names the exact cause.
- Startup logs never print key values. A test checks this (section 13).

### 6.7 Spending guard

The server counts calls per Google API per calendar month in SQLite. Defaults equal the reported free monthly amount: Routes 5,000, Elevation 5,000. Places has its own setting. When a count reaches its limit, planning stops with "Monthly Google limit reached on this server" (P14: a hard stop beats a surprise bill; the admin can raise it).

Each user also has a rate limit of 30 plans an hour (P15: stops a stolen account from burning the free tier).

The Google Cloud quotas from step 1.4 are the real backstop. The guard is the readable one.

## 7. Architecture

### 7.1 Parts

```
 Phone (Play app)                         Self-hoster's server (1 container)
 +------------------------+   HTTPS JSON  +------------------------------+
 | Compose UI + Maps SDK  | <-----------> | Ktor API  /api/v1            |
 | Car App Library screen |               | Planner                      |
 | Share-in parser        |               | Google client + guard        |---> Routes, Elevation,
 | Live data: dongle, GPS |               | Weather client               |     Places (server key)
 +-----------+------------+               | Charger importer             |---> Open-Meteo
             |                            | Admin pages (HTML)           |---> Open Charge Map
             | Bluetooth                  | SQLite /data                 |
     OBD dongle in car                    +--------------^---------------+
                                                         | HTTP telemetry
                                                 other tools, e.g. bridges
```

The phone talks only to its own yabrp server and to Google's map tiles through the Maps SDK. It never calls Routes, Elevation or Places itself.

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
- `POST /places/search` and `POST /places/resolve`: server-side Places calls, return only place_id and lat/lng plus the text the user typed
- `POST /telemetry`: live samples, device token
- `POST /telemetry/abrp`: later, accepts ABRP's telemetry payload (I19)

The plan response looks like ABRP's `plan` output: steps with arrival %, departure %, charge time, drive time, distance, `is_valid_step`, and a path with SoC along it (P23: a proven shape, and the old prototype used it).

### 7.4 Map key on the phone

D6 says the owner probably owns the app's map key. The docs show the key in the manifest at build time only. Setting it at runtime is unproven. I1 tests it.

- If runtime keys work: still ship the owner's key as default. Optionally let a self-hoster's server hand out its own Android key later.
- If not: the owner's key stays in the build, restricted to package name and Play signing certificate. Map display is free on the reported price list, so the cost to the owner is 0.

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

- `v` is the segment speed from Routes, capped by max speed and scaled by the speed factor. `v_air` adds the head wind from weather.
- `CdA` and `Crr` are fitted so that flat, 20 °C, no wind, 110 km/h gives exactly the reference consumption. A default 60/40 split between air and rolling loss at 110 km/h sets the second degree of freedom (P25: a physical model needs few inputs and extrapolates to other speeds better than a lookup table; the split is a tunable guess until data exists).
- `P_aux(T)` is heating or cooling power from a small temperature table per vehicle.
- `eta_drive`, `eta_regen`, `f_rain`, the aux table and the split live in the vehicle profile file, so S6 can fit them.
- Battery health % scales usable kWh.

### 8.3 Charge curve

- A curve is a list of (battery %, kW) points.
- Default when nothing is measured: flat at peak DC kW up to 50%, then a straight line down to 30% of peak at 100% (P26: a common shape for older 400 V cars; replaced by learned data in S6).
- Charge time between two % values = sum over 1% steps of energy / min(curve kW, charger kW, plug limit), divided by a charging efficiency of 0.92 (P27: typical DC loss; tunable).
- AC charging at destinations uses a flat line at min(car AC kW, charger kW).
- Cold battery slowdown: later, once there is data.

e-Golf 2019 profile: hand-made file `vehicles/vw-e-golf-2019.json` in the repo (F8). Values for usable kWh, peak DC kW, curve shape and reference consumption must come from the owner's documents and car, then from learned data. This design does not state numbers for them.

### 8.4 Stop selection

1. **Base route.** One Routes call from origin to destination through the user's stops, traffic-aware (Pro SKU, F5). Returns polyline, per-step distance and duration, and traffic speed intervals.
2. **Elevation.** Elevation API with path sampling along the polyline, up to 512 samples per call, one call per 400 km or so. Kept in memory only (F1).
3. **Weather.** One Open-Meteo call with up to 20 points along the route at the forecast hour of passing.
4. **Energy profile.** Run the model over the whole route. Gives battery % along the route with no charging.
5. **Candidates.** Query SQLite for chargers within 5 km of the polyline that pass the filters (P28: 5 km keeps detours short and the candidate list small; configurable). For each, record distance along the route and straight-line offset.
6. **Detour estimate, no Google calls.** Extra distance = 2 × offset × 1.4. Extra time at 50 km/h (P29: cheap estimate; step 8 checks the chosen ones with real routing).
7. **Search.** A shortest-time search over states (charger, arrival % in 1% steps). From each state, try departure % values in 5% steps up to max charge, and every later candidate that can be reached above the minimum arrival %. Cost = drive time + detour time + charge time + overhead + setting penalty. Network preferences multiply charge time, as ABRP does. Setting penalty per stop: Optimal 0, Fewer 15 min, Fewest 45 min (P30: ABRP's three settings as a per-stop cost; tunable). Locked stops are forced.
8. **Verify.** One Routes call through the chosen chargers as intermediate waypoints, at most 25 (F5). Recompute energy with the real detours. If a leg now fails or any arrival drops more than 3 points below estimate, mark that charger as bad, search again, verify again. At most 2 retries.
9. **Alternatives.** The search keeps the best 3 solutions that differ in at least one stop. Their numbers use estimated detours and say so. Choosing one triggers its verify call.
10. **Swap options** in stop editing come from step 7 states, no calls.

### 8.5 Google calls per plan

| Call | Count |
|---|---|
| Routes, base | 1 |
| Elevation | 1 to 3 |
| Routes, verify | 1, plus up to 2 retries |
| Places, only when searching | 1 per search |

Typical plan: 3 to 5 calls. 30 trips a month with a plan and 2 replans each is about 270 to 450 calls a month, under the reported 5,000 free (prices as reported on 2026-12-16, not re-checked).

The server holds an active trip in memory: route geometry, elevation, weather and the search state. A server restart drops it, and the next replan starts from step 1. Replans reuse the route geometry held for the active trip. If the driver is still on the route, a replan runs steps 4 to 9 from the current position with zero base calls and one verify call. Elevation for the active trip stays in memory for the trip's length and is never written to disk. Whether in-memory reuse for a few hours counts as caching under F1 is part of R4.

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

All in SQLite in `/data` on the self-hoster's server. Nothing goes to the project or the owner.

| Data | Contents | Kept | Notes |
|---|---|---|---|
| Users, devices | Name, password hash, hashed device tokens | Until deleted | |
| Vehicles | Catalogue from open-ev-data plus hand-made profiles. User vehicles with learned values | Until deleted | |
| Plan inputs | Stops with user coordinates, place_id, labels, preferences, locked stops | Until the user deletes | User data. place_id has no limit |
| Plan results | Polyline, Google durations and distances, our computed numbers | 30 days, then deleted | Routes lat/lng limit is 30 days. Opening an older plan replans it |
| Plan traces | See section 12 | 30 days for parts with Google content. The rest, 1 year | P32: keeps traceability within the terms |
| Elevation | Never on disk | Memory during a plan or active trip | F1 |
| Chargers | Source, source ID, licence, attribution, position, plugs, power, network, updated time | Replaced on import | |
| Telemetry samples | Time, battery %, position, speed, power, source | 30 days, configurable | P33: long enough to learn, short enough to limit exposure |
| Trip and charge summaries | Distance, energy, start and end %, curve points, no route trace | Until deleted | Feeds S6 learning without keeping where you drove |
| Google usage counts | Per API per month | 2 years | Spending guard |

Users can delete their own plans, trips and telemetry in the app. Deleting a user deletes all their rows.

### 9.2 Licences and attribution

| Source | Licence | What yabrp does |
|---|---|---|
| Google Maps SDK, Routes, Elevation, Places | Google terms | SDK shows Google's attribution. No Google step text or Places details on our map |
| Open Charge Map | Own contributions CC BY 4.0. Imported data keeps its provider's licence | Show "Open Charge Map" and the data provider for each charger in the details sheet |
| NOBIL, later | CC BY 4.0 | Same, attribution in charger details |
| OpenStreetMap, later if used | ODbL | Attribution. Data stays on the self-hoster's server. No dumps in the repo |
| Greek official registry | Licence not found | Not used until a licence is found |
| open-ev-data | CDLA-Permissive-2.0 | Bundle the derived catalogue with the licence text and a notice |
| Open-Meteo | Data CC BY 4.0, free API non-commercial | Attribution in plan details. yabrp is non-commercial |

An "About and data sources" screen in the app and on the admin page lists all of them.

## 10. Accounts, access and security

### 10.1 Accounts

- Users and an admin role. The first user, created through the one-time setup link, is admin.
- New users join with an invite code from the admin page, as a QR code holding server address and code. Codes expire after 7 days and work once.
- Login gives a device token: 256 random bits, stored hashed on the server, stored by the app in encrypted storage backed by Android Keystore. Tokens do not expire on their own. Users and the admin can revoke them (P34: a car app must not ask for a password while driving).
- The admin sees usage counts per user, not other users' trips (P35: household privacy; whoever runs the server can still read the database, and the guide says so).

### 10.2 Exposed to the internet

- HTTPS only, outside the LAN (6.4).
- Login rate limit: 5 failures per 15 minutes per username and per IP, then a delay.
- Admin pages use a session cookie with `SameSite=Strict`, `Secure`, `HttpOnly`, and CSRF tokens on forms.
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
| OBD dongle (Vgate vLinker MC+) | Car -> Bluetooth -> phone -> server | S5 |
| HTTP endpoint for other tools | Tool -> `POST /api/v1/telemetry` | S5 |
| ABRP-format endpoint | Tool -> `POST /api/v1/telemetry/abrp` | S5, untested |
| Typed by the user | Phone | v1 |

### 11.2 Data boundary

Every source produces the same sample. Protocol details stay inside the dongle reader.

```
LiveSample {
  time            UTC timestamp, required
  socPercent      battery % as the dashboard shows it, required
  source          "obd" | "http" | "abrp" | "manual"
  vehicleId       required
  lat, lon        optional, from phone GPS for the dongle
  speedKmh        optional
  powerKw         optional, negative while charging
  batteryTempC    optional
  odometerKm      optional
  isCharging      optional
}
```

Pending, from the protocol research running now: how the e-Golf 2019 exposes battery %, whether it gives dashboard % or raw battery % or both, and which of power, temperature and odometer are readable. If only raw % is readable, the reader converts it to dashboard % inside the reader, so the boundary does not change.

### 11.3 On the phone

- The dongle reader runs as a foreground service with a visible notification while a drive is active or Android Auto is connected. It polls every 10 seconds (P38: often enough for the car screen, light on the dongle; tune after the protocol research).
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
- The reader tries to reconnect every 30 seconds. Nothing blocks the plan or the car screen.
- After 10 minutes without data, the phone shows one notification, not repeated.

## 12. Logs, metrics and health

### 12.1 Every plan is traceable

Each plan and replan gets a time-ordered ID (ULID). The app shows it in plan details. The server stores a trace:

- Inputs, including start % and its source.
- Server version and git commit, planner settings, vehicle profile version.
- Charger data import time per source.
- Each external call: API, SKU class, HTTP status, latency, whether it counted against the guard. Never the key.
- Candidate count, search time, chosen stops, best 3 alternatives with their costs, verify results and retries.
- Final status and reason.

The admin page lists traces and shows one per page. "Download trace" gives JSON. Google content in traces follows the 30-day rule (9.1).

### 12.2 Logs

JSON lines to stdout, one per request and one per plan, each with the plan ID when there is one. Levels: info by default. Logs carry no coordinates at info level (P40: logs often end up in places with weaker protection than the database).

### 12.3 Metrics

On the private metrics port:

- `yabrp_plans_total{status}`, `yabrp_plan_duration_seconds`
- `yabrp_google_calls_total{api,sku,result}`, `yabrp_google_guard_remaining{api}`
- `yabrp_charger_data_age_seconds{source}`, `yabrp_chargers{source}`
- `yabrp_telemetry_samples_total{source}`, `yabrp_live_sessions`
- `yabrp_arrival_error_points` histogram, from real trips

### 12.4 Health

- `/healthz`: the process is up.
- `/readyz`: the database is writable and migrations are done.
- `/api/v1/status`: key checks, data age, guard use. The app and the admin page both read it.

## 13. Testing

### 13.1 What agents can test without a car, phone or Google key

- Planner, model and search: plain JVM unit tests.
- Server end to end: `YABRP_GOOGLE_FAKE=1` makes the server answer Routes, Elevation and Places from synthetic fixtures. Fixtures are made-up lines with made-up elevation, generated by a script in the repo. Real Google responses never go into the repo (caching terms). Open-Meteo and Open Charge Map get the same fake mode.
- Golden plans in CI (8.7).
- Security tests: key never in output, auth required where it should be, rate limits.
- Android: JVM unit tests for view models and the share parser. Car screens with `androidx.car.app:app-testing`, which runs screens without a car host. Compose UI tests on an emulator if a runner can host one. Heavy builds go to the offload runners.
- Dongle reader: parser tests against recorded responses from the owner's car. Recordings must not contain positions.
- Share-in parser: tests built from the examples I1 records, with public places, not anyone's home.

### 13.2 What only the owner can test

- Android Auto in the real car, installed from Play internal testing.
- The dongle with the car.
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
| R4 | Reading of Google terms is wrong: durations next to the map, Places suggestions in a map-free list, in-memory elevation reuse, stored derived numbers, Android Auto as "embedded" | Change what is stored or shown | Owner reads the quoted clauses. If unsure, ask Google Maps Platform support in writing |
| R5 | Play rejects the foreground service or location declarations for the dongle reader | Live data only while the app is open | Submit to closed testing with declarations before S5 ends |
| R6 | Car review rejects the app, or needs more than a demo login | Public release slips. Internal testing still works | Submit a closed testing build early in S7 |
| R7 | e-Golf battery % cannot be read reliably over the dongle | Live data for e-Golf drops to typed values. HTTP endpoint still works | Bench test: read % 10 times at 3 charge levels, compare with dashboard (pending protocol research) |
| R8 | Planner with estimated curve and hand-made profile is too far off | More weight on S6 learning before trusting plans | 5 real trips, arrival error per stop (8.7) |
| R9 | Calls per plan or Pro SKU price make households pay | Cut traffic-aware calls, or make traffic optional | Read call counts from traces after 2 weeks of use. Re-check the price list |
| R10 | Built-in navigation never becomes possible or affordable: Nav SDK Pre-GA in vehicles (F3), and its cost would fall on the app's key | Hand-off to Google Maps stays permanent | Re-check when Nav SDK for Android Auto reaches GA. Check Nav SDK pricing then |
| R11 | Open Charge Map needs a key, rate-limits imports, or has poor coverage in target countries | Add NOBIL or OSM earlier | I4: full import for 3 countries, count chargers, compare with what the owner knows |
| R12 | Self-hosters cannot get HTTPS working | Self-hosting fails anti-goal 1 | Someone who has not seen the project follows the guide on a clean machine |
| R13 | New personal Play account needs 12 testers for 14 days | Production release waits | Only matters for S7. Internal testing does not need it |

## 15. Delivery

### 15.1 Stages

Each stage is useful on its own.

| Stage | Result | Issues |
|---|---|---|
| S0 | Risks R1 to R3 settled | I1 |
| S1 | A plan from `curl` against a server with fake or real Google | I2, I3, I4, I5, I6, I9 |
| S2 | A self-hosted server with setup, admin, users, metrics | I7, I8, I17 |
| S3 | Plans on the phone, share-in, open in Google Maps | I10, I11, I12 |
| S4 | Plan and battery in Android Auto, hand-off to Google Maps | I13 |
| S5 | Live battery from the dongle and from HTTP, correction and replan prompts | I14, I15, I16, I19 |
| S6 | Learned consumption and charge curve, trip history | I18 |
| S7 | Public Play release | I20 |
| Later | NOBIL and live availability, web planner, ferries, built-in navigation | I21, I22, more |

### 15.2 Proposed issues

| Issue | Title | Depends on | Owner action |
|---|---|---|---|
| I1 | Spike, throwaway: car map, runtime map key, Google Maps share | none | Yes: Play internal track, car test, share tests |
| I2 | Gradle project with `shared`, `server`, `android`, CI, licence notices | design approval | |
| I3 | Planner core: model, charge time, search, golden tests, no I/O | I2 | |
| I4 | Charger import from Open Charge Map into SQLite with corridor query | I2 | |
| I5 | Google and weather clients with fake mode, call counting, guard, key checks | I2 | |
| I6 | Plan API with traces, wiring I3, I4, I5 | I3, I4, I5 | |
| I7 | Container image, compose, setup link, admin pages, migrations, backups, self-hosting guide | I2 | |
| I8 | Accounts, invites with QR, device tokens, rate limits, security tests | I2 | |
| I9 | Vehicle catalogue from open-ev-data, e-Golf 2019 profile, user vehicles | I2 | Yes: e-Golf values |
| I10 | Android app shell: connect by QR, login, consent, pick car, server status | I8, I1 | |
| I11 | Phone plan screen: map, stops, edit, alternatives, open in Google Maps | I6, I10 | |
| I12 | Share-in from Google Maps | I1, I10 | Yes: phone test |
| I13 | Android Auto car screen and next-charger hand-off | I11, I1 | Yes: car test |
| I14 | Telemetry endpoint, device tokens for tools, retention | I8 | |
| I15 | Dongle reader for e-Golf 2019 | I10, protocol research | Yes: car test |
| I16 | Live correction and replan prompts | I6, I13, I14 | Yes: drive test |
| I17 | Metrics, health checks, trace viewer | I6, I7 | |
| I18 | Learning: consumption, charge curve, trip history | I14, I16 | Yes: drives |
| I19 | ABRP-format telemetry endpoint | I14 | Needs someone with a supported bridge |
| I20 | Public release: privacy policy, demo server, reviewer login, closed then production testing | I13, I16 | Yes: Play Console |
| I21 | NOBIL source and live availability | I4 | Yes: request NOBIL key |
| I22 | Web planner | I6, I8 | |

Each issue gets one agent thread (D8). Each issue states its acceptance checks, the test command an agent runs, and the owner's checklist if it needs one.

I1 acceptance checks:

1. A hello-world POI car app with `MAP_TEMPLATES` draws a Maps SDK map in `MapWithContentTemplate` with one polyline and 3 markers. It installs from the Play internal test track and runs in the owner's car and in the Desktop Head Unit. Settles R1.
2. Every documented way to set the Maps API key at runtime is tried. The result is "works" with the method, or "not supported". Settles R2.
3. Five Google Maps shares go into the app: one place, a dropped pin, directions with no stops, directions with 3 stops, a saved list. The app logs the received text and the expanded URL. Use public landmarks only. Settles R3.
4. A car-screen button sends one destination to Google Maps with `ACTION_NAVIGATE` and Google Maps starts guidance.

### 15.3 What runs in parallel

- I1 runs alongside all of S1 and S2. It needs the owner, not the server.
- After I2: I3, I4, I5, I7, I8 and I9 touch different modules and can run in parallel, one agent each.
- I10 can start once I8's API types exist, in parallel with I6.
- I14 can run in parallel with all of S3 and S4.
- I15 waits for the protocol research, not for S3 to finish.

I1 is throwaway. Its code lives on a branch that is never merged. Its findings go into `docs/spikes/2026-xx-car-map-key-share.md` without personal places.

## 16. Project licence

- The repo has an MIT licence (`LICENSE`). Keep it (P41: permissive, matches the existing file, lets anyone self-host or fork).
- open-ev-data (CDLA-Permissive-2.0) may be bundled with its licence text and a notice.
- EVMap is MIT. Code taken from it keeps its copyright notice in a `NOTICE` file.
- evnav has no licence. Read it for ideas only. Copy nothing.
- Pumperly is AGPL-3.0. Do not copy its code into this MIT project.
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
| P2 | No automatic replans in v1, prompt only |
| P3 | Image on ghcr.io |
| P4 | One container, SQLite, no other services |
| P5 | About 1 GB RAM needed, to measure |
| P6 | Daily Google quotas in the guide: 200, 200, 100 |
| P7 | No Helm chart |
| P8 | Major version image tag |
| P9 | Plain numbered SQL migrations |
| P10 | Nightly `VACUUM INTO`, keep 7 |
| P11 | App refuses `http://` outside the LAN |
| P12 | Two HTTPS recipes: Caddy or Tailscale |
| P13 | Open Charge Map only at v1 |
| P14 | Hard monthly Google guard |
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
| P26 | Default charge curve shape |
| P27 | Charging efficiency 0.92 |
| P28 | 5 km charger corridor |
| P29 | Detour estimate 2 x offset x 1.4 at 50 km/h |
| P30 | Per-stop penalties 0, 15, 45 min |
| P31 | Accuracy target within 5 points |
| P32 | Trace retention 30 days and 1 year |
| P33 | Telemetry 30 days |
| P34 | Device tokens without expiry, revocable |
| P35 | Admin cannot see other users' trips in the UI |
| P36 | Metrics on a private port |
| P37 | No third-party crash or analytics SDK |
| P38 | Dongle poll every 10 s |
| P39 | Trip correction over 20 km |
| P40 | No coordinates in info logs |
| P41 | Keep MIT |
| P42 | Places search on a map-free screen |
| P43 | English only at v1 |

## 19. Open questions for the owner

Ordered by how much the answer changes what gets built.

- **Q1.** Who uses one server: one household, or also friends? Friends change the security model, per-user quotas, and whether the admin may see usage.
- **Q2.** Which remote access recipe should the guide lead with, Caddy with a domain or Tailscale? It sets the default compose file and the first page of the guide.
- **Q3.** Is a web planner needed before the public release? ABRP has one for free. Adding it moves I22 into S3 and adds Dynamic Maps calls on the self-hoster's key.
- **Q4.** Play developer account: personal or organisation, and what app ID? The app ID can never change after release. A personal account brings the 12-tester rule.
- **Q5.** Which countries must charger data cover first? It decides whether NOBIL moves up from "later".
- **Q6.** Built-in navigation would likely bill the app's key, which is yours, for every user. Do you still want it on the roadmap, or should hand-off to Google Maps be permanent?
