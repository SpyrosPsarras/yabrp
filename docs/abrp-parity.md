# yabrp against ABRP

Every feature and behaviour of A Better Route Planner (ABRP) that we could find, what yabrp has, and what is missing. What is Premium at ABRP is free in yabrp, always.

ABRP 8.0.5 for Android was used on 2026-12-27 on an emulated phone, without an account and without Premium, with a simulated drive on the E6 from Oslo. yabrp is the state after version 6 on 2026-12-27, for the phone. The page has the planning rows (26 to 30, 32 to 38, 40, 41, 46, 47, 49 to 51, 58, 65), and the car screen rows 1 to 6 and 21 to 23.

## How to read it

- **ABRP**: free, account (free, but needs a login) or Premium.
- **Seen**: **app** = used in the running app. **web** = their website. **pic** = their own pictures. **help** = their help pages and articles, not seen working.
- **Size**: **S** = one screen or function. **M** = several screens, or app and server. **L** = a new data source or a whole new area.
- **Needs**: *key* = the self-hoster's Google key. Maps, roads and turns work without one, from OpenStreetMap and our own road server. *data* = charger or place data that yabrp does not have yet. *car* = a test in a real car.
- Rows are in the order in which a driver notices them. "Have" means that nothing is missing.

## 1. While driving

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 1 | Turn banner: arrow, distance, road signs, exit number, lanes, and the turn after this one | free | app | Banner with arrow, distance, road, lanes and the turn after this one, from the turns of our own road server. With a key Google's guidance is built in, never run | Exit numbers and road signs as pictures | S | |
| 2 | Low sheet: minutes to the **next stop** in very large type, clock and km, next charger with free plugs, battery on arrival | free | app | Have, in the same order | Free plugs, see #44 | | data |
| 3 | Battery pill on the map, always visible. A dot shows whether live data comes in | free | app, dot: help | Have | | | |
| 4 | Speed limit sign with own speed beside it | free | app | Own speed | The limit. The live thread sends it for each piece of road | S | |
| 5 | Question when the battery will not last: map zooms to the change, road red, new charger as a green plus with its minutes, "-10%" at the destination, Accept and Dismiss | free | app | Have. It works out the better plan first, shows it on the map, then asks. In the car too | | | |
| 6 | After Dismiss: a strip above the time says which speed still reaches the destination | free | app | Have, with every low battery warning | | | |
| 7 | A faster route or a better charger is offered, with the minutes saved. Closes after up to 30 s. Dismissed offers stay away longer when they gain little | free, with live traffic and charger status Premium | pic, help | Only when the car has more battery than planned and the new plan saves at least 3 minutes. Closes after 30 s | Compare plans for traffic and busy chargers | M | data |
| 8 | Labels at the forks: "+1 min", "Similar time", with the charger there. One tap changes the route | free | app | Have: other chargers for the next stop, and other good roads when the road server knows any, with a label on the map. A tap works it out and asks, so a wrong tap changes nothing | | | |
| 9 | Off the route: "Calculating route" at once, no question, map keeps following | free | app | Have. A new road without a question | | | |
| 10 | Sheet pulled up: all stops with arrival, charge and time, battery with - and +, Add stop, Share, Settings, End | free | app | Have. Share is a button on the map | | | |
| 11 | Without live data the battery is an estimate that goes down with the distance | free | app | Have, and it says that it is an estimate | | | |
| 12 | Tap a stop during the drive: its details over the map | free | app | Have. Another charger in one tap. Battery, target and time of the next stop while the car stands | | | |
| 13 | Sound off, warnings only, sound on. Choice of voice | free | app | Have, with the voice of the phone | Choice of voice in yabrp | S | |
| 14 | Follow the car, whole way to the next stop, north up | free | app | Have, with one button for the three views | | | |
| 15 | Notification with progress line, arrival and End | free | app | Have. The line shows the trip, and the battery at a charger | | | |
| 16 | A better route appears as a notification over other apps | free | help | Have for #7 | | | |
| 17 | No signal: red "Offline", the drive goes on | free | app | Have, with a sign on the map. The phone calculates by itself and gives advice | | | |
| 18 | Speed cameras on the map and as a warning | Premium | app (switches), help | Fixed cameras of OpenStreetMap as a sign, a pin and a tone, in Norway and Sweden only. Off by default, for the server and the driver ([speed-cameras.md](speed-cameras.md)) | Average speed sections, other countries, a sign on the car screen | | data: OpenStreetMap |
| 19 | Arrival: the trip ends by itself | free | app | Says "You have arrived", ends after 30 minutes or with End | | | |
| 20 | Search along the route during the drive | free | app (button) | Chargers ahead, in the list of the drive | Other places | L | data |

