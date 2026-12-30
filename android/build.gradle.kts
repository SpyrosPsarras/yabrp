plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "yabrp.android"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        // Temporary. The real ID is open (design Q4) and can never change after release.
        // -PappId and -Pabi make the build for a real car: Play refuses com.example, and takes only a smaller file.
        applicationId = providers.gradleProperty("appId").getOrElse("com.example.evplanner.temporary")
        providers.gradleProperty("abi").orNull?.let { ndk.abiFilters += it }
        manifestPlaceholders["appName"] = providers.gradleProperty("appName").getOrElse("@string/app_name")
        minSdk = 24
        targetSdk = 36
        versionCode = 12
        versionName = "10"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // The Navigation SDK needs it.
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
    }

    // The Google key is tied to the signature, so every build needs the same debug key. Without the file Android makes its own.
    val debugKey = file("${System.getenv("HOME")}/.local/sdk/yabrp-debug.keystore")
    if (debugKey.exists()) signingConfigs.getByName("debug").storeFile = debugKey

    buildTypes {
        // Shows the car screen on the Android Automotive emulator. Never published, because yabrp does not target such cars (design F4).
        create("carTest") {
            initWith(getByName("debug"))
            matchingFallbacks += "debug"
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // See SavedJoinTest.
        unitTests.all { test -> providers.gradleProperty("savedRuns").orNull?.let { test.systemProperty("savedRuns", it) } }
    }
}

androidComponents {
    // The library for Android Automotive needs it.
    beforeVariants(selector().withBuildType("carTest")) { it.minSdk = 29 }
}

// The Navigation SDK contains the Maps SDK. Both in one app do not work (design F31).
configurations.configureEach {
    exclude(group = "com.google.android.gms", module = "play-services-maps")
}

dependencies {
    implementation(project(":shared"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.car.app)
    debugImplementation(libs.car.app.projected)
    releaseImplementation(libs.car.app.projected)
    "carTestImplementation"(libs.car.app.automotive)
    implementation(libs.navigation.sdk)
    implementation(libs.maplibre)
    debugImplementation(libs.okhttp)
    coreLibraryDesugaring(libs.desugar)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.car.app.testing)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test)
}
