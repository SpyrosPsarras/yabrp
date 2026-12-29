# Measuring the battery and the mobile data of the phone

How much battery and mobile data yabrp costs the phone, measured, not estimated. One standard drive that anybody can repeat, numbers per state of the phone with their spread, and the ten largest users of each. Whoever makes yabrp lighter runs the same measurement again and compares.

The emulator gives exact bytes, CPU time per thread, frames, GPS time, wakelocks and the work of the garbage collector. It gives no milliamp-hours: its battery is made up. True mAh come only from a real phone, with the Battery test page of a test build.

## The standard drive

`android/src/debug/assets/standard-drive.csv`, made once by `tools/measure/make-drive.py` from a plan of the dev server. Its first lines hold the trip as the app's trip link: Oslo S to Minnesund on the E6, 75 km, with one charge stop at Recharge Esso Kløfta (charge to 45%, start with 40%), in a Volkswagen e-Golf 2019. Then one line a second: time, position, speed and the state of the phone. The speeds are those of the plan, so the drive runs in real time: 66 minutes.

| Part | Time | The phone |
|---|---|---|
| f planning at home | 5 min, before the drive | yabrp open. Search Lillehammer, plan from the current position, look at the next plan and back, move the map six times, open the trip of the drive from its link, plan it |
| a drive | minute 0 to 13 | yabrp in front, screen on. In minute 2 the car misses a turn and drives a 5.8 km detour through the city, up to 1.2 km away from the road of the plan |
| b drive | minute 13 to 31 | screen off. From minute 15 to 20 the phone has no network |
| d at the charger | 10 min | yabrp in front, screen on, the car stands at the charger |
| c drive | the next 13 min | another app (Settings) in front, screen on |
| a drive | the last 12 min | yabrp in front again, until the destination |
| e no trip | 10 min after the end | yabrp in the background, screen off |

Every part runs in real time, because almost everything that costs depends on time: the calls every 30 s, the GPS, the frames.

## On the emulator

```sh
# On the machine of the emulator, with a built debug APK and server of the version to measure:
python3 tools/measure/run.py android-debug.apk server/build/install/server <data template> <out folder>
# Several runs of several versions, in turns:
sh tools/measure/series.sh 3 <data template> runs v7=builds/v7 next=builds/next
python3 tools/measure/report.py v7=runs/v7-1,runs/v7-2,runs/v7-3 next=runs/next-1,runs/next-2,runs/next-3
```

The data template is a data folder of the server with the chargers of Norway imported (`server import-chargers NO`). Each run starts a server of the version on port 8090 with a copy of it, `YABRP_SOURCES=dev`, and `tools/measure/counter.py` in front of it on 8091. The app talks to `10.0.2.2:8091`. Each run installs the app from zero, connects, chooses the e-Golf, and starts in the state of a new user: the map cache is empty. With `MEASURE_KEEP_MAP=1` it keeps MapLibre's cache (`files/mbgl-offline.db`) of the run before and removes everything else of the app, so the run drives the same road a second time. The emulator `measure` is an API 36 phone with Google Play services, 720x1600, 4 cores and 4 GB, on mobile data only (Wi-Fi off), unplugged (`dumpsys battery unplug`), with a screen timeout of 30 minutes so that only the harness switches the screen off. Positions go to the emulator console with `geo fix` once a second, with the speed. yabrp gets them as from GPS, at the rate it asks for.

At the end of each part the harness keeps:

| What | How | Exact? |
|---|---|---|
| Bytes of the app, up and down | `TrafficStats.getUidRxBytes` and `TxBytes` of the app's UID, read by the app itself in a debug build (`android/src/debug/.../Meter.kt`). Android's own count per UID from `dumpsys batterystats` is the check | yes, IP packets with headers |
| Requests to the yabrp server, by route | `counter.py`: the bytes on the TCP connection of each request, headers included | yes |
| Map downloads | MapLibre's OkHttp client gets counting sockets (all bytes, TLS included) and a counter of each response body by kind: tiles, glyphs, sprites, style, tilejson | yes |
| Do the parts add up? | the API and the map sockets are 95 to 96% of the UID bytes. The rest is the IP and TCP headers: with 52 bytes for each counted packet the sum is 100% of the UID total within 1% | the 52 bytes are an assumption |
| Radio wake-ups | transfers of the API and the map, joined when less than 10 s apart. Each group counts as one wake-up | from the times of the transfers |
| CPU per thread | `utime` and `stime` of `/proc/self/task/*/stat`, by the app itself | yes, in steps of 10 ms |
| Frames | `dumpsys gfxinfo`, frames that the app's window drew. MapLibre draws into a TextureView, so its frames are in it | yes |
| Frames of each map | `MapFrames` in `LibreMap.kt` counts the frames that MapLibre finished, for the map of the phone and the map of the car | yes |
| Tiles by zoom | the zoom of each tile from its address, so the report splits the tiles of each part by zoom | yes |
| GPS on, wakelocks, wakeup alarms, jobs | `dumpsys batterystats` for the app's UID, reset at the start of each part | Android's own count |
| Garbage collection | `Debug.getRuntimeStats()`: number, time, bytes allocated | yes |
| Log lines | `logcat --pid` of the app | yes |

What the emulator cannot tell:

- mAh. Its battery is made up. The tables never show mAh from it.
- GPU work. The emulator draws with SwiftShader on the host, so the GPU work of the map shows as CPU time of MapLibre's render thread (`TextureViewRend`), mostly kernel time. On a phone the same work goes to its GPU.
- Bluetooth and the dongle. The emulator has no dongle, so the reading every 5 s (`ROUND_MS` in `DongleReader.kt`) is not in these numbers.
- The power of the radio. The wake-ups are counted, what they cost depends on the phone and the network.


## Baseline

Version 7 is 54f5f44 with the counters of the debug build added (`android/src/debug` and its OkHttp line, nothing else). The branch is `ui-abrp-style` at 7fca909 with the same counters and parts of the Battery test page, unused. Each has one full run so far; the spread comes with the next runs. Another script may have sent positions to the emulators of the same machine during the branch's run. Its replans and warnings came at the same places as in v7 (five at 1.9 km into the detour, the low warning at km 34), so nothing shows that positions reached it. The plans had no weather: the free weather service did not answer the dev server (`WEATHER_UNAVAILABLE` in its log), so every plan used careful weather. Per hour means per hour of that part.

### Data per part

| Part | Version | Minutes | UID down KB/h | UID up KB/h | yabrp API KB/h | Map KB/h | Requests/h | Radio wake-ups/h |
|---|---|---|---|---|---|---|---|---|
| f planning at home | v7 | 5.0 | 62,302 | 456 | 1,724 | 58,527 | 452 | 36 |
| f planning at home | branch | 5.0 | 56,258 | 463 | 1,801 | 52,626 | 452 | 36 |
| a drive, yabrp in front | v7 | 25.2 | 6,868 | 219 | 919 | 5,841 | 281 | 136 |
| a drive, yabrp in front | branch | 25.2 | 8,825 | 229 | 1,013 | 7,646 | 315 | 133 |
| b drive, screen off | v7 | 17.7 | 3,814 | 163 | 194 | 3,588 | 230 | 112 |
| b drive, screen off | branch | 17.7 | 6,053 | 217 | 205 | 5,749 | 379 | 115 |
| c drive, other app in front | v7 | 13.0 | 2,311 | 211 | 1,119 | 1,242 | 208 | 120 |
| c drive, other app in front | branch | 13.0 | 5,797 | 199 | 1,299 | 4,433 | 194 | 129 |
| d at the charger | v7 | 10.0 | 6,012 | 148 | 256 | 5,652 | 168 | 120 |
| d at the charger | branch | 10.0 | 179 | 111 | 268 | 0 | 120 | 126 |
| e no trip, background | v7 | 10.5 | 11 | 10 | 19 | 0 | 11 | 11 |
| e no trip, background | branch | 10.5 | 12 | 10 | 20 | 0 | 11 | 11 |

