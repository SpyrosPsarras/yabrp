# Run your own yabrp server

yabrp needs a small server that is always on: an old laptop, a mini PC, a NAS or a Raspberry Pi 4 or 5 with a 64-bit system. It needs [Docker](https://docs.docker.com/engine/install/), 1 GB of free memory and 2 GB of free disk. With the chargers of Norway and one long trip it used 340 MB of memory at most. One server is for one person.

There are two ways, Docker Compose and one `docker run` command. Both give the same server.

## Start it

### With Docker Compose

```sh
mkdir yabrp && cd yabrp
curl -fLO https://raw.githubusercontent.com/SpyrosPsarras/yabrp/main/compose.yaml
docker compose up -d
docker compose logs yabrp
```

### With docker run

```sh
docker run -d --name yabrp --restart unless-stopped -p 8080:8080 -v yabrp_data:/data \
  --read-only --tmpfs /tmp --cap-drop ALL --security-opt no-new-privileges ghcr.io/spyrospsarras/yabrp
docker logs yabrp
```

In the rest of this page, write `docker exec yabrp` where it says `docker compose exec yabrp`.

### The address and the code

After some seconds the log shows this. If it does not yet, ask for the log again.

```
yabrp runs. Type this in the app, or open the address in a browser:

  Address      http://ADDRESS-OF-THIS-COMPUTER:8080
  Access code  abcd-efgh-jkmn
```

The server cannot see its own address from inside Docker. On Linux `hostname -I` shows it, and it is the first number, for example `192.168.1.10`. Then the address is `http://192.168.1.10:8080`.

Type both in the app, under Server address and Access code. The phone must be on the same network. Or open the address in a browser and plan a trip there. Capitals and the lines in the code do not matter.

The chargers of a country come with your first search or trip there. For Norway that took two to three minutes when we measured it. The first plan waits for them. The page says how long it still takes and goes on by itself. In the app, tap Plan again if it says that the chargers are still loading.

## The access code

Phone, car and browser use the same code. Nothing works without it, except the empty web page and `/healthz`.

```sh
docker compose exec yabrp yabrp code        # shows it
docker compose exec yabrp yabrp new-code    # makes a new one, and the old one stops at once
```

The first log holds the code, because you need it there. Who can read that log can use the server, so make a new code if the log goes to somebody else.

Your code always works, whatever others try. After 10 different wrong codes in 10 minutes, an address only hears that it was too many.

## Show a plan to somebody else

On the page of a plan, Share makes a link for somebody without your code. It opens that one plan in a browser and nothing else. It ends after 1, 7 or 30 days, and in the same place you can take it back at once. Your start is hidden unless you want to show it: the link has only a square of about 5 by 5 km, and no road inside of it. All other stops are exact, also the last one, unless it is in that square.

The link works where your server can be reached. With only a home network, it works only at home. With Tailscale, only for people in your network there. For everybody you need a domain, see below.

## Live data from other tools

Tools that were made to send live data to ABRP, for example for TeslaMate, can send it to yabrp. They need two things:

- The address `https://your-server/abrp/1` in place of `https://api.iternio.com/1`. Many tools have ABRP's address fixed inside, so somebody has to change that one line.
- As the token, what this shows: `docker compose exec yabrp yabrp send-token`. It can only send. `new-send-token` replaces it.

Do not use your access code there. These tools put the token into the address of each request, and that ends up in logs.

The page then offers the battery of the car for a new plan. yabrp keeps only the newest value, in memory and without the position.

## Update

Make a backup first. Then, in the folder with `compose.yaml`:

```sh
docker compose pull && docker compose up -d
```

With `docker run`, the data is safe in the volume `yabrp_data`: run `docker pull ghcr.io/spyrospsarras/yabrp`, then `docker rm -f yabrp`, then the long command from above again.

## Backup

Everything of yours is in one database: your last 200 plans, with the places in them, your own cars and the numbers of your car. The first command writes a safe copy while the server runs, and the second one brings it into the folder where you are. Keep that file on another machine, and keep it private. Your settings are in `.env`, so copy that too.

```sh
docker compose exec yabrp yabrp backup
docker compose cp yabrp:/data/backup.db .
```

To put a copy back, also on a new machine after `docker compose up -d`:

```sh
docker compose stop yabrp
docker compose run --rm -T --entrypoint sh yabrp -c "rm -f /data/yabrp.db-*; cat > /data/yabrp.db" < backup.db
docker compose up -d
```

With `docker run`, this makes the copy:

```sh
docker exec yabrp yabrp backup
docker cp yabrp:/data/backup.db .
```

And this puts it back, also on a new machine after the long command from above:

```sh
docker stop yabrp
docker run --rm -i -v yabrp_data:/data --entrypoint sh ghcr.io/spyrospsarras/yabrp -c "rm -f /data/yabrp.db-*; cat > /data/yabrp.db" < backup.db
docker start yabrp
```

The copy does not hold the access code, so a new machine has a new one.

## Use it away from home

The app sends your code only through HTTPS or inside your home network. So for the road you need one of these.

**Tailscale** is the easy one. It opens nothing to the internet. Install [Tailscale](https://tailscale.com/download) on the server and on the phone, with the same account, and run this on the server:

```sh
sudo tailscale serve --bg 8080
```

The first time it gives a link to switch on HTTPS. Then it shows an address such as `https://my-server.tail1234.ts.net`. Type that in the app. Tailscale must be on while you drive.

**An own domain** puts the server on the internet, where only the code protects it. Point the domain at your home, forward the ports 80 and 443 of your router to the server, and write this in a file named `.env` next to `compose.yaml`:

```
YABRP_DOMAIN=yabrp.example.org
COMPOSE_PROFILES=domain
```

After `docker compose up -d`, Caddy gets a certificate by itself and the address is `https://yabrp.example.org`. Port 8080 then answers only on the server itself, so use the domain at home too. Without a domain, never forward port 8080 in your router: it has no HTTPS.

## Settings

You need none. Settings go into the file `.env` next to `compose.yaml`, one on each line, and `docker compose up -d` applies them. With `docker run`, add `--env-file .env`.

| Setting | Effect |
|---|---|
| `YABRP_PORT` | Another port than 8080 on your computer. Only with Compose. The log still says 8080. With `docker run`, change the first number of `-p 8080:8080` |
| `YABRP_TOKEN` | Your own access code, 12 characters or more. yabrp then makes none |
| `YABRP_NOBIL_KEY`, `YABRP_OCM_KEY` | Better charger data, see below |
| `YABRP_FREE_PLUGS=off` | Asks nobody which plugs are free. Without it, yabrp asks the open national feeds of the Netherlands, France, Finland and Lithuania, for the whole country and only when a plan goes there |
| `YABRP_AMENITIES=1` | Food, toilets, shops and playgrounds near chargers, see below |
| `YABRP_SPEED_CAMERAS=1` | Fixed speed cameras in plans, for drivers who turn them on in the app. Only in Norway and Sweden, see [speed-cameras.md](speed-cameras.md). Needs `YABRP_AMENITIES=1` |
| `YABRP_CHARGER_COUNTRIES` | Countries to load at the start and not with the first trip, for example `NO,SE` |
| `YABRP_OSRM_URL`, `YABRP_PHOTON_URL` | Your own road server and place search, see below |
| `YABRP_GOOGLE_SERVER_KEY` | Roads with traffic, heights and place search from Google, instead of the free services. Google wants a billing account. Then plans do not survive a restart, because Google does not allow storing its data |
| `YABRP_GOOGLE_ANDROID_KEY` | Google's map and navigation in the app |
| `YABRP_BEHIND_PROXY=1` | Only behind your own reverse proxy with HTTPS, and only when nobody can reach port 8080 past it. Without it, all visitors count as one when the server counts wrong codes. With the `domain` profile it is set for you |

## Where the data comes from

Without a key, yabrp uses services that others run for free. It names itself to them, keeps their answers, and stays below their limits. Checked on 27 December 2026:

| For | Service | What its terms allow | What yabrp does |
|---|---|---|---|
| Roads and turns | [OSRM of FOSSGIS](https://fossgis.de/arbeitsgruppen/osm-server/nutzungsbedingungen/) | Requests of people, 10 a minute on average, **for all users of an application together** | At most 1 a second and 100 in 10 minutes. Keeps roads for 30 days |
| Places | [Photon of Komoot](https://photon.komoot.io/) | "Please be fair". Its [project page](https://github.com/komoot/photon#demo-server) says very occasional searches | At most 1 a second |
| Weather | [Open-Meteo](https://open-meteo.com/en/terms) | Not commercial, below 10,000 places a day | 20 places for each plan, at most 9,000 a day |
| Heights | [Terrain Tiles on AWS](https://registry.opendata.aws/terrain-tiles/) | Open data, with credit | Keeps up to 500 MB |
| Map in the browser | [OpenStreetMap](https://operations.osmfoundation.org/policies/tiles/) | Normal viewing, with credit | Your browser loads it, not the server |
| Map in the app | [OpenFreeMap](https://openfreemap.org/) | No limit | The phone loads it, not the server |
| Chargers, tunnels and bridges | Official registers of Germany, the Netherlands, France, Finland and Lithuania. [Overpass of Christian Dresel](https://ovp.dresel.systems/) for the rest of Europe | "Fair" use | The chargers of each country once a day, its tunnels and bridges once a month |

None of them promises to be there tomorrow. For a trip now and then they are enough. **If you plan every day, run your own road server and place search**: the limit of the road server counts everybody who uses yabrp, and FOSSGIS may block yabrp when we are too many. The others can stay.

Chargers will later come from a shared yabrp data server. It has no address yet. Until then your server gets them from the sources in the table, without any setting. That Overpass server has Europe only at the address that yabrp uses. For the rest of the world, get a free [Open Charge Map key](https://openchargemap.org/site/develop/api) and set `YABRP_OCM_KEY`. A [NOBIL key](https://info.nobil.no/api) gives better data for Norway and Sweden. [data-server.md](data-server.md) has all charger settings.

## Food, toilets, shops and playgrounds near chargers

With `YABRP_AMENITIES=1` the charger's page and each list of chargers show the nearest place to eat, toilet, food shop and playground within 400 m, in a straight line, as icons with metres. The list of chargers can keep only those with food nearby. The places come from OpenStreetMap, for each country that your server has chargers for, once a month.

Without a data server your server loads the whole map of the country from Geofabrik for that, one country after the other. Measured on 28 December 2026:

| Country | Download | Read | File that stays | Most memory while reading |
|---|---|---|---|---|
| Norway | 1.4 GB in 2 to 13 minutes | 69 to 95 s | 345 kB | 33 MB |
| Sweden | 1.1 GB in 2 to 12 minutes | 55 to 78 s | 639 kB | 49 MB |

The memory is the most heap that was in use after a collection, in a reader with `-Xmx128m`. Both countries in the server take 12 MB more: 3 MB for the files and 9 MB to find places fast. So they fit in the 512 MB of the image.

The whole server was measured once too, with `-Xmx512m`, the chargers of Norway and Sweden from OpenStreetMap, both maps read one after the other, and a plan from Trondheim to Malmö: 1,047 km, 10 charge stops, 19 seconds. The heap after a collection was at most 115 MB, and 48 MB at the end. The whole process used at most 787 MB of memory, within the 1 GB at the top of this page. The disk needs 1 GB more than the download, for a short time.

You can also load them by hand, without the setting:

```sh
docker compose exec yabrp yabrp import-places NO
```

It loads the whole map of the country from [Geofabrik](https://download.geofabrik.de/), keeps the few places that yabrp needs, and deletes the map. Measured for Norway on 28 December 2026: a download of 1.4 GB in 13 minutes, and 69 seconds to read it. The disk needs 1 GB more than the download for that time. Other countries on that day: Denmark 0.5 GB, Finland 0.8 GB, Sweden 1.1 GB, Germany 4.9 GB. Then restart yabrp with `docker compose restart yabrp`. Run both again when you want newer places.

When the shared data server has an address, your server gets these places from there by itself, in a small file, and you do not need the command.

## Your own road server and place search

Both are in the same `compose.yaml`, switched off. This in `.env` switches them on for Norway:

```
COMPOSE_PROFILES=roads,places
YABRP_OSRM_URL=http://roads:5000
YABRP_PHOTON_URL=http://places:2322
```

Then `docker compose up -d`. `docker compose logs -f roads places` shows how far they are. The first start takes from half an hour to many hours. Until it is done, plans fail.

For another region, add these. The map is a file from [Geofabrik](https://download.geofabrik.de/), and the region a name from the [list of the place search](https://github.com/rtuszik/photon-docker#available-regions). `db` is for regions with a ready index and is faster.

```
YABRP_ROADS_MAP=https://download.geofabrik.de/europe-latest.osm.pbf
YABRP_PLACES_REGION=europe
YABRP_PLACES_MODE=db
```

A trip that leaves the region finds no road, so take Europe if you drive abroad. If you use the `domain` profile too, name all of them: `COMPOSE_PROFILES=domain,roads,places`.

| | Norway | Europe |
|---|---|---|
| Road server, memory for the first start | 9 GB | 230 GB |
| Road server, memory after that | 3 GB | 70 GB |
| Road server, disk | 8 GB | 200 GB |
| Place search, disk | 2 GB | 50 GB, and 35 GB more during the first start |
| Place search, memory | 2 GB | 32 GB |

These are calculated, not measured. The road server's are [OSRM's figures for the whole world](https://github.com/Project-OSRM/osrm-backend/wiki/Disk-and-Memory-Requirements), by the size of the map. The place search's are [Photon's](https://github.com/komoot/photon#requirements), by the size of the download, and the 2 GB for Norway is a guess. Europe is too much for a machine at home. For most people that means the free road server, or one country of their own.

To get a newer map, delete the old one: `docker compose rm -sf roads`, `docker volume rm yabrp_roads`, `docker compose up -d`.

## When something is wrong

| You see | Do this |
|---|---|
| The app cannot reach the server | Open the address in the phone's browser. If that fails too, the phone is on another network, the address is wrong, or a firewall blocks port 8080 |
| Too many wrong access codes | Compare the code with that of `yabrp code`. The right one works at once |
| "allows only a few requests" | The free road server had enough of you. Wait as long as it says |
| Anything else | `docker compose logs yabrp` says why. It holds no places and, after the first start, no code |

`docker compose ps` says `healthy` when the server answers. For Prometheus there is `/metrics` on port 8081 of the container. It has no code, so Compose does not publish it. Add yabrp to the Docker network of your Prometheus, and never publish the port.
