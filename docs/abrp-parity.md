# yabrp against ABRP

Every feature and behaviour of A Better Route Planner (ABRP) that we could find, what yabrp has, and what is missing. What is Premium at ABRP is free in yabrp, always.

ABRP 8.0.5 for Android was used on 2026-12-27 on an emulated phone, without an account and without Premium, with a simulated drive on the E6 from Oslo. yabrp is the state of `prototype` plus the drive branch `obd-reader` at `ce3bf36`, which is not merged yet.

## How to read it

- **ABRP**: free, account (free, but needs a login) or Premium.
- **Seen**: **app** = used in the running app. **web** = their website. **pic** = their own pictures. **help** = their help pages and articles, not seen working.
- **Size**: **S** = one screen or function. **M** = several screens, or app and server. **L** = a new data source or a whole new area.
- **Needs**: *key* = the self-hoster's Google key. *data* = charger or place data that yabrp does not have yet. *car* = a test in a real car.
- Rows are in the order in which a driver notices them. "Have" means that nothing is missing.

## 1. While driving

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 1 | Turn banner: arrow, distance, road signs, exit number, lanes, and the turn after this one | free | app | Google's guidance is built in, never run | A key, and our look around it | M | key |
| 2 | Low sheet: minutes to the **next stop** in very large type, clock and km, next charger with free plugs, battery on arrival | free | app | Battery largest, then next stop and arrival | The order of ABRP: time first, battery in its own pill on the map | S | |
| 3 | Battery pill on the map, always visible. A dot shows whether live data comes in | free | app, dot: help | Battery in the sheet, with its source in words | The pill | S | |
| 4 | Speed limit sign with own speed beside it | free | app | Nothing | Own speed from GPS. The limit comes with Google's guidance | S | key for the limit |
| 5 | Question when the battery will not last: map zooms to the change, road red, new charger as a green plus with its minutes, "-10%" at the destination, Accept and Dismiss | free | app | Warning with the reason, Replan and Ignore. The new plan comes after the tap | Work out the better plan first, show the change on the map, then ask | M | key for new roads |
| 6 | After Dismiss: a strip above the time says which speed still reaches the destination | free | app | The same advice, only when there is no signal | Show it with every low battery warning | S | |
| 7 | A faster route or a better charger is offered, with the minutes saved. Closes after up to 30 s. Dismissed offers stay away longer when they gain little | free, with live traffic and charger status Premium | pic, help | Nothing | Compare plans again during the drive | M | key |
| 8 | Labels at the forks: "+1 min", "Similar time", with the charger there. One tap changes the route | free | app | Nothing | Alternatives during the drive | M | key |
| 9 | Off the route: "Calculating route" at once, no question, map keeps following | free | app | Warning "Off the planned road" and Replan | Follow a new road without asking. The battery question stays | M | key |
| 10 | Sheet pulled up: all stops with arrival, charge and time, battery with - and +, Add stop, Share, Settings, End | free | app | Stops, Replan, End. The battery is typed in a dialog | One tap - and + in the sheet, Add stop | S | |
| 11 | Without live data the battery is an estimate that goes down with the distance | free | app | Have, and it says that it is an estimate | | | |
| 12 | Tap a stop during the drive: its details over the map | free | app | Only the list of stops | Details and change of a stop during the drive | M | |
| 13 | Sound off, warnings only, sound on. Choice of voice | free | app | Google's voice | The three choices | S | key |
| 14 | Follow the car, whole way to the next stop, north up | free | app | Google's guidance should do the first two | Buttons in our look. Sketch without a key: whole road only | S | key |
| 15 | Notification with progress line, arrival and End | free | app | Notification with the next stop, and a loud one for warnings | Progress line | S | |
| 16 | A better route appears as a notification over other apps | free | help | Warnings do | The same for #7 | S | #7 |
| 17 | No signal: red "Offline", the drive goes on | free | app | Have. The phone calculates by itself and gives advice | A sign on the map | S | |
| 18 | Speed cameras on the map and as a warning | Premium | app (switches), help | Nothing | Everything. Illegal to use while driving in some countries, so off by default | M | data: OpenStreetMap |
| 19 | Arrival: the trip ends by itself | free | app | Says "You have arrived", ends after 30 minutes or with End | | | |
| 20 | Search along the route during the drive | free | app (button) | Nothing | Chargers along the route, see #37 | M | |

