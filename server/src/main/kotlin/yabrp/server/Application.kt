package yabrp.server

import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.shared.Health
import java.nio.file.Path

fun main() {
    val dataDir = Path.of(System.getenv("YABRP_DATA_DIR") ?: "/data")
    val database = Database(dataDir.resolve("yabrp.db"))
    database.migrate()
    embeddedServer(Netty, port = 8080) { module(database) }.start(wait = true)
}

fun Application.module(database: Database) {
    install(ContentNegotiation) { json() }
    routing {
        get("/healthz") { call.respond(Health("ok")) }

        // I4: charger routes

        // I8: account routes

        // I9: vehicle routes
    }
}
