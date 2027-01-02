# How yabrp looks and works

yabrp follows the layout, order and density of A Better Route Planner (ABRP), so that an ABRP user needs no explanation. This page is the reference for the browser page and the Android app. Its sources are ABRP's website 8.0.5 and its Android app 8.0.5, used without an account on 2026-12-26 and 27, with a simulated drive. What the app does and yabrp does not is in [abrp-parity.md](abrp-parity.md).

We copy the layout, never ABRP's code, icons, images, logo, name, colours or texts (design F16 and R14). **D** marks a deliberate difference from ABRP.

## Frame

The map fills the window. Everything else floats on it.

| | Wide, from 801 px | Phone, up to 800 px |
|---|---|---|
| Panel | Card at the left, 420 px wide, 16 px from the edges, as tall as its content | Sheet from the bottom, over the full width |
| Map buttons | Round, top right | The same |
| Settings | Panel at the right, full height | Full screen |
| Plan options, menu of a place | Dialog in the middle | Dialog from the bottom |
| Battery line and table | Second card below the map, opened with a map button | At the end of the high sheet |

The sheet of the page has two heights, and the one of the app three. Low shows the summary and leaves the map visible. Middle, only in the app, is up to 60% of the screen plus the main button. High ends 56 px below the top (ABRP's app: 75). The sheet is never higher than its content. Drag the handle or the title, or tap the handle. In the app a finger on the list opens the sheet first and then scrolls. Every panel has Back at the left, the title in the middle and Plan options at the right.

## Main flow

1. **Home.** Search field, Plan options, and the car with its battery slider. Home, Work, bookmarks and saved trips are chips, and the last trip is one tap away. A long press on the map saves a place, Save under a plan saves the trip. The page keeps them on the server.
2. **Search.** The panel grows to full height. Recent places first, then results. One tap chooses. With typed text only what fits it is in the list.
3. **Your trip.** One row per place: grip to move it, name, menu. Below: Add stop, Reverse, the car, and the wide Plan button. The map already shows the plain road, pale, with its time and distance without charging. Pull it, and the trip gets a stop there. With Google as the source there is no road before the plan, because each one costs. The menu of the start has the battery when you leave and the departure time. The menu of the destination has Arrival: Any time or Arrive by. Leave at and Arrive by end each other, and the other menu says so. With Arrive by the plan has "Leave 14:20" at its top, or "Leave now · 25 min late".
4. **Plan.** See below. When a setting changes, Plan again appears at the bottom. ABRP's app does the same: Drive stays at the bottom, also when the list scrolls, and turns into Replan when the plan is old or changed.
5. **Stop.** Tap a stop in the list or on the map. The map moves to it. The cross goes back. Here you set the battery on arrival, an own charge target, and when to leave, or choose another charger. A charger with a wish becomes a stop of the trip, with a dot. A charger can also be left out of every plan.
6. **Chargers.** Along the road from the plan, or near a place after a long press on the map (page: the right button too). The map shows only the strongest charger of each stretch.

**Share** on the web page gives a link with the trip in it, after the #, so that no server sees or keeps it. It opens the page or the app. Car and settings stay those of whoever opens it.

Back, the back gesture and Escape go one step back.

**A new trip.** Where to?, Home, Work and bookmarks on the first screen, a saved place or trip, a place shared from Google Maps, a trip link, and Go here after a long press on the first screen begin one. It has nothing of the trip before: no stops, times, weather to try or speed limit. In the app it starts at the current position. The page does not know the position, so it keeps the start of the trip before, only the place. Without one, or on the way to that place, it asks for a start. Back from the search leaves the old trip as it was. The first screen has this trip and the one before, each with a clock and "via Hamar" or "3 stops", and a tap makes the one before this one again. So there is no Undo. Choosing another place in Your trip changes only that place. During a drive a new trip changes nothing of the drive.

## Reading a plan

- **Alternatives.** Wide: a row of chips with the total time. Phone: swipe the summary card, with dots below it. **D**: Previous and Next buttons beside the dots, because a swipe does not work for everybody.
- **Summary card.** Total time large, a badge at the right, then driving, charging, distance and number of charge stops and kWh as icons with numbers. A plan with a month or own weather adds a brighter line, "December weather" or "-5 °C". In the app its main button is Use the forecast.
- **D: Alternatives page** in the app: one short card for each way, with only the chargers that differ from the best plan. A tap shows the way on the map and the page stays. A pale road or its label can be tapped too. The shown card has a border, All stops, and Use, which takes it. Back leaves the plan as it was before. The web page does this on the plan itself, with the same differences.
- **Tags and labels.** A plan that is not the best one says why somebody could want it: Fewer stops, Saves energy, Less charging, Shorter. On the map it has a pale label with the difference, "+4 min", and a tap chooses it. A label never covers another pin. Without a free place there is none, and the Alternatives page still has the plan.
- **D**: alternatives with other chargers are estimates. They show `~`, and the map shows their stops with `~` at once. The road of the shown one follows after a moment, asked for once (`/road`). Until then, with Google or without an answer it has none. Time and battery keep their `~` until Use checks them. The way with or without a ferry is worked out in full, with its own name and road.
- **Stops.** One card per stop. Charger: power and time of arrival, network, name, then battery "34% to 75%" and minutes. Between the cards: driving time and distance to the next stop.
- **Charging during a stay.** The place keeps its card, with the stay and a light box in it: "28% to 100%", ⚡ 135 kW · footprints 350 m, and "your limit" when the charge ended there. The map label has the same percentages. With chargers near and none in use the card has a chip ⚡ with their number. With a long stay and no charger it says "No charger near", and a tap opens the list around the stop.
- **The menu of a stop**, before the plan and on the page of the stop: How long?, then Charge while you stay (When it helps, Always, No), then Charge to, then the chargers near, then Battery on arrival. Charge to starts at "Charge to at most" of the settings and counts for this stop only, up to 100%. "100% here saves a stop" is one tap and plans at once. Charge at my stops in the settings under Charging is the usual choice.
- **Ferry.** A step of its own between two parts of the drive: ports, time to be there, boarding and time at sea, the battery that stays the same on board, and a reminder to check the timetable. The summary shows ferry time apart from driving. On the map the crossing is a dotted line with a ship.
- **Map.** One line for the road. A label at each stop: battery at the start and the destination, minutes at a charger. The open stop has the accent colour.
- **Battery.** Always whole percent. The line chart has distance below and a dashed line at the lowest arrival. **D**: ABRP's website showed us only the table. We put a chart above it.
- **Charge time** is the time on the plug. The extra minutes per stop count only in the total and the times of arrival.

## Waiting and errors

- Planning: a moving bar, the seconds that passed, and Cancel in the place of Plan. ABRP opens the plan page at once with grey lines in the shape of the summary, but it needs only 5 to 12 seconds. A new long trip can take over a minute.
- No plan: a red message above the trip, with the reason of the server.
- A trip that does not work but has stops: the plan opens with the badge Does not work, the reason, and the failing part in red in the list and on the map.
- No server: the message says so. On the first screen it has Try again.
- Missing weather or an estimated plan: a grey message.

## Settings

Plan options, for this trip: charge stops (Optimal, Fewer, Fewest), battery at the destination, ferries (When faster, Avoid), networks. Settings, for all trips:

| Page | Holds |
|---|---|
| Vehicle | The chosen car (a tap opens the choice: a search that forgives order, dots, spaces and small mistakes, your cars, then make, model and version in steps with usable kWh, fastest charging and years, and New own car at the end. A step with one car is that car. The first start and the page have the same), the dongle with its switch, what is on the car now (roof box, trailer or own), consumption and usable battery, speed compared with the limit, maximum speed |
| Charging | Networks (Favorite, Prefer, None, Avoid), excluded chargers, minimum charger power, plugs at a station, charge limit, extra time per stop, lowest battery at a charger and at the destination |
| Routing | Charge stops, weather: the forecast, or for this trip only the usual weather of a month or own numbers to try, replan while driving, speed cameras |
| Appearance | Dark, Light, Device. In the app also Day and night, and the map |
| About and data | Version, sources, credits, forget everything |

- **D**: dark on the first visit, whatever the device says.
- **D**: every change is kept at once. There is no Save.
- **D**: avoiding tolls and motorways is not on the browser page, because its test sources refuse it. With Google's routes it belongs in Plan options, as chips below the battery at the destination.
- **D**: nothing is shown that the server does not have: account, live traffic, free or busy chargers, prices, tolls, amenities.

## Only in the Android app

- **First run.** Server address and token, then the car, without a map. Settings has a row Server to change it.
- **Search** looks up 0.7 s after the last letter, from 3 letters on, as the page does: one call at a time, none twice for the same text. With Google as the source only a tap on Search looks up, because Google counts every search. A call is 0.5 to 1 KB.
- **The places of the user** that fit the typed text come first, marked Last place or Bookmark, and what is found comes below them. So a late answer never moves a row under the finger.
- **Map.** OpenStreetMap by default, without a key. The night look is ours (`map-night.json`): nearly black ground, grey roads that get brighter with their size, green road numbers, and nothing brighter than the route. The credit line shows for five seconds and then folds into the (i), as the rules of OpenStreetMap allow.
- **Map buttons** lie under the sheet, so it covers them when it is high. "Show the whole trip" appears only after the user moved the map.
- **D: route sketch.** When no map can load, the sketch takes its place: the real shape of the route, the same labels, a grid of latitude and longitude, and a scale. A small note says what it is. It has no roads or place names.
- **Eat here** is on the page of a charger with a place to eat nearby. That place becomes a stop of its own with a stay of 45 minutes, and the car charges at the charger meanwhile.
- **An alternative** has a button to use it. The server then works it out in full. The way without a ferry is asked for with ferries avoided, or the server takes the ferry again.
- **A running drive** is on every other page as a strip at the very top: "Driving to Oslo" and End. A tap goes back to the drive. The plan page of another trip shows nothing of the drive. Its main button is then "End the drive to Oslo and start this one", with Demo below it in test builds. A replan of the drive never touches the other trip.
- **Your drives**, in Settings: the sum, then one row for each drive, with battery and consumption. A drive has its chart, its charge stops and a table to share. Demo drives are not in it, and it stays on the phone.
- **Dongle.** One row on the page of the car: its name and what it does, or "None". Its own page has Try now, Read battery while charging, and Remove, which asks first. Without one: likely dongles by their name, the other paired devices behind one row, and with none paired two steps with the code 1234 and a button to Android's Bluetooth settings. The choice stays when the dongle is out of reach, Bluetooth is off or not allowed, or Android has forgotten the pairing. The page says which.
- **Where the battery comes from** is in plain words: "Read from the car 5 min ago". Without a dongle there is no such line, because the number is what the user sets.

## Driving

This is what ABRP's app does, and yabrp follows it. What is still missing is in abrp-parity.md.

**On the way.** The map fills the screen, tilted, with the car low in the free part, at about four fifths, so that most of the picture is the road ahead. Faster, the map tilts more and looks further. The camera follows the car, and the car is drawn on top at a fixed place, so it cannot run away from the picture. Only the road ahead is drawn. From top to bottom:

1. Turn banner: arrow, distance, road signs, exit number. When they matter: lanes, and a darker second row with the turn after this one. Bright when the turn is close, dark when it is far.
2. Battery now in a pill at the left. Speed limit with own speed at the right.
3. Round buttons at the lower right: compass when the map does not follow, whole way or follow, sound (off, warnings only, on).
4. Low sheet with three lines: minutes to the **next stop**, then clock and distance, then the stop with free plugs and the battery on arrival. Without a stop ahead the same for the destination.

**Speed camera**, only when the driver and the server turned it on, and only in Norway and Sweden ([speed-cameras.md](speed-cameras.md)): 500 m before it a pill with the camera and the metres below the turn card, a pin on the map, and one short tone. Never while a turn, a stop or a warning is near.

Pulled up, the sheet has the stops, the battery with - and +, Add stop, Settings and a red End.

**Share in the app** is at the top of the page of a plan, in sight without a pull, also while that plan is driven, and a button on the map during a drive. The sheet of the drive has a wide button "Google Maps" on every page of it: one tap hands over the stops that are left, without a choice in between. It is in sight where the sheet has room, and else the first thing when it goes up. While Google Maps leads, the card at the top has Open, or Send when the stops changed, and the button in the sheet sends them again. It opens one choice: Google Maps, or Send with Android's list of apps. The text has the stops with time, battery and charging, and a link for Google Maps. It never has the start. The link to the plan on the user's own server is a switch, off at first.

**D: Google Maps can lead.** It gets the stops that are left, in their order, from where the car is, and what the plan avoids. A place where the car charges nearby is sent as that charger. Google's app takes 10 stops and a browser 4, so with more it says "First 10 of 12 stops". yabrp then gives no turns, and battery, warnings, charging and the record of the drive go on. The card at the top says "Google Maps leads". When the stops of yabrp change, or the last one that Google got is reached, it says "New stops" with Send, and the voice says it once.

**Not enough battery.** The map zooms out to the rest of the way. The road is red, the destination has a warning sign with the percent, and the proposed charger has a plus with its minutes. The sheet says what is wrong in one line, what would change in the next (plus for a new charger, minus for one that goes), then Accept above Dismiss, both over the full width. After Dismiss the road stays red, and a strip above the time names the speed that still works.

**A better way.** The same sheet with the minutes saved. It closes by itself after up to 30 seconds. Smaller differences are only labels at the fork on the map, and one tap changes the way.

**Another charger.** Other chargers for the next stop have a pale label on the map with the difference, "+4 min", and a row under "Charge somewhere else" in the high sheet. **D**: a tap works the way out and asks with Accept. ABRP changes the route at once, and a wrong tap while driving is easy. They are gone 5 km before the exit, and while there is a question.

**Add stop.** The question begins with the new place, "+ Farville", then what it costs, large, "19 h 47 min longer" and "11 more charge stops", then the arrival with its day, and only then the chargers. More than two are "and 11 more".

**Undo.** For 5 minutes after Accept the low sheet says "+ Farville" with Undo beside it, and the car has Undo in the place of Replan. It brings the old plan back at once, without the server. Later, or after another new plan, the page of the stop in the list of the drive has "Take it out of the trip", which asks with the time that it saves.

**The map of a question** has the whole new way, the old one pale below it, and the new place with its name. A low battery, the way back to a passed charger and another road to the next stop are about what comes next, so there the road ends at the first charger.

**Off the road.** The banner says that a new route is on its way, and the sheet shows grey lines. No question.

**Charging.** Starts by itself at the charger. It says "At the charger" and the planned target, and "Charging" only when the car or a typed battery value shows it. The banner goes away. The sheet shows battery now, minutes left, a bar with the target, and a button to end. The map shows the rest of the trip: the part that the battery reaches now in the road colour with its kilometres, the rest grey, and the percent at the destination. Both change while the car charges. Pulled up: Change charger, the next stops, Search along the route.

**Landscape.** One column at the left, a third of the width and at most 360: the turn card on top, smaller than in portrait, and the low sheet at the bottom, pulled up for more. The map has all the rest from top to bottom, with battery and speed at its top and the buttons at its lower right. The car is low in the middle of that part.

**D**, where yabrp does it differently on purpose:

- It never puts an advertisement, a login or a request for a rating over the drive.
- It warns again after Ignore when the arrival at the same stop gets 2 points worse, or the last charger in reach comes near. A new road or Skip does not bring the same warning back. ABRP kept silent.
- An answer that comes after Ignore waits behind "New plan" and opens no sheet. A sheet that opens by itself takes no tap in its first half second, because a finger may be on its way to what was there before.
- A question waits while a finger is on the screen and half a second after it, so that a tap goes where it was aimed. A finger or a holder that rests on the glass holds it back 3 seconds at most. The voice does not wait.
- It ends charging when the car moves. ABRP waited for a tap.
- It asks for the permission for notifications before the first drive.
- It says where the battery number comes from.
- The question stays until it is answered. In the car the alert goes away after 25 seconds, the map follows the road again, and Accept and Ignore stay above the map.

## Car screen

ABRP's was seen only in pictures of CarPlay, which shares its code with Android Auto. It has a list at the left (car, Home, Work, bookmarks, search), the map beside it, and Find chargers above. On the way: turn card, arrival time, battery now and on arrival in one small box, free plugs of the next charger, alternatives as labels on the map, End trip.

**Before a drive** the first page is "Where to?": the plan of today, Home and Work, chargers nearby, the battery, saved trips and the last places, and a search. A tap plans the way from here and shows it with Start drive, so the phone can stay in the pocket. While it plans, the car shows the seconds and Cancel at once, and soon the plain road, pale, with its time without charging, and the first charger as an estimate with `~`. A plan that the phone makes opens by itself. A charger nearby may be planned with less battery than usual.

**Every state says what to do**, in the card or on a page of its own: no server yet, no car chosen, location not allowed or switched off, planning, no plan and why, the trip changed, waiting for GPS, off the road, wait for the ferry, on board, charging, arrived, another app gives the turns. A page that sends the driver to the phone says to look at it only when parked.

Ours follows design 5.6 and Android's templates. The order is that of the phone: summary, stops with arrival battery and charge time, one main button. During the drive the battery on arrival comes first in the bottom line, because the car cuts off the end. Same words, icons and colours. The car decides between dark and light, and may replace a colour that is hard to read. We can set the stop icons, the ground of the turn card and the button colours. The rest belongs to Google's templates.

## Colours

The names are those in `style.css` and in the app's `Theme.kt`. Text on its background has a contrast of at least 4.5:1 in both looks.

| Name | Dark | Light | Used for |
|---|---|---|---|
| panel | `#14161b` | `#eff1f5` | Panel, sheet, dialog |
| card | `#24272f` | `#ffffff` | Card, list, map label |
| control | `#3b404c` | `#dfe2ea` | Round button, second button, empty part of a slider |
| line | `#3b404c` | `#d5d9e2` | Divider |
| text / muted | `#f1f3f7` / `#aeb5c2` | `#171a21` / `#555d6c` | Text, second text |
| accent / on-accent | `#b7a3ff` / `#1a1430` | `#5a3fc0` / `#ffffff` | Main button, choice, road, focus |
| route / route-next / route-edge | `#9478ff` / `#4a2fb5` / `#f1ecff` | `#5a3fc0` / `#a78cff` / `#ffffff` | Road of a plan on the map: every second part in route-next, so that each stop splits it, each with an edge |
| accent-soft / on-accent-soft | `#352c5c` / `#d9ceff` | `#e4ddff` / `#412c94` | Badge |
| charge | `#5fd0c5` | `#0c746b` | Battery, charger power |
| bad / bad-soft | `#ff8f87` / `#4a1f20` | `#a8231c` / `#fde4e2` | Error, failing part |

**D**: violet and teal are ours. ABRP uses white buttons, a blue road and a green battery. Red never stands alone: words or an icon say the same.

## Sizes

1 px here is 1 dp in Android, and 1 sp for type.

- Spacing: 16 at the edges, 12 between cards, 14 inside a card, 8 between small things.
- Corners: panel 24, card 18, round controls half their height.
- Controls: 48 high, never under 44. Rows in settings 50. Slider: 28 high in a touch area of 44.
- While driving, about as in ABRP's app: banner 8 from the edges and 96 high, distance 32; minutes 44, clock and stop 24; battery pill and round buttons 56; low sheet about 165 high.
- Type, the font of the system: title 20, total and stop title 18, text 16, second text 14 to 15, chart and map credit 12. Titles 650, buttons 600.
- Icons: [Lucide](https://lucide.dev), 20, line width 2. In use: `navigation` start, `map-pin` stop, `flag` destination, `zap` charger, `car` driving, `battery-charging` charging, `route` distance, `plug-zap` charge stops, `sliders-horizontal` Plan options.