## 2. At the charger

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 21 | Charging view starts by itself at the charger | free | app | Have: "At the charger" with target and minutes | | | |
| 22 | Bar with battery now, target and minutes left. With live data the real battery | free, live data: account | app | Target and planned minutes as text | The bar, and minutes left from the car's battery | S | car |
| 23 | The map shows how far the battery reaches **now**: blue road, "25 km", and the battery at the destination. It grows while the car charges | free | app | Nothing | Everything. The energy profile for it is already on the phone | S | |
| 24 | Change charger, rate, add a photo, "Were you able to charge?" | free | app | Nothing | Change charger. Ratings only among users of one server | M | |
| 25 | Charging status on the lock screen | free | pic (iPhone) | Nothing | A notification while charging | S | car |

## 3. The plan

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 26 | Totals: time, driving, charging, km, stops, **kWh**, tolls, charging cost | free | app | Time, driving, charging, ferry, km, stops | kWh is known to the planner, only not shown. Tolls and cost: see section 8 | S | |
| 27 | Edit a stop: battery on arrival with 5, 10, 15%, own charge target, power or minutes, leave at, stay for, replace, avoid | free | app | Stop page with its facts. Charger as a fixed stop | Everything except the fixed stop. This is the largest gap in planning | M | |
| 28 | An edited stop becomes a stop of the trip, with a blue dot | free | app | Nothing | With #27 | S | #27 |
| 29 | Alternatives page: each way with all its stops and arrival times, tags such as Fewer stops and Saves energy, more on request | free | app | Swipe between ways. Others are estimates | The page, and the tags from the totals | S | |
| 30 | Alternatives on the map with "+4 min", one tap chooses | free | app | Dotted road, swipe | Labels and tap | S | |
| 31 | Restaurant, café, hotel or toilet stop: ABRP lists chargers with such a place, the extra minutes and the walk | free | app | Nothing | Everything | L | data: OpenStreetMap places |
| 32 | Leave at a date and time. Battery at the start with 80, 90, 100% | free | app | Have, with a slider | The three chips | S | |
| 33 | Plan options: stops, arrival battery, avoid tolls, motorways, ferries, borders, networks | free | app | Have, except borders | Avoid borders. Low value in the Nordics | S | |
| 34 | A pale estimated road as soon as two places are known | free | app | Nothing before Plan | Road before planning. It costs one Google call | S | key |
| 35 | Drag the road to change it | free | help | Nothing | Everything | M | key |
| 36 | Long press on the map: address, Add to plan, Nearby chargers | free | app | Nothing | Everything | S | key |
| 37 | Chargers along the route with filter and + | free | app | Nothing | A list from our charger data | M | |
| 38 | Weather: forecast, season or typed in | forecast Premium, others free | app | Forecast, always, and season as a fallback | Typed weather | S | |
| 39 | Live traffic | Premium | help | With Google's routes | | | key |
| 40 | Share: link, live drive, other map app, Excel, calendar | free | app (list) | Nothing. Takes places from Google Maps | Link for users of one server, calendar | M | |
| 41 | Save plans, home, work, bookmarks | account | app (asks for login) | Last trip | Everything. No account needed at ours | M | |
| 42 | Ferry: long press on a ferry line adds it | free | help | Ferry as an own step, with and without it compared | Have the better part. Choose a ferry by hand | M | key |
| 43 | Battery chart and table | free | web | Have. We did not find them in ABRP's app | | | |

## 4. Chargers

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 44 | "5/6" free plugs in green or red on every card and on the map | free | app | Nothing | Everything | L | data: NOBIL real time for Norway, OCPI feeds elsewhere |
| 45 | Free plugs count in the plan, with a forecast | Premium | help | Nothing | After #44 | M | #44 |
| 46 | Number of plugs | free | app | In our data, not shown | Show it | S | |
| 47 | Find chargers: list and map near a place. Filter for power, plugs, network, card, places, number | free | app | Nothing | List and filter for power, network, plug, number | M | key for the map |
| 48 | Charger page: plugs, hours, address, last successful charge, photos, rating, prices, places nearby | free | app | Name, network, plug, power, source | Address and hours where the source has them. Photos and ratings: see section 8 | M | data |
| 49 | Networks: Favorite (worth a detour), Prefer (when close), Avoid (only when nothing else works) | free | app | Prefer and Avoid by typed name | Favorite, a list to choose from, networks popular in the country | S | |
| 50 | Leave out one charger in every plan | free | app | Nothing | A list of excluded chargers | S | |
| 51 | At least so many plugs | free | app | Nothing | One setting. The data is there | S | |
| 52 | Prefer toilets, trailer, dog, family | Premium | app (switches) | Nothing | Toilets from OpenStreetMap. The others have no open data | L | data |
| 53 | Charge cards and their prices | free | app | Nothing | See section 8 | | |

