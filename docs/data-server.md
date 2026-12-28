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
| `YABRP_CHARGER_SOURCE=open` | The best source without the shared data server: your keys first, then the official registers of Germany, the Netherlands and France, then OpenStreetMap |
| `YABRP_CHARGER_SOURCE=osm` | OpenStreetMap through an Overpass server, no key |
| `YABRP_DATA_URL` | The address of another data server, for example your own |
| `YABRP_CHARGER_COUNTRIES` | Not needed. Countries to load before the first trip, for example `NO,SE` |

A trip loads the countries on its road that are not there yet, and the first plan waits up to 110 seconds for them, a replan 20. `/api/v1/status` says under `loading` what is on its way and how long it usually takes. If one takes longer, the reply has `retryAfterS`, and the page asks again by itself. If it takes longer or fails, the plan names it, for example "yabrp has no charger data for Germany yet". A country that was loaded once stays up to date every day.

If a download fails or looks wrong, the old chargers stay and the log says why.

## Run one

| Setting | Meaning |
|---|---|
| `YABRP_DATA_COUNTRIES` | Required. The countries to serve, for example `NO,SE,DK` |
| `YABRP_NOBIL_KEY`, `YABRP_OCM_KEY` | Optional keys. Without a key, Germany, the Netherlands and France come from their official registers, and the others from OpenStreetMap |
| `YABRP_DATA_DIR` | The data folder, `/data` by default |
| `YABRP_DATA_BEHIND_PROXY=1` | Set it behind a reverse proxy, and only there. The rate limit then counts the last address in `X-Forwarded-For`. Without it, all visitors share the limit of the proxy's address |
| `YABRP_DATA_HOST` | The address to listen on, all by default |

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
    mem_limit: 640m
    volumes: ["data:/data"]
    expose: ["8090"]        # the reverse proxy reaches it, the internet does not
    restart: unless-stopped

volumes:
  data:
```

Turn off the access log of the reverse proxy for this address, or keep it for a few days at most. The data server itself logs no requests.

Watch two metrics. `yabrp_data_age_seconds` above 3 days means that a source no longer answers. `yabrp_data_requests_total{status="429"}` shows visitors that hit a limit.

If a source suddenly has less than half of its stations, the data server keeps the old file and logs it. If the change is real, delete `/data/shared/<country>.json.gz` and restart.

If you run a data server for others, you publish the data. Read the licences in section 9.2 of the design.

## Addresses

| Address | Answer |
|---|---|
| `/v1/countries.json` | The list of countries, each with source, licence, credit, time of the last good import, stations, size and SHA-256 |
| `/v1/chargers/NO.json.gz` | All chargers of one country, with the licence and the credit |
| `/v1/structures.json` | The countries that have their tunnels and bridges, each with time, number, size and SHA-256, and once for all the licence and credit |
| `/v1/structures/NO.json.gz` | The tunnels and long bridges of the main roads of one country |
| `/healthz` | The program runs |

Both files have an `ETag`. A request with `If-None-Match` gets HTTP 304 when nothing changed. A yabrp server does not need it: it compares the SHA-256 in the list with its last file and asks for nothing more when they match.

One address can take 30 MB in 10 minutes, and each request counts as at least 0.5 MB, so 60 requests. All visitors together can take 100 MB a minute. Above that the answer is HTTP 429.

## Tunnels and bridges

The heights that yabrp uses are those of the terrain, which has a mountain above a tunnel and a valley below a bridge. So the data server also has the tunnels and bridges of 100 m or more on motorway to tertiary roads, from OpenStreetMap (ODbL 1.0). Each has its line, exact to 2 m, and its layer. It asks the Overpass server box by box, one request at a time, once a month for each country of `YABRP_DATA_COUNTRIES`. The files are in `structures` in the data folder. If a country suddenly has less than half of its structures, the old file stays. Delete it to accept the change.

A yabrp server takes these files for each country that it has chargers for. Without a data server it asks Overpass itself, after the chargers.

Measured on 28 December 2026 with the public Overpass server:

| Country | Tunnels | Bridges | File | Time |
|---|---|---|---|---|
| Norway | 1,558 | 1,308 | 60 kB | 7 minutes, 70 boxes |
| Denmark | 32 | 344 | 5 kB | 2 minutes, 7 boxes |

Sweden and Germany are not measured. The server was overloaded that day. yabrp then waits and asks again, at most four times for a box, and goes on two hours later where it stopped.

## Add a source

Write a `ChargerImporter` in `yabrp.server.chargers` and add it to the list in `Sources.kt`, with its key setting, countries, licence and credit. The yabrp server and the data server both read that list. If only some of its records may be passed on, leave the others out when `Access.forSharing` is set, as `OcmImporter` does. Add the source to section 9.2 of the design.
