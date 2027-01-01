// The server of one walk: the made-up world of webtest/server.js, with its data and log in a folder that the walk reads.
// usage: node tools/walks/server.js <server dist> <port> <data folder> <log file>
// WALK_CLUSTER="lat,lon,kW;..." adds chargers close together, for the pins of a list (walk demo).
const { spawn } = require('node:child_process')
const { mkdirSync, openSync } = require('node:fs')
const { join } = require('node:path')
const { DatabaseSync } = require('node:sqlite')
const { CODE, healthy, seed, places } = require('../../webtest/server.js')

const [dist, port, data, log] = process.argv.slice(2)
mkdirSync(data, { recursive: true })
const out = openSync(log, 'a')
const env = {
  ...process.env, YABRP_DATA_DIR: data, YABRP_SOURCES: 'fake', YABRP_TOKEN: CODE, YABRP_PORT: port,
  YABRP_DATA_URL: 'http://127.0.0.1:9', YABRP_FREE_PLUGS: 'off', JAVA_OPTS: '-Xmx512m',
}
const run = () => spawn(join(dist, 'bin/server'), [], { env, stdio: ['ignore', out, out] })

function cluster(file, spec) {
  const db = new DatabaseSync(file)
  const station = db.prepare("INSERT INTO charger (id, country, name, lat, lon, network, source, attribution) VALUES (?, 'NO', ?, ?, ?, 'Cluster network', 'test', 'Made up for the walks')")
  const plug = db.prepare("INSERT INTO charger_connector (charger_row, plug, power_kw, count, power_known) VALUES (?, 'CCS2', ?, 2, 1)")
  spec.split(';').forEach((one, n) => {
    const [lat, lon, kw] = one.split(',').map(Number)
    plug.run(station.run(`cluster-${n + 1}`, `Cluster ${n + 1}`, lat, lon).lastInsertRowid, kw)
  })
  db.close()
}

async function main() {
  // The first start makes the database, the second one finds the chargers and places in it.
  let server = run()
  await healthy(server, port)
  server.kill()
  await new Promise(resolve => server.once('exit', resolve))
  seed(join(data, 'yabrp.db'))
  if (process.env.WALK_CLUSTER) cluster(join(data, 'yabrp.db'), process.env.WALK_CLUSTER)
  places(join(data, 'files'))
  server = run()
  await healthy(server, port)
  console.log(`server on ${port}, code ${CODE}`)
  process.on('SIGTERM', () => server.kill())
  server.once('exit', code => process.exit(code ?? 0))
}

main().catch(e => { console.error(e); process.exit(1) })
