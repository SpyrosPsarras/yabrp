plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass = "yabrp.server.ApplicationKt"
}

dependencies {
    implementation(project(":shared"))
    implementation(platform(libs.ktor.bom))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.rate.limit)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.body.limit)
    implementation(libs.ktor.server.compression)
    implementation(libs.ktor.server.conditional.headers)
    implementation(libs.sqlite.jdbc)
    runtimeOnly(libs.logback)

    // Not used yet. Here so that parallel issues do not all edit this file.
    // I4 and I5: calls to Google, Open-Meteo and the charger sources.
    implementation(libs.ktor.client.cio)
    // I5: the public OSRM server speaks only TLS 1.3, which CIO cannot.
    implementation(libs.ktor.client.java)
    implementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.client.mock)
    // I8: device tokens, admin login and Argon2id.
    implementation(libs.ktor.server.auth)
    implementation(libs.bouncycastle)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    // A made-up NOBIL stream.
    testImplementation(libs.ktor.server.websockets)
}

tasks.test {
    useJUnitPlatform()
}
