# Development

## Who owns which package

Each issue works in its own package, with tests in the same package under `src/test/kotlin` and test files in `src/test/resources/<area>/`.

| Issue | Server package | API types | Migration |
|---|---|---|---|
| I3 planner core | `yabrp.server.planner` | `yabrp.shared.planner` | none |
| I4 charger import | `yabrp.server.chargers` | `yabrp.shared.chargers` | `0003_chargers.sql` |
| I5 Google and weather clients | `yabrp.server.google`, `yabrp.server.weather` | none | `0004_google_usage.sql` |
| I8 accounts | `yabrp.server.accounts` | `yabrp.shared.accounts` | `0001_accounts.sql` |
| I9 vehicles | `yabrp.server.vehicles` | `yabrp.shared.vehicles` | `0002_vehicles.sql` |
| I30 shared data server | `yabrp.server.dataserver`, and the download in `yabrp.server.chargers` | none | none |

Files that several issues touch:

- `server/.../Application.kt`. Write `fun Route.<area>Routes(...)` in your package and call it under your comment.
- `server/build.gradle.kts`. The Ktor client, Ktor auth and Bouncy Castle are already there.

## Database

`Database.transaction { connection -> ... }` in `yabrp.server.db` runs plain SQL. It commits when the block returns and rolls back when it throws. It blocks, so call it on `Dispatchers.IO` from a route. Tests use a `Database` on a file in a `@TempDir`, after `migrate()`.

Migrations are SQL files in `server/src/main/resources/migrations`. `Migrations.kt` lists them in order, and the position is the version in `PRAGMA user_version`.

1. The five issues above fill only their reserved file. They do not add files.
2. Later issues take the next number and append the file to the list. If two branches do that, Git reports a conflict in the list. The second one to merge renumbers its file.
3. Until the first release a reserved file may still change. The server does not run a file twice, so delete your local `yabrp.db` after such a change.
4. After the first release, never edit a migration. Add a new one.

A script can hold several statements. It runs inside a transaction, so do not write `BEGIN` or `COMMIT`.

The Google cache (`google-cache.db`, design 9.1) does not use these migrations. I6 drops and recreates it.

## Where things are set

| What | Where |
|---|---|
| Library and plugin versions | `gradle/libs.versions.toml` |
| Gradle version and checksum | `gradle/wrapper/gradle-wrapper.properties` |
| Temporary application ID | `android/build.gradle.kts` |
| Temporary app name | `android/src/main/res/values/strings.xml` |

The list of charger sources is `Sources.kt` in `yabrp.server.chargers`. [data-server.md](data-server.md) says how to add one and how to run the data server.

Never add `play-services-maps`. The Navigation SDK contains the Maps SDK, and `android/build.gradle.kts` excludes the separate one.
