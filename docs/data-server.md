# Data server

The data server gives charger data to yabrp servers whose owners have no NOBIL or Open Charge Map key (design D10). It is the yabrp server program, started with the argument `data-server`. The project runs one for everybody. You can also run your own.

It serves whole countries. It never sees a route, a position or a battery level. The phone app does not use it.

## What a yabrp server does with it

The shared data server has no address yet. Until then a yabrp server without `YABRP_DATA_URL` works as with `YABRP_CHARGER_SOURCE=open`, so it needs no setting. The table says what holds once there is an address:

| Setting | Effect |
|---|---|
| none | The shared data server |
| `YABRP_NOBIL_KEY` | Norway and Sweden come straight from NOBIL. Other countries come from the shared data server |
| `YABRP_OCM_KEY` | Every country without a NOBIL key comes straight from Open Charge Map |
| `YABRP_CHARGER_SOURCE=own` | Only your own keys. The shared data server is never asked |
| `YABRP_CHARGER_SOURCE=shared` | Only the data server, also when a key is set |
| `YABRP_CHARGER_SOURCE=open` | The best source without the shared data server: your keys first, then the official registers of Germany, the Netherlands, France, Finland and Lithuania, then OpenStreetMap |
| `YABRP_CHARGER_SOURCE=osm` | OpenStreetMap through an Overpass server, no key |
| `YABRP_DATA_URL` | The address of another data server, for example your own |
| `YABRP_CHARGER_COUNTRIES` | Not needed. Countries to load before the first trip, for example `NO,SE` |

A trip loads the countries on its road that are not there yet, and the first plan waits up to 110 seconds for them, a replan 20. `/api/v1/status` says under `loading` what is on its way and how long it usually takes. If one takes longer, the reply has `retryAfterS`, and the page asks again by itself. If it takes longer or fails, the plan names it, for example "yabrp has no charger data for Germany yet". A country that was loaded once stays up to date every day.

If a download fails or looks wrong, the old chargers stay and the log says why.

## Run one

| Setting | Meaning |
|---|---|
| `YABRP_DATA_COUNTRIES` | Required. The countries to serve, for example `NO,SE,DK` |
| `YABRP_DATA_PLUGS=all` | Also serve the free plugs of the open feeds. Without it only those of NOBIL, because a yabrp server asks the open ones itself. The file of the Netherlands alone is 17 MB every five minutes |
| `YABRP_NOBIL_LIVE_KEY` | Optional key for NOBIL's stream of free plugs. It is another one than `YABRP_NOBIL_KEY` |
| `YABRP_NOBIL_KEY`, `YABRP_OCM_KEY` | Optional keys. Without a key, Germany, the Netherlands, France, Finland and Lithuania come from their official registers, and the others from OpenStreetMap |
| `YABRP_DATA_DIR` | The data folder, `/data` by default |
| `YABRP_DATA_BEHIND_PROXY=1` | Set it behind a reverse proxy, and only there. The rate limit then counts the last address in `X-Forwarded-For`. Without it, all visitors share the limit of the proxy's address |
| `YABRP_DATA_HOST` | The address to listen on, all by default |
| `YABRP_DATA_PLACES=1` | Also makes the places of each country, see below. It loads the whole map of each country once a month |

For Kubernetes there is [a page of its own](data-server-kubernetes.md) with a manifest.

Port 8090 is for the public, behind a reverse proxy with HTTPS. Port 8091 has `/metrics` for Prometheus. Never publish 8091.

It is the image of the yabrp server with another command:

```yaml
services:
  data-server:
    image: ghcr.io/spyrospsarras/yabrp:latest
    command: ["data-server"]
    env_file: .env          # the keys, never in this file
    environment:
      YABRP_DATA_COUNTRIES: NO,SE
      YABRP_DATA_BEHIND_PROXY: "1"
      JAVA_OPTS: -Xmx384m
    read_only: true
    tmpfs: [/tmp]
    cap_drop: [ALL]
    security_opt: ["no-new-privileges:true"]
    mem_limit: 1g
    volumes: ["data:/data"]
    expose: ["8090"]        # the reverse proxy reaches it, the internet does not
    restart: unless-stopped

volumes:
  data:
```

Turn off the access log of the reverse proxy for this address, or keep it for a few days at most. The data server itself logs no requests.

Watch two metrics. `yabrp_data_check_age_seconds{kind="chargers"}` above 3 days means that a source no longer answers. `yabrp_data_age_seconds` is how old the data itself is. `yabrp_data_requests_total{status="429"}` shows visitors that hit a limit.

If a source suddenly has less than half of its stations, the data server keeps the old file and logs it. If the change is real, delete `/data/shared/chargers/<country>.json.gz` and restart.

