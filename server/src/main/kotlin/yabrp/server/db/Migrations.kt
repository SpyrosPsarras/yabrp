package yabrp.server.db

/** In order. The position is the version, so append only. See docs/development.md. */
val migrationFiles = listOf(
    "0001_accounts.sql",
    "0002_vehicles.sql",
    "0003_chargers.sql",
    "0004_google_usage.sql",
    "0005_charger_import.sql",
    "0006_car_settings.sql",
    "0007_charger_age.sql",
    "0008_plans.sql",
    "0009_links.sql",
    "0010_plug_ids.sql",
    "0011_unknown_power.sql",
    "0012_own_cars.sql",
    "0013_history.sql",
    "0014_drive_bounds.sql",
    "0015_saved.sql",
    "0016_saved_join.sql",
)

private fun bundledMigrations() = migrationFiles.map { name ->
    checkNotNull(Database::class.java.getResource("/migrations/$name")) { "Migration $name is missing" }.readText()
}

/** Applies the scripts that the database has not seen yet, each in its own transaction. */
// shortcut: no snapshot before a migration. The guide makes a backup before an update.
fun Database.migrate(scripts: List<String> = bundledMigrations()) {
    val version = transaction { db ->
        db.createStatement().use { it.executeQuery("PRAGMA user_version").use { row -> row.next(); row.getInt(1) } }
    }
    check(version <= scripts.size) {
        "The database has version $version, but this server only knows ${scripts.size}. Install a newer server."
    }
    for (index in version until scripts.size) {
        transaction { db ->
            db.createStatement().use {
                it.executeUpdate(scripts[index])
                it.executeUpdate("PRAGMA user_version = ${index + 1}")
            }
        }
    }
}
