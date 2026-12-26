# How yabrp looks and works

yabrp follows the layout, order and density of A Better Route Planner (ABRP), so that an ABRP user needs no explanation. This page is the reference for the browser page and the Android app. It describes ABRP's website 8.0.5, seen without an account on 2026-12-26, in our own words.

We rebuild the layout with our own code. We never copy ABRP's code, icons, images, logo, name, colours or texts (design F16 and R14).

**D** marks a deliberate difference from ABRP.

## Frame

The map fills the window. Everything else floats on it.

| | Wide, from 801 px | Phone, up to 800 px |
|---|---|---|
| Panel | Card at the left, 420 px wide, 16 px from the edges, as tall as its content | Sheet from the bottom, over the full width |
| Map buttons | Round, top right | The same |
| Settings | Panel at the right, full height | Full screen |
| Plan options, menu of a place | Dialog in the middle | Dialog from the bottom |
| Battery line and table | Second card below the map, opened with a map button | At the end of the high sheet |

The sheet has two heights. Low shows the summary and leaves the map visible. High ends 56 px below the top. Drag the handle or the title, or tap the handle. The top of every panel is the same: Back at the left, the title in the middle, Plan options at the right.

## Main flow

1. **Home.** Search field, Plan options, and the car with its battery slider. The last trip is one tap away.
2. **Search.** The panel grows to full height. Recent places first, then results. One tap chooses.
3. **Your trip.** One row per place: grip to move it, name, menu. Below: Add stop, Reverse, the car, and the wide Plan button. The menu of the start has the battery when you leave and the departure time.
4. **Plan.** See below. When a setting changes, Plan again appears at the bottom. **D**: ABRP has Drive there. It comes with navigation.
5. **Stop.** Tap a stop in the list or on the map. The map moves to it. The cross goes back.

Back, the back gesture and Escape go one step back.

## Reading a plan

- **Alternatives.** Wide: a row of chips with the total time. Phone: swipe the summary card, with dots below it. **D**: Previous and Next buttons beside the dots, because a swipe does not work for everybody.
- **Summary card.** Total time large, a badge at the right, then driving, charging, distance and number of charge stops as icons with numbers.
- **D**: only the first plan is worked out in full. Alternatives show `~` and the badge Estimate, and the map keeps the road of the first plan as a dotted line.
- **Stops.** One card per stop. Charger: power and time of arrival, network, name, then battery "34% to 75%" and minutes. Between the cards: driving time and distance to the next stop.
- **Map.** One line for the road. A label at each stop: battery at the start and the destination, minutes at a charger. The open stop has the accent colour.
- **Battery.** Always whole percent. The line chart has distance below and a dashed line at the lowest arrival. **D**: ABRP's website showed us only the table. We put a chart above it.
- **Charge time** is the time on the plug. The extra minutes per stop are in the total and in the times of arrival, not in the charge time.

## Waiting and errors

- Planning: a moving bar, the seconds that passed, and Cancel in the place of Plan. A new long trip can take over a minute.
- No plan: a red message above the trip, with the reason of the server.
- A trip that does not work but has stops: the plan opens with the badge Does not work, the reason, and the failing part in red in the list and on the map.
- No server: the message says so. On the first screen it has Try again.
- Weather missing or an estimated plan: a grey message, not a red one.

## Settings

Plan options, for this trip: charge stops (Optimal, Fewer, Fewest), battery at the destination, networks. Settings, for all trips:

| Page | Holds |
|---|---|
| Vehicle | Car, speed compared with traffic, maximum speed |
| Charging | Networks (Prefer, No choice, Avoid), minimum charger power, charge limit, extra time per stop, lowest battery at a charger and at the destination |
| Routing | Charge stops |
| Appearance | Dark, Light, Device |
| About and data | Version, sources, credits, forget everything |

- **D**: dark on the first visit, whatever the device says.
- **D**: every change is kept at once. There is no Save.
- **D**: avoiding tolls, motorways and ferries is not on the browser page, because its test sources refuse it. With Google's routes it belongs in Plan options, as chips below the battery at the destination.
- **D**: nothing is shown that the server does not have: account, live traffic, free or busy chargers, prices, tolls, energy in kWh, amenities, saved plans, nearby chargers.

## Car screen

Not seen in ABRP: it needs a car and a subscription. Ours follows design 5.6 and Android's templates. The order is that of the phone: summary, stops with arrival battery and charge time, one main button. Same words, icons and colours, dark by default.

## Colours

The names are those in `style.css`. Use them in Android too. Text on its background has a contrast of at least 4.5:1 in both looks.

| Name | Dark | Light | Used for |
|---|---|---|---|
| panel | `#14161b` | `#eff1f5` | Panel, sheet, dialog |
| card | `#24272f` | `#ffffff` | Card, list, map label |
| control | `#3b404c` | `#dfe2ea` | Round button, second button, empty part of a slider |
| line | `#3b404c` | `#d5d9e2` | Divider |
| text / muted | `#f1f3f7` / `#aeb5c2` | `#171a21` / `#555d6c` | Text, second text |
| accent / on-accent | `#b7a3ff` / `#1a1430` | `#5a3fc0` / `#ffffff` | Main button, choice, road, focus |
| accent-soft / on-accent-soft | `#352c5c` / `#d9ceff` | `#e4ddff` / `#412c94` | Badge |
| charge | `#5fd0c5` | `#0c746b` | Battery, charger power |
| bad / bad-soft | `#ff8f87` / `#4a1f20` | `#a8231c` / `#fde4e2` | Error, failing part |

**D**: violet and teal are ours. ABRP uses white buttons, a blue road and a green battery. Red never stands alone: words or an icon say the same.

## Sizes

1 px here is 1 dp in Android.

- Spacing: 16 at the edges, 12 between cards, 14 inside a card, 8 between small things.
- Corners: panel 24, card 18, round controls half their height.
- Controls: 48 high, never under 44. Slider: 28 high in a touch area of 44.
- Type, the font of the system: title 20, total and stop title 18, text 16, second text 14 to 15, chart and map credit 12. Titles 650, buttons 600.
- Icons: [Lucide](https://lucide.dev), 20, line width 2. In use: `navigation` start, `map-pin` stop, `flag` destination, `zap` charger, `car` driving, `battery-charging` charging, `route` distance, `plug-zap` charge stops, `sliders-horizontal` Plan options.
