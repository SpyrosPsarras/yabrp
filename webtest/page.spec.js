// The planning page in a browser, against the server of server.js. Nothing leaves this machine: the map library comes from
// node_modules, and the map pictures are empty.
const base = require('@playwright/test')
const { readFileSync } = require('node:fs')
const { join } = require('node:path')
const { CODE, UNKNOWN } = require('./server')

const { expect } = base
const leaflet = join(__dirname, 'node_modules/leaflet/dist')
const blank = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGO4c+fOfwAIRAN5w2f2YQAAAABJRU5ErkJggg==', 'base64')
const places = {
  oslo: { label: 'Oslo (fake)', lat: 59.9111, lon: 10.7528 },
  lillehammer: { label: 'Lillehammer (fake)', lat: 61.1151, lon: 10.4663 },
  trondheim: { label: 'Trondheim (fake)', lat: 63.4305, lon: 10.3951 },
  bergen: { label: 'Bergen (fake)', lat: 60.3913, lon: 5.3221 },
}

const allowed = /^https:\/\/(unpkg\.com\/leaflet@1\.9\.4\/|tile\.openstreetmap\.org\/)/
/** Answers what the page asks outside the server: Leaflet from node_modules, empty map pictures, and nothing else. */
const offline = (page, baseURL, asked = []) => page.route(url => !url.href.startsWith(baseURL), route => {
  const url = new URL(route.request().url()), dist = '/leaflet@1.9.4/dist/'
  asked.push(url.href)
  if (url.host === 'unpkg.com' && url.pathname.startsWith(dist)) return route.fulfill({ path: join(leaflet, url.pathname.slice(dist.length)), headers: { 'Access-Control-Allow-Origin': '*' } })
  if (url.host === 'tile.openstreetmap.org') return route.fulfill({ body: blank, contentType: 'image/png' })
  return route.abort()
})

const test = base.test.extend({
  /** What the page asked outside the server. */
  outside: [async ({ page, baseURL }, use) => {
    const asked = []
    await offline(page, baseURL, asked)
    await use(asked)
    expect(asked.filter(url => /google|gstatic/.test(url)), 'requests to Google').toEqual([])
    expect(asked.filter(url => !allowed.test(url)), 'other outside requests').toEqual([])
  }, { auto: true }],

  /** Errors in the console. The browser writes one for each 401 of the server, which asks for the code. */
  errors: [async ({ page }, use) => {
    const errors = []
    page.on('pageerror', error => errors.push(error.message))
    page.on('console', message => { if (message.type() === 'error' && !/status of 401/.test(message.text())) errors.push(`${message.text()} ${message.location().url}`) })
    await use(errors)
    expect(errors, 'console errors').toEqual([])
  }, { auto: true }],
})

/** The code, the car and a trip in the browser, as a visit before left them. */
async function before(page, trip, more) {
  await page.addInitScript(({ code, kept }) => {
    if (sessionStorage.seeded) return
    sessionStorage.seeded = '1'
    localStorage.yabrpCode = code
    localStorage.yabrp = JSON.stringify(kept)
  }, { code: CODE, kept: { car: 'vw-e-golf-2019', trip, ...more } })
}
const picture = (page, name) => page.screenshot({ path: test.info().outputPath(`${name}.png`) })
const stopRows = page => page.locator('#trip .stop-row .item .grow')
const planButton = page => page.locator('#foot [data-key="plan"]')

test('asks for the access code and refuses a wrong one', async ({ page }) => {
  await page.goto('/')
  const dialog = page.getByRole('dialog', { name: 'Access code' })
  await expect(dialog).toContainText('The access code of your server')
  await picture(page, 'code')
  await dialog.getByLabel('Access code').fill('not-the-code-of-this-server')
  await dialog.getByRole('button', { name: 'Continue' }).click()
  await expect(dialog).toContainText('Wrong access code')
  await dialog.getByLabel('Access code').fill(CODE)
  await dialog.getByRole('button', { name: 'Continue' }).click()
  await expect(dialog).toBeHidden()
  await expect(page.getByRole('button', { name: 'Where to?' })).toBeVisible()
  await expect(page.getByRole('alert')).toHaveCount(0)
})

test('plans a trip', async ({ page }) => {
  await page.addInitScript(code => { localStorage.yabrpCode = code }, CODE)
  await page.goto('/')
  await page.getByRole('button', { name: 'Where to?' }).click()
  await page.getByLabel('Search a place').fill('Trondheim')
  await page.getByRole('button', { name: /Trondheim \(fake\)/ }).click()
  await expect(stopRows(page)).toHaveText(['Choose a start', 'Trondheim (fake)'])
  await page.locator('[data-key="place 0"]').click()
  await page.getByLabel('Search a start').fill('Oslo')
  await page.getByRole('button', { name: /Oslo \(fake\)/ }).click()
  await expect(stopRows(page)).toHaveText(['Oslo (fake)', 'Trondheim (fake)'])
  await planButton(page).click()
  // The first plan asks for the car.
  const dialog = page.getByRole('dialog', { name: 'Choose your car' })
  await dialog.getByLabel('Search a car').fill('e-Golf')
  await dialog.getByRole('button', { name: /^Volkswagen e-Golf/ }).click()
  await expect(page.locator('#head h1')).toHaveText('Trondheim (fake)', { timeout: 45_000 })
  await expect(page.locator('.plans .badge').first()).toHaveText('Best plan')
  await expect(page.locator('.stops .card.stop').filter({ hasText: 'Test network' }).first()).toBeVisible()
  await expect(page.locator('#map .leaflet-overlay-pane path').first()).toBeAttached()
  // The parts beside each stop in two shades, each with a light edge.
  for (const stroke of ['#9478ff', '#4a2fb5', '#f1ecff']) await expect(page.locator(`#map path[stroke="${stroke}"]`).first()).toBeAttached()
  await picture(page, 'plan')
  await page.locator('.stops .card.stop').filter({ hasText: 'Test network' }).first().click()
  await picture(page, 'plan-stop')
})

test('a station with one plug can be like any other', async ({ page }) => {
  await before(page, [places.oslo, places.lillehammer])
  await page.goto('/')
  await page.getByRole('button', { name: 'Settings', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: 'Charging' }).click()
  await dialog.getByRole('button', { name: /One plug can be taken/ }).click()
  await expect(page.getByText('That is a guess').last()).toBeVisible()
  await picture(page, 'one-plug')
  await page.keyboard.press('Escape')
  await dialog.getByText('Allow', { exact: true }).click()
  expect(await page.evaluate(() => JSON.parse(localStorage.yabrp).changed)).toEqual({ avoidSinglePlug: false })
  await dialog.getByText('Avoid', { exact: true }).click()
  expect(await page.evaluate(() => JSON.parse(localStorage.yabrp).changed)).toEqual({})
})

test('edits a trip', async ({ page }) => {
  await before(page, [places.oslo, places.trondheim])
  await page.goto('/')
  await page.locator('[data-key="last trip"]').click()
  await expect(stopRows(page)).toHaveText(['Oslo (fake)', 'Trondheim (fake)'])

  // Add a stop and plan with it.
  await page.getByRole('button', { name: 'Add stop' }).click()
  await page.getByLabel('Search a place').fill('Lillehammer')
  await page.getByRole('button', { name: /Lillehammer \(fake\)/ }).click()
  await expect(stopRows(page)).toHaveText(['Oslo (fake)', 'Lillehammer (fake)', 'Trondheim (fake)'])
  await picture(page, 'edit')
  await planButton(page).click()
  await expect(page.locator('.stops .card.stop').filter({ hasText: 'Lillehammer (fake)' })).toBeVisible({ timeout: 45_000 })
  await page.getByRole('button', { name: 'Back to the trip' }).click()

  // Move it, then remove it.
  await page.getByRole('button', { name: 'More for stop 1' }).click()
  await page.getByRole('dialog', { name: 'Stop 1' }).getByRole('button', { name: 'Move later' }).click()
  await expect(stopRows(page)).toHaveText(['Oslo (fake)', 'Trondheim (fake)', 'Lillehammer (fake)'])
  await page.getByRole('button', { name: 'More for the destination' }).click()
  await page.getByRole('dialog', { name: 'Destination' }).getByRole('button', { name: 'Remove' }).click()
  await expect(stopRows(page)).toHaveText(['Oslo (fake)', 'Trondheim (fake)'])

  // A lower battery at the start.
  await page.getByRole('button', { name: 'More for the start' }).click()
  const start = page.getByRole('dialog', { name: 'Start' })
  await start.getByRole('button', { name: '80%' }).click()
  await expect(start.getByRole('slider', { name: 'Battery when you leave' })).toHaveValue('80')
  await start.getByRole('button', { name: 'Close' }).click()
  await planButton(page).click()
  await expect(page.locator('.stops .card.stop').first()).toContainText('80%', { timeout: 45_000 })
  await expect(page.locator('.stops .card.stop').filter({ hasText: 'Lillehammer' })).toHaveCount(0)
})

