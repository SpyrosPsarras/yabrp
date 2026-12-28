# I2 project setup implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** One Gradle project with `shared`, `server` and `android` that I3, I4, I5, I8 and I9 can build on at the same time.

**Architecture:** `shared` is a plain Kotlin JVM library with the API types. `server` is a Ktor app that opens one SQLite file and applies numbered SQL migrations before it serves. `android` is a Compose app that depends on `shared`, the Car App Library and the Navigation SDK, so the build proves that the pinned versions work together.

**Tech stack:** Kotlin 2.5.0, Gradle 9.9.4, Android Gradle plugin 9.5.3, Ktor 3.6.3, sqlite-jdbc 3.55.0.0, Car App Library 1.8.0, Navigation SDK 8.2.0, JDK 21.

**Spec:** `docs/superpowers/specs/2026-12-25-yabrp-design.md`, sections 3.6, 6.1, 7, 10.2, 13.1, 16, 17. Issue 3.

## Global constraints

- The Navigation SDK replaces the Maps SDK. `play-services-maps` is excluded from every Android configuration (F31, N5).
- `BLUETOOTH_SCAN`, which the Navigation SDK merges in, is removed (N5).
- Minimum API 24, target API 36, minimum car API level 5 (section 17), which I13 declares with the car service. Compile API 37.1, because Compose 1.13.1 asks for it.
- The Navigation SDK needs `desugar_jdk_libs_nio` 2.1.5.
- SQLite through sqlite-jdbc, plain SQL, no ORM (P18). Numbered SQL files tracked with `PRAGMA user_version` (P9).
- Every version sits in `gradle/libs.versions.toml`. The Gradle version sits in the wrapper file with its checksum.
- Application ID `com.example.evplanner.temporary` only in `android/build.gradle.kts`. App name `EV Planner (temporary)` only in `strings.xml`. Google Play refuses `com.example` IDs, so nobody can publish the temporary one by mistake.
- The app ships with no Google key (P67).
- No product features beyond `/healthz` and one shared type.
- MIT licence stays. No personal details, keys or home network details.

## Decisions

**Packages.** One package per issue under `yabrp.server`, the same path under `src/test`, and API types under `yabrp.shared.<area>`. I3 `planner`, I4 `chargers`, I5 `google` and `weather`, I8 `accounts`, I9 `vehicles`.

**Migrations.** `user_version` is one number, so numbers must have no gaps and must land in order. The four issues that need tables get a reserved file now: 0001 accounts (I8), 0002 vehicles (I9), 0003 chargers (I4), 0004 google_usage (I5). Each issue fills only its own file. Accounts come first because vehicles refer to users. `Migrations.kt` lists the files in order. Later issues append to that list, so two of them collide as a Git conflict and not as a silent clash. A reserved file may change until the first release. A developer who already ran it deletes the local database.

**Dependencies.** The build file already has the libraries that the design names for the five issues: Ktor client (I4, I5), Ktor auth and Bouncy Castle (I8). They do not all have to edit the same lines.

## Review focus

1. A migration fails halfway. The database must stay at the previous version with nothing half applied.
2. An older server opens a database from a newer one. It must refuse to start and leave the file alone.
3. A second start on the same file. It must apply nothing and keep the data.
4. Migrations load from a jar, not only from a class folder. The installed server must start.
5. The app reads a reply from something that is not yabrp, for example a router's login page. It must say "not healthy" and not crash.

---

### Task 1: Gradle base, `shared` and `server` with `/healthz`

**Files:** `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/libs.versions.toml`, wrapper files, `.gitignore`, `shared/build.gradle.kts`, `shared/src/main/kotlin/yabrp/shared/Health.kt`, `server/build.gradle.kts`, `server/src/main/kotlin/yabrp/server/Application.kt`, `server/src/main/resources/logback.xml`. Test: `server/src/test/kotlin/yabrp/server/ApplicationTest.kt`.

**Interfaces:** Produces `@Serializable data class Health(val status: String)` and `fun Application.module()`.

- [ ] Write `healthz says the process is up`: `testApplication { application { module() } }`, `GET /healthz` gives 200 and the body `{"status":"ok"}`.
- [ ] Run `./gradlew :server:test`. It fails with 404.
- [ ] Add the route, answering `Health("ok")` through ContentNegotiation. Run again. It passes.
- [ ] Commit.

### Task 2: database and migrations

**Files:** `server/src/main/kotlin/yabrp/server/db/Database.kt`, `server/src/main/kotlin/yabrp/server/db/Migrations.kt`, `server/src/main/resources/migrations/0001_accounts.sql` to `0004_google_usage.sql`, `Application.kt`. Test: `server/src/test/kotlin/yabrp/server/db/DatabaseTest.kt`.

**Interfaces:**
- `class Database(file: Path)` with `fun <T> transaction(block: (Connection) -> T): T`. It commits when the block returns and rolls back when it throws. Foreign keys are on.
- `fun Database.migrate(scripts: List<String> = bundledMigrations())`. Script `i` moves `user_version` from `i` to `i + 1`, each in its own transaction.
- `val migrationFiles: List<String>` in order.
- `fun Application.module(database: Database)` replaces the version of Task 1. `main` reads `YABRP_DATA_DIR`, default `/data`, and opens `yabrp.db` there.

- [ ] Write the tests: applies scripts in order and sets `user_version`; a second run keeps the data; a failing script leaves the previous version and no partial table; a newer database throws and stays unchanged; a script with several statements and a trigger works; foreign keys are enforced; `migrationFiles` equals the files in the folder and file `i` starts with `%04d_` of `i + 1`.
- [ ] Run `./gradlew :server:test`. They fail. Implement. Run again. They pass.
- [ ] Run the installed server from its jar (`./gradlew :server:installDist`) and `curl` `/healthz`.
- [ ] Commit.

### Task 3: `android`

**Files:** `android/build.gradle.kts`, `android/src/main/AndroidManifest.xml`, `android/src/main/res/values/strings.xml`, `android/src/main/kotlin/yabrp/android/MainActivity.kt`, `android/src/main/kotlin/yabrp/android/ServerHealth.kt`. Test: `android/src/test/kotlin/yabrp/android/ServerHealthTest.kt`.

**Interfaces:** `fun isHealthy(body: String): Boolean`, decoding `yabrp.shared.Health`.

- [ ] Write the tests: `{"status":"ok"}` is healthy; `{"status":"down"}`, `<html>` and an empty body are not; an unknown extra field from a newer server is still healthy.
- [ ] Run `./gradlew :android:testDebugUnitTest`. They fail. Implement. Run again. They pass.
- [ ] `MainActivity` shows the app name in Compose, nothing else. No car service yet, that is I13.
- [ ] Run `./gradlew :android:assembleDebug`. Check in the merged manifest that `BLUETOOTH_SCAN` is gone and the ID is the temporary one. Check in `:android:dependencies` that `play-services-maps` is absent.
- [ ] Commit.

### Task 4: CI, notices and docs

**Files:** `.github/workflows/ci.yml`, `NOTICE`, `README.md`, `docs/development.md`.

- [ ] CI on pull requests and pushes to `main`: `permissions: contents: read`, actions pinned by commit SHA, checkout without stored credentials, wrapper check, JDK 21, `./gradlew build`.
- [ ] `NOTICE` says no third-party source is in the repo yet, and what goes there (section 16).
- [ ] README: what it is, requirements, `./gradlew build`, single-module tests, running the server. `docs/development.md`: issue to package map, migration rules, where versions, app ID and app name live.
- [ ] Run `actionlint` and `./gradlew build` on a clean clone. Commit.
