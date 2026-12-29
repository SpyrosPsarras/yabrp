# The data server in Kubernetes

What a public [data server](data-server.md) needs in a cluster. The manifest is [`deploy/data-server.yaml`](../deploy/data-server.yaml). Nobody has run it in a cluster yet: it was only checked against the Kubernetes 1.33 schemas.

## Before you start

You need:

- a published version of the image `ghcr.io/spyrospsarras/yabrp`
- a storage class for one volume that one pod writes
- an ingress controller, a public host name and a certificate for it
- a network plugin that enforces a NetworkPolicy. Without one the policy does nothing

Change every line marked `CHANGE`: the image version, the countries, the ingress class, the host, the certificate, and the namespaces of the ingress and of Prometheus. The policy also expects DNS in `kube-system`, and an ingress that runs as pods in its own namespace.

```sh
kubectl apply -f deploy/data-server.yaml
kubectl -n yabrp-data rollout status deployment/data-server
```

The pod is ready after seconds, but its list of files is still empty. The chargers of nine countries took 16 minutes in the test. Tunnels take longer.

## Keys

It works without any key. If you have one, make the secret `yabrp-data-keys` with your own secret tool, never in this repository. It can hold `YABRP_NOBIL_KEY`, `YABRP_NOBIL_LIVE_KEY` and `YABRP_OCM_KEY`. Restart the pod after a change.

## Size

Measured on 28 December 2026 with NO, SE, DK, FI, NL, DE, FR, LT and GR, `-Xmx384m`, and the open feeds of free plugs on. The tunnels failed in that run because of an error that is fixed since, so they are not in these numbers.

| | Measured | In the manifest |
|---|---|---|
| Memory, highest | 750 MiB | 800 MiB requested, 1 GiB limit |
| Disk | 16 MB | 3 GiB, enough for the places of Norway, see below |
| Processor | 2 min 12 s in the first 7 minutes, in an earlier run | 100m requested, no limit |

### Places

Toilets, food, shops, playgrounds, hotels and speed cameras are off. `YABRP_DATA_PLACES=1` turns them on for all countries of the list. Then the server loads the whole map of each country, one after the other, and deletes it again. Before you turn it on:

- Make the volume larger than the largest map. Norway is 1.4 GB. [Geofabrik](https://download.geofabrik.de/) shows the size of the others.
- Give it more memory. Reading the map was only measured with `-Xmx512m`, without the other work of the server. The limit of 1 GiB is not tested for it.

## Schedule

The program does this itself, so there is no CronJob.

| Data | Every | After a failure |
|---|---|---|
| Chargers | day | 6 hours |
| Tunnels, bridges, ferries | 30 days | 2 hours, and it goes on where it stopped |
| Places, when they are on | 30 days | 1 day |
| Free plugs | 5 minutes, only in memory | 5 minutes |

Only one copy may run. Two would ask the free sources twice and hand out different files. So an update stops the server for some seconds. A yabrp server keeps its old files in that time.

## Limits for visitors

One address can take 30 MB in 10 minutes, all together 100 MB a minute. Above that the answer is HTTP 429. For the first limit, two things must be right:

- The ingress must add the address of the visitor as the last one in `X-Forwarded-For`.
- The ingress must see that address. With `externalTrafficPolicy: Cluster` on its Service it often sees a node, and then all visitors share one limit.

Turn off the access log of the ingress for this host, or keep it for a few days at most.

## Alerts

Port 8091 has the metrics. Only Prometheus may reach it, so the ingress does not lead there. Let Prometheus scrape the service `data-server-metrics`, with the job name `yabrp-data-server`.

```yaml
groups:
  - name: yabrp-data-server
    rules:
      - alert: YabrpDataServerDown
        expr: absent(up{job="yabrp-data-server"} == 1)
        for: 15m
      - alert: YabrpChargersNotChecked
        expr: yabrp_data_check_age_seconds{kind="chargers"} > 3 * 86400
        for: 1h
      - alert: YabrpTunnelsNotChecked
        expr: yabrp_data_check_age_seconds{kind="structures"} > 35 * 86400
        for: 1h
```

A country that never loaded has no age, so these rules do not see it. After the first day, compare `/v1/files.json` with your list of countries.

## A new version

1. A tag such as `v0.2.0` on `main` runs the tests and publishes the image `0.2.0`.
2. Change the version in the manifest and apply it, or let your GitOps tool do that.
3. Look at `rollout status` and at `/v1/files.json`.

To go back, set the old version again. A file that the old version cannot read is made again from its source. The volume needs no backup for the same reason. Deleting the namespace deletes everything.