test('shows why a trip does not work', async ({ page }) => {
  await before(page, [places.oslo, places.bergen])
  await page.goto('/')
  await page.locator('[data-key="last trip"]').click()
  await planButton(page).click()
  const alert = page.getByRole('alert').filter({ hasText: 'This trip does not work' })
  await expect(alert).toBeVisible({ timeout: 45_000 })
  // The reason of the server follows the title.
  await expect(alert).toHaveText(/This trip does not work\S.{10,}/)
  await expect(alert).toBeInViewport()
  await picture(page, 'fails')
})

test('opens a trip link, and a link that only shows the plan', async ({ page, browser, baseURL }) => {
  await before(page, [])
  const trip = { stops: [places.oslo, places.trondheim], battery: 70 }
  await page.goto('/#trip=' + Buffer.from(JSON.stringify(trip)).toString('base64url'))
  // A link plans at once.
  await expect(page.locator('#head h1')).toHaveText('Trondheim (fake)', { timeout: 45_000 })
  await expect(page.locator('.stops .card.stop').first()).toContainText('70%')

  await page.getByRole('button', { name: 'Share' }).click()
  // The plan for other apps: Google Maps with the stops, the calendar and text.
  const share = page.getByRole('dialog', { name: 'Share this trip' })
  await expect(share.getByRole('link', { name: /Google Maps/ })).toHaveAttribute('href', /^https:\/\/www\.google\.com\/maps\/dir\/\?api=1&travelmode=driving&origin=59\.911\d*%2C10\.75\d*&destination=\d+\.\d{6}%2C\d+\.\d{6}&waypoints=/)
  await picture(page, 'share')
  const download = page.waitForEvent('download')
  await share.getByRole('button', { name: 'Calendar' }).click()
  const calendar = readFileSync(await (await download).path(), 'utf8').replace(/\r\n /g, '')
  expect(calendar).toContain('SUMMARY:Drive to Trondheim (fake)')
  // Late in the evening the charger is on the next day.
  expect(calendar).toMatch(/DESCRIPTION:\d\d:\d\d  Oslo \(fake\)  70%\\n(\w{3} )?\d\d:\d\d  Charger \d+  \d+% to \d+%\\, \d+ min\\n/)
  await share.getByRole('button', { name: 'Copy the plan as text' }).click()
  await expect(page.locator('#live')).toHaveText('Copied')
  await page.getByRole('button', { name: 'A link that only shows this plan' }).click()
  await page.getByRole('button', { name: 'Make the link' }).click()
  const link = await page.getByLabel('The new link').inputValue()
  expect(link.startsWith(baseURL)).toBe(true)

  // Somebody else, without the code.
  const { viewport, userAgent, isMobile, hasTouch, deviceScaleFactor } = test.info().project.use
  const context = await browser.newContext({ viewport, userAgent, isMobile, hasTouch, deviceScaleFactor, locale: 'en-GB', timezoneId: 'Europe/Oslo' })
  const other = await context.newPage()
  try {
    const asked = []
    await offline(other, baseURL, asked)
    const errors = []
    other.on('console', message => { if (message.type() === 'error') errors.push(message.text()) })
    await other.goto(link)
    await expect(other.locator('#trip h1')).toContainText('Trondheim (fake)')
    await expect(other.locator('#trip .card').filter({ hasText: 'Oslo (fake)' })).toHaveCount(0)
    await expect(other.locator('#map .leaflet-overlay-pane path').first()).toBeAttached()
    // Icons and numbers, the explanation behind the (i).
    const charger = other.locator('#trip .card').filter({ hasText: 'Test network' }).first()
    await expect(charger).toContainText(/150 kW.*\d\d:\d\d/)
    await expect(charger.locator('.battery')).toHaveText(/^\d+% to \d+%\d+ min$/)
    await expect(other.locator('#trip .facts')).toHaveText(/^Distance\s*\d+ km\s*charge stops?\s*\d$/)
    await expect(other.locator('#trip p.note')).toHaveCount(1)
    // No stop under the panel or the (i) of the credit, which folds after five seconds.
    await expect(other.locator('.leaflet-control-attribution')).toBeHidden({ timeout: 10_000 })
    const covers = await Promise.all(['#trip', '.credit'].map(cover => other.locator(cover).boundingBox()))
    const stops = await other.locator('#map .pin').evaluateAll(pins => pins.map(pin => pin.getBoundingClientRect().toJSON()))
    expect(stops.length).toBeGreaterThan(2)
    const inside = (a, b) => a.x + a.width / 2 > b.x && a.x + a.width / 2 < b.x + b.width && a.y + a.height / 2 > b.y && a.y + a.height / 2 < b.y + b.height
    expect(stops.filter(stop => covers.some(cover => inside(stop, cover)))).toEqual([])
    await other.screenshot({ path: test.info().outputPath('shared.png') })
    await other.getByRole('button', { name: /^Times and battery are those of the plan/ }).click()
    await expect(other.locator('#info')).toContainText('The start is somewhere in the square.')
    await other.screenshot({ path: test.info().outputPath('shared-info.png') })
    await other.getByRole('button', { name: 'OK' }).click()
    await expect(other.locator('#info')).toBeHidden()
    // Twice the text, and the credit folds.
    if (isMobile) {
      const big = await context.newPage()
      await offline(big, baseURL)
      await bigText(big)
      await big.goto(link)
      await expect(big.locator('#trip h1')).toContainText('Trondheim (fake)')
      await big.screenshot({ path: test.info().outputPath('shared-big.png') })
      await expect(big.locator('.leaflet-control-attribution')).toBeHidden({ timeout: 10_000 })
      await expect(big.getByRole('button', { name: 'Map data' })).toBeVisible()
      await big.screenshot({ path: test.info().outputPath('shared-big-folded.png') })
    }
    expect(errors).toEqual([])
    expect(asked.filter(url => !allowed.test(url))).toEqual([])
  } finally {
    await context.close()
  }
})

// ---- Settings, drives and chargers, with live values and places that the tests send to the server

/** A call of the API with the code, as the app makes them. */
const call = (request, path, data, method = data ? 'POST' : 'GET') =>
  request.fetch('/api/v1' + path, { method, data, headers: { Authorization: 'Bearer ' + CODE } }).then(async reply => {
    expect(reply.ok(), `${method} ${path}: ${await reply.text()}`).toBe(true)
    return reply.status() === 204 ? null : reply.json()
  })
function decode(line) {
  const points = []
  let i = 0, lat = 0, lon = 0
  const next = () => { let value = 0, shift = 0, byte; do { byte = line.charCodeAt(i++) - 63; value |= (byte & 31) << shift; shift += 5 } while (byte >= 32); return value & 1 ? ~(value >> 1) : value >> 1 }
  while (i < line.length) points.push([(lat += next()) / 1e5, (lon += next()) / 1e5])
  return points
}
const egolf = 'vw-e-golf-2019'
const planOf = (request, from, to) => call(request, '/plans', { stops: [from, to], startBatteryPercent: 90, vehicleId: egolf })
/** A drive along a plan, as the app sends it: one sample every 3 minutes, the battery [end] at the end. [hoursAgo] is its start. */
async function driveAlong(request, from, to, end, hoursAgo) {
  const { id, plan } = await planOf(request, from, to)
  const points = decode(plan.polyline), start = Date.now() / 1000 - hoursAgo * 3600
  for (let k = 0; k <= 10; k++) {
    const [lat, lon] = points[Math.floor(k * (points.length - 1) / 10)]
    await call(request, `/plans/${id}/live`, { samples: [{ utc: start + k * 360, lat, lon, soc: 90 - k * (90 - end) / 10, speed: 90 }] })
  }
  return plan
}