## 2. At the charger

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 21 | Charging view starts by itself at the charger | free | app | Have | | | |
| 22 | Bar with battery now, target and minutes left. With live data the real battery | free, live data: account | app | Have | Test in the car | | car |
| 23 | The map shows how far the battery reaches **now**: blue road, "25 km", and the battery at the destination. It grows while the car charges | free | app | Have | | | |
| 24 | Change charger, rate, add a photo, "Were you able to charge?" | free | app | Change charger | Ratings, only among users of one server | M | |
| 25 | Charging status on the lock screen | free | pic (iPhone) | The notification shows battery and progress while charging | Test in the car | | car |

## 3. The plan

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 26 | Totals: time, driving, charging, km, stops, **kWh**, tolls, charging cost | free | app | Have, except tolls and cost | See section 8 | | |
| 27 | Edit a stop: battery on arrival with 5, 10, 15%, own charge target, power or minutes, leave at, stay for, replace, avoid | free | app | Have, except power. Minutes are Stay or Leave at | Not planned: power at a stop. The plan takes the power of the charger and the car, and learns the curve from real charges. A typed power is a guess | | |
| 28 | An edited stop becomes a stop of the trip, with a blue dot | free | app | Have, with a dot | | | |
| 29 | Alternatives page: each way with all its stops and arrival times, tags such as Fewer stops and Saves energy, more on request | free | app | Have, with tags. Most are estimates and show `~` | | | |
| 30 | Alternatives on the map with "+4 min", one tap chooses | free | app | Have. A label only where it covers no other pin | | | |
| 31 | Restaurant, café, hotel or toilet stop: ABRP lists chargers with such a place, the extra minutes and the walk | free | app | With `YABRP_AMENITIES=1`: food, toilets, shops and playgrounds within 400 m on the charger's page and in each list of chargers, and the filter Food nearby. Eat here on a charger's page makes the nearest place to eat a stop of its own for 45 minutes, which the stop can change, and the car charges at that charger meanwhile. The walk counts in the time | Not planned: the walk on real paths. Our road server knows only roads for cars, so the walk is 1.3 times the straight line | | |
| 32 | Leave at a date and time. Battery at the start with 80, 90, 100% | free | app | Have, with the three chips | | | |
| 33 | Plan options: stops, arrival battery, avoid tolls, motorways, ferries, borders, networks | free | app | Have, except borders | Not planned: avoid borders. Neither OSRM nor Google's routes can leave out a border. A stop on your side keeps the road there | | |
| 34 | A pale estimated road as soon as two places are known | free | app | Have, with time and distance. Not with Google as the source, where each road costs | | | |
| 35 | Drag the road to change it | free | help | Have: hold and pull in the app, the mouse on the page. Not with Google as the source, before there is a plan | | | |
| 36 | Long press on the map: address, Add to plan, Nearby chargers | free | app | Have, with Home, Work and Bookmark | | | |
| 37 | Chargers along the route with filter and + | free | app | Have, with filters for power, network and plugs | | | |
| 38 | Weather: forecast, season or typed in | forecast Premium, others free | app | Have. The season is a month: its usual temperature along the road, from 30 years of weather. Typed weather and the month are for one trip and only for planning. Such a plan says which weather it has, and has "Use the forecast" instead of Start drive | | | |
| 39 | Live traffic | Premium | help | With Google's routes | | | key |
| 40 | Share: link, live drive, other map app, Excel, calendar | free | app (list) | Have: the plan or the rest of a drive as text, a link to the plan, Google Maps with the stops that are left, and the calendar. The web page has the same for a plan, the calendar as a file, and a link that opens the trip | A live drive that somebody else can follow. Left out for now: the server keeps no position of a drive on purpose, and this needs one, with its own yes and end | M | |
| 41 | Save plans, home, work, bookmarks | account | app (asks for login) | Home, Work, bookmarks and trips: on the phone in the app, on the server for the page | The app shares them with the server | S | |
| 42 | Ferry: long press on a ferry line adds it | free | help | Ferry as an own step, with and without it compared | Not planned: choose a ferry by hand. The road server chooses the ferries. A stop at the port, or Avoid ferries, decides it | | |
| 43 | Battery chart and table | free | web | Have. We did not find them in ABRP's app | | | |

