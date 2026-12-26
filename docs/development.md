# Development

## Who owns which package

Each issue works in its own package, with tests in the same package under `src/test/kotlin` and test files in `src/test/resources/<area>/`.

| Issue | Server package | API types | Migration |
|---|---|---|---|
| I3 planner core | `yabrp.server.planner` | `yabrp.shared.planner` | none |
| I4 charger import | `yabrp.server.chargers` | `yabrp.shared.chargers` | `0003_chargers.sql` |
| I5 Google and weather clients | `yabrp.server.google`, `yabrp.server.weather` | none | `0004_google_usage.sql` |
| I6 server API and plans | `yabrp.server.api`, `yabrp.server.plans` | `yabrp.shared.api` | `0005_charger_import.sql` |
| I8 accounts | `yabrp.server.accounts` | `yabrp.shared.accounts` | `0001_accounts.sql` |
| I9 vehicles | `yabrp.server.vehicles` | `yabrp.shared.vehicles` | `0002_vehicles.sql` |
| I30 shared data server | `yabrp.server.dataserver`, and the download in `yabrp.server.chargers` | none | none |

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

## Run a server for tests

```sh
scripts/dev-server        # builds, imports the chargers of Norway once, starts on http://127.0.0.1:8080
scripts/dev-server stop
```

The database, the log and the answers of the test servers are in `~/.local/share/yabrp-dev`, or in `YABRP_DATA_DIR`. With `YABRP_SERVER_DIST` the script starts a server that is already built, for example one from another machine. The page at `/` plans a trip in the browser. Its files are in `server/src/main/resources/testpage`, and [ui.md](ui.md) says how it should look. It exists only with `YABRP_SOURCES=dev` or `fake`.

| Variable | Effect |
|---|---|
| `YABRP_SOURCES` | `dev` uses free public servers, `fake` a made-up world without a network. Empty means Google |
| `YABRP_TOKEN` | Every call under `/api/v1` needs it as a bearer token, and the server listens on all addresses. Without it, only this machine can connect |
| `YABRP_PORT` | The port of the server, 8080 without it. A second server also needs its own `YABRP_DATA_DIR` |
| `YABRP_GOOGLE_ANDROID_KEY` | `/api/v1/status` gives it to the app |

The free servers have limits. Open-Meteo counts every height as a call: 600 a minute and 10,000 a day. A new long trip takes up to 400, so the second new trip within a minute waits, and about 20 new long trips fit in a day. A trip that was planned before costs only its weather. Delete `dev-cache` in the data folder to ask again for roads and heights.

`GET /api/v1/plans/{id}/trace` tells why a plan came out as it did. Plans and traces are in memory, the last 200.

## The dongle

`yabrp.android.obd` reads an e-Golf 2019 through a Vgate vLinker MC+. `DongleReader` holds the safety rules of design 11.7. Nothing else may send a request to the car.

A debug build has a second icon, "yabrp dongle test". It connects, sends one check or reads one round, and gives text to copy. That text is a recording. To make it a test:

1. Save it as a file in `android/src/test/resources/obd/`. It has no position, address or vehicle number. The lines with `#` are notes, and one of them is the odometer. Remove it if the car should stay unknown.
2. Play it with `ReplayDongle`, as in `RecordingTest`.

The conversion to the battery % of the dashboard is two numbers in `EGolf.kt`, `DASHBOARD_FACTOR` and `DASHBOARD_OFFSET`.

## Where things are set

| What | Where |
|---|---|
| Library and plugin versions | `gradle/libs.versions.toml` |
| Gradle version and checksum | `gradle/wrapper/gradle-wrapper.properties` |
| Temporary application ID | `android/build.gradle.kts` |
| Temporary app name | `android/src/main/res/values/strings.xml` |

The list of charger sources is `Sources.kt` in `yabrp.server.chargers`. [data-server.md](data-server.md) says how to add one and how to run the data server.

Never add `play-services-maps`. The Navigation SDK contains the Maps SDK, and `android/build.gradle.kts` excludes the separate one.