test('finds a car in steps and with the search', async ({ page }) => {
  // The rows follow the catalogue of the server, which grows with each new car.
  const catalogue = await (await page.request.get('/api/v1/vehicles/catalogue', { headers: { Authorization: `Bearer ${CODE}` } })).json()
  const of = (make, model) => catalogue.filter(car => car.kind?.make === make && (!model || car.kind.model === model))
  await before(page, [])
  await page.goto('/')
  await page.getByRole('button', { name: 'Vehicle settings' }).click()
  const dialog = page.getByRole('dialog'), title = dialog.getByRole('heading', { level: 1 })
  await dialog.getByRole('button', { name: 'Volkswagen e-Golf 2019' }).click()
  await expect(dialog.getByRole('heading', { name: 'Your cars' })).toBeVisible()
  // A few rows and not all 250 cars.
  expect(await dialog.locator('.item').count()).toBeLessThan(60)
  await picture(page, 'cars-makes')
  await dialog.getByRole('button', { name: `Volkswagen, ${of('Volkswagen').length} cars` }).click()
  await expect(title).toHaveText('Volkswagen')
  await picture(page, 'cars-models')
  const id3 = of('Volkswagen', 'ID.3')
  await dialog.getByRole('button', { name: `ID.3, ${id3.length} cars` }).click()
  await expect(title).toHaveText('Volkswagen ID.3')
  // Each version once, and two of the same name tell apart by battery, power or years.
  const rows = dialog.locator('.list .item')
  await expect(rows).toHaveCount(id3.length)
  const texts = (await rows.allInnerTexts()).map(text => text.replace(/\s+/g, ' ').trim())
  expect(new Set(texts).size, texts.join(' | ')).toBe(texts.length)
  for (const car of id3) await expect(dialog.locator(`[data-key="${car.id}"]`)).toContainText(String(car.kind.firstYear))
  await picture(page, 'cars-versions')
  await dialog.getByRole('button', { name: 'Back' }).click()
  await expect(title).toHaveText('Volkswagen')
  await dialog.getByRole('button', { name: 'Back' }).click()
  const search = dialog.getByLabel('Search a car')
  for (const text of ['id4', 'ID.4 vw', 'volkswagon id 4']) {
    await search.fill(text)
    await expect(dialog.locator('.item').first()).toContainText('Volkswagen ID.4')
  }
  await search.fill('model3')
  await expect(dialog.locator('.item').first()).toContainText('Tesla Model 3')
  await picture(page, 'cars-search')
  await search.fill('zzqx')
  await expect(dialog.getByText('No such car')).toBeVisible()
  await expect(dialog.getByRole('button', { name: 'New own car' })).toBeVisible()
  await search.fill('')
  // After Back the makes stand where they were.
  const tesla = dialog.getByRole('button', { name: /^Tesla, \d+ cars/ })
  await tesla.scrollIntoViewIfNeeded()
  const was = (await tesla.boundingBox()).y
  await tesla.click()
  await dialog.getByRole('button', { name: 'Back' }).click()
  expect((await tesla.boundingBox()).y).toBeCloseTo(was, 0)
  await tesla.click()
  const model3 = of('Tesla', 'Model 3')
  const chosen = model3.filter(car => car.kind.version.startsWith('Performance')).sort((a, b) => b.kind.lastYear - a.kind.lastYear)[0]
  await dialog.getByRole('button', { name: `Model 3, ${model3.length} cars` }).click()
  await dialog.locator(`[data-key="${chosen.id}"]`).click()
  // Back at the page of the car, however deep the choice was.
  await expect(title).toHaveText('Vehicle')
  await dialog.getByRole('button', { name: chosen.name }).click()
  await expect(dialog.locator('.item').nth(0)).toContainText('Tesla Model 3 Performance')
  await expect(dialog.locator('.item').nth(1)).toContainText('Volkswagen e-Golf')
})

test('makes, changes and deletes an own car', async ({ page, errors }) => {
  await before(page, [])
  await page.goto('/')
  await page.getByRole('button', { name: 'Vehicle settings' }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: 'New own car' }).click()
  await expect(dialog.getByRole('heading', { level: 1 })).toHaveText('Own car')
  // It starts as the chosen car.
  await expect(dialog.getByLabel('Name')).toHaveValue('My Volkswagen e-Golf 2019')
  await expect(dialog.getByLabel('Usable battery in kWh')).toHaveValue(/^\d+(\.\d)?$/)
  await picture(page, 'own-car')
  await dialog.getByLabel('Name').fill('Test car')
  await dialog.getByRole('button', { name: 'Save' }).click()
  await expect(dialog.getByRole('heading', { level: 1 })).toHaveText('Vehicle')
  await expect(dialog.getByRole('button', { name: 'Test car' })).toBeVisible()

  // Wrong numbers.
  await dialog.getByRole('button', { name: 'Change car' }).click()
  await dialog.getByLabel('Usable battery in kWh').fill('400')
  await dialog.getByRole('button', { name: 'Save' }).click()
  await expect(dialog.getByRole('alert')).toContainText('The usable battery must be 5 to 250 kWh')
  // The browser writes each refusal of the server as an error.
  expect(errors.splice(0).map(error => error.replace(/own-\w+/, 'own'))).toEqual([`Failed to load resource: the server responded with a status of 400 (Bad Request) ${page.url()}api/v1/vehicles/own`])
  await dialog.getByLabel('Usable battery in kWh').fill('abc')
  await dialog.getByRole('button', { name: 'Save' }).click()
  await expect(dialog.getByRole('alert')).toContainText('A number in every field')
  await picture(page, 'own-car-wrong')
  await dialog.getByLabel('Usable battery in kWh').fill('35,5')
  await dialog.getByRole('button', { name: 'Save' }).click()
  await expect(dialog.getByRole('heading', { level: 1 })).toHaveText('Vehicle')
  await expect(dialog.getByRole('slider', { name: 'Usable' })).toHaveAttribute('aria-valuetext', '35.5 kWh')

  // Empty, from nothing.
  await dialog.getByRole('button', { name: 'New own car' }).click()
  await dialog.getByRole('button', { name: 'Start empty' }).click()
  await expect(dialog.getByLabel('Name')).toHaveValue('')
  await expect(dialog.getByLabel('Usable battery in kWh')).toHaveValue('')
  await dialog.getByRole('button', { name: 'Back' }).click()

  // It asks first, and No keeps the car.
  await dialog.getByRole('button', { name: 'Change car' }).click()
  const asked = []
  page.once('dialog', question => { asked.push(question.message()); question.dismiss() })
  await dialog.getByRole('button', { name: 'Delete' }).click()
  await expect.poll(() => asked).toEqual(['Delete Test car?'])
  await expect(dialog.getByRole('heading', { level: 1 })).toHaveText('Change car')
  page.once('dialog', question => question.accept())
  await dialog.getByRole('button', { name: 'Delete' }).click()
  await expect(dialog.getByRole('heading', { level: 1 })).toHaveText('Vehicle')
  await expect(dialog.getByRole('button', { name: 'Test car' })).toHaveCount(0)
})

test('shows the drives against the plan, and forgets one and all', async ({ page, request }) => {
  await driveAlong(request, places.oslo, places.lillehammer, 14, 3)
  await driveAlong(request, places.lillehammer, places.trondheim, 30, 2)
  await before(page, [])
  page.on('dialog', question => question.accept())
  await page.goto('/')
  await page.getByRole('button', { name: 'Settings', exact: true }).click()
  const dialog = page.getByRole('dialog')
  // The number, as in the app.
  await expect(dialog.getByRole('button', { name: 'Your drives' })).toHaveText(/Your drives\s*2$/)
  await dialog.getByRole('button', { name: 'Your drives' }).click()
  await expect(dialog.getByRole('heading', { level: 2 })).toContainText('2 drives')
  const first = dialog.getByRole('button', { name: /^Oslo \(fake\) to Lillehammer \(fake\)/ })
  await expect(first).toContainText('−3%')
  // When the last values came.
  await expect(first).toContainText(/\d\d:\d\d–\d\d:\d\d/)
  await picture(page, 'drives')
  await first.click()
  await expect(dialog.getByRole('heading', { level: 1 })).toHaveText('Oslo (fake) to Lillehammer (fake)')
  await expect(dialog.locator('dd').first()).toHaveText('149 km')
  await expect(dialog.locator('dd').nth(1)).toHaveText('90% → 14%')
  await expect(dialog.locator('svg.chart .curve')).toBeVisible()
  await expect(dialog.locator('svg.chart .planned')).toBeVisible()
  await picture(page, 'drive')
  await dialog.getByRole('button', { name: 'Forget this drive' }).click()
  await expect(dialog.getByRole('heading', { level: 2 })).toContainText('1 drive')
  await expect(first).toHaveCount(0)
  await dialog.getByRole('button', { name: 'Forget all drives and live values' }).click()
  await expect(dialog.getByRole('heading', { level: 2 })).toContainText('No drives yet')
  await dialog.getByRole('button', { name: 'Back', exact: true }).click()
  await expect(dialog.getByRole('button', { name: 'Your drives' })).toHaveText(/Your drives\s*None$/)
})