If you run a data server for others, you publish the data. Read the licences in section 9.2 of the design.

## Addresses

| Address | Answer |
|---|---|
| `/v1/files.json` | The list of all files, each with its kind, country, source, licence, credit, age (`asOf`), number of entries, size and SHA-256 |
| `/v1/<kind>/NO.json.gz` | One kind of data for one country, with the licence and the credit inside |
| `/healthz` | The program runs |

The kinds are `chargers`, `structures` (tunnels, bridges and car ferries) and `plugs` (which plugs are free). All have an `ETag`. A request with `If-None-Match` gets HTTP 304 when nothing changed. A yabrp server does not need it: it compares the SHA-256 in the list with its last file and asks for nothing more when they match.

One address can take 30 MB in 10 minutes, and each request counts as at least 0.5 MB, so 60 requests. All visitors together can take 100 MB a minute. Above that the answer is HTTP 429.

## Add a kind of data

One way serves all kinds (`yabrp.server.files`). A new one needs:

1. A `FileKind` with its name, a size limit, and a function that reads a file, throws when anything in it cannot be right, and says its source, licence and number of entries. Both sides use it, so the data server never hands out what a yabrp server would refuse.
2. A `FileKeeper` that makes the file of a country, with how often. Add the kind and the keeper to `main` in `DataServer.kt`.
3. On the yabrp server, a `FileKeeper` that takes the file with `SharedFiles.file(kind, country)`, or makes it itself when there is no data server.

`FileStore` then keeps the last good file, on disk or only in memory, refuses one with less than half of the entries, and lists it. `StructureFile.kt` and `StructureSources.kt` are the example to copy.

## Free plugs

Which plugs are free, for a whole country in one file, made new every five minutes. It has only fast plugs (CCS and CHAdeMO), because nobody plans a trip by a slow one. For each it says since when, and `at` is when the source reported. A plug that charges for more than a day or is free for more than 30 days counts as unknown.

