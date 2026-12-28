# yabrp

A self-hosted EV route planner with charge stops. It is one Android app with Android Auto, and a small server that you run yourself.

The server plans trips with charge stops, hills, weather and ferries, imports open charger data, corrects a trip while you drive, and has a web page to plan in the browser. The app shows the plan on the phone and in the car, gives the turns, and reads the battery of a Volkswagen e-Golf 2019 through a Bluetooth dongle. It plans for about 250 other electric cars too, with numbers that are partly estimates. Nothing is released yet. The [design](docs/superpowers/specs/2026-12-25-yabrp-design.md) explains where it goes.

## Run your own server

You need Docker and nothing else, no key and no account. [docs/self-hosting.md](docs/self-hosting.md) has the steps.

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
docker build -t yabrp .           # the server image, without the Android SDK
```

[docs/development.md](docs/development.md) says how to start a server for tests, which issue owns which package and how to add a migration.

## Licence

MIT, see [LICENSE](LICENSE). Notices for third-party code are in [NOTICE](NOTICE).
