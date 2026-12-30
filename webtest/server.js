// Starts a server of server/build/install with the made-up world, made-up chargers and made-up places, without any network.
// Each project has its own server, because drives, live values and own cars belong to the whole server.
const { spawn } = require('node:child_process')
const { mkdirSync, mkdtempSync, rmSync, writeFileSync } = require('node:fs')
const { tmpdir } = require('node:os')
const { join } = require('node:path')
const { DatabaseSync } = require('node:sqlite')
const { gzipSync } = require('node:zlib')

const PORTS = { computer: 8099, phone: 8100 }
const CODE = 'made-up-code-for-tests'
const dist = process.env.YABRP_SERVER_DIST ?? join(__dirname, '../server/build/install/server')
/** One fast charger whose power nobody knows, beside the road from Oslo to Lillehammer. */
const UNKNOWN = { name: 'Charger of unknown power', lat: 60.65, lon: 10.79 }

async function healthy(server, port) {
  for (let i = 0; i < 120; i++) {
    if (server.exitCode != null) throw new Error(`The server stopped with ${server.exitCode}`)
    if (await fetch(`http://127.0.0.1:${port}/healthz`).then(reply => reply.ok, () => false)) return
    await new Promise(resolve => setTimeout(resolve, 500))
  }
  throw new Error('The server did not start in 60 s')
}

/** A charger every 0.2° north and 0.3° east, only east of 9.6°: Oslo to Trondheim works, Oslo to Bergen does not. */
function seed(file) {
  const db = new DatabaseSync(file)
  const now = Math.floor(Date.now() / 1000)
  const station = db.prepare("INSERT INTO charger (id, country, name, lat, lon, network, source, attribution) VALUES (?, 'NO', ?, ?, ?, 'Test network', 'test', 'Made up for the tests')")
  const plug = db.prepare("INSERT INTO charger_connector (charger_row, plug, power_kw, count, power_known) VALUES (?, 'CCS2', ?, 4, ?)")
  let n = 0
  for (let lat = 59.6; lat < 63.9; lat += 0.2) {
    for (let lon = 9.6; lon < 11.5; lon += 0.3) {
      n++
      plug.run(station.run(`test-${n}`, `Charger ${n}`, lat, lon).lastInsertRowid, 150, 1)
    }
  }
  plug.run(station.run('test-unknown', UNKNOWN.name, UNKNOWN.lat, UNKNOWN.lon).lastInsertRowid, 50, 0)
  // Fresh, so that the server does not load Norway.
  db.prepare("INSERT OR REPLACE INTO charger_import (country, imported, checked) VALUES ('NO', ?, ?)").run(now, now)
  db.close()
}

/** Toilets, a shop and a playground beside the chargers at 10.8° east between Oslo and Lillehammer, and food beside two of them. */
function places(folder) {
  const at = (lat, lon, name = '') => `${lat.toFixed(5)} ${lon.toFixed(5)} ${name}`.trimEnd()
  const kinds = { RESTAURANT: [at(60.001, 10.8, 'Made-up diner'), at(60.601, 10.8, 'Made-up diner')], TOILETS: [], SHOP: [], PLAYGROUND: [] }
  for (let lat = 59.6; lat < 61.3; lat += 0.2) {
    kinds.TOILETS.push(at(lat + 0.0005, 10.8))
    kinds.SHOP.push(at(lat - 0.002, 10.8, 'Made-up shop'))
    kinds.PLAYGROUND.push(at(lat, 10.803))
  }
  const file = { format: 1, country: 'NO', licence: 'ODbL 1.0', licenceUrl: 'https://opendatacommons.org/licenses/odbl/1-0/', credit: 'Made up for the tests', changes: 'Made up', places: kinds }
  mkdirSync(join(folder, 'places'), { recursive: true })
  writeFileSync(join(folder, 'places/NO.json.gz'), gzipSync(JSON.stringify(file)))
}

async function start(port) {
  const data = mkdtempSync(join(tmpdir(), 'yabrp-webtest-'))
  const env = {
    ...process.env, YABRP_DATA_DIR: data, YABRP_SOURCES: 'fake', YABRP_TOKEN: CODE, YABRP_PORT: String(port),
    // Every other source points at a closed port, so nothing leaves this machine.
    YABRP_DATA_URL: 'http://127.0.0.1:9', YABRP_FREE_PLUGS: 'off', JAVA_OPTS: '-Xmx512m',
  }
  const run = () => spawn(join(dist, 'bin/server'), [], { env, stdio: ['ignore', 'ignore', 'inherit'] })
  // The first start makes the database, the second one finds the chargers and places in it.
  let server = run()
  await healthy(server, port)
  server.kill()
  await new Promise(resolve => server.once('exit', resolve))
  seed(join(data, 'yabrp.db'))
  places(join(data, 'files'))
  server = run()
  await healthy(server, port)
  return async () => {
    server.kill()
    await new Promise(resolve => server.once('exit', resolve))
    rmSync(data, { recursive: true, force: true })
  }
}

module.exports = async function setup() {
  const stops = await Promise.all(Object.values(PORTS).map(start))
  return () => Promise.all(stops.map(stop => stop()))
}
module.exports.PORTS = PORTS
module.exports.CODE = CODE
module.exports.UNKNOWN = UNKNOWN
// For tools/walks/server.js
Object.assign(module.exports, { healthy, seed, places })