test('learns the charging speed, and resets it', async ({ page, request }) => {
  await planOf(request, places.oslo, places.lillehammer)
  // A fast charge from 30% to 50%, slower than the curve of the car, and the first sample after it.
  const start = Date.now() / 1000 - 3000, charge = []
  for (let k = 0; k < 20; k++) charge.push({ utc: start + k * 60, soc: 30 + k, power: -28, is_charging: 1, is_dcfc: 1, batt_temp: 25 })
  charge.push({ utc: start + 1200, soc: 50, power: 0, is_charging: 0 })
  await call(request, '/telemetry', charge)
  await before(page, [])
  await page.goto('/')
  // The last value is half an hour old, as the phone sends them, and the button says so.
  await expect(page.locator('[data-key="battery from the car"]')).toHaveText(/^50% · 3[01] min ago$/)
  await picture(page, 'battery-age')
  await page.getByRole('button', { name: 'Vehicle settings' }).click()
  const speed = page.getByRole('dialog').getByText('95%', { exact: true })
  await speed.scrollIntoViewIfNeeded()
  await expect(page.getByRole('dialog').getByLabel(/95% of the charge curve/)).toBeVisible()
  await picture(page, 'charging-speed')
  await page.getByRole('dialog').getByRole('button', { name: 'Reset the charging speed' }).click()
  await expect(page.getByRole('dialog').getByLabel(/100% of the charge curve/)).toBeVisible()
  await expect.poll(async () => (await call(request, `/vehicles/${egolf}/settings`)).charge).toBeNull()
})

test('Day and night follows the sun at the start of the trip', async ({ page }) => {
  await before(page, [places.oslo, places.trondheim], { look: 'hour' })
  // Oslo at noon in winter, the sun 7° up.
  await page.clock.setFixedTime(new Date('2026-12-29T11:00:00Z'))
  await page.goto('/')
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'light')
  await page.getByRole('button', { name: 'Settings', exact: true }).click()
  await expect(page.getByRole('dialog').getByRole('button', { name: 'Appearance' })).toContainText('Day and night')
  await page.getByRole('dialog').getByRole('button', { name: 'Appearance' }).click()
  await expect(page.getByRole('dialog').getByRole('button', { name: 'Day and night', exact: true })).toHaveAttribute('aria-pressed', 'true')
  await picture(page, 'look')
  // At nine in the evening.
  await page.clock.setFixedTime(new Date('2026-12-29T20:00:00Z'))
  await page.reload()
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
})

test('a charger chosen by hand that needs seconds or nothing says so', async ({ page }) => {
  // The server's answer with two such stops, as a charger chosen by hand can give.
  await page.route('**/api/v1/plans', async route => {
    const response = await route.fetch(), json = await response.json(), [few, none] = json.plan.stops.filter(stop => stop.charger)
    Object.assign(few, { arrivalPercent: 49.4, departurePercent: 50.2, chargeMinutes: 0.4 })
    Object.assign(none, { arrivalPercent: 61, departurePercent: 61, chargeMinutes: 0 })
    await route.fulfill({ response, json })
  })
  await before(page, [places.oslo, places.trondheim])
  await page.goto('/')
  await page.locator('[data-key="last trip"]').click()
  await planButton(page).click()
  const stops = page.locator('.stops .card.stop').filter({ hasText: 'Test network' })
  await expect(stops.first()).toContainText('49% to 50%< 1 min', { timeout: 45_000 })
  await expect(stops.nth(1)).toContainText('61%No charge')
  await expect(stops.first()).not.toContainText('0 min')
  await stops.first().scrollIntoViewIfNeeded()
  await picture(page, 'charge-seconds')
})

test('an estimated way shows its stops and what is different, its road follows once, and Use checks it', async ({ page }) => {
  let changed = true
  await page.route('**/api/v1/plans', async route => {
    const response = await route.fetch(), json = await response.json(), { plan } = json
    if (!changed) return route.fulfill({ response, json })
    changed = false
    const stops = structuredClone(plan.stops), other = stops.find(stop => stop.charger)
    // The next charger to the east, 0.3° further.
    other.charger.id = `test-${Number(other.charger.id.slice(5)) + 1}`
    other.charger.name = other.name = 'Charger elsewhere'
    other.lon += .3
    plan.alternatives = [{ stops, totals: { ...plan.totals, totalMinutes: plan.totals.totalMinutes + 12 }, estimated: true }]
    await route.fulfill({ response, json })
  })
  // The road of the estimate waits until the test lets it go. The one of the trip before the plan has two places.
  let roads = 0, letGo
  const held = new Promise(resolve => { letGo = resolve })
  await page.route('**/api/v1/road', async route => {
    if (route.request().postDataJSON().places.length > 2) { roads++; await held }
    await route.continue()
  })
  await before(page, [places.oslo, places.trondheim])
  await page.goto('/')
  await page.locator('[data-key="last trip"]').click()
  await planButton(page).click()
  await expect(page.locator('.plans .badge').first()).toHaveText('Best plan', { timeout: 45_000 })
  const next = page.locator('[data-key="plan 1"], [data-key="Next plan"]').filter({ visible: true }).first(), use = page.locator('#foot [data-key="use"]')
  await expect(use).toHaveCount(0)
  // A click while the sheet still moves makes the browser scroll its content.
  const still = () => page.locator('#panel').evaluate(panel => Promise.all(panel.getAnimations().map(one => one.finished)))
  await still()
  await next.click()
  await expect(page.locator('.differences')).toContainText('Charger elsewhere')
  await expect(page.locator('.differences .row')).toHaveCount(2)
  await expect(page.locator('#map .pin.charge').first()).toHaveText(/^~/)
  // The only road is the pale one of the best plan, and it can be tapped.
  await expect(page.locator('#map path[stroke="#4a2fb5"]')).toHaveCount(0)
  await expect(page.locator('#map path.other-road')).toHaveCount(1)
  await still()
  await expect(page.locator('.plans .card .title').filter({ visible: true }).last()).toBeInViewport()
  await picture(page, 'estimated-way')
  await expect.poll(() => roads).toBe(1)
  letGo()
  await expect(page.locator('#map path[stroke="#4a2fb5"]').first()).toBeAttached()
  await expect(page.locator('#map .pin.charge').first()).toHaveText(/^~/)
  await expect(page.locator('.plans .card .title').filter({ visible: true }).last()).toHaveText(/^~/)
  await picture(page, 'estimated-road')
  await page.locator('#map path.other-road').dispatchEvent('click')
  await expect(page.locator('.differences')).toHaveCount(0)
  await expect(page.locator('#map path[stroke="#4a2fb5"]').first()).toBeAttached()
  await next.click()
  // Longer than the pause before a call.
  await page.waitForTimeout(1000)
  expect(roads, 'one call for one card').toBe(1)
  const asked = page.waitForRequest(request => request.url().endsWith('/api/v1/plans') && request.method() === 'POST')
  await use.click()
  expect((await asked).postDataJSON().stops.filter(stop => stop.chargeHere).length).toBeGreaterThan(0)
  await expect(page.locator('.plans .badge').first()).toHaveText('Best plan', { timeout: 45_000 })
  await expect(page.locator('#map path[stroke="#4a2fb5"]').first()).toBeAttached()
})

