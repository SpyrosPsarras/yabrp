# Development

## Who owns which package

Each issue works in its own package, with tests in the same package under `src/test/kotlin` and test files in `src/test/resources/<area>/`.

| Issue | Server package | API types | Migration |
|---|---|---|---|
| I3 planner core | `yabrp.server.planner` | `yabrp.shared.planner` | none |
| I4 charger import | `yabrp.server.chargers` | `yabrp.shared.chargers` | `0003_chargers.sql` |
| I5 Google and weather clients | `yabrp.server.google`, `yabrp.server.weather` | none | `0004_google_usage.sql` |
| I6 server API and plans | `yabrp.server.api`, `yabrp.server.plans` | `yabrp.shared.api` | `0005_charger_import.sql` |
| I16 live correction, I14 telemetry | `yabrp.server.plans` | `yabrp.shared.live`, `yabrp.shared.api` (`Live.kt`) | none |
| I8 access code | `yabrp.server` (`AccessCode.kt`) | none | none, `0001_accounts.sql` stays empty |
| I9 vehicles | `yabrp.server.vehicles` | `yabrp.shared.vehicles` | `0002_vehicles.sql` |
| I30 shared data server | `yabrp.server.dataserver` and `yabrp.server.files`, and the download in `yabrp.server.chargers` and `yabrp.server.structures` | none | none |
| I21 free plugs | `yabrp.server.plugs` | `yabrp.shared.plan` (`PlugsNow`) | `0010_plug_ids.sql` |

Files that several issues touch:

- `server/.../Application.kt`. Write `fun Route.<area>Routes(...)` in your package and call it under your comment.
- `server/build.gradle.kts`. The Ktor client, Ktor auth and Bouncy Castle are already there.

## Database

`Database.transaction { connection -> ... }` in `yabrp.server.db` runs plain SQL. It commits when the block returns and rolls back when it throws. It blocks, so call it on `Dispatchers.IO` from a route. Tests use a `Database` on a file in a `@TempDir`, after `migrate()`.

Migrations are SQL files in `server/src/main/resources/migrations`. `Migrations.kt` lists them in order, and the position is the version in `PRAGMA user_version`.

1. Issues I3, I4, I5, I8 and I9 fill only their reserved file. They do not add files.
2. Later issues take the next number and append the file to the list. If two branches do that, Git reports a conflict in the list. The second one to merge renumbers its file.
3. Until the first release a reserved file may still change. The server does not run a file twice, so delete your local `yabrp.db` after such a change.
4. After the first release, never edit a migration. Add a new one.

A script can hold several statements. It runs inside a transaction, so do not write `BEGIN` or `COMMIT`.

The Google cache (`google-cache.db`, design 9.1) does not use these migrations. I6 drops and recreates it.

## Tests of the app

GitHub's machines are slower than most, so no test of the app may wait for a time. `MainThread.kt` has what a test needs instead: `Calls` knows how many answers of a server are on their way, and `MainThread` is the one queue that the app has too. With Robolectric, `wait()` of `DrivingTest.kt` lets every answer arrive before it moves the clock of the test. Where the order matters, the small server of the test holds its answer until the test lets it go.

### A slow mobile network

`Line` in `android/src/test/.../slow` is a proxy on localhost that behaves like a mobile network: both ways limited, the round trips of TCP and TLS, lost segments sent again, gaps without a signal, and a change of network in the middle of an answer. All connections share one queue each way, so map tiles and a plan take the line from each other. It does not slow down after a loss as TCP does, so real answers on a weak line can be a bit slower.

| Network | Down | Up | Round trip | Lost |
|---|---|---|---|---|
| N0 fast | 50 Mbit/s | 20 Mbit/s | 20 ms | 0 |
| N1 good 3G | 3 Mbit/s | 1 Mbit/s | 100 ms | 0 |
| N2 plain 3G | 384 kbit/s | 128 kbit/s | 200 ms | 1% |
| N3 weak | 100 kbit/s | 50 kbit/s | 500 ms | 3% |
| N4 gaps | N2 with 20 to 120 s without anything | | | |
| N5 change | another network in the middle of an answer | | | |

`SlowNetworkTest` runs in CI: the order of answers on a slow line, and a change of network. `SlowNetworkMeasure` measures each call of the app against a server with the made-up world, on each network, and writes `build/slow-network.md`. It takes about 40 minutes:

```sh
touch build/slow-measure.on
./gradlew :server:installDist :android:testDebugUnitTest --tests '*SlowNetworkMeasure*'
```

On the emulated phone `tools/emulator/slow-line.py` is the same line as a proxy for all its traffic, map tiles included: `adb shell settings put global http_proxy 10.0.2.2:<port>`. `adb emu network speed` does not slow this emulator down. Measure a download through the line before each run.

A call knows the network it began on. When Android says that the phone uses another one, `networkChanged` ends the calls of the old network at once, because their connection may never answer again, and the drive asks for its new road again.

What the app costs the battery and the mobile data of a phone, and how to measure it again: [measuring.md](measuring.md).

## Run a server for tests

```sh
scripts/dev-server        # builds, imports the chargers of Norway once (a trip loads other countries), starts on http://127.0.0.1:8080
scripts/dev-server stop
```

The database, the log and the answers of the test servers are in `~/.local/share/yabrp-dev`, or in `YABRP_DATA_DIR`. With `YABRP_SERVER_DIST` the script starts a server that is already built, for example one from another machine. The page at `/` plans a trip in the browser. Its files are in `server/src/main/resources/webpage`, and [ui.md](ui.md) says how it should look. Without `YABRP_SOURCES` the page asks for the access code.

| Variable | Effect |
|---|---|
| `YABRP_SOURCES` | `dev` uses the free public servers, also with a Google key. `fake` is a made-up world without a network. Without `YABRP_TOKEN` both answer only this machine and need no code. Empty is the normal server of [self-hosting.md](self-hosting.md) |
| `YABRP_TOKEN` | The access code, 12 characters or more. The server then listens on all addresses |
| `YABRP_METRICS_PORT` | A second port, only for `/metrics`. The image has it on 8081. Never publish it |
| `YABRP_PORT` | The port of the server, 8080 without it. A second server also needs its own `YABRP_DATA_DIR` |
| `YABRP_GOOGLE_ANDROID_KEY` | `/api/v1/status` gives it to the app |

The free servers have limits. The road server takes one request a second and 100 in 10 minutes. The weather counts 20 of 10,000 calls a day for each plan. Heights have no limit: they come from the Terrain Tiles on AWS Open Data, about 12 tiles and 1.5 MB for each 100 km of new road. The folder `terrain` keeps up to 500 MB of them, `dev-cache` keeps the roads. Delete a folder to ask again.

`GET /api/v1/plans/{id}/trace` tells why a plan came out as it did. The last 200 plans and traces are in the table `plan`, but not when Google gives the roads. What happened on the road is in memory only.

### The page in a browser

`webtest/` tests the page in Chromium, at a computer size and a phone size, each against its own server with `YABRP_SOURCES=fake`, a made-up access code, made-up chargers east of 9.6° (one of them without a known power) and made-up places beside some of them. The tests send drives and a charge through the API. The phone also gets twice the text, dark and light, and a test fails when a text is cut or a control has no name. It needs Node 24 and a built server, and no network: Leaflet comes from `node_modules`, the map pictures are empty, and a request to anywhere else fails the test, as does an error in the console. CI runs it in the job `web`, and keeps the pictures of each test.

