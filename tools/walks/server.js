// The server of one walk: the made-up world of webtest/server.js, with its data and log in a folder that the walk reads.
// usage: node tools/walks/server.js <server dist> <port> <data folder> <log file>
const { spawn } = require('node:child_process')
const { mkdirSync, openSync } = require('node:fs')
const { join } = require('node:path')
const { CODE, healthy, seed, places } = require('../../webtest/server.js')

const [dist, port, data, log] = process.argv.slice(2)
mkdirSync(data, { recursive: true })
const out = openSync(log, 'a')
const env = {
  ...process.env, YABRP_DATA_DIR: data, YABRP_SOURCES: 'fake', YABRP_TOKEN: CODE, YABRP_PORT: port,
  YABRP_DATA_URL: 'http://127.0.0.1:9', YABRP_FREE_PLUGS: 'off', JAVA_OPTS: '-Xmx512m',
}
const run = () => spawn(join(dist, 'bin/server'), [], { env, stdio: ['ignore', out, out] })

async function main() {
  // The first start makes the database, the second one finds the chargers and places in it.
  let server = run()
  await healthy(server, port)
  server.kill()
  await new Promise(resolve => server.once('exit', resolve))
  seed(join(data, 'yabrp.db'))
  places(join(data, 'files'))
  server = run()
  await healthy(server, port)
  console.log(`server on ${port}, code ${CODE}`)
  process.on('SIGTERM', () => server.kill())
  server.once('exit', code => process.exit(code ?? 0))
}

main().catch(e => { console.error(e); process.exit(1) })