test('chargers on the way: places nearby, the filter Food nearby, and a charger of unknown power', async ({ page }) => {
  await before(page, [places.oslo, places.lillehammer])
  await page.goto('/')
  await page.locator('[data-key="last trip"]').click()
  await planButton(page).click()
  await expect(page.locator('#head h1')).toHaveText('Lillehammer (fake)', { timeout: 45_000 })
  await page.getByRole('button', { name: 'Chargers on the way' }).click()
  const dialog = page.getByRole('dialog', { name: 'Chargers along the road' })
  const cards = dialog.locator('.card')
  await expect(cards).toHaveCount(5)
  await expect(cards.filter({ hasText: UNKNOWN.name })).toContainText('? kW')
  await expect(cards.filter({ hasText: 'Charger 40' }).locator('.facts')).toContainText('60 m')
  await expect(dialog).toContainText('Places nearby')
  await dialog.getByRole('button', { name: 'Food nearby' }).click()
  await expect(dialog.getByRole('button', { name: 'Food nearby' })).toHaveAttribute('aria-pressed', 'true')
  await expect(cards).toHaveCount(2)
  await picture(page, 'chargers-food')
  await dialog.getByRole('button', { name: 'Use Charger 40', exact: true }).click()
  await page.locator('#foot').getByRole('button', { name: 'Plan again' }).click()
  const stop = page.locator('.stops .card.stop').filter({ hasText: 'Charger 40' })
  await expect(stop).toBeVisible({ timeout: 45_000 })
  await stop.click()
  // Chosen by hand, it charges from 49% to 50%, which is never "0 min".
  await expect(page.locator('#body .grid')).not.toContainText(/(^|\D)0 min/)
  await expect(page.locator('#body .facts').first()).toContainText('Food')
  await expect(page.locator('#body')).toContainText('Places nearby')
  await picture(page, 'stop-places')

  // Another charger here, one whose power nobody knows.
  await page.getByRole('button', { name: 'Use another charger here' }).click()
  await page.getByRole('dialog').getByRole('button', { name: `Use ${UNKNOWN.name}`, exact: true }).click()
  await page.locator('#foot').getByRole('button', { name: 'Plan again' }).click()
  const unknown = page.locator('.stops .card.stop').filter({ hasText: UNKNOWN.name })
  await expect(unknown).toContainText('? kW', { timeout: 45_000 })
  await expect(page.locator('.plans .card .title').first()).toHaveText(/^~/)
  await picture(page, 'unknown-power')
})

/** The text of the browser at twice its size, as a phone with the largest text: every size in pixels of the page's styles doubles. */
const bigText = page => page.addInitScript(() => addEventListener('DOMContentLoaded', () => {
  const grow = rule => {
    for (const inner of rule.cssRules ?? []) grow(inner)
    if (rule.style?.fontSize.endsWith('px')) rule.style.fontSize = `${parseFloat(rule.style.fontSize) * 2}px`
  }
  for (const sheet of document.styleSheets) try { grow(sheet) } catch { /* Leaflet's, from another address */ }
}))
/** Texts that the page cuts or that leave their box, beside those that end with … on purpose. */
const cut = page => page.evaluate(() => [...document.querySelectorAll('#panel *, dialog[open] *')].filter(element => {
  const style = getComputedStyle(element), box = element.getBoundingClientRect()
  if (!box.width || style.visibility === 'hidden' || element.closest('.hidden, svg, .one-line, .chips, .scroll, .plans')) return false
  const text = [...element.childNodes].some(node => node.nodeType === Node.TEXT_NODE && node.textContent.trim())
  return text && (element.scrollWidth > element.clientWidth + 1 && style.overflowX !== 'visible' || box.right > innerWidth + 1 || box.left < -1)
}).map(element => element.textContent.trim().slice(0, 60)))
/** Controls without a name for a screen reader. */
const unnamed = page => page.evaluate(() => [...document.querySelectorAll('#panel :is(button, input), dialog[open] :is(button, input)')]
  .filter(control => !control.closest('[aria-hidden=true]') && !(control.getAttribute('aria-label') || control.labels?.length || control.textContent.trim()))
  .map(control => control.outerHTML.slice(0, 80)))

for (const look of ['dark', 'light']) {
  test(`with the largest text, ${look}`, async ({ page, request }, { project }) => {
    test.skip(project.name !== 'phone', 'The text of a phone')
    await driveAlong(request, places.oslo, places.lillehammer, 14, 1)
    await bigText(page)
    await before(page, [places.oslo, places.lillehammer], { look, battery: 40 })
    await page.goto('/')
    const look_ = async name => {
      await picture(page, `${look}-${name}`)
      expect(await cut(page), name).toEqual([])
      expect(await unnamed(page), name).toEqual([])
    }
    await look_('home')
    // The credit of the map folds into an (i) after five seconds, and the (i) brings it back.
    const credit = page.locator('.leaflet-control-attribution'), creditButton = page.getByRole('button', { name: 'Map data' })
    await expect(credit).toBeHidden({ timeout: 10_000 })
    await expect(creditButton).toHaveAttribute('aria-expanded', 'false')
    await creditButton.click()
    await expect(credit).toBeVisible()
    await picture(page, `${look}-credit`)
    await creditButton.click()
    await expect(credit).toBeHidden()
    await page.locator('[data-key="last trip"]').click()
    await look_('trip')
    // Add stop on one line.
    // The road of the trip comes in this moment and draws the page anew, so it looks again when the button was just replaced.
    await expect.poll(async () => (await page.locator('[data-key="add"]').boundingBox())?.height).toBeLessThan(60)
    await planButton(page).click()
    await expect(page.locator('#head h1')).toHaveText('Lillehammer (fake)', { timeout: 45_000 })
    await page.locator('#handle').click()
    await look_('plan')
    await page.locator('.stops .card.stop').filter({ hasText: 'Test network' }).first().click()
    await look_('stop')
    await page.getByRole('button', { name: 'Close this stop' }).click()
    await page.getByRole('button', { name: 'Chargers on the way' }).click()
    await look_('chargers')
    await page.getByRole('button', { name: 'Close', exact: true }).click()
    await page.getByRole('button', { name: 'Settings', exact: true }).click()
    await look_('settings')
    const dialog = page.getByRole('dialog')
    await dialog.getByRole('button', { name: 'Vehicle' }).click()
    await look_('vehicle')
    await dialog.getByText('Charging speed').scrollIntoViewIfNeeded()
    await look_('vehicle-end')
    await dialog.getByRole('button', { name: 'New own car' }).click()
    await look_('own-car')
    await dialog.getByRole('button', { name: 'Back' }).click()
    await dialog.getByRole('button', { name: 'Back' }).click()
    await dialog.getByRole('button', { name: 'Routing' }).click()
    await dialog.getByRole('button', { name: 'Month', exact: true }).click()
    await look_('routing-month')
    // The plan with it says which weather it has.
    await dialog.getByRole('button', { name: 'Close', exact: true }).click()
    await page.locator('#foot').getByRole('button', { name: 'Plan again' }).click()
    await expect(page.locator('.plans .tried').first()).toContainText(' weather', { timeout: 45_000 })
    await page.locator('#handle').click()
    await expect(page.locator('.plans .tried').first()).toBeInViewport()
    await look_('month-plan')
    await page.getByRole('button', { name: 'Settings', exact: true }).click()
    await dialog.getByRole('button', { name: 'Your drives' }).click()
    await look_('drives')
    await dialog.getByRole('button', { name: /^Oslo \(fake\) to Lillehammer/ }).first().click()
    await look_('drive')
    await dialog.getByRole('button', { name: /^The full line is your car/ }).click()
    await look_('info')
  })
}

test('charges during a long stay near a stop, and the user can say no', async ({ page }) => {
  // About 300 m from a made-up charger, and an hour there.
  const mall = { label: 'Mall (fake)', lat: 60.8027, lon: 10.8, wish: { stay: 65 } }
  await before(page, [places.oslo, mall, places.trondheim])
  await page.goto('/')
  await page.locator('[data-key="last trip"]').click()
  await planButton(page).click()
  const card = page.locator('.stops .card.stop').filter({ hasText: 'Mall (fake)' })
  await expect(card).toContainText('300 m', { timeout: 45_000 })
  await expect(card).toContainText('stay 1 h 05 min')
  await expect(card.locator('use[href="#i-footprints"]')).toBeAttached()
  await card.scrollIntoViewIfNeeded()
  await picture(page, 'stay-card')

  await card.click()
  await expect(page.getByRole('heading', { name: 'Charge while you stay' })).toBeVisible()
  // Up to the limit of the settings, until he says something else for this stop.
  await page.locator('[data-key="charge to 90"]').click()
  await expect(page.locator('[data-key="charge to 90"]')).toHaveAttribute('aria-pressed', 'true')
  await page.locator('[data-key="near 0"]').scrollIntoViewIfNeeded()
  await expect(page.locator('[data-key="near 0"]')).toHaveAttribute('aria-pressed', 'true')
  await picture(page, 'stay-choice')
  const choice = name => page.locator(`[data-key="Charge while you stay ${name}"]`)
  await expect(choice('When it helps')).toHaveAttribute('aria-pressed', 'true')
  await choice('Always').click()
  const always = page.waitForRequest(request => request.url().endsWith('/api/v1/plans') && request.method() === 'POST')
  await planButton(page).click()
  const first = JSON.parse((await always).postData()).stops[1]
  expect([first.stayCharge, first.chargeToPercent, first.chargeNear]).toEqual(['always', 90, undefined])
  await expect(card).toContainText('your limit', { timeout: 45_000 })
  await expect(card).toContainText('to 90%')
  await expect(page.locator('#map .pin.charge').filter({ hasText: 'to 90%' })).toHaveCount(1)
  await picture(page, 'stay-limit')
  await card.click()
  await choice('No').click()
  await expect(choice('No')).toHaveAttribute('aria-pressed', 'true')
  await expect(page.locator('[data-key="near 0"]')).toHaveCount(0)
  const asked = page.waitForRequest(request => request.url().endsWith('/api/v1/plans') && request.method() === 'POST')
  await planButton(page).click()
  expect(JSON.parse((await asked).postData()).stops[1].chargeNear).toEqual({})
  await expect(page.locator('#head h1')).toHaveText('Trondheim (fake)', { timeout: 45_000 })
  await expect(card).toBeVisible()
  await expect(card).not.toContainText('300 m')
})

