// Starts a server of server/build/install with the made-up world and made-up chargers, without any network.
const { spawn } = require('node:child_process')
const { mkdtempSync, rmSync } = require('node:fs')
const { tmpdir } = require('node:os')
const { join } = require('node:path')
const { DatabaseSync } = require('node:sqlite')

const PORT = 8099
const CODE = 'made-up-code-for-tests'
const dist = process.env.YABRP_SERVER_DIST ?? join(__dirname, '../server/build/install/server')

async function healthy(server) {
  for (let i = 0; i < 120; i++) {
    if (server.exitCode != null) throw new Error(`The server stopped with ${server.exitCode}`)
    if (await fetch(`http://127.0.0.1:${PORT}/healthz`).then(reply => reply.ok, () => false)) return
    await new Promise(resolve => setTimeout(resolve, 500))
  }
  throw new Error('The server did not start in 60 s')
}

/** A charger every 0.2° north and 0.3° east, only east of 9.6°: Oslo to Trondheim works, Oslo to Bergen does not. */
function seed(file) {
  const db = new DatabaseSync(file)
  const now = Math.floor(Date.now() / 1000)
  const station = db.prepare("INSERT INTO charger (id, country, name, lat, lon, network, source, attribution) VALUES (?, 'NO', ?, ?, ?, 'Test network', 'test', 'Made up for the tests')")
  const plug = db.prepare("INSERT INTO charger_connector (charger_row, plug, power_kw, count) VALUES (?, 'CCS2', 150, 4)")
  let n = 0
  for (let lat = 59.6; lat < 63.9; lat += 0.2) {
    for (let lon = 9.6; lon < 11.5; lon += 0.3) {
      n++
      plug.run(station.run(`test-${n}`, `Charger ${n}`, lat, lon).lastInsertRowid)
    }
  }
  // Fresh, so that the server does not load Norway.
  db.prepare("INSERT OR REPLACE INTO charger_import (country, imported, checked) VALUES ('NO', ?, ?)").run(now, now)
  db.close()
}

module.exports = async function setup() {
  const data = mkdtempSync(join(tmpdir(), 'yabrp-webtest-'))
  const env = {
    ...process.env, YABRP_DATA_DIR: data, YABRP_SOURCES: 'fake', YABRP_TOKEN: CODE, YABRP_PORT: String(PORT),
    // Every other source points at a closed port, so nothing leaves this machine.
    YABRP_DATA_URL: 'http://127.0.0.1:9', YABRP_FREE_PLUGS: 'off', JAVA_OPTS: '-Xmx512m',
  }
  const start = () => spawn(join(dist, 'bin/server'), [], { env, stdio: ['ignore', 'ignore', 'inherit'] })
  // The first start makes the database, the second one finds the chargers in it.
  let server = start()
  await healthy(server)
  server.kill()
  await new Promise(resolve => server.once('exit', resolve))
  seed(join(data, 'yabrp.db'))
  server = start()
  await healthy(server)
  return async () => {
    server.kill()
    await new Promise(resolve => server.once('exit', resolve))
    rmSync(data, { recursive: true, force: true })
  }
}
module.exports.PORT = PORT
module.exports.CODE = CODE
