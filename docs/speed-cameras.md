# Speed cameras

The app can show a fixed speed camera on the road ahead: a sign with the metres, a pin on the map, and one short tone. It needs two switches, and both are off at first:

1. The self-hoster sets `YABRP_SPEED_CAMERAS=1`. The cameras come with the places of OpenStreetMap, so the server needs `YABRP_AMENITIES=1` or `yabrp import-places` too.
2. The driver turns on Settings, Routing, Speed cameras. The info button there has the legal note. While the server has them off, the app shows "Off on your server" instead of the switch.

A place file of version 9.1 or older has no direction for most cameras. With `YABRP_SPEED_CAMERAS=1` and `YABRP_AMENITIES=1` the server sees that and loads the map of Norway and Sweden again by itself, once, in the background: 1.4 and 1.1 GB. From a data server it takes the new file, and asks once a day until that one has it. If you loaded the places with `yabrp import-places`, run it again.

## Where yabrp warns

Only in Norway and Sweden. Checked on 30 December 2026:

| Country | Law | yabrp |
|---|---|---|
| Norway | [Vegtrafikkloven § 13 a](https://lovdata.no/lov/1965-06-18-4) forbids equipment in a car "som har til formål å varsle om eller forstyrre trafikkontroller". The working group of the Ministry of Transport explains in its [report for the hearing of 28 February 2025](https://www.regjeringen.no/id3090078/) (ref. 25/2166) that apps fall outside this ban, because they do not receive signals from the control equipment. Its proposal for a wider ban leaves out the fixed cameras of point and section control (ATK), because the authorities announce them with signs. The hearing was still "Under behandling" | Warns |
| Sweden | [Lag (1988:15)](https://www.riksdagen.se/sv/dokument-och-lagar/dokument/svensk-forfattningssamling/lag-198815-om-forbud-mot-vissa-radar-och_sfs-1988-15/) forbids devices that receive the waves of a radar or laser speed meter, or disturb a laser. [Trafikverket](https://www.trafikverket.se/resa-och-trafik/trafiksakerhet/sakerhet-pa-vag/trafiksakerhetskameror/) says that every camera is visible and signposted, and publishes a map of them | Warns |
| Germany | [§ 23 Abs. 1c StVO](https://www.gesetze-im-internet.de/stvo_2013/__23.html): a driver may not use a device meant to show traffic enforcement, and on other devices "dürfen die entsprechenden Gerätefunktionen nicht verwendet werden" | Never |
| France | Article R413-15 of the Code de la route. [Sécurité routière](https://www.securite-routiere.gouv.fr/les-medias/les-faq/faq-radar/interdiction-des-avertisseurs-de-radars-et-autorisation-des-assistants): "Les avertisseurs de radars demeurent strictement interdits". Only danger zones along the route are allowed. Légifrance refused this machine, so the article itself was not read | Never |
| Switzerland | [Art. 98a Abs. 3 SVG](https://www.fedlex.admin.ch/eli/cc/1959/679_705_685/de), version of 1 July 2026: a fine for whoever uses devices that are not mainly meant for it "zu solchen Zwecken", to warn of controls | Never |
| Every other country | Not checked | Never |

`CAMERA_COUNTRIES` in `SpeedCameras.kt` holds the list. A country joins it only with its law checked at an official source and written here.

The text alone does not keep the warning off. The server sends a camera only when it is in Norway or Sweden and no other country is within 7 km of it. The sum:

| | Metres |
|---|---|
| The app warns at most so far before a camera | 500 |
| The car is at most so far beside the planned road | 40 |
| The camera is at most so far beside the road | 25 |
| So the car is at most so far from the camera, rounded up | 600 |
| The borders of `Borders.kt` are at most so far off, where Finland or Russia begin on land | 5,500 |
| Together | 6,100 |

The border error was measured on 30 December 2026 against the borders of OpenStreetMap, at 5,700 places: 3.5 km between Sweden and Finland, 3.7 km between Norway and Finland, 5.5 km between Norway and Russia. Of the 2,883 cameras of both countries, 4 are left out because of the 7 km, all of them within 2 km of Finland.

## What the app does

- `SpeedCameras.kt` on the server puts the cameras within 25 m of the road into each plan, `Plan.cameras`, when their cars drive within 45° of the road's direction. A road that comes back passes a camera again after 500 m.
- `Cameras.kt` in the app follows them with the metres of the drive. The sign and the pin come 500 m before a camera and go when the car is past it. Only while the car is within 40 m of the planned road. The tone sounds once for each camera, also when a new plan comes, unless the sound is off. It sounds again when the car was more than 1 km away and comes back.
- Never at the same time as a turn within 1.5 km, a stop within 1 km, a battery warning or a question. Those come first, and the camera stays quiet.
- The cameras come with each plan from the user's own server. The phone asks nobody for them during the drive, so they cost no network then, and the server does not learn whether the driver uses them.
- The car screen shows the pin on its map and plays the tone. It has no sign, because Google's templates have no place for one.

## How good the data is

Measured on 30 December 2026 with Overpass, and against the official lists: [NVDB](https://nvdbapiles.atlas.vegvesen.no/) of the Norwegian road authority (object types 162 ATK-punkt and 823 Streknings-ATK, NLOD), and the number on Trafikverket's page.

| | Norway | Sweden |
|---|---|---|
| Cameras in OpenStreetMap | 406 | 2,477 |
| Official | 465 points: 396 of them have a camera of OpenStreetMap within 100 m | 2,735 at the end of 2025 |
| Direction from the enforcement relation | 254 | 1,662 |
| Direction only from the tag `direction` | 9 | 803 |
| With a direction, so the app can warn | 263 | 2,465 |

- The relation goes from where the measurement begins to where it ends, so it gives the direction of the cars.
- The tag `direction` is where the camera looks. In Sweden it points against the cars of the relation for 1,530 of 1,623 cameras that have both, so yabrp turns it round.
- A camera without either is left out. "On my road and in my direction" cannot be told for it.

**Average speed sections are not built.** In Norway OpenStreetMap has 67 of them (65 with both ends), and 55 of the 88 official directions of NVDB match one on the same road: 63%. In Sweden OpenStreetMap has none. That is not good enough.
