# Walks on emulated phones

`.github/workflows/walks.yml` builds this commit and the app of the last release, then starts one job for each walk. Each job
has its own emulator (API 34 without Google's apps, KVM), its own server with the made-up world of `webtest/server.js`, and
`tools/emulator/slow-line.py` in front of both. The line lets only the runner itself pass, so the map stays blank and nothing
reaches a real service. Every walk runs on 720x1600 at density 320 (360 dp, a small real phone). `drive` and `interrupt` run again on 1080x2400 at 420 (411 dp).
`walk.py` drives the app from outside with adb and UiAutomator, as a person would, and plays positions
in the irregular rhythm of a phone: one every 1 to 5 seconds.

It runs by hand (Actions, Walks, Run workflow), on a pull request with the label `walk`, and in `image.yml` before a release.

| Job | What it does |
|---|---|
| `update` | Installs the app of the last version given to users: the highest tag vX.Y.Z before this commit (`last-release`), sets it up with the fake dongle, chooses the light look, saves Oslo (fake) as Home, turns on Read battery while charging, saves a trip with a stay at the shops and excludes its charger, then installs this build over it. Server, car, look, Home, saved trip, excluded charger, the dongle and its switch must be there, and the saved trip must plan with the same stay and without the excluded charger. Then Where to? Bergen (fake) on the first screen begins a new trip with nothing of that one, and one tap on the trip before, via Shopping, brings it back with its plan and its stay |
| `drive` | Plans with search, a stop at the shops and a charge stop, starts the drive, misses an exit and comes back, arrives at the charger with a low battery, charges without values for longer than planned, then with values typed by the driver, drives on to the shops and to the destination. After the typed value the app may not ask "Charged at ...?" |
| `big` | `drive` in landscape, with the largest letters of Android (font scale 2) |
| `slow` | Plans on N3 of `docs/development.md` (100 kbit/s, 500 ms). When the app asks for a new road after the missed exit, the answer is cut halfway: the phone changes from Wi-Fi to mobile data and nothing passes for 25 s. The new road must arrive whole afterwards. Then the car drives past its charge stop beside the road without stopping: the battery may drop at once by at most the plan's energy for 2 km back to that charger and 2 km out again, and 1 point (the tracker of 0.9.1 takes that way without a battery value, see docs/development.md), else by 2. From 2.2 km after the charger on a plan may lead back to it only when the screen says the battery is low (no other charger in reach) |
| `blind` | `slow` with 40% typed by the driver at the start, so that from 2.2 km after the charger on nothing may lead back to it and the battery may not be better than the typed 40% minus the plan's road since then and 2 points, on a Wi-Fi that Android never calls validated: the line refuses Android's own check (`generate_204`), so the app gets no callback for the new network. In `slow` the line answers that check itself, as a real network does |
| `dongle` | A drive with the fake dongle of debug builds (`FileDongle.kt`), whose values the walk writes into `files/fake-dongle.txt` as the car drives (`car.txt` of the artifact). The dongle reads the car at home, the drive shows the battery from the car, a car that empties faster than planned gives a low warning before the charger, which ends by itself within about 2 minutes after the arrival while no warning for a later stop starts there, a DC charge waits for Read, then shows 38 kW and offers Always, the battery rises with the charge, the end of the charge needs no question, and Always has turned on "Read battery while charging" |
| `dongle-far` | At a real car's rate: over 20 km to Trondheim (fake) at up to 100 km/h with no charge stop, and the fake dongle tells a car that uses 40% more than the plan. A low warning must come at least 3 km before the destination, and there the battery on the screen must be the car's |
| `charge-tap` | Arrives low at a charger whose car tells nothing (the fake dongle reads no state), waits until the quiet time of the stop is over (its planned stay and 10 minutes), taps Charging on the warning, and stands 8 minutes more: no low warning may come back while the car charges. About 30 minutes |
| `leave` | The car stands 3 minutes at its charger, tells nothing, and drives on: from 250 m on no new plan and no text may lead back to the charger |
| `climb` | No dongle. On the stretch of 7.5 km where the plan uses most, the phone repeats one position for 5 minutes while the car drives on, then finds the right place: the battery on the screen may be at most 2 points above the plan there |
| `climb-past`, `climb-past-silent` | By hand only, with the input `jobs`: no dongle, the car passes its charger without charging, is seen 1.2 km past it, and then the phone has no new position for 13 km (`climb-past` gives the old place now and then, `climb-past-silent` nothing). At the first position after the gap, 10 km or more from the charger, and 2 km later, the battery may be at most 2 points above what the plan's road needs without the charge |
| `maps`, `maps-land` | Google Maps leads, on 1080x2400 at 420 (411 dp) and in landscape on 720x1280 at 320 (640 x 360 dp). A stand-in app takes the place of Google Maps (`catcher/`, package `com.google.android.apps.maps`; it only shows and logs the link). One tap on the button Google Maps: the link has the stops that are left, in order, and navigates. Back in yabrp the card Google Maps leads has Open and Use yabrp. Leaving the road gives a new plan: with the same stops the card stays, with others it says New stops. Skip at the charger: New stops, Send, and the new link has the stops without it. The app killed: Google Maps still leads. Use yabrp: the turn card is back. Then, while the car stands, Add stop: the search has last places, "Loo" leaves only fitting rows, Lookout (fake) is chosen, the question names it with what it costs, Accept puts it into the plan, the driver types the battery 14 points lower, and Undo more than 2 minutes later takes the stop out again without bringing the old battery back. Plan again from here: the charger skipped 500 m before it is not in the new plan, or the plan says why. The steps are a list in `job_maps`, so that more can come |
| `narrow` | `drive` at 720x1600 and density 420, 274 dp wide, narrower than any phone. It may look ugly, but no step may fail |
| `long` | Only before a release, or by hand with the input `long`: 40 minutes of driving on the road to Lillehammer (fake), with a charge stop, three detours that bring new roads, and six times Settings or the home screen in front for 2 minutes. Each step is red on a map that draws no frame for 5 s, on the watchdog and on MapLibre's copy error |
| `demo` | With a made-up ferry on the last part of its road (`YABRP_FAKE_FERRY`, off for every other walk). First the pins of a list: the server has 14 chargers close together beside the road (`WALK_CLUSTER`), Chargers on the way shows them as pins and dots (the map logs where, debug builds only), three double taps zoom in and more of them become pins, a tap on a pin and one on a dot choose the card of that charger, and Show the whole trip zooms out. After the demos, Alternatives with a way with and one without the ferry: a tap on the label of another way and on the pale road of the best plan give the right card the border, Back leaves the plan as it was, and Use takes the way that is shown. In between The demo of debug builds on a plan of 60 km, at 1x, 5x, 20x and 100x. 6 s of each as frames 100 ms apart (`frames/<pace>/strip.png`), and the screen must change in at least a quarter of them. With `setprop log.tag.yabrpArrow VERBOSE` the map logs where each frame draws the arrow (`frames/<pace>/arrow.txt`). In each half second the arrow must drive 0.75 to 1.33 times the speed that the car tells, times the pace; at most one half second may be off, and it may never step back by more than 3 m |
| `interrupt` | On the way to the charge stop: screen off for 35 s, Settings in front for 35 s, then the app killed as Android does when it needs the memory, and opened again. The drive must go on with its battery and its next stop, and the charge stop must still be open when the car gets there. Then the car leaves the charger early, with no dongle to tell what it charged. When the screen says Way back, one tap on Skip must end it at once, and no new plan may lead back after it |

Each step checks what can fail: texts on the screen, no crash or ANR in logcat, no `ERROR` in the server log, no line of the map's
watchdog ("The map drew nothing for") and no "out of range destination coordinates" of MapLibre. With `setprop log.tag.yabrpArrow
VERBOSE` the map logs each frame that it really drew, each position, and when it is seen: while the car moves and the map is seen,
5 s without a frame make the step red (`map-gaps.txt`). It keeps a
picture and the screen as XML in `steps/`. At the end `sheet.py` makes `sheet.png` and `table.md`. The artifact `walk-<job>`
keeps them for 7 days with `logcat.txt`, `server.log`, `positions.csv`, `plan.json`, the log of the line, and
`refused-hosts.txt`: what the app asked for outside.

The trip: from 1.7 km south of the made-up charger at 63.4° N 10.5° E with 12% battery, to "Shopping centre (fake)" with a stay,
and on to "Trondheim (fake)". The positions follow the road of the plan that the server made for the app.

## Run one on your own emulator

```sh
./gradlew :server:installDist :android:assembleDebug
WALK_NEW_APK=android/build/outputs/apk/debug/android-debug.apk python3 tools/walks/walk.py drive walk-out
```

It needs Node 24, Java 21, adb with exactly one emulator, Pillow for the contact sheet and imageio-ffmpeg for the frames of the demo.

## What the walks cannot see

- The fake dongle answers as an ELM327 in an e-Golf with the formulas of `EGolf.kt`. A real car, its timing and its faults are not in it.
- The map has no tiles, only the road line, the pins and the arrow. On a blank map a road that moves along itself does not change the picture, so the frames alone cannot show a jerky arrow. That is why the demo walk reads the arrow from the log.
- Where a new road begins comes from the plan on the server, not from the screen.
- The turns come from the made-up server: right, left, a roundabout and the arrival on each leg. Google's guidance needs a key and is not walked.
- Timing on a shared runner is not that of a phone. A step waits for a text, never for a fixed time.
