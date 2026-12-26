plugins {
    alias(libs.plugins.kotlin.jvm)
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
    implementation(libs.ktor.serialization.json)
    implementation(libs.sqlite.jdbc)
    runtimeOnly(libs.logback)

    // Not used yet. Here so that parallel issues do not all edit this file.
    // I4 and I5: calls to Google, Open-Meteo and the charger sources.
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.client.mock)
    // I8: device tokens, admin login and Argon2id.
    implementation(libs.ktor.server.auth)
    implementation(libs.bouncycastle)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
}

tasks.test {
    useJUnitPlatform()
}
