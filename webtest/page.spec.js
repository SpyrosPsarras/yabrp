// The planning page in a browser, against the server of server.js. Nothing leaves this machine: the map library comes from
// node_modules, and the map pictures are empty.
const base = require('@playwright/test')
const { join } = require('node:path')
const { CODE } = require('./server')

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
async function before(page, trip) {
  await page.addInitScript(({ code, kept }) => {
    if (sessionStorage.seeded) return
    sessionStorage.seeded = '1'
    localStorage.yabrpCode = code
    localStorage.yabrp = JSON.stringify(kept)
  }, { code: CODE, kept: { car: 'vw-e-golf-2019', trip } })
}
const picture = (page, name) => page.screenshot({ path: test.info().outputPath(`${name}.png`) })
const stopRows = page => page.locator('#trip .stop-row .item .grow')
const planButton = page => page.locator('#foot [data-key="plan"]')

test('asks for the access code and refuses a wrong one', async ({ page }) => {
  await page.goto('/')
  const dialog = page.getByRole('dialog', { name: 'Access code' })
  await expect(dialog).toContainText('Type the access code of your server')
  await picture(page, 'code')
  await dialog.getByLabel('Access code').fill('not-the-code-of-this-server')
  await dialog.getByRole('button', { name: 'Continue' }).click()
  await expect(dialog).toContainText('The server does not take this code')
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
  await dialog.getByRole('button', { name: 'Volkswagen e-Golf 2019' }).click()
  await expect(page.locator('#head h1')).toHaveText('Trondheim (fake)', { timeout: 45_000 })
  await expect(page.locator('.plans .badge').first()).toHaveText('Best plan')
  await expect(page.locator('.stops .card.stop').filter({ hasText: 'Test network' }).first()).toBeVisible()
  await expect(page.locator('#map .leaflet-overlay-pane path').first()).toBeAttached()
  await picture(page, 'plan')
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
    await expect(other.locator('#trip li').filter({ hasText: 'Oslo (fake)' })).toHaveCount(0)
    await expect(other.locator('#map .leaflet-overlay-pane path').first()).toBeAttached()
    // No stop under the credit or the panel.
    const covers = [await other.locator('.leaflet-control-attribution').boundingBox(), await other.locator('#trip').boundingBox()]
    const stops = await other.locator('#map path.leaflet-interactive').evaluateAll(paths => paths.map(path => path.getBoundingClientRect().toJSON()))
    expect(stops.length).toBeGreaterThan(2)
    const inside = (a, b) => a.x + a.width / 2 > b.x && a.x + a.width / 2 < b.x + b.width && a.y + a.height / 2 > b.y && a.y + a.height / 2 < b.y + b.height
    expect(stops.filter(stop => covers.some(cover => inside(stop, cover)))).toEqual([])
    await other.screenshot({ path: test.info().outputPath('shared.png') })
    expect(errors).toEqual([])
    expect(asked.filter(url => !allowed.test(url))).toEqual([])
  } finally {
    await context.close()
  }
})
