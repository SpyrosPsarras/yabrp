# yabrp

A self-hosted EV route planner with charge stops. It is one Android app with Android Auto, and a small server that each household runs. The [design](docs/superpowers/specs/2026-12-25-yabrp-design.md) explains what it will do. So far the repository has only the project setup.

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