The whole run, 81 minutes:

| | v7 | branch |
|---|---|---|
| UID bytes down / up | 10,752,903 / 250,601 | 11,507,190 / 262,439 |
| Android's own count down (batterystats) | 10,132,470 | 10,994,510 |
| Map, on its sockets | 9,644,428, 88% of all | 10,290,177, 87% of all |
| Map tiles | 130 requests, 9,036,385 bytes of body | 178 requests, 9,383,710 |
| Map glyphs | 5 requests, 228,312 | 5 requests, 228,312 |
| yabrp API, up and down | 878,014 | 1,054,983 |
| of that, 22 to 25 replans | 366,204 | 424,213 |
| of that, 125 to 127 live calls | 332,196 | 356,197 |
| 2 plans | 137,441 | 143,297 |
| New TCP connections to the server (each a TLS handshake behind https) | not counted yet | 5 for 165 requests, with setup |
| Requests that ask for gzip / answers in gzip | not counted yet | 165 / 0: Android's HttpURLConnection asks by itself, the server does not compress |
| API + map + 52 bytes for each packet, against the UID total | 100.4% | 100.4% |

Android's count per UID is 4 to 6% below TrafficStats: batterystats reads the counters only now and then, so its last minutes are missing.

**Where the replans come from.** v7 asked for 25 new plans, the branch for 22. Five belong to the script: during the missed turn the app asks once a minute while the car drives the detour, and each new plan leads elsewhere than the detour goes. The other 20 (v7) and 17 (branch) come after the charger. The script leaves the charger after 10 of the 15 planned minutes, without a dongle, and nobody answers "Did you charge? To how much?". So the app keeps the battery it had on arrival (about 20%), counts it down, and warns at km 34 that Minnesund is out of reach. From then on it asks for a new plan once a minute until the destination, without waiting longer between them. In v7 the server answered with two plans, then four invalid ones, then 14 times with no plan (`notfound`, 510 bytes each), at a battery of 0%. A real driver with a dongle or an answer would not get there, but an unanswered question or a lost dongle leads to the same loop.

### Battery causes per part

Wakelocks and notifications are Android's own count, which it keeps only while the screen is off, so they are in part b only.

| Part | Version | App CPU s/h | Map render thread s/h | Other busiest threads s/h | Frames/s | GPS on | Notifications/h | Wakelock s/h | GC/h | Allocated MB/h | Log lines/h |
|---|---|---|---|---|---|---|---|---|---|---|---|
| f | v7 | 564 | 225 | RenderThread 110, Worker 104 | 2.0 | 1% | | | 83 | 627 | 1,344 |
| f | branch | 537 | 203 | Worker 108, RenderThread 102 | 1.6 | 1% | | | 48 | 607 | 1,404 |
| a | v7 | 1,680 | 1,449 | RenderThread 121, main 60 | 2.1 | 100% | | | 79 | 495 | 410 |
| a | branch | 1,595 | 1,303 | RenderThread 152, main 79 | 2.5 | 100% | | | 100 | 975 | 493 |
| b | v7 | 1,383 | 1,276 | main 64, Worker 16 | 0.0 | 100% | 494 | 121 | 142 | 449 | 355 |
| b | branch | 1,557 | 1,421 | main 79, Worker 18 | 0.0 | 100% | 501 | 120 | 240 | 875 | 653 |
| c | v7 | 1,576 | 1,458 | main 54, Worker 31 | 0.0 | 100% | | | 203 | 643 | 203 |
| c | branch | 1,310 | 1,174 | main 68, Worker 29 | 0.0 | 100% | | | 272 | 1,018 | 212 |
| d | v7 | 113 | 60 | Worker 20, main 16 | 0.1 | 100% | | | 24 | 163 | 168 |
| d | branch | 53 | 19 | main 17, RenderThread 8 | 0.1 | 100% | | | 18 | 154 | 30 |
| e | v7 | 63 | 42 | Worker 16, main 3 | 0.0 | 3% | | | 17 | 39 | 17 |
| e | branch | 63 | 30 | Worker 20, RenderThread 7 | 0.1 | 3% | | | 6 | 45 | 17 |

