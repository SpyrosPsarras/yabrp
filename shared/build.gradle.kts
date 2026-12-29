import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
    // The Android module compiles for Java 17.
    compilerOptions.jvmTarget = JvmTarget.JVM_17
}

java {
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(libs.kotlinx.serialization.json)
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // See RandomDrivesTest.
    providers.gradleProperty("drives").orNull?.let { systemProperty("drives", it) }
}