```sh
./gradlew :server:installDist
cd webtest && npm ci && npx playwright install chromium && npx playwright test
```

`YABRP_SERVER_DIST` takes a server that is already built. The pictures are in `webtest/results`.

## The dongle

`yabrp.android.obd` reads an e-Golf 2019 through a Vgate vLinker MC+. `DongleReader` holds the safety rules of design 11.7. Nothing else may send a request to the car.

A DC charge is read only after a tap on Read, every 30 seconds, until the charge ends (design 11.7, rule 7). AC charging is not read. The switch "Read battery while charging" on the dongle's page changes that: DC every 30 seconds and AC every 60 seconds, without a tap, and no reminder to unplug the dongle. It is for a car without an active alarm, dongle always plugged in, no problem known (one car). It is off by default, `readWhileCharging` in `Dongle.kt` keeps it, and `DongleReader` applies it. The question, the switch and the charge line "72% · 38 kW · 18 min" of the charge page, the dongle's card and the notification are in `drive/ReadCharge.kt`.

A debug build has the page Dongle test in the settings. It connects, sends one check or reads one round, and gives text to copy. That text is a recording. To make it a test:

1. Save it as a file in `android/src/test/resources/obd/`. It has no position, address or vehicle number. The lines with `#` are notes, and one of them is the odometer. Remove it if the car should stay unknown.
2. Play it with `ReplayDongle`, as in `RecordingTest`.

The conversion to the battery % of the dashboard is two numbers in `EGolf.kt`, `DASHBOARD_FACTOR` and `DASHBOARD_OFFSET`.

A debug build has a fake dongle for the emulator: `FileDongle.kt` in `android/src/debug` answers as an ELM327 in an e-Golf, through the real `DongleReader`. It is the chosen dongle when the app finds `files/fake-dongle.txt` at its start. The last line of the file is the car now, for example `volts=13.5 mode=6 soc=40 voltage=360 current=-105`, so the walk `dongle` of `tools/walks` changes the car by writing it:

```sh
adb shell "run-as com.example.evplanner.temporary sh -c 'mkdir -p files && echo volts=13.5 mode=1 soc=60 > files/fake-dongle.txt'"
```

## Consumption and battery of the car

A plan counts with the profile of the car, or with the user's own numbers in `PlanRequest.car`: the consumption at a steady 110 km/h and the usable battery. `CarSettings` in `yabrp.shared.car` holds them with what the drives taught. The app and the web page share them through `GET` and `PUT /api/v1/vehicles/{id}/settings`, and the newest wins.

After a real drive the app compares the whole drive with its plan, at the real speed, with the hills and the heating.

| Rule | Number |
|---|---|
| A drive counts | from 20 km and 10 battery points, with a real forecast and a checked road. Never a demo |
| One drive | 8% doubt for wind nobody forecast, load and tyres, more with much heating or hills. It moves the number by its share of the doubt, at most 5% |
| Limits | 0.7 to 1.5 times the profile for learning, 0.6 to 1.7 for a number of the user |
| Never surer than | 4%, so that it follows winter tyres |
| Battery size | only from drives with the power of the dongle and at least 20 points, at most 3% a drive. Without power a small battery looks like a thirsty car, and the consumption takes it all |
| Manual | the number of the user stays. A trip still corrects itself |

`POST /api/v1/vehicles/{id}/shown` works out the number from the average on the display. A slow average has stops and short cold trips in it, which the model does not know, so it is unsure. The answer suggests a change only when it is 1.5 doubts away, and then a number between the two. 155 Wh/km without a speed gives 203 with a doubt of 37, so the 190 stays.

## Drives and charges on the server

`History.kt` in `yabrp.server.plans` keeps what the car told, without any position. It is in the database, so also in `yabrp backup`.

| Table | Holds | Kept |
|---|---|---|
| `sample` | Every live sample of `/telemetry`, `/abrp` and `/plans/{id}/live`: battery, power, speed, charging, battery temperature. One a minute, and each change of the charging or of a battery point | 30 days, at most 50,000 |
| `drive`, `drive_point` | Each drive of a plan and its replans: where on the road, the battery, what the plan in use expected there. A point each 500 m, battery point or 10 minutes | a year, at most 500 drives of 2,000 points |

`GET /api/v1/drives` lists them, `GET /api/v1/drives/{id}` gives the points, `DELETE /api/v1/drives/{id}` forgets one with its samples, `DELETE /api/v1/drives` forgets all drives and samples. The web page shows them under Settings, Your drives. The app keeps its own drives, and since this version also what the plan expected (`DrivePoint.expected`).

**The charge curve.** When a charge ends, `chargeSeen` compares the measured power with the curve of the profile, and `CarSettings.learnCharge` moves one factor on the power of the whole curve. The car tells power out of its battery, so the curve counts with its losses (0.92 for the e-Golf).

| Rule | Number |
|---|---|
| A charge counts | DC, at least 5 minutes and 3 battery points below 80%, at least 5 kW, no gap over 3 minutes, battery 15 °C or warmer when the car tells it |
| One charge | 10% doubt, for chargers that share their power. Kalman filter as for the consumption, never surer than 3% |
| Slower | at most 5% a charge |
| Faster | at most 2% a charge, and only when the charge before was faster too. One wrong value never makes the curve faster |
| Limits | 50 to 110% of the profile |

It learns for the car of the newest plan. The e-Golf over the dongle tells nothing while it charges unless the driver taps Read or turns on "Read battery while charging" (11.7). Until then only a car that sends power through `/telemetry` or `/abrp` teaches it. A real charge gave 3.18 kWh in the first 5 minutes from about 17%, at a 50 kW charger. Taken as energy into the battery, that is 1.04 times the e-Golf curve, so alone it changes nothing (`ChargeLessonsTest`).

**Replan by itself.** Settings, Routing, Replan while driving. Off by default. `LiveDrive.autoReplan` tells it, and the replan logic asks it.

## Cars