## 4. Chargers

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 44 | "5/6" free plugs in green or red on every card and on the map | free | app | Nothing | Everything | L | data: NOBIL real time for Norway, OCPI feeds elsewhere |
| 45 | Free plugs count in the plan, with a forecast | Premium | help | Nothing | After #44 | M | #44 |
| 46 | Number of plugs | free | app | Have | | | |
| 47 | Find chargers: list and map near a place. Filter for power, plugs, network, card, places, number | free | app | Have near any place, with filters for power, network, plugs and food nearby | | | |
| 48 | Charger page: plugs, hours, address, last successful charge, photos, rating, prices, places nearby | free | app | Name, network, plug, power, source, and with `YABRP_AMENITIES=1` places nearby | Address and hours where the source has them. Photos and ratings: see section 8 | M | data |
| 49 | Networks: Favorite (worth a detour), Prefer (when close), Avoid (only when nothing else works) | free | app | Have, with the networks of our charger data, largest first | | | |
| 50 | Leave out one charger in every plan | free | app | Have | | | |
| 51 | At least so many plugs | free | app | Have | | | |
| 52 | Prefer toilets, trailer, dog, family | Premium | app (switches) | Nothing | Toilets from OpenStreetMap. The others have no open data | L | data |
| 53 | Charge cards and their prices | free | app | Nothing | See section 8 | | |

## 5. The car

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 54 | Live battery from a dongle | account | help | Have for the e-Golf 2019 | Test in the car | | car |
| 55 | Learns the use of this car | free with live data | help | Built by the live thread: learns from drive to drive | Test in the car | | car |
| 56 | Android Auto: map with driving panel, battery now and on arrival, free plugs, alternatives, Home, Work, chargers | Premium | pic (CarPlay, which shares its code) | Plan, turns, battery, warnings, and a first page with Home, Work, saved trips, last places, search and chargers nearby. A trip starts without the phone | Free plugs, alternatives on the way | M | data, car |
| 57 | Settings: use, maximum speed, speed compared with the limit, plugs, **battery wear** | free | app | Have. Wear is the usable battery in kWh | | | |
| 58 | Several configurations: winter, trailer, roof box | Premium | pic, help | Have, as what is on the car: roof box, trailer or own, with extra consumption and a top speed. Each device has its own list | | | |
| 59 | Over 1,400 cars, with picture and colour | free | app | One car | More cars. No open source has measured curves | L | data |
| 60 | Several cars | Premium | app (list) | Choice of car | With #59 | S | #59 |
| 61 | Drive and charge history, export | Premium | app (page), help | Have for drives, on the phone: distance, battery, consumption, charge stops, chart, table to share. A drive that Android cuts off is lost | Charging at home | M | car |
| 62 | Battery from the car maker's cloud | Premium | help | Any program can send it to our server | See section 8 | | |
| 63 | Share a car or its live data | Premium | app (page), help | Nothing | For users of one server | M | |

## 6. Around it

| # | ABRP does | ABRP | Seen | yabrp today | Missing | Size | Needs |
|---|---|---|---|---|---|---|---|
| 64 | Real map: light, dark, low detail, satellite | free | app | OpenStreetMap without a key, in our night look and in a light one. Google's map with a key | Satellite and low detail | S | key for satellite |
| 65 | Look: light, dark, by the hour, as the device | free | app | Have, on the page too. By the hour is Day and night, which follows the sun where the trip starts | | | |
| 66 | Landscape: banner and sheet at the left, map at the right | free | app | Have | | | |
| 67 | Results while typing, with kind of place and distance | free | app | After a tap on Search, with the distance, and the kind of place from OpenStreetMap | Kind of place with Google as the source | S | key |
| 68 | Grey lines in the shape of the answer while planning | free | app | Bar, seconds and Cancel. They tell more than grey lines | | | |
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

## 9. What is left

Every other row above is done.

- **No new data, still open:** #40 a live drive for others, #41 the app with the server's places, #63 sharing between users, #69 languages and miles, and the small rests in #1, #4, #13 and #67.
- **New data:** #44 free plugs first, because every ABRP user looks for the green "5/6". Then #45, #18, #48, #52, #59.
- **A real car:** #22, #25, #54, #55.
- **Only the page:** consumption and charge stops on the page of a drive (#61).

## Not checked

- Everything behind an account or Premium was not used: live data, saved plans, Android Auto, history, live traffic. Rows say help or pic.
- Dragging the road (#35) did not work with simulated fingers.
- Accept on the battery question (#5) was not tapped. A tap on a label (#8) changed the route.
- We gave no answer to "Were you able to charge?" and no rating, because they go into ABRP's public data.
