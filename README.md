# yabrp

A self-hosted EV route planner with charge stops. It is one Android app with Android Auto, and a small server that you run yourself.

The server plans trips with charge stops, hills, weather and ferries, imports open charger data, corrects a trip while you drive, and has a web page to plan in the browser. The app shows the plan on the phone and in the car, gives the turns, and reads the battery of a Volkswagen e-Golf 2019 through a Bluetooth dongle. That is also the only car so far. Nothing is released yet. The [design](docs/superpowers/specs/2026-12-25-yabrp-design.md) explains where it goes.

## Build and test

You need JDK 21 and the Android SDK. Set `JAVA_HOME` and `ANDROID_HOME`, and accept the SDK licences once with `sdkmanager --licenses`. Gradle downloads the SDK packages it needs.

```sh
./gradlew build
```

This builds and tests `shared`, `server` and `android`. For one part:

```sh
./gradlew :server:test
./gradlew :android:testDebugUnitTest
./gradlew :android:assembleDebug   # android/build/outputs/apk/debug/android-debug.apk
```

## Run the server

```sh
./gradlew :server:installDist
mkdir -p data
YABRP_DATA_DIR=./data server/build/install/server/bin/server
curl http://localhost:8080/healthz   # {"status":"ok"}
```

Without `YABRP_DATA_DIR` the server uses `/data`.

[docs/development.md](docs/development.md) says which issue owns which package and how to add a migration.

## Licence

MIT, see [LICENSE](LICENSE). Notices for third-party code are in [NOTICE](NOTICE).