1,440 s/h is 0.4 of a core all the time. The map render thread is `TextureViewRend`, MapLibre's renderer.

## The largest users, ranked

From the runs above. "Per run" is the 81 minutes of the standard drive.

### Battery

| # | What | Number | Where | Idea that costs the driver nothing |
|---|---|---|---|---|
| B1 | The map draws while nobody sees it | render thread 1,276 to 1,458 CPU s/h with the screen off (b) and with another app in front (c), as much as with yabrp in front | `PhoneMaps.kt`, `KeylessTripMap`: the MapLibre view is started in `LibreMap.init` and stopped only in `close()`. The Google maps beside it get `onStart`/`onStop` from the lifecycle, this one not | `LifecycleStartEffect` and `LifecycleResumeEffect` for the keyless map, as for the Google ones. Also stop `car()` gliding while stopped |
| B2 | The map draws every move of the car | render thread 1,303 to 1,449 CPU s/h with yabrp in front, 2.1 to 2.5 frames/s of the window | `LibreMap.car()`: a glide of up to 1 s at `FRAME_MS` 30 ms after each fix | Fewer frames per glide at low zoom or high speed; no glide when the shift is below a pixel |
| B3 | GPS on all the time | 100% of the drive, also the 10 minutes at the charger | `Gps.kt`, high accuracy every 5 s | At a charger or standing still: low power or a longer interval until the car moves |
| B4 | Radio wake-ups | 112 to 136 an hour while driving, mostly one live call every 30 s | `Driving.kt`, `FLUSH_MS` | Send the samples less often (branch less-data); join them with other calls |
| B5 | The ongoing notification | posted 494 to 501 times an hour with the screen off, each with about 0.2 s of a system wakelock (120 s/h) | `LiveService.onCreate`: `combine(...)` posts again whenever the text or the metres to the turn change | With the screen off, post only when the turn or a warning changes |
| B6 | A replan loop without a plan | 14 refused replans, one a minute, at a battery of 0% | `LiveDrive`, the low warning asks again every minute | Wait longer after each refused plan, as for a question that ran out |
| B7 | Memory churn | 450 to 1,018 MB allocated and 79 to 272 collections an hour while driving; the branch allocates about twice as much as v7 | not located yet: needs an allocation profile | Find the allocation in a profile first |
| B8 | Map work while planning | 225 s/h of the render thread, 2 frames/s | the plan map | small; the planning lasts minutes |
| B9 | Logging | 200 to 650 lines an hour while driving, 1,350 while planning | not split by tag yet | Count by tag in the next run |
| B10 | The dongle every 5 s | not measured: the emulator has no dongle | `DongleReader.kt`, `ROUND_MS` | Measure with the Battery test page in the car first |

Checked and not a cost of a real drive: `TICK_MS` 250 ms in `Driving.kt` belongs to the demo only. A real drive ticks every 5 s.

### Data

| # | What | Bytes per run | Where | Idea that costs the driver nothing |
|---|---|---|---|---|
| D1 | Map tiles | 9.0 to 9.4 MB of body, 130 to 178 tiles of 53 to 70 KB on average; with the rest of the map 87 to 88% of all data | `LibreMap`, OpenFreeMap vector tiles, an empty cache at the start | A larger offline cache for the trip ahead, less prefetch of other zooms, no tiles while the map is stopped (B1) |
| D2 | Map tiles while nobody sees the map | 3.6 to 5.7 MB an hour with the screen off, 1.2 to 4.4 MB an hour with another app in front | as B1 | as B1 |
| D3 | Replans | 366 to 424 KB, 40 to 42% of all API data | `LiveDrive` replan, no compression | gzip (less-data), fewer replans (B6) |
| D4 | Live calls | 332 to 356 KB in 125 to 127 calls | `Driving.kt` `FLUSH_MS`, `Outbox.kt` | Fewer calls and gzip (less-data) |
| D5 | Glyphs | 228 KB | the map style | keep them in the app's assets |
| D6 | Plans | 94 KB for Lillehammer, 43 KB for the standard trip (v7); the battery array is 57 to 63% of a plan's JSON (measured in the server's saved plans) | `Plan.battery` | gzip (36 to 38% of the size), fewer battery points or fewer decimals |
| D7 | TLS and HTTP headers of the map | 0.4 to 0.7 MB (sockets minus bodies) | OkHttp of MapLibre | fewer, larger requests come with D1 |
| D8 | IP and TCP headers | about 4% of the UID bytes | | come down with the bytes above |
| D9 | Road lookups | 29 KB in 8 calls | `Driving.lookForRoads` | gzip |
| D10 | Charger search, search, status | under 10 KB | | |

