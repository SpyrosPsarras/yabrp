# yabrp on your phone: the first test

You need your phone, the APK file, and for the last part the car and the dongle. Part 1 and 2 need your home Wi-Fi.

## 1. Install and set up

1. Open the APK file on the phone. Android asks if this app may install apps. Allow it, go back, and tap Install.
2. Open yabrp. Type the server address, for example `http://192.168.1.10:8080`, and under Access code the code of the server. It is in the log of the first start. A test server that was started without `YABRP_TOKEN` answers only its own machine, so the phone cannot reach it.
3. Tap Connect, then choose Volkswagen e-Golf 2019.

If it says "Cannot reach your server", the phone is not on your home Wi-Fi, the address has a typing error, or it is a test server without `YABRP_TOKEN`.

## 2. At your desk: the demo

1. Tap "Where to?", search for a city, and tap it. Tap "Current position" to search for another start, or keep it and allow the location.
2. Tap Plan. A long trip that is new can take a minute or two.
3. Look at the stops, swipe to another plan, and open Plan options.
4. Tap Demo. Choose "+25% use" under Battery and "100x" under Pace, then Start demo.
5. The car drives on the map. After a while a red warning comes, and the demo waits for you. Tap Replan.
6. Go to your home screen while the demo runs, and wait for a warning at the top of the screen. It comes only if you allowed notifications. Tap it to go back.
7. Tap End. Then try the demo "No dongle". The battery is now an estimate, and "Correct the battery" lets you type it.

The demo never talks to the dongle or to your car.

## 3. In the parked car: the dongle

Another device can hold the dongle at home. If yabrp says that it cannot connect, do this part away from home. It needs no server.

1. Park, and leave the car switched on. Plug in the dongle.
2. In Android's Bluetooth settings, pair "vLinker MC-Android" or "vLinker MC". The code is 1234. Do not pair the one with IOS in its name.
3. In yabrp open Settings, Vehicle. Under "Dongle in the car" allow Bluetooth and choose the dongle.
4. Go back to Settings and open Dongle test. Tap step 1, 2 and 3, one after the other. After each step tap "Copy the text" and send it to me.
5. Write down the battery % on the dashboard at the same moment.
6. Switch the car off, wait two minutes, and tap step 2 again. It must say "The car is off" and "Requests to the car: 0".
7. Unplug the dongle before you leave the car locked and charging. Or turn on "Read battery while charging" on the dongle's card: for a car without an active alarm, dongle always plugged in, no problem known (one car).

Stop at once if the dashboard shows a warning or the alarm sounds, and tell me.

## Your first real drive

Make the plan at home, because your server answers only there. In the car tap Start drive. yabrp then follows the drive without the internet. It does not give turns yet, so use your normal navigation next to it. Without the dongle, correct the battery now and then while the car stands. If you tap Replan away from home, yabrp has no server and tells you what to do with what it knows.