test('plans with the usual weather of a month, for this trip only', async ({ page }) => {
  // Typed weather from before version 10 stays no more.
  await before(page, [places.oslo, places.lillehammer], { changed: { weather: { temperatureC: 30, headWindMs: 0, rain: false } } })
  await page.goto('/')
  await page.getByRole('button', { name: 'Settings', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: 'Routing' }).click()
  await dialog.getByRole('button', { name: 'Month', exact: true }).click()
  const months = dialog.locator('.months button')
  await expect(months).toHaveText(['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'])
  // The month of the browser. Around midnight the test itself can be in another one.
  await expect(months.nth(await page.evaluate(() => new Date().getMonth()))).toHaveAttribute('aria-pressed', 'true')
  // Two rows of six, in a phone and beside the map.
  const tops = await months.evaluateAll(all => all.map(one => Math.round(one.getBoundingClientRect().top)))
  expect(new Set(tops).size).toBe(2)
  await dialog.getByRole('button', { name: 'Jan', exact: true }).click()
  await expect(months.first()).toHaveAttribute('aria-pressed', 'true')
  // The explanation is behind the info button only.
  await expect(dialog).not.toContainText('30 years')
  await picture(page, 'weather-month')
  await dialog.getByRole('button', { name: 'Close' }).click()
  await page.locator('[data-key="last trip"]').click()
  const asked = page.waitForRequest(request => request.url().endsWith('/api/v1/plans') && request.method() === 'POST')
  await planButton(page).click()
  const preferences = JSON.parse((await asked).postData()).preferences
  expect([preferences.month, preferences.weather]).toEqual([1, null])
  await expect(page.locator('.message.info').filter({ hasText: 'usual weather of January' })).toBeVisible({ timeout: 45_000 })
  await expect(page.locator('.plans .tried').first()).toHaveText('WeatherJanuary weather')
  await picture(page, 'month-plan')

  // After a reload, or for another destination, it is the forecast again.
  await page.reload()
  await page.locator('[data-key="last trip"]').click()
  const again = page.waitForRequest(request => request.url().endsWith('/api/v1/plans') && request.method() === 'POST')
  await planButton(page).click()
  const later = JSON.parse((await again).postData()).preferences
  expect([later.month, later.weather]).toEqual([null, null])
  await expect(page.locator('#head h1')).toHaveText('Lillehammer (fake)', { timeout: 45_000 })
  await expect(page.locator('.plans .tried')).toHaveCount(0)
  await page.getByRole('button', { name: 'Settings', exact: true }).click()
  await dialog.getByRole('button', { name: 'Routing' }).click()
  await expect(dialog.getByRole('button', { name: 'Forecast', exact: true })).toHaveAttribute('aria-pressed', 'true')
})

test('keeps Home and a trip on the server, for every browser', async ({ page, browser, baseURL }) => {
  await before(page, [places.oslo, places.lillehammer])
  // The made-up world has no names for a place on the map.
  await page.route('**/api/v1/places/at', async route => route.fulfill({ json: { label: 'Hill (fake), Norway', ...JSON.parse(route.request().postData()) } }))
  await page.goto('/')
  await expect(page.getByRole('button', { name: 'Where to?' })).toBeVisible()
  const map = await page.locator('#map').boundingBox()
  await page.locator('#map').click({ button: 'right', position: { x: map.width * 0.6, y: map.height * 0.3 } })
  const spot = page.getByRole('dialog')
  await spot.getByRole('button', { name: 'Home', exact: true }).click()
  await expect(spot.getByRole('button', { name: 'Home', exact: true })).toHaveAttribute('aria-pressed', 'true')
  await picture(page, 'save-home')
  await spot.getByRole('button', { name: 'Close' }).click()
  await expect(page.locator('[data-key="saved Home"]')).toBeVisible()

  await page.locator('[data-key="last trip"]').click()
  await planButton(page).click()
  await expect(page.locator('#head h1')).toHaveText('Lillehammer (fake)', { timeout: 45_000 })
  await page.getByRole('button', { name: 'Save', exact: true }).click()
  await expect(page.getByRole('button', { name: 'Save', exact: true })).toHaveAttribute('aria-pressed', 'true')

  // Another browser, with an empty trip, has them from the server.
  const other = await browser.newPage({ baseURL })
  await offline(other, baseURL)
  await before(other, [null, null])
  await other.goto('/')
  await expect(other.locator('[data-key="saved Home"]')).toBeVisible()
  await picture(other, 'saved-home')
  await other.locator('[data-key="saved trips"]').click()
  const saved = other.getByRole('dialog', { name: 'Saved' })
  await expect(saved.locator('.saved-row')).toHaveText(['Oslo (fake) to Lillehammer (fake)', 'Home'])
  await picture(other, 'saved')
  await saved.getByRole('button', { name: 'Oslo (fake) to Lillehammer (fake)', exact: true }).click()
  await expect(stopRows(other)).toHaveText(['Oslo (fake)', 'Lillehammer (fake)'])

  // Forgotten in one browser, gone in the other.
  await other.getByRole('button', { name: 'Settings', exact: true }).click()
  await other.getByRole('dialog').getByRole('button', { name: /^Saved places and trips/ }).click()
  await saved.getByRole('button', { name: 'Forget Oslo (fake) to Lillehammer (fake)' }).click()
  await saved.getByRole('button', { name: 'Forget Home' }).click()
  await expect(saved).toContainText('None yet')
  await other.close()
  await page.reload()
  await expect(page.getByRole('button', { name: 'Where to?' })).toBeVisible()
  await expect(page.locator('[data-key="saved Home"]')).toHaveCount(0)
})

test('a plan with own weather says the temperature on its card', async ({ page }) => {
  await before(page, [places.oslo, places.lillehammer])
  await page.goto('/')
  await page.getByRole('button', { name: 'Settings', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: 'Routing' }).click()
  await dialog.getByRole('button', { name: 'Own', exact: true }).click()
  await dialog.getByRole('slider', { name: 'Temperature' }).fill('-5')
  await picture(page, 'weather-own')
  await dialog.getByRole('button', { name: 'Close' }).click()
  await page.locator('[data-key="last trip"]').click()
  await planButton(page).click()
  await expect(page.locator('.plans .tried').first()).toHaveText('Weather-5 °C', { timeout: 45_000 })
  await picture(page, 'own-plan')
})

test('a trip between long names is saved with a short name, and a refusal shows on the plan', async ({ page, errors }) => {
  const long = name => ({ ...places[name], label: `${places[name].label.replace(' (fake)', '')} lufthavn avgangshall og terminal (fake)` })
  await before(page, [long('oslo'), long('lillehammer')])
  await page.goto('/')
  await page.locator('[data-key="last trip"]').click()
  await planButton(page).click()
  await expect(page.locator('#head h1')).toHaveText(/Lillehammer/, { timeout: 45_000 })
  const save = page.getByRole('button', { name: 'Save', exact: true })
  await save.click()
  await expect(save).toHaveAttribute('aria-pressed', 'true')
  const name = (await (await page.request.get('/api/v1/saved', { headers: { Authorization: `Bearer ${CODE}` } })).json()).trips[0].name
  expect(name.length).toBeLessThanOrEqual(60)
  expect(name).toMatch(/^Oslo lufthavn.*… to Lillehammer lufthavn.*…$/)

  // The server refuses, for example because 200 are saved already.
  await save.click()
  await expect(save).toHaveAttribute('aria-pressed', 'false')
  await page.route('**/api/v1/saved/trips', route => route.fulfill({ status: 400, json: { code: 'BAD_REQUEST', message: 'There are 200 saved places and trips. Forget some first' } }))
  await save.click()
  const alert = page.getByRole('alert').filter({ hasText: 'Not saved' })
  await expect(alert).toContainText('200 saved')
  await expect(alert).toBeInViewport()
  await expect(save).toHaveAttribute('aria-pressed', 'false')
  await picture(page, 'not-saved')
  // The browser writes the refusal in the console. Here it is wanted.
  errors.splice(0, errors.length, ...errors.filter(error => !error.includes('/api/v1/saved/trips')))
})