## True mAh on a real phone

A test build has Settings, Battery test. It plays the standard drive as a real drive on your server: the samples go to the server and GPS runs, but the positions come from the file, so the phone can lie at home. It reads Android's battery counter (`BATTERY_PROPERTY_CHARGE_COUNTER`) and `CURRENT_NOW` every 10 seconds, with the bytes and CPU time of yabrp, the screen brightness, the temperature and whether the screen is on and yabrp shown. The result has no place, position or name.

1. Install the test build. Connect to your server, allow the location in yabrp, and choose OpenStreetMap under Settings, Appearance, Map. Google's guidance is not part of the test.
2. Charge to at least 60%, then unplug. Switch off automatic brightness and battery saver. Leave mobile data on.
3. Open Settings, Battery test, and tap Start the test. Lay the phone down and stay near it.
4. It tells you, with a vibration and its voice, when to press the power button, when to turn the screen on and show yabrp, when to open another app, and when to open yabrp again.
5. After the drive, press the power button and leave the phone for 10 minutes. Then open yabrp again. The last part is a still picture of the drive for 10 minutes.
6. Tap Share the result. Do the test three times, on different days if you like.

The test takes about 1 hour 40 minutes: a black page for 10 minutes, the drive of 66 minutes, at least 10 minutes in the background, and the still picture for 10 minutes.

**What yabrp costs.** yabrp in front (a) minus the still picture is yabrp's own work on top of the screen. The still picture minus the black page is what the pixels of the drive screen cost. Screen off (b) has no zero line of its own; the background part (e) is close to one only because yabrp does little there (63 CPU s/h on the emulator).

**How long a part must run.** The counter moves in steps, and each reading can be off by one step at each end. For two runs to tell 5% apart, that error must stay below 2.5% of what the part uses: minutes = 2 × step (mAh) / 0.025 / current (mA) × 60. The result file has the smallest step it saw and this number for each part. With steps of 1 mAh, a part at 300 mA needs 16 minutes and a part at 20 mA needs 4 hours. So the screen-on parts of one test can tell 5% on such a phone, the screen-off parts only over several tests added up. A phone with finer steps needs less.

## A guard in CI

Two tests run without an emulator and fail when a change makes the data worse by accident:

- `server/.../WireBudgetTest.kt` plans a trip of about the standard drive on the made-up world and sends one live call as the app does. Today: 31,407 bytes for the plan, 486 up and 1,134 down for a live call. The budgets are 33,000, 520 and 1,200, and an hour of live drive, 120 calls, at most 200,000 bytes. The made-up world has other roads than the real one, so these numbers guard the trend, not the real size. Lower them when a change makes the bytes smaller.
- `android/.../WireBudgetTest.kt` holds the samples to at most 120 calls an hour with at most 6 positions each.

## What is uncertain

- One run per version so far. The spread needs the next runs.
- The emulator gives no mAh, and its GPU work shows as CPU time of the render thread. A phone's GPU does it with other power.
- The dongle and Bluetooth are not measured.
- The plans had no weather forecast, so new weather every 30 minutes did not happen.
- Each run starts with an empty map cache, as for a new trip. A road driven before costs fewer tiles.
- The radio wake-ups count transfers of the app that are more than 10 s apart. What a wake-up costs depends on the phone and the network.
- The share of headers uses 52 bytes per packet, which is an assumption.