`yabrp.server.vehicles.catalogue` has the e-Golf, made by hand, and the cars of `vehicles/open-ev-data.json`. `tools/cars/build.py` makes that file from a release of [open-ev-data](https://github.com/open-ev-data/open-ev-data-dataset) (CDLA-Permissive-2.0) and prints what it left out. The dataset has cars from 2023 on, only what a maker publishes, and mistakes. So the script keeps the cars that are sold in Europe, gives them the European plugs, and leaves out cars without a WLTP range, a weight or fast charging, and those with an impossible range. The weights of Škoda and Jaguar are missing there and come from the open data of [RDW](https://opendata.rdw.nl/d/m9d7-ebf2), the Dutch vehicle register (CC0). The script stops when the ID of a car would disappear, because saved plans and settings use it.

Cars from before 2023 stand in `tools/cars/older.json`, typed by hand. `build.py` makes `vehicles/older-cars.json` of them. The rules:

- Battery, plugs and charging power come from a document of the maker, with a link for each number. Nothing comes from EV Database, ABRP or another site that forbids copying. A number that the maker does not give is in `estimates`, and `note` says why. A car without a battery number or a plug from its maker stays out.
- In doubt the usable battery is on the low side, because too much strands people. Fast charging is the standard power when the maker names it, else the highest that he names, with a `note`: too much only makes a planned stop too short, and yabrp corrects it with the values of the real charge. Where fast charging itself was an option, the version says "with CCS". An entry whose name changes gets its old `id`.
- Weight, WLTP range and WLTP consumption are the medians of the cars of that trade name in the open data of RDW, over the years in the entry.
- Battery ÷ range ÷ consumption must be 0.75 to 0.93, because the consumption is measured at the socket. A test checks it. It finds the battery of another version, but not always the whole battery in the place of the usable one, which is only 6 to 12% more. So read that in the document twice.

The WLTP range in open-ev-data is often the highest one of the maker, for the smallest wheels, and a plan with it promises too much. On 31 December 2026 each car was compared with the registered ones of the same version, battery and years at RDW. `tools/cars/rdw.json` has the median for the 28 cars that were more than 5% above it, and names the 62 of which fewer than 10 are registered. The details of a car show the range with the origin `rdw`, `open-ev-data` (compared) or `estimate` (nobody could compare it). After a new release compare again: by version and not only by battery and weight, because a BYD Dolphin Surf is no Dolphin.

`GET /api/v1/vehicles/{id}` lists every value with its origin: `specification`, `open-ev-data` (nobody has checked it), `rdw` (the Dutch vehicle register) or `estimate`. The consumption at 110 km/h is always an estimate:

1. The force in the WLTP test follows from the usable battery and the WLTP range.
2. Rolling follows from the weight. The rest is air, and at 110 km/h there is 2.03 times as much of it as in the test. Both numbers are set so that the e-Golf gets its 190 Wh/km.
3. The result stays between 1.30 and 1.45 times the WLTP consumption. The e-Golf has 1.37. Without the lower limit a streamlined car comes out too good.

The method knows one car only, the e-Golf. Every car that somebody has measured makes it better.

### Own cars

The user can make an own car, from a car of the catalogue or empty, in the vehicle settings of the app and the page. `POST /api/v1/vehicles` makes one from `CarNumbers`, `PUT` and `DELETE /api/v1/vehicles/{id}` change and delete it. They are in the table `own_car`, so the backup has them, and the catalogue lists them first with `own`. A number that differs from the start has the origin `own`. The rest comes from the start car, or is guessed as for the cars of open-ev-data. A saved plan keeps a copy of its car, so it still opens and replans after its car is deleted. Deleting a car also deletes its settings.

## Speed

100% in the setting Speed is the speed limit, and the energy counts with it on every piece of road.

- **OSRM.** The server drives at 80% of a limit, so yabrp divides by that and gets the limit of pieces of at least 150 m. Roads without a limit in OpenStreetMap have the server's own guess, for example 31 km/h on a street with houses. The delay of a turn costs time and no energy, because the server does not say how hard the car brakes.
- **Arrival.** Nobody drives at the limit all the way. The time has its own allowance: 6% more than at the limit, plus the turns. That is the 94% that yabrp used for both before.
- **Google.** Its times are those of the traffic, for whole steps. yabrp uses them for the time and the energy.
- **Motorways without a limit** count as 130 km/h, the recommended speed in Germany. An own maximum in the settings replaces that.
- **On the road** the tracker compares the real speed with the limit, not with the arrival time.

### The tip for a lower top speed

`Plan.slower` names a top speed of 120, 110, 100 or 90 km/h that makes the whole trip at least 5 minutes faster. Both must say so: the estimates, which see all speeds with the same chargers and roads, and a real plan at the best of these speeds. A replan has no tip.

Do not compare two finished plans to find a tip. On a long trip they can differ by 30 minutes because the planner found other chargers, not because of the speed. Hamburg to Munich takes 778 minutes at 130 km/h and 753 at 120, but with the same chargers the lower speed saves only 3 to 11.

## Live correction

`TripTracker` in `yabrp.shared.live` follows a trip. It has no network and no Android in it. The phone and the server run the same code: make one from the plan, give it every sample with `add`, read `status`. When a live reply holds a `profile`, give it to `use`.

`Plan.profile` splits the energy of each piece of road into air, rolling, hills and heating. The correction multiplies only air and rolling. A factor on the whole energy cannot work: over a pass, the climb and the descent almost cancel, and a ratio of two small numbers says nothing.

| Rule | Number |
|---|---|
| Compares the car with the model | every 700 m, the first time after 2.1 km |
| Trust | a Kalman filter: a battery value is right to 1.4 points, one comparison to 2, a car to 15% of the model. So early evidence moves the arrival little |
| Forgets old road | the consumption may drift 3% per 20 km |
| Limits of the driving factor | 0.7 to 1.6 |
| Speed | the mean against the plan, 0.65 to 1.25, weighed by the planned air drag, so a street says less than a motorway. The planned speed counts like 20 km at 90 km/h and fades over 20 km. Below 65% of the planned speed is a jam and does not count |
| Nothing learned | while charging, after 2 minutes within 100 m, off the route, in a gap over 5 minutes that is much longer than the drive |
| Wrong battery value | 5 points or more from the estimate. Three in a row that agree count as true. While the car charges or stands at its charge stop, two higher ones are enough, because reading can start late in a charge |
| Falls faster than the model | the forecast starts with at most 1.5 points more than the car says, by the higher one of its last two values. The comparisons need 700 m of road, and 2.1 km after a start, and a charger can be nearer. What the drive teaches does not change by this |
| Low warning | starts below the minimum + 3 points, when that is also 3 points below the plan, or below the minimum itself. The arrival must be lower than that by its own doubt, which shrinks as the trip goes on. Ends 2 points above the limit |
| Low on the way | the same for the lowest place before the stop, and it comes first: a good arrival after a pass says nothing about its top. Leaving the route does not end a low warning |
| Doubt | below the minimum it delays a warning by 0.05 points per km that is left, at least 0.5. That is a third of what slowing down from 110 to 80 km/h still saves |
| Late battery | the value of the car counts as 20 seconds old, and is moved to now with the measured power, or with the model when there is none. 20 seconds are an assumption, nobody has measured the e-Golf |
| Climbs ahead | 5% more until the car has shown how it climbs, 0.7 points for 900 m. A third of it is left after about 300 m of climbing |
| Surplus | also needs its doubt on top. Starts 8 points above the plan at the next charge stop, ends below 5. Or when the trip works without that charger with 5 points to spare |
| Off the route | two positions more than 1 km away. Ends within 500 m |
| Without any battery value | the model goes on from the start battery of the plan. A car that stands and is silent is switched off and needs nothing |
| A charge stop without a battery value | no charge, until the driver or the car says so. The car may have waited for a free charger. The warnings use the lower value |
| Charge stops | `ChargeStops.kt` keeps one state for each: open, unsure, charged or skipped. The way into a charger is often the way out too, so while a stop is open the car can only be on the road before it |
| Charged | only from an observation: the car says that it charges, its measured battery goes up by 5 points during the visit (two values in a row), or the driver says so. The driver also says so by typing 5 points more at the charger than the app shows there. Never because the battery is better than the model |
| Flags of the car | the position and the values of the car come in separate samples, so a missing flag says nothing. "Charging" and "parked" count until the car moves, drives, says the opposite, or is silent for 5 minutes. When the driver says that it charges, his word has no time limit |
| Quiet at a charger | a new low battery warning waits while the car says that it charges, once for each stop. Without values it waits for the planned stay and 10 minutes, because nobody knows anything against the plan. With values that do not rise it waits for 8 minutes from the time that the car is known to stand there. 2 points more give another 10 minutes. A warning that was already on for the way there waits too, or it would move on to the next stop. It ends when the car drives off |
| Leaving | more than 200 m from the charger and from where the car stood. A queue on the road near a charger where it was is no visit |
| Unsure | it stood there: 2 minutes within 200 m of it or 5 minutes within 1 km, with a position at least every minute and no speed above 7 km/h. Or nobody saw it: more than 5 minutes without a position, or a restart. Without a battery value the app then asks once |
| Skipped | the driver goes on without it, or the car is 2 km away on the road out that is not the road in. Nearer than that it looks for the charger (`pastChargeStop`): a new road leads back to it |
| Passed, over all plans | each new plan has a tracker of its own, for which the charger is ahead again. So `PassedChargers.kt` remembers for the whole drive. The voice says once that the car passed it. The first new road leads back, also over a far exit. Who drives past it again, or needs a third new road, more than 2 km from the charger, goes on without it for good. A way back that comes only when the stop is skipped or charged already is not taken, and the phone asks for the trip without it. After a charge there, or more than 20 km away, it is a charger like all others. The app keeps this through a restart |
| The question about a passed charger | `passedChargeStop` begins when the stop becomes skipped, 2 km after the charger. It ends when the trip works without that charge with the usual minimum, when the driver taps that he goes on without it, or with a new plan |
| A skipped charger in a new plan | never again as a stop that the trip must have. A place of the user near which the car would have charged stays, without the charge. The server first plans without it, and takes it only when no plan works otherwise: a car with a low battery may have nothing else in reach. All plans of one replan, three at most, share the time limit of one (170 s), because the app waits 180 s. |
| A charger that the driver skipped with a tap | before the car is there or after it, the phone remembers it for the whole drive and names it in each replan (`ReplanRequest.skipped`), however far away it is. The server looks for a plan without it, then around the car, and takes it only when neither works. The note of the plan then says that the driver skipped it. Also a stop that the user chose is gone. A charge there, or asking for it again, ends that |
| No charger ahead | the planner looks for chargers up to 5 km from the road ahead. Only when a replan finds no plan with them, it looks around the car, as far as the battery goes and at most 100 km. It asks the road server for the true way to 6 of them, fast ones first and then the nearest, and plans over up to 3. The first with the usual reserve wins, else the one that arrives highest, but above 0, with a note that says how low. A wish for a least power or more plugs does not count then, a charger that the driver excluded stays out |
| The forecast | adds the planned charge only at open stops. Everywhere else it goes on from the battery of now. While the car stands at a charger no new low warning starts, but one that is on stays |
| The phone and the server | the phone sends its states with the samples, because a restarted server knows none |
| Typed value | counts like the best value of the car and teaches at once, also at a stop. A drive with only typed values teaches the car too, from the first value on. A stop over 30 minutes or at a planned charger begins a new stretch. More than 10 points off, it only sets the battery |
| Ferry | on board nothing is learned and no warning starts, also when the ship is far from the straight line of the plan. Who has used more than 2 points since the port is not on board. A replan on board starts at the other port, at the time the ship gets there |

The design warns below the minimum + 3 points. The planner uses the battery down to the minimum, so that rule alone would warn on most good plans from the first km.

New weather comes with a `live` call when the last forecast is 30 minutes old, and with every replan. A plan without a forecast asks at its first `live` call, and then every minute until one comes: a plan with a month or typed weather (`Plan.weatherToTry`), or one with careful weather because the forecast failed. After a restart the server has no road with heights any more. Such a plan then gets the forecast from its saved profile (`Restored.kt`): each piece keeps its hills, and its air, rolling and heating change as much as the model of the whole piece says. Weather to try belongs to one trip, in memory only, as the top speed of a trip. A plan with it starts no drive: the app says which weather it has and offers "Use the forecast" instead, and a replan always uses the forecast. The tracker then checks the last 20 km against the new forecast. If the new forecast has the head wind that the car already felt, the factor goes down, or the wind would count twice.

A replan uses the heights of the old road again. A car that is low on battery may go down to 3% to its first charger, if nothing else is in reach. The plan then has a `note`.

When a source fails, the plan uses what is known, and its `note` says what is missing. A replan waits at most 10 seconds for each source.

| Missing | Instead |
|---|---|
| Heights | those of the running plan, then 7 m of climb for each km without a height. For the e-Golf that is 34 Wh per km. On 9 trips from Norway, 95% of the stretches of 50 to 150 km need less for hills. A short road up a mountain can need more. Without a forecast too, it is 5 m, because careful weather and careful hills on the same day are less likely than one of them |
| Roads, for a replan | the road of the running plan, and straight lines to the chargers, 1.4 times as long at 50 km/h. The plan is `estimated` |
| Roads to the chargers, for a first plan | the same straight lines. Without any road there is no plan |
| Weather, for a replan | the forecast of the running plan, then careful weather as for a first plan |

`RandomDrivesTest` checks the rules of the charge stops with made-up drives: missed exits, turning round, waiting, all kinds of charges, no GPS, no battery values, restarts and new plans. The truth comes from the made-up car and road only, up to the door. It also checks the low battery warnings: each one must come within 40 seconds after it could be known, and at most 0.25 false ones for each 1,000 km are allowed (0.08 measured). Only a car that charges, or that came to a charger less than 10 minutes ago, may wait with a new warning. No true one may be missing for more than 640 seconds, wherever the car is. The clock stops only while the car stands at a planned charge without values. And a planned charge without values gives no warning. The learned consumption must stay within 0.2 (0.25 with values 60 seconds late) of the plan and the real car. 300 of them run with the tests. After a change of `ChargeStops.kt` run more: `./gradlew :shared:test --tests '*RandomDrives*' -Pdrives=1..60000`. A failure names its seed, and `-Pdrives=<seed>` runs only that one.

**The live correction is that of 0.9.1.** Rewrites of it after 0.9.1 repaired some of the limits below, and each one lost a low warning somewhere else. [What the rewrite taught](live-correction-rewrite.md) says which limits are worth another try, and how. So the tests hold it: `Shadow.kt` gives the same samples to the tracker of 0.9.1 (`old091`, test code only), and place, battery, arrivals and warnings must be equal at each sample. `SameAs091Test` has the drives of the reviewers, and `RandomDrivesTest` compares too. The normal build takes a small sample. After a change here run at least 2,000, in parts of 500: `:shared:test --tests '*SameAs091*' --tests '*RandomDrives*' -Pdrives=1..500`. A change needs a name there, and it may never remove or delay a warning of 0.9.1. Known limits:

- Who drives past a charger beside the road without a battery value has the way there and back taken from the battery, down to 0% in the worst case. The next value repairs it.
- After a place of the driver beside the road, without a charge there and without a battery value, the way back to the road counts twice.
- After 20 minutes in which the car stood and told nothing, one wrong value is believed until the next right ones.
- The app starts again and nobody told the battery since the plan began: it counts with the battery of the plan from its start, and can be 20 points too good behind a charger that gave nothing. With any value before, typed or of the car, it is right.
- The car leaves the road of the plan and comes back without a battery value: the way beside it is not taken, so 10 km there and back are 8 points too good.
- A car that turns round after a long descent, without a battery value, has up to 8 points too much, because the climb back is not counted.
- After a restart of the app, or minutes without a position, a car that is found at its charger can get a needless low warning for about 2 minutes.
- A queue of 5 minutes within 1 km before a charger counts as a visit: the low warning goes off while the car stands there, and comes back when it drives on.

`GET /api/v1/plans/{id}/trace` lists every correction, warning, forecast and replan under `live`. The log has the same without names of places.

The simulator is in the tests, `yabrp.server.simulator`. It drives plans with its own physics and sensor faults and prints tables. With a copy of the dev data folder in `server/build/sim-data` it also drives from Oslo to Trondheim and Bergen.

```sh
mkdir -p server/build/sim-data
cp -r ~/.local/share/yabrp-dev/dev-cache ~/.local/share/yabrp-dev/yabrp.db server/build/sim-data/
python3 scripts/sim-tunnels.py
cp -r ~/.local/share/yabrp-dev/files server/build/sim-data/
./gradlew :server:test --tests '*SimulatedDrives*' -i
```

The simulated car has its own heights: the ground, with straight lines only through the real tunnels and bridges of OpenStreetMap. The planner has to guess them, because the public OSRM server sends no `classes`. `RoadHeights.kt` keeps every road that is less steep than 15% between two samples of 800 m, and smooths only from the first to the last cliff that is steeper. Climb in metres against the real tunnels, for eight positions of the samples:

| Road | Real | Error | Lost at the top |
|---|---|---|---|
| Lysebotn | 1,473 | 0 to 3 | 23 |
| Aurlandsfjellet | 1,424 | 0 to 7 | 5 |
| Trollstigen | 808 | 0 | 0 |
| Vikafjellet | 1,711 | -4 to 125 | 3 |
| E16 Flåm to Lærdal, 24.5 km of tunnel | 56 | -7 to 91 | 8 |
| E16 Voss to Bergen, 36 km of tunnel | 862 | 358 to 830 | |

A tunnel under a gentle hill counts as a climb. That is too much energy and the careful side.

### What a drive in the car must measure

Nobody has driven with yabrp yet. These numbers of `TripTracker.kt` are assumptions, and the first real drives must replace them:

| Assumption | Now | How to measure it |
|---|---|---|
| Age of the battery value, `LATE_S` | 20 seconds | with power in the samples: how long after the power rises at the foot of a climb the battery % falls faster |
| Extra for a climb ahead, `CLIMB_CARE` | 5% | the battery used on a climb of at least 300 m against the plan, on a day without wind |

## A replan while the car drives

`LiveDrive` asks, and the old plan with its turns stays until a new one fits. The rules are in `MovingCar.kt`.

| Rule | Number |
|---|---|
| Ahead | the car keeps its road for 1.5 times the last answer + 17 seconds, 20 to 120 s, at its speed now. The first answer counts as 8 s. A car that stands plans from where it is |
| A question to the driver | 45 s more, to think. Each question that ran out doubles that, up to 6 minutes, so that an open warning does not cost a call to the server every minute |
| The server | keeps that part of the old road with its turns and asks for a road from there, in the driving direction (`ReplanRequest.aheadM`, `RoadAhead.kt`). It never keeps road past 300 m before the next stop or ferry |
| Fits | the car is still at least 12 s and 150 m before the point where the two roads part, and the battery is within 3 points of the new plan. Off the road: within 60 m of the new one |
| Does not fit | it asks once more by itself, now with the real answer time. After that the old plan stays and the app says so |
| Off the road, and no answer fits | asks again after 1, 2, 4, 8 and then every 15 minutes, until the car has driven 1 km on a road of the plan |
| On board of a ferry | a place more than 400 m from any road and near the line of a ferry of `OsrmRoutes.kt` is on the water. The plan starts at the port ahead, when the ship gets there (`Plan.startsOnShip`). Until then the battery stays, and nothing warns or asks. The port is the one in the driving direction, or without one the port nearer to the next stop. Other ferries, such as those over the fjords, come from the file of the country, with their course on the map (`RoadStructures.ferriesNear`) |
| Accept, too late | the plan is not taken. yabrp plans again |

**When the driver does nothing** the warning stays. yabrp looks for chargers of 40 kW or more within 3 km of the road ahead and names the last one that the car reaches with 3%, also on the car screen. The question comes back, with the voice and a new notification, 15 km before it, 5 km before it, and when no charger is in reach any more. Without a signal it uses the chargers of the alternatives.

**The demo** drives on during a warning and a replan, at most 5x then. Only Pause stops it.

## The drive in the app

`yabrp.android.drive` holds everything between Start drive and End.

| File | Holds |
|---|---|
| `LiveDrive.kt` | The trip: `TripTracker`, warnings, replan. Plain Kotlin, one thread, no Android |
| `DriveText.kt` | Every text about the drive, and the advice for a replan without a server |
| `Cameras.kt` | The speed camera ahead, from the plan, for the sign, the pin and the tone. [speed-cameras.md](speed-cameras.md) has the rules and the law |
| `Outbox.kt` | Samples on their way to the server. They wait in the file `outbox` until the server has confirmed them. A new file is written beside it and takes its place in one step |
| `Pauses.kt` | After a new plan that brought nothing, the next one waits 1, 2, 4, 8, then 15 minutes, unless the battery rises, the car charges, the driver taps or the network is back. A new road also asks again 1, 2, 4 km from the place of the refusal, and once when the car is on the road of an answer that did not fit. While the car drives, a new road waits at most 90 s or 2 km, because an answer is about 28 KB and the driver has no turns. A new road that the car took and left again is no refusal, but the next one waits 30 s, unless the car followed it for 200 m or turned into another road (more than 60° for 50 m), or a car beside the road asks every few seconds. A call without a whole answer (cut, timeout, no network, any error) is no refusal: a new road asks again after 10, 20, 40, then every 60 s, and at once when another call comes through or a network comes |
| `KeptDrive.kt` | The running drive in the files `drive` and `drive-plan`, written as the outbox is, when it changes and at most every 10 seconds: plan, passed stops, the chargers that the car has driven past, the state of each charge stop, typed battery, learned correction, the stops for Google Maps and the drive so far |
| `Driving.kt` | Joins GPS, dongle, guidance, service and demo |
| `LiveService.kt` | The foreground service and the notifications |
| `DrivePanel.kt`, `DriveParts.kt` | The phone |
| `CarDrive.kt` | The car. While a first plan is on its way, the car shows the plain road, a first charger as an estimate, the seconds and Cancel (`Early` in `Model.kt`, Google's rule DR-3) |
| `Permissions.kt` | Asks for the user's yes to the location (design 10.3), then for Android's permissions for the location and the notifications, each with its reason. Without the yes yabrp reads no position and sends no values of the dongle outside a drive |
| `DongleTest.kt` | The page Dongle test in the settings of test builds |

**After Android ended the app.** When yabrp starts again, a drive younger than 2 hours goes on by itself where the car is, with "Drive goes on". An older one asks "Go on with the drive to X?", and No keeps what was driven in the drives. A drive that the driver ended, a demo, or a drive after a No to the location never comes back. Charge stops keep only what was known, the others become unsure as after a restart of the server. During a drive the service is `START_STICKY`. From Android 12 Android may refuse to start it from the background, and from Android 14 a service with the location needs a screen of yabrp unless an exemption holds. Then a notification opens yabrp with one tap, and the drive goes on.

**A drive that starts in the car.** The car session binds `LiveService` while the car shows yabrp, as Google's sample of a navigation app does. Android 14 decides about the location of a foreground service when the service is started or bound, so a drive that starts later from the car can make the bound service a foreground service with the phone locked. It is then also started, so it stays when the car shows another app. A drive that Android refused before, also one that went on after Android ended the app, tries again as soon as the car holds the service. In the car, an older drive that waits for its answer is the first place, "Go on to X". Another trip is a No.

What stays impossible without `ACCESS_BACKGROUND_LOCATION`, which yabrp does not ask for (design N5): starting the drive while neither the phone nor the car shows yabrp, for example after Android ended the app with the car screen on another app. Then the notification asks for a tap. Whether Android Auto on a phone counts the car screen as yabrp in front is not documented. Google's sample relies on it, and only a real car shows it.

Without a Google key the button says Start drive, and the trip runs without turns. With a key it says Navigate, and trip and guidance start and end together.

**Demo drive.** Debug builds have it below Start drive on the plan. It drives the plan 20 or 100 times faster, as planned, with 25% more use, or with a dongle that goes silent. It blocks the dongle and sends the server no samples. A replan does ask the server. It drives on during a warning and a replan, at 5x at most, and only Pause stops it.

**Pictures without a phone.** `PicturesTest` draws the app at each step of a demo drive into `android/build/pictures`. `LayoutPicturesTest` draws each state of a drive in landscape and portrait into `android/build/layout`, with the part of the map that the camera has and the place of the car in it, and writes their sizes to `layout.txt`.

**Phone code against a real server.** `RealServerTest` runs only with an address, for example a server with `YABRP_SOURCES=fake` and imported chargers:

```sh
YABRP_TEST_SERVER=http://127.0.0.1:8099 ./gradlew :android:testDebugUnitTest --tests '*RealServerTest*' --rerun -i
```

yabrp does not ask a car that charges, unless the driver allows it (11.7 rule 7), so the dongle is often silent at a charger. `TripTracker` then keeps the battery as it was. When the car has left the charger by 500 m and there is still no value, the app asks "Did you charge? To how much?" (`unseenCharge`), and takes off what the road since the charger needs. After charging, Continue asks the dongle again.

## Data between the phone, the page and the server

A phone on the road has a slow and often expensive connection, and each transfer wakes its radio. `TrafficTest` in `yabrp.server.api` measures what yabrp sends: it starts a server with the made-up world, talks to it as the app and Chrome do, and counts every byte with its headers, the requests and the new connections. Each new connection is one TLS handshake more, which the test does not count in bytes. The table is in `server/build/traffic.md`. The test fails when a plan, an hour of driving, an hour at a charger or the second load of the page costs more than its budget. Make a budget smaller when a change saves more.

| What | How |
|---|---|
| Answers | gzip from 1,000 bytes. Android's HttpURLConnection and every browser ask for it by themselves. Never `/status` and the links, which hold a secret: beside text of somebody else, the size of a compressed answer gives a secret away (BREACH) |
| Cars, a car's values, networks | an ETag, so a browser that has them gets 304 |
| The page | `app.js`, `shared.js` and `style.css` have their hash in the address and are kept a year. The page itself is asked again each time and is 304 when nothing changed |
| Samples of a trip | each live answer has `nextS`, the seconds until the next forecast is due. The app keeps the samples until then, also through a restart, and sends them at once before a replan and at the end of a trip. Up to 1,000 in a call, in gzip, and the answer leaves out the `status` that the phone works out itself |
| Digits of a sample | positions to 1 cm, the speed as the float that Android gives, the power to 7 decimals, which hold the quarters of volt and ampere of the car exactly. The trip on the phone has the numbers as they came |
| The history | the server looks at the trip only where a drive may take a point: each 500 m, 10 minutes or battery point. So half an hour at once gives the same points, and costs a status about every 20 seconds |
| Newer fields of a plan | `Status.api` says which fields of a plan request the server takes. The app leaves out the others and does not offer them, because a server of 9.1 refuses a field that it does not know |

The app of version 0.1.0 gets gzip and nothing else changes for it. The app sends to a server of 0.1.0 as before: every 30 seconds, 200 samples at most, without gzip.

Bytes up and down in `TrafficTest`, before and after:

| Case | Before | After |
|---|---|---|
| Plan of 500 km | 219,721 | 72,286 |
| Plan of 1,000 km | 435,928 | 139,117 |
| An hour of driving | 484,562 in 120 requests | 39,871 in 2 requests |
| An hour at a charger | 369,163 in 120 requests | 20,268 in 2 requests |
| The page, second load | 226,414 in 7 requests | 4,014 in 5 requests |

The battery line is 80% of a plan. The trip on the phone reads it for the battery that the plan expected, and a line with fewer points would move that number, so it stays whole.

## Maps and turns without a Google key (prototype)

Settings, Appearance, Map chooses the map: the official one with a key, Google's public website, or OpenStreetMap. `KeylessMap` is what the phone and the car need from the last two.

| File | Holds |
|---|---|
| `LibreMap.kt` | MapLibre with the free maps of OpenFreeMap. Nobody sees it: it stops. While it follows the car it draws a frame only when the picture moves by a pixel (`FramesTest`). The Vulkan build, because the OpenGL one shows no labels on our emulator. While the map follows the car, the car is a view on top of it, because the map draws a moved marker some frames after a moved camera |
| `Glide.kt` | The arrow between two positions: along the road with the last speed, or straight on with its direction, slower before a sharp turn that the car may not take, and never backwards. `SmoothTest` plays made-up positions in the rhythms of a phone, frame by frame, and writes its numbers to `android/build/smooth-*.md` |
| `assets/map-night.json` | Our night look for it |
| `WebMap.kt`, `assets/webmap.js` | Google's website in a WebView. The script reads where the map pictures are and draws the route above them. The app moves the map only by touch, because each load brings back Google's "open the app?" page. The user answers Google's questions, never the app |
| `OsrmTurns.kt` (server), `drive/Turns.kt` | The turns of the road server, in words, with lanes, and Android's voice. After leaving the road the drive asks for a new plan by itself |

While a yabrp screen shows, on the phone or in the car, Android gives a position each second, for the arrow. The trip, the turns and the samples to the server keep one each 5 seconds, as their rules expect (`Gps.kt`). The map draws at most 30 frames a second, and none while nothing moves. Its zoom changes in steps of the speed, a few km/h past each edge, because a zoom that moves all the time loads the same place at each level of the tiles.

`yabrp.stats` in the page counts slow frames and wrong places. The demo drive at 1x speaks the turns.

## The choice of chargers

The planner guesses the way to a charger from its distance to the road. The search takes what looks best, so it takes the ones with the kindest guess, often on the other side of the motorway. So the planner asks the OSRM server for the real way:

- One request has up to 30 chargers: those of the plan and those near them. Each comes with a place on the road 10 km before and after it. The free table service answers too seldom for this.
- The request needs `continue_straight=false`. The places overlap, and without turning round a charger beside the road can look 13 km away.
- With it the road can also turn round at a charger, because the car stops there. It cannot do so on a motorway or another road with one direction. In 36 trips with 152 stops, 92 begin with a turn at the charger: 63 on its own ground, 14 on a small street, and 15, at 7 stations, on a road for more than 30 km/h. There the map place of the charger is probably closer to the road than to the car park.
- It asks until the best plan has no guess in it: at most 6 requests for a plan, and 1 for a replan. Google's routes do not have this.
- The answers also correct the guesses for the others, by how much the guesses were too short on average.

One plug is a risk, because it can be taken or broken. This is an assumption and not measured: 1 time in 10, and it costs 30 minutes. So a station with one plug costs 3 minutes in the search, and up to 6 when the car arrives with 10%. Two plugs cost 18 seconds. An unknown number counts as two. The user can switch it off in the settings, Charging, "Stations with one plug" (`avoidSinglePlug`). The shown times do not have this in them, so a plan with more plugs can be a minute or two longer than the fastest one.

## Arrive by

`PlanRequest.arriveBy` (status `api` 11). For a first plan `Planner.backwards` plans as if the car left at that time, to learn how long the trip takes, then from the corrected start, at most 3 rounds, until the start moves less than 2 minutes. Each round asks only for the weather again, at its hours: roads, heights and chargers are those of the first round (`Remembered.kt`), so a road of Google keeps the traffic of the first round. The plan gets `leaveAt`, earlier by what the last round would still be late, and arrives at the time or a few minutes before. Even leaving now too late, it leaves now and has `lateMinutes`. When the rounds do not come closer, for example because a stop has a time to leave, it keeps the last start and says how late. Nobody leaves early to wait at such a stop: the plan is made once more for leaving later by that wait, and counts when it arrives as early. The trace has `leaveAt` as its departure, so the drive, a link and a replan start then.

A replan keeps the time only as a wish (`Plan.arriveBy`) and plans the fastest way from where the car is. The app says once when the arrival of the drive gets more than 10 minutes later. The time belongs to this trip and goes with another destination. A saved trip and a trip link keep no time.

## Charging during a stay

`StayCharge.kt` in `yabrp.server.planner`. A stop of the user without "charge here" and with a stay can charge at a charger a short walk away, while the user is there. The car drives to the charger, not to the door. The plan stop keeps the name of the place and gets `charger`, `walkM` (straight line), `stayMinutes` and `chargersNear` (up to 6, the best first). `Stop.chargeNear` in the request: null is automatic, `{}` is no, a charger ID (and plug) is that charger, also when the trip needs nothing. `Stop.stayCharge`, or `Preferences.stayCharge` for all stops: `helps` is automatic, `never` is no, and `always` charges whenever a charger is near. A charger in `chargeNear` counts more than both.

| Rule | Number |
|---|---|
| Stay | 20 minutes or more, from `stayMinutes` or `leaveAt`. Less leaves too little time between the walks |
| Distance | 600 m in a straight line, about 10 minutes on foot |
| Walk | 80 m a minute on ways 1.3 times the straight line, both ways. It adds to the stop, so the user keeps the whole stay at the place |
| Chargers | the filters of the user, as on the road: plugs, power, plugs at the station, excluded chargers, avoided networks. Only a known power. AC counts, each plug kind of a station counts by itself |
| Which | the first that reaches the battery % in the time, in this order: walks within 100 m are the same, then more plugs, then the slower one. Free plugs do not count |
| When | with `helps` only when it makes the trip faster by more than a minute, with `always` whenever the battery has room. Then as much as the stay allows, up to the maximum charge. No overhead per stop |
| Maximum | "Charge to" of the stop (`chargeToPercent`), also above the maximum charge of the road, because the time there costs nothing. Else the maximum charge. Never above it by itself |
| Always without a stay | also for one under 20 minutes. The driver waits, so the charge is the stay: 20 minutes at least, or until the maximum. The search decides how much more is worth it, and the charger that gives the most in the time wins |
| The arrival at the charger | must keep the minimum of the stop |
| Alternatives | charge at the charger of the plan or not at all |
| Replan | keeps the charger that the plan chose (`stopsAhead` in `Plans.kt`), also while it charges. Without it (`without`), the place stays and another charger may come |

**The wishes of a stop.** `PlanStop.wishes` is what the user asked for at a stop of his, in the answer only when there is something (`status` `api` 14). A replan puts the charger of the plan or the rest of a charge in the request by itself; `PlanTrace.asks` keeps what the user wants apart from that. The app shows it on the page of the next stop and sends all of it back with `ReplanRequest.allWishes`, so a wish that is missing there is none any more. Without `allWishes`, from an older app, the server keeps the wishes that nobody names.

**The hint.** `PlanStop.stayHint` says what the user could change at a stop to charge less often on the road: `chargeToPercent` 90 or 100 where the car charges up to the general maximum, or `stayMinutes` at a stop without a stay ("stay 35 minutes here and charge"). When the plan is done, the search runs once more for each such stop, only over the chargers whose detour is known by now. That takes about 10 ms and no request, also with 3,200 chargers. On a road that nobody has checked yet it keeps 2 points of battery in reserve. On 1,092 made-up trips with roads longer than the guess, 97% of the hints were true. In the others the new plan had as many stops and was, but for one, at most a minute slower. In a second set of 1,082 hints, from a review, two made the trip longer, by 3.5 and 4.9 minutes. A stop with a "Charge to" of its own gets none, nor does a replan.

The app and the page show the place with ⚡ power · walk, and on the stop the choice. A stop without a stay shows ⚡ and the number of chargers near it.

## Free plugs

`yabrp.server.plugs`. A charger of a plan has `now`: how many of its plugs are free, broken and known, and when the source said so (`PlugsNow`). `GET /api/v1/plans/{id}/plugs` gives the newest for all chargers of a plan, by their ID. [data-server.md](data-server.md#free-plugs) has the sources.

| Rule | Number |
|---|---|
| Changes a plan | only news of the last 15 minutes. Up to 30 minutes it is shown |
| All plugs in use | counts as 15 minutes of waiting for a car that is there now, and nothing for one that comes in an hour |
| All plugs broken | counts as 30 minutes for a car that is there within 6 hours |

The numbers are estimates. They decide only between chargers that are almost as good, and the times of the plan do not have them. `wait` in `Search.kt` holds them.

## Saved places and trips

`SavedPlaces.kt` in `yabrp.server.plans` keeps Home, Work, bookmarks and trips of the web page in the table `saved`, so every browser has them, and the backup too. `GET /api/v1/saved` lists them, the newest first. `PUT /api/v1/saved/places` or `/trips` with `{"name":"Home","value":{...}}` keeps one, `DELETE /api/v1/saved/places?name=Home` forgets it. A value is a place as the page keeps it, or a list of them. A position from Google loses `lat`, `lon` and `placeId` after 29 days, also on the disk, and the page then searches for it again.

The app keeps its own copy on the phone, so they work without a server, and joins it with the server's (`SavedJoin.kt`, `POST /api/v1/saved/sync`). The rules are in `SavedRules` of `yabrp.shared.api`, the same for both sides. No clock counts, neither of a phone nor of the server:

| Rule | How |
|---|---|
| Version | each change on the server gives the entry a new random version, and keeps the versions before it (the last 50). A deletion stays as a row without a value |
| The page | its change is always kept |
| A change of the phone | it sends the version that it knew. When that is the server's, its change is kept, also a deletion |
| Both changed | both values stay: the phone's comes as "Home (phone)", "Home (phone 2)" and so on, cut to 60 characters. "Home (phone)" belongs to Home, so its copy is "Home (phone 2)". A value that the server has under a name of this family comes no second time, and when the phone saves it under its own name, the copy goes. A deletion loses against a change, so it never takes a value away that the other side wrote |
| The phone takes | an entry of the server only when it descends from the version that the phone has. One whose version the server does not know, after a backup went back or on another server, the server asks for, and the phone sends it again as it got it, with every field of the page |
| First join | the phone knows no versions, so each entry is a change of both: nothing is written over |
| When | only when something changed: the status has `savedHead`, the version of the last change on the server, which is another after each change and after a backup went back. The phone sends what waits. A call that fails keeps it for the next time |
| Refused | an entry that the server does not take, for example at 200, comes back with its name and why. It stays on the phone only, says so under Saved places and trips, and goes again only when it changes |
| Older server | without `savedHead` the app does not ask and keeps its own |
| Size | in gzip, so a first join of 200 entries is far below the 100 KB of a request |
| Across | a place has label, position, Google's `placeId` and `googleMs`, a charger and the wishes. The page knows only the ID of a charger, and the phone then shows its power as unknown. A time to leave belongs to one day and stays where it was set. The phone's own position travels as a place without a position |
| Google | each side takes a position from Google away after 29 days. The server does it without a new version, so it does not wake the phone. A copy without the position is the same place as one with it, so it never doubles |

`SavedJoinTest` drives three phones with wrong clocks and the page at random: changes, deletions, joins, lost networks and answers, restarts and a server from a backup. A value may go only when somebody who had it changed or deleted its entry, and at the end the phones and the server have the same. 40 runs go with the tests, `-PsavedRuns=1..1000` more, and a failure names its seed.

Deletions stay for ever, a row of a name each.

## Links and live data for others

**A link to a plan.** `POST /api/v1/plans/{id}/links` with `{"days":7,"exactStart":false}` gives `path`, which goes behind the address of the server. `GET /api/v1/links` lists the links, `DELETE /api/v1/links/{id}` takes one back. The page `shared.html` asks `/shared/plan` with the secret, which is behind the `#` and so in no log of a proxy. The database has only its SHA-256 and a copy of the plan (`SharedPlan`), made when the link is made. With Google there are no links, because its roads may not be stored.

A hidden start is a square of a fixed grid. Everything inside it is left out, and the metres count only the road that is shown. A circle around the home would give its middle away after a few links, and the true length of the first leg would lead back to the door.

**ABRP's format.** `GET` and `POST /abrp/1/tlm/send` and `/abrp/1/tlm/bulk` take what ABRP's [telemetry API](https://abetterrouteplanner.com/resources/api/telemetry) takes: parameters in the address, a form or JSON, also mixed. The token is the access code or the send token. Tried on 28 December 2026 with [teslamate-abrp](https://github.com/fetzu/teslamate-abrp), with a made-up car on an MQTT broker and only the address changed in its code. It has no setting for the address.

## Tunnels and bridges

`yabrp.server.structures` knows where a road runs in a tunnel or on a long bridge. The planner takes a height at both ends and draws a straight line between (`KnownTunnels`). The 15% rule of `RoadHeights.kt` is only for a road through a country without data yet. It also knows the car ferries: `RoadStructures.ferriesNear(place)`, see [data-server.md](data-server.md#car-ferries).

```kotlin
val found = structures.along(route.points, withinM = 8.0, along = metresOfEachPoint)
found.stretches // Stretch(fromM, toM, kind, layer), in the order of the road
found.missing   // countries on the road without data yet
structures.credit
```

It never waits for a network. `withinM` is 8 for a road that comes from OpenStreetMap and 20 for one of Google. `along` can be left out. Then the metres are those of the line itself.

Checked on 28 December 2026 against the surveyed road heights of the Norwegian road authority, a height every 200 m. Climb in metres, and in brackets how far the worst 5% of the heights are off:

| Road | Surveyed | Terrain | `roadHeights` | Straight through tunnels and bridges | The same, following the terrain only beyond ±5 m |
|---|---|---|---|---|---|
| Voss to Bergen, 100 km | 774 | 5,301 (233) | 1,570 (68) | 1,406 (24) | 808 (22) |
| E6 Vinstra to Sjoa past Kvam, 18 km | 298 | 1,037 (642) | 336 (7) | 326 (11) | 255 (16) |
| Lysebotn to Sirdal, 35 km | 1,222 | 1,547 (18) | 1,270 (17) | 1,306 (17) | 1,150 (20) |

To repeat it, with a folder that keeps what it downloads. The first run takes some minutes:

```sh
YABRP_SURVEY=$HOME/yabrp-survey ./gradlew :server:test --tests '*SurveyedRoads*' --rerun -i
```

The surveyed heights are from Statens vegvesen, Nasjonal vegdatabank (NVDB), under the [Norwegian Licence for Open Government Data](https://www.nvdb.no/en/how-to-use-nvdb/terms-of-use-of-data-in-nvdb/). The repository has none of them.

The real tunnels matter where many short ones follow each other, as between Voss and Bergen. There `roadHeights` alone is off by up to 68 m. On the other two roads it is as good. The climb that is left over is mostly noise of the terrain beside a road cut into a mountainside, and not tunnels.

That noise belongs to the height every 200 m of this check. The planner takes one every 800 m, and there the tunnels are enough. A dead band alone is not, and on top of the tunnels it hides real climbs. Climb in metres, the mean of four positions of the samples. "Hidden" is the most energy that the plan misses between any two places, in battery points of the e-Golf, for the worst position:

| Road | Surveyed | 15% rule: climb, hidden | 15% rule and ±5 m | Tunnels | Tunnels and ±5 m |
|---|---|---|---|---|---|
| Voss to Bergen | 761 | 1,335, 2.2 | 1,086, 2.4 | 741, 1.1 | 501, 1.8 |
| E6 past Kvam | 298 | 303, 1.0 | 264, 1.1 | 271, 0.3 | 233, 0.5 |
| Lysebotn to Sirdal | 1,222 | 1,097, 3.6 | 1,026, 3.6 | 1,111, 1.3 | 1,037, 1.6 |

## Where things are set

| What | Where |
|---|---|
| Library and plugin versions | `gradle/libs.versions.toml` |
| Gradle version and checksum | `gradle/wrapper/gradle-wrapper.properties` |
| Temporary application ID | `android/build.gradle.kts` |
| Temporary app name | `android/src/main/res/values/strings.xml` |

The list of charger sources is `Sources.kt` in `yabrp.server.chargers`. [data-server.md](data-server.md) says how to add one and how to run the data server.

Never add `play-services-maps`. The Navigation SDK contains the Maps SDK, and `android/build.gradle.kts` excludes the separate one.