test('arrive by: the plan says when to leave, Leave at ends it, and too late says by how much', async ({ page }) => {
  await before(page, [places.oslo, places.lillehammer])
  await page.goto('/')
  await page.locator('[data-key="last trip"]').click()
  await page.getByRole('button', { name: 'More for the destination' }).click()
  const dialog = page.getByRole('dialog', { name: 'Destination' })
  await dialog.getByRole('button', { name: 'Arrive by', exact: true }).click()
  const by = await page.evaluate(() => local(Date.now() + 5 * 3600000))
  await dialog.getByLabel('Arrive by', { exact: true }).fill(by)
  await expect(dialog.getByRole('button', { name: 'Arrive by', exact: true })).toHaveAttribute('aria-pressed', 'true')
  await picture(page, 'arrive-by')
  await dialog.getByRole('button', { name: 'Close' }).click()
  const asked = page.waitForRequest(request => request.url().endsWith('/api/v1/plans') && request.method() === 'POST')
  await planButton(page).click()
  const body = JSON.parse((await asked).postData())
  // The time of the browser's zone.
  expect([body.departure, body.arriveBy]).toEqual([null, await page.evaluate(text => new Date(text).toISOString(), by)])
  const leave = page.locator('#body .leave')
  // With the day when that is after midnight, as in every run in the evening.
  await expect(leave).toHaveText(/^Leave ([A-Z][a-z]{2} )?\d\d:\d\d$/, { timeout: 45_000 })
  // It arrives at the time or a few minutes before.
  const arrival = (await page.locator('.stops .card.stop').last().locator('.row > .muted').first().innerText()).match(/(\d\d):(\d\d)$/)
  const early = ((+by.slice(11, 13) * 60 + +by.slice(14, 16)) - (+arrival[1] * 60 + +arrival[2]) + 1440) % 1440
  expect(early, `arrives ${arrival[0]} for ${by}`).toBeLessThanOrEqual(5)
  await picture(page, 'arrive-by-plan')

  // Leave at on the start ends it, and the destination says so.
  await page.getByRole('button', { name: 'Back to the trip' }).click()
  await page.getByRole('button', { name: 'More for the start' }).click()
  const start = page.getByRole('dialog', { name: 'Start' })
  await expect(start).toContainText('Arrive by')
  await start.getByRole('button', { name: 'Leave at', exact: true }).click()
  await expect(start).not.toContainText('Arrive by')
  await start.getByRole('button', { name: 'Close' }).click()
  await page.getByRole('button', { name: 'More for the destination' }).click()
  await expect(dialog.getByRole('button', { name: 'Any time' })).toHaveAttribute('aria-pressed', 'true')
  await expect(dialog).toContainText('Leave at')

  // Too late: it leaves now.
  await dialog.getByRole('button', { name: 'Arrive by', exact: true }).click()
  await dialog.getByLabel('Arrive by', { exact: true }).fill(await page.evaluate(() => local(Date.now() + 10 * 60000)))
  await dialog.getByRole('button', { name: 'Close' }).click()
  await planButton(page).click()
  await expect(leave).toHaveText(/^Leave now · \d+ min late$/, { timeout: 45_000 })
  await picture(page, 'arrive-late')
})

test('excludes a charger from a search of a place, and from the list of chargers on the way, and takes it back', async ({ page }) => {
  await before(page, [places.oslo, places.lillehammer])
  await page.goto('/')
  await page.getByRole('button', { name: 'Settings', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: 'Charging' }).click()
  await dialog.getByRole('button', { name: /^Excluded chargers/ }).click()
  await expect(dialog).toContainText('No plan leaves out a charger yet.')
  await picture(page, 'excluded-empty')
  await dialog.getByLabel('Place or charger').fill('Trondheim')
  await dialog.getByRole('button', { name: 'Search', exact: true }).click()
  await dialog.getByRole('button', { name: /Trondheim \(fake\)/ }).click()
  // The chargers of the place over the map, the nearest first, from 1 km on in km.
  await expect(dialog.getByRole('heading', { level: 1 })).toHaveText('Chargers near Trondheim (fake)')
  const cards = dialog.locator('[data-charger]')
  await expect(cards.first()).toBeVisible()
  const metres = (await cards.allInnerTexts()).map(text => text.match(/([\d.]+) (k?m) away/)).map(([, n, unit]) => +n * (unit === 'km' ? 1000 : 1))
  expect(metres).toEqual([...metres].sort((a, b) => a - b))
  expect(await cards.allInnerTexts()).not.toContainEqual(expect.stringMatching(/\d{4} m/))
  // No + here: the list is for leaving chargers out.
  await expect(dialog.locator('[data-charger] use[href="#i-plus"]')).toHaveCount(0)
  const id = await cards.first().getAttribute('data-charger')
  await cards.first().getByRole('button', { name: /^Never use / }).click()
  await expect(page.locator(`#map [data-pin="${id}"]`)).toHaveClass(/fails/)
  await picture(page, 'excluded-one')
  // Back at Excluded chargers, it is in the list.
  await dialog.getByRole('button', { name: 'Back' }).click()
  await expect(dialog.locator(`[data-key="allow ${id}"]`)).toBeVisible()
  // The plan does not use it.
  await dialog.getByRole('button', { name: 'Close' }).click()
  await page.locator('[data-key="last trip"]').click()
  const asked = page.waitForRequest(request => request.url().endsWith('/api/v1/plans') && request.method() === 'POST')
  await planButton(page).click()
  expect(JSON.parse((await asked).postData()).preferences.excludedChargers).toEqual([id])

  // On the way: never, and back.
  await expect(page.locator('#head h1')).toHaveText('Lillehammer (fake)', { timeout: 45_000 })
  await page.getByRole('button', { name: 'Chargers on the way' }).click()
  const list = page.getByRole('dialog', { name: 'Chargers along the road' })
  const never = list.getByRole('button', { name: /^Never use / }).first()
  const name = (await never.getAttribute('aria-label')).slice('Never use '.length)
  await never.click()
  await expect(list.getByRole('button', { name: `Use ${name} again`, exact: true })).toHaveAttribute('aria-pressed', 'true')
  await picture(page, 'chargers-never')
  await list.getByRole('button', { name: `Use ${name} again`, exact: true }).click()
  await expect(list.getByRole('button', { name: `Never use ${name}`, exact: true })).toBeVisible()
})

test('the chargers of a list are pins: a tap on a card chooses its pin, a tap on a pin its card, and close ones are dots', async ({ page }, { project }) => {
  test.skip(project.name === 'phone', 'On a phone the list covers the map')
  await before(page, [places.oslo, places.lillehammer])
  await page.goto('/')
  await page.locator('[data-key="last trip"]').click()
  await planButton(page).click()
  await expect(page.locator('#head h1')).toHaveText('Lillehammer (fake)', { timeout: 45_000 })
  await page.getByRole('button', { name: 'Chargers on the way' }).click()
  const list = page.getByRole('dialog', { name: 'Chargers along the road' })
  const cards = list.locator('[data-charger]')
  await expect(cards.first()).toBeVisible()
  const count = await cards.count()
  const pins = page.locator('#map [data-pin]'), dots = page.locator('#map path.leaflet-interactive')
  await expect(pins.first()).toBeVisible()
  // Each charger is a pin or a dot.
  expect(await pins.count() + await dots.count()).toBeGreaterThanOrEqual(count)
  const second = await cards.nth(1).getAttribute('data-charger')
  await cards.nth(1).locator('b').click()
  await expect(cards.nth(1)).toHaveClass(/chosen/)
  await expect(page.locator(`#map [data-pin="${second}"]`)).toHaveClass(/chosen/)
  await picture(page, 'list-pin-chosen')
  const first = await cards.first().getAttribute('data-charger')
  await page.locator(`#map [data-pin="${first}"]`).click()
  await expect(list.locator(`[data-charger="${first}"]`)).toHaveClass(/chosen/)
  await expect(cards.nth(1)).not.toHaveClass(/chosen/)
})