## 5. The car

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 54 | Live battery from a dongle | account | help | Have for the e-Golf 2019 | Test in the car | | car |
| 55 | Learns the use of this car | free with live data | help | Learns during a trip | Keep it for the next trip | M | car |
| 56 | Android Auto: map with driving panel, battery now and on arrival, free plugs, alternatives, Home, Work, chargers | Premium | pic (CarPlay, which shares its code) | Plan, stops, turns, battery and warnings | Quick places and chargers | M | key, car |
| 57 | Settings: use, maximum speed, speed compared with the limit, plugs, **battery wear** | free | app | All except use and wear | Both. Wear is 5% at ABRP | S | |
| 58 | Several configurations: winter, trailer, roof box | Premium | pic, help | Nothing | Copies of a car with their own use | M | |
| 59 | Over 1,400 cars, with picture and colour | free | app | One car | More cars. No open source has measured curves | L | data |
| 60 | Several cars | Premium | app (list) | Choice of car | With #59 | S | #59 |
| 61 | Drive and charge history, export | Premium | app (page), help | The server keeps the samples | A page for them | M | car |
| 62 | Battery from the car maker's cloud | Premium | help | Any program can send it to our server | See section 8 | | |
| 63 | Share a car or its live data | Premium | app (page), help | Nothing | For users of one server | M | |

## 6. Around it

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 64 | Real map: light, dark, low detail, satellite | free | app | Google's map with a key, sketch without | Satellite and low detail | S | key |
| 65 | Look: light, dark, by the hour, as the device | free | app | Dark, light, device | By the hour | S | |
| 66 | Landscape: banner and sheet at the left, map at the right | free | app | Works, sheet over the full width | The left column | S | |
| 67 | Results while typing, with kind of place and distance | free | app | After a tap on Search | Distance. While typing costs Google calls | S | |
| 68 | Grey lines in the shape of the answer while planning | free | app | Bar, seconds and Cancel | Grey lines. Keep seconds and Cancel | S | |
| 69 | Units, currency, language, choice of kWh or km | free | app | Metric, English | Languages first, then miles | M | |
| 70 | Holiday mode: a slider like a candy cane | free | app | Nothing | Nothing | | |

## 7. Where yabrp should not follow

All seen in the app:

- An advertisement for Premium opens during the drive.
- "Create an account" covers the arrival time during the drive.
- After Dismiss, ABRP was silent for over two minutes while the battery at the destination fell from -10% to -30%. yabrp must warn again when it gets clearly worse.
- The map said -10% while the sheet said -30%.
- At 115 km/h it still showed Charging and counted the battery up, because nobody had tapped Done. yabrp has to stop charging when the car moves.
- It never asked for the permission to send notifications, so there were none.

## 8. What we cannot offer

| ABRP | Why |
|---|---|
| Measured data of 1,400 cars | Their own, from their users. No open source has it |
| Their ratings, photos, last successful charge | Their own data. Copying it is not allowed |
| Prices per charge card | No open source. Free text of a charger where the source has it |
| Car maker clouds | Closed or paid. Our server takes the battery from other programs instead |
| Toll and charging cost in the totals | Google's toll price is a paid class of calls, and prices per kWh are missing |
| CarPlay, iPhone, Apple Watch | yabrp has no iPhone app |
| App built into the car (Android Automotive) | Google's map terms forbid it (design F4) |

## 9. What to build first

Without a key, new data or a car, and visible at once:

1. #23 reach on the map while charging, #22 the bar.
2. #6 the speed that still works, in every low battery warning.
3. #2, #3, #10 the order of ABRP's drive screen, with - and + for the battery.
4. #26 kWh, #46 number of plugs, #29 and #30 the page and labels for alternatives.
5. #27, #28, #50, #51 the stop editor, excluded chargers, minimum number of plugs.

Then #37 and #47, chargers along the route and nearby. With a Google key: #1, #5, #7, #8, #9. New data: #44 first, because every ABRP user looks for the green "5/6", then #31.

## Not checked

- Everything behind an account or Premium was not used: live data, saved plans, Android Auto, history, live traffic. Rows say help or pic.
- Dragging the road (#35) did not work with simulated fingers.
- Accept on the battery question (#5) was not tapped. A tap on a label (#8) changed the route.
- We gave no answer to "Were you able to charge?" and no rating, because they go into ABRP's public data.