| Country | Source | Licence | Plugs known | File |
|---|---|---|---|---|
| Netherlands | [NDW](https://opendata.ndw.nu/) | CC0 1.0 | 5,952 | 32 kB |
| France | [transport.data.gouv.fr](https://transport.data.gouv.fr/datasets/beta-bases-nationales-des-points-de-recharge-pour-vehicules-electriques-en-france-irve) | Licence Ouverte 2.0 | 25,448 | 145 kB |
| Finland | [Fintraffic](https://www.digitraffic.fi/en/road-traffic/afir/) | CC BY 4.0 | 6,136 | 30 kB |
| Lithuania | [Via Lietuva](https://ev.vialietuva.lt/en/data-provision) | CC BY 4.0 | 2,319 | 12 kB |
| Norway, Sweden | [NOBIL's stream](https://info.nobil.no/images/API_NOBIL_Documentation_v3_20260816.pdf), needs `YABRP_NOBIL_LIVE_KEY` from data.enova.no | not checked, there is no key yet | | |

Measured on 28 December 2026. Not used, after a look at each source that day:

| Country | Why not |
|---|---|
| Germany | [MobiData BW](https://api.mobidata-bw.de/ocpdb/documentation/public.html) has it openly, but gives 1,000 of 149,000 plugs for each request and refused more after ten |
| Portugal, Greece | Open to read, but we found no licence |
| Switzerland | Free to use, but commercial use needs a permission, so a data server cannot pass it on |
| Ireland | CC BY 4.0 since December 2026. Not looked at yet |

A yabrp server asks these feeds itself, only when a plan needs the country, and for the whole country. So no source learns a trip. NOBIL is different, because its key is needed: with the own `YABRP_NOBIL_LIVE_KEY` a yabrp server listens itself, and with `YABRP_FREE_PLUGS=shared` it takes NOBIL's plugs from the data server every ten minutes, also when nobody drives, so that the data server does not learn when somebody plans. `YABRP_FREE_PLUGS=off` asks nobody.

NOBIL's stream names the station and a number of the plug, but its charger export does not have that number. So for NOBIL the count is for all plugs of a station together. The stream sends only changes, so after a start the stations fill up slowly.

## Tunnels and bridges

The heights that yabrp uses are those of the terrain, which has a mountain above a tunnel and a valley below a bridge. So the data server also has the tunnels and bridges of 100 m or more on motorway to tertiary roads, from OpenStreetMap (ODbL 1.0). Each has its line, exact to 2 m, and its layer. It asks the Overpass server box by box, one request at a time, once a month for each country of `YABRP_DATA_COUNTRIES`. The files are in `shared/structures` in the data folder. If a country suddenly has less than half of its structures, the old file stays. Delete it to accept the change.

A yabrp server takes these files for each country that it has chargers for. Without a data server it asks Overpass itself, after the chargers.

Measured on 28 December 2026 with the public Overpass server:

| Country | Tunnels | Bridges | File | Time |
|---|---|---|---|---|
| Norway | 1,558 | 1,308 | 82 kB with the ferries | 12 to 15 minutes, 70 boxes |
| Denmark | 32 | 344 | 5 kB, without ferries | 2 minutes, 7 boxes |

Sweden and Germany are not measured. The server was overloaded that day. It says so with an error status or with a web page and status 200. yabrp then waits and asks again, at most four times for a box, and goes on two hours later where it stopped.

## Car ferries

The file of the tunnels also has the ferries that take cars, so that yabrp knows when the car is on board. Each has its name, its course from port to port, exact to 30 m, and the crossing time. They come with the same request to Overpass.

- A ferry takes cars when `motorcar` or else `motor_vehicle` says so. Without both, it does when `ferry` names a kind of road: Bognes - Lødingen has only `ferry=trunk`.
- OpenStreetMap cuts lines on the water. yabrp joins the pieces from port to port. A port is where the line touches a road, or an end without a road.
- The time is the one of the map when it is for this course. Otherwise it is 2.66 × metres^0.72 seconds, marked `estimated`. Half of the 205 known times are within 13% of that, one in ten is more than 47% off.
- A ferry that has the car tags only on its route relation is missing. Around Norway these are 35 of 227 relations, for example Askrova - Florø.
- A name can be empty.

`RoadStructures.ferriesNear(place)` gives the ferries within 1.5 km of a place on the water, the nearest first.

Measured on 28 December 2026: the file of Norway has 407 ferries. They are 374 different connections with both ports in Norway, and some to other countries or drawn twice. 113 of the 374 have their time from the map, and 99 have no name. The file grew from 60 to 82 kB.

## Toilets, food, shops, playgrounds, hotels and speed cameras

With `YABRP_DATA_PLACES=1` the data server makes one more file for each country, from OpenStreetMap (ODbL 1.0): public toilets, places to eat, food shops, playgrounds, hotels and fixed speed cameras. Overpass would need too long for that, so it loads the map of the country from [Geofabrik](https://download.geofabrik.de/), reads it in two passes, and deletes it. It does not start when the disk would have less than 1 GB left. After a failure it waits a day.

Measured for Norway on 28 December 2026: 1,382 MB in 803 seconds, and 69 seconds to read it with 512 MB of memory. That gave 5,483 toilets, 3,643 restaurants, 2,557 cafés, 1,697 places with fast food, 1,173 hotels and 406 speed cameras. Only 21 of the cameras have a direction. Since then a camera also has the direction of its cars when its enforcement relation has both ends, see [speed-cameras.md](speed-cameras.md). Hotels that are a relation of several buildings are missing. Shops and playgrounds came later: Norway has 6,382 food shops and 11,733 playgrounds, and the file is 345 kB. Sweden: 8,600 toilets, 11,492 restaurants, 4,281 cafés, 4,034 places with fast food, 7,631 food shops, 20,788 playgrounds, 1,727 hotels and 2,483 speed cameras, 639 kB.

A yabrp server with `YABRP_AMENITIES=1` takes these files for each country that it has chargers for, and without a data server makes them itself from Geofabrik. Without the setting it loads nothing by itself. Its owner can run `yabrp import-places NO`.

## How exact the places of chargers are

OpenStreetMap and NOBIL, matched by NOBIL's station number (`ref:nobil`), on 28 December 2026. The copy of NOBIL is the one in the [export of Open Charge Map](https://github.com/openchargemap/ocm-export), mostly from 2023 and 2024.

| | Stations in both | Half within | 90% within | More than 100 m apart | More than 300 m |
|---|---|---|---|---|---|
| Norway | 592 | 11 m | 75 m | 6.6% | 1.0% |
| Sweden | 1,077 | 0 m | 46 m | 3.4% | 0.5% |

- In Sweden 73% are within 2 m: an import from NOBIL that nobody moved. So the two are not independent, and nobody knows which one is right where they differ.
- Old entries are not further apart than new ones. In Sweden 1.9% of those last edited in 2023 are more than 100 m apart, and 5.7% of those of 2026. So yabrp shows no warning for an old entry.

## Add a source

Write a `ChargerImporter` in `yabrp.server.chargers` and add it to the list in `Sources.kt`, with its key setting, countries, licence and credit. The yabrp server and the data server both read that list. If only some of its records may be passed on, leave the others out when `Access.forSharing` is set, as `OcmImporter` does. Add the source to section 9.2 of the design.