/** A plan from Oslo to Lillehammer on the page. */
async function planned(page) {
  await before(page, [places.oslo, places.lillehammer])
  await page.goto('/')
  await page.locator('[data-key="last trip"]').click()
  await planButton(page).click()
  await expect(page.locator('#head h1')).toHaveText('Lillehammer (fake)', { timeout: 45_000 })
}
const mapView = page => page.evaluate(() => { const c = map.getCenter(); return [c.lat, c.lng, map.getZoom()] })
/** The same view of the map, but for a pixel. */
const sameView = (now, then) => { expect(now[2]).toBe(then[2]); expect(Math.abs(now[0] - then[0]) + Math.abs(now[1] - then[1])).toBeLessThan(0.02) }
async function excludedSearch(page) {
  await page.getByRole('button', { name: 'Settings', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: 'Charging' }).click()
  await dialog.getByRole('button', { name: /^Excluded chargers/ }).click()
  return dialog
}

test('a list of chargers takes its pins with it when it closes, and the map shows the trip again', async ({ page }) => {
  await planned(page)
  const trip = await mapView(page)
  await page.getByRole('button', { name: 'Chargers on the way' }).click()
  const list = page.getByRole('dialog', { name: 'Chargers along the road' })
  await expect(list.locator('[data-charger]').first()).toBeVisible()
  await expect(page.locator('#map [data-pin]').first()).toBeAttached()
  await list.getByRole('button', { name: 'Close' }).click()
  // Its timer came after the close, and drew them again.
  await page.waitForTimeout(1000)
  await expect(page.locator('#map [data-pin]')).toHaveCount(0)
  sameView(await mapView(page), trip)
  // The same after a list from Excluded chargers.
  const dialog = await excludedSearch(page)
  await dialog.getByLabel('Place or charger').fill('Trondheim')
  await dialog.getByRole('button', { name: 'Search', exact: true }).click()
  await dialog.getByRole('button', { name: /Trondheim \(fake\)/ }).click()
  await expect(page.locator('#map [data-pin]').first()).toBeAttached()
  await dialog.getByRole('button', { name: 'Close' }).click()
  await page.waitForTimeout(1000)
  await expect(page.locator('#map [data-pin]')).toHaveCount(0)
  sameView(await mapView(page), trip)
})

test('Escape closes a list of chargers and stays on the plan', async ({ page }, { project }) => {
  test.skip(project.name === 'phone', 'A phone has no Escape key')
  await planned(page)
  await page.getByRole('button', { name: 'Chargers on the way' }).click()
  await expect(page.getByRole('dialog', { name: 'Chargers along the road' }).locator('[data-charger]').first()).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(page.getByRole('dialog')).toBeHidden()
  await expect(page.locator('#head h1')).toHaveText('Lillehammer (fake)')
  expect(await page.evaluate(() => view)).toBe('plan')
})

test('a tap on a card or on Never leaves the list where it is', async ({ page }) => {
  await planned(page)
  await page.getByRole('button', { name: 'Chargers on the way' }).click()
  const list = page.getByRole('dialog', { name: 'Chargers along the road' })
  const cards = list.locator('[data-charger]')
  await expect(cards.first()).toBeVisible()
  const last = cards.last(), scroll = () => page.evaluate(() => document.querySelector('#dialog .content').scrollTop)
  await last.scrollIntoViewIfNeeded()
  const before = await scroll()
  expect(before).toBeGreaterThan(0)
  await last.getByRole('button', { name: /^Never use / }).click()
  await expect(last.getByRole('button', { name: /^Use .* again$/ })).toBeVisible()
  expect(await scroll()).toBe(before)
  await last.locator('b').click()
  await expect(last).toHaveClass(/chosen/)
  expect(await scroll()).toBe(before)
})

test('the search of Excluded chargers shows the last answer, keeps what is typed, and an answer after Close changes nothing', async ({ page }) => {
  await page.route('**/destinations/search', async route => { await new Promise(done => setTimeout(done, /Trond/.test(route.request().postData()) ? 2000 : 200)); await route.continue() })
  await before(page, [places.oslo, places.lillehammer])
  await page.goto('/')
  const dialog = await excludedSearch(page)
  const input = dialog.getByLabel('Place or charger')
  await input.fill('Trondheim')
  await dialog.getByRole('button', { name: 'Search', exact: true }).click()
  await input.fill('Bergen')
  await dialog.getByRole('button', { name: 'Search', exact: true }).click()
  await expect(dialog.getByRole('button', { name: /Bergen \(fake\)/ })).toBeVisible()
  await input.fill('Stavang')
  // The slow answer for Trondheim comes now.
  await page.waitForTimeout(2500)
  await expect(input).toHaveValue('Stavang')
  await expect(dialog.getByRole('button', { name: /Bergen \(fake\)/ })).toBeVisible()
  await expect(dialog.getByRole('button', { name: /Trondheim \(fake\)/ })).toHaveCount(0)
  // An answer after the page closed: no error (the fixture checks the console).
  await input.fill('Trondheim')
  await dialog.getByRole('button', { name: 'Search', exact: true }).click()
  await dialog.getByRole('button', { name: 'Close' }).click()
  await page.waitForTimeout(2500)
  await expect(page.getByRole('dialog')).toBeHidden()
})

test('empty Saved and Your drives lead to a trip', async ({ page }) => {
  await before(page, [places.oslo, places.lillehammer])
  await page.route('**/api/v1/drives', route => route.fulfill({ json: [] }))
  await page.goto('/')
  await page.getByRole('button', { name: 'Settings', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: /^Your drives/ }).click()
  await picture(page, 'drives-empty')
  await dialog.getByRole('button', { name: 'Plan a trip' }).click()
  await expect(page.getByLabel('Search a place')).toBeVisible()
})

test('a trip from the first page has nothing of the trip before, which stays behind a clock', async ({ page }) => {
  const mall = { label: 'Mall (fake)', lat: 60.8027, lon: 10.8, wish: { stay: 600 } }
  // The last places of older versions have the wishes of the stop that they once were.
  await before(page, [{ ...places.oslo, wish: { stay: 200 } }, mall, places.trondheim], { recent: [{ ...places.bergen, wish: { stay: 300 } }, places.oslo] })
  await page.goto('/')
  const old = page.locator('[data-key="last trip"]'), where = page.getByRole('button', { name: 'Where to?' })
  await expect(old).toContainText('via Mall (fake)')
  await picture(page, 'home-old-trip')
  await where.click()
  await page.getByRole('button', { name: 'Close the search' }).click()
  await old.click()
  await expect(stopRows(page)).toHaveText(['Oslo (fake)', 'Mall (fake)', 'Trondheim (fake)'])
  await page.getByRole('button', { name: 'Back', exact: true }).click()

  await where.click()
  await page.getByRole('button', { name: /Bergen \(fake\)/ }).click()
  // A browser does not know where the car is, so the trip starts where the last one did. Only the place, without a wish.
  await expect(stopRows(page)).toHaveText(['Oslo (fake)', 'Bergen (fake)'])
  expect(await page.evaluate(() => kept.trip.map(place => place.wish))).toEqual([undefined, undefined])
  await picture(page, 'new-trip')
  await page.getByRole('button', { name: 'Back', exact: true }).click()
  await expect(old).toContainText('Oslo (fake) to Bergen (fake)')
  const earlier = page.locator('[data-key="trip before"]')
  await expect(earlier).toContainText('via Mall (fake)')
  await picture(page, 'home-both')
  // It is there after a reload too, with its night.
  await page.reload()
  await earlier.click()
  await expect(stopRows(page)).toHaveText(['Oslo (fake)', 'Mall (fake)', 'Trondheim (fake)'])
  const asked = page.waitForRequest(request => request.url().endsWith('/api/v1/plans') && request.method() === 'POST')
  await planButton(page).click()
  expect((await asked).postDataJSON().stops[1].stayMinutes).toBe(600)
})

test('a trip to the place where the last one started asks for a start', async ({ page }) => {
  await before(page, [places.oslo, places.trondheim], { recent: [places.oslo] })
  await page.goto('/')
  await page.getByRole('button', { name: 'Where to?' }).click()
  await page.getByRole('button', { name: /Oslo \(fake\)/ }).click()
  await expect(stopRows(page)).toHaveText(['Choose a start', 'Oslo (fake)'])
})
