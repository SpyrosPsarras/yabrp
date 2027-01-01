const $ = id => document.getElementById(id)
const phone = matchMedia('(max-width: 800px)'), deviceDark = matchMedia('(prefers-color-scheme: dark)')

// What the browser remembers. The numbers are the defaults of PlanRequest.
const usual = {
  minArrivalChargerPercent: 10, minArrivalDestinationPercent: 10, maxChargePercent: 100, chargeStops: 'optimal', minChargerKw: 0,
  favoriteNetworks: [], preferredNetworks: [], avoidedNetworks: [], excludedChargers: [], minPlugs: 1, avoidSinglePlug: true, stayCharge: 'helps', stopOverheadMinutes: 5, speedPercent: 100, maxSpeedKmh: null, avoidFerries: false,
}
const kept = { look: 'dark', car: null, battery: 90, trip: [null, null], recent: [], networks: [], usedCars: [], excluded: {}, loads: [{ name: 'Roof box', extra: 15 }, { name: 'Trailer', extra: 50, most: 80 }], loaded: null }
try { Object.assign(kept, JSON.parse(localStorage.yabrp)) } catch { /* the first visit, or no storage */ }
// Google's places may stay 29 days (design 9.1).
const KEEP_GOOGLE_MS = 29 * 86400000
const mayStay = place => !place?.googleMs || Date.now() - place.googleMs < KEEP_GOOGLE_MS
kept.trip = kept.trip.map(place => mayStay(place) ? place : null)
kept.recent = kept.recent.filter(mayStay)
if (!Array.isArray(kept.before) || !kept.before.every(mayStay)) kept.before = null
kept.settings = { ...usual, ...kept.changed }
// Weather to try belongs to one trip. Before version 10 it stayed.
delete kept.settings.weather
delete kept.settings.month
// A position from Google may stay for 29 days only. Google's places have an ID, and those from before had no date.
const tooOld = place => (place?.placeId || place?.googleMs) && !(Date.now() - place.googleMs < 29 * 864e5)
if (kept.before?.some(tooOld)) kept.before = null
if (kept.trip.some(tooOld) || kept.recent.some(tooOld)) {
  kept.trip = kept.trip.map(place => tooOld(place) ? null : place)
  kept.recent = kept.recent.filter(place => !tooOld(place))
  keep()
}
/** Keeps only the settings that differ from the defaults, so that a new default reaches everybody who never chose one. */
function keep() {
  kept.changed = Object.fromEntries(Object.entries(kept.settings).filter(([name, value]) => JSON.stringify(value) !== JSON.stringify(usual[name])))
  try { localStorage.yabrp = JSON.stringify({ ...kept, settings: undefined }) } catch { /* works without storage too */ }
}

let token = localStorage.yabrpCode, cars = [], server = null, problem = null
let view = 'home', target = 1, chosenStop = 0
/** The place that the user chooses in the search begins a new trip. */
let begins = false
let leaveAt = ''
let result = null // { plans, plan, asked, start }, where plans[0] is the plan itself and the others are its alternatives
let picked = 0, planning = null, moreOpen = false

// ---- Small helpers

/** Makes an element. Text stays text, never HTML, because names come from open data. */
function h(tag, props, ...children) {
  const element = document.createElement(tag)
  for (const [name, value] of Object.entries(props ?? {})) {
    if (name.startsWith('on')) element.addEventListener(name.slice(2), value)
    else if (name === 'style') element.style.cssText = value
    else if (value === true) element.setAttribute(name, '')
    else if (value != null && value !== false) element.setAttribute(name, value)
  }
  element.append(...children.flat(Infinity).filter(child => child != null && child !== false))
  return element
}
function drawing(tag, attributes, ...children) {
  const element = document.createElementNS('http://www.w3.org/2000/svg', tag)
  for (const name in attributes) element.setAttribute(name, attributes[name])
  element.append(...children)
  return element
}
const icon = name => drawing('svg', { class: 'icon', 'aria-hidden': 'true' }, drawing('use', { href: '#i-' + name }))
/** [key] finds the button again after the panel is drawn anew, so the keyboard focus stays there. */
const button = (className, key, onclick, ...children) => h('button', { type: 'button', class: className, 'data-key': key, onclick }, ...children)
const round = (name, label, onclick, className = 'round') => {
  const element = button(className, label, onclick, icon(name))
  element.setAttribute('aria-label', label)
  element.title = label
  return element
}
const say = text => { $('live').textContent = text }
const pressed = (element, on) => { element.setAttribute('aria-pressed', on); return element }

const minutes = m => { m = Math.round(m); return m < 60 ? `${m} min` : `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, '0')} min` }
const percent = p => `${Math.round(p)}%`
/** As kilometres() of the app: "350 m", "2.4 km", "152 km". */
const km = m => m < 995 ? `${Math.round(m / 10) * 10} m` : m < 10000 ? `${(m / 1000).toFixed(1)} km` : `${Math.round(m / 1000)} km`
const clock = time => new Date(time).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const day = time => new Date(time).toDateString() === new Date(result.start).toDateString() ? clock(time) : `${new Date(time).toLocaleDateString([], { weekday: 'short' })} ${clock(time)}`
const shortName = label => label.split(',')[0]
/** Only the first plan is worked out in full, the others are estimates. */
const guessed = (one, i) => i > 0 && one.estimated
/** Nobody knows its power, so the times with it are about right at best. */
const unknown = stop => stop.charger?.powerKnown === false
const kilowatts = charger => charger.powerKnown === false ? '? kW' : `${Math.round(charger.powerKw)} kW`
/** A charger chosen by hand can need a few seconds, or nothing at all, and neither is "0 min". */
const chargeTime = stop => stop.chargeMinutes <= 0 ? 'No charge' : (unknown(stop) ? '~' : '') + (stop.chargeMinutes < 1 ? '< 1 min' : minutes(stop.chargeMinutes))
const charged = stop => stop.chargeMinutes > 0 ? `${percent(stop.arrivalPercent)} to ${percent(stop.departurePercent)}` : percent(stop.arrivalPercent)
const total = (one, i) => (guessed(one, i) || one.stops.some(unknown) ? '~' : '') + minutes(one.totals.totalMinutes)
const ferriesOf = one => one.stops.flatMap(stop => stop.ferries)
const sum = (list, value) => list.reduce((all, one) => all + value(one), 0)
const ferryMinutes = one => sum(ferriesOf(one), ferry => ferry.crossingMinutes + ferry.boardingMinutes)
/** One sentence for each source. */
const credits = texts => h('p', { class: 'note credits' }, 'Data: ', texts.filter(Boolean).map(text => text.replace(/\.$/, '')).join('. ').concat('.').split(/(https:\/\/[^\s,]*[^\s,.])/).map((bit, i) => i % 2 ? h('a', { href: bit, target: '_blank', rel: 'noopener' }, bit.slice(8)) : bit))
const count = (n, word) => `${n} ${word}${n === 1 ? '' : 's'}`

// ---- Server

let asking = null
async function api(path, body, signal, method = body ? 'POST' : 'GET') {
  const headers = { ...(body && { 'Content-Type': 'application/json' }), ...(token && { Authorization: 'Bearer ' + token }) }
  let reply, json
  const used = token
  try {
    reply = await fetch('/api/v1' + path, { method, headers, body: body && JSON.stringify(body), signal })
    json = reply.status === 204 ? null : await reply.json()
  } catch (error) {
    if (error.name === 'AbortError') throw error
    throw new Error('The server does not answer.\nCheck that it runs and that this device can reach it.')
  }
  if (reply.status === 401 || json?.code === 'TOO_MANY_TRIES') {
    if (used === token) await (asking ??= askToken(!!used).finally(() => { asking = null }))
    return api(path, body, signal, method)
  }
  if (!reply.ok) throw new Error(`${json.message}\nError code ${json.code}.`)
  return json
}

const FIND_CODE = 'Your server shows it with the command "yabrp code", and in its log at the first start: "docker compose logs yabrp".'
function askToken(wrong) {
  return new Promise((resolve, reject) => {
    let given = false
    const input = h('input', { class: 'box', autocomplete: 'off', autocapitalize: 'none', spellcheck: 'false', 'aria-label': 'Access code', required: true, autofocus: true })
    const form = h('form', { onsubmit: event => { event.preventDefault(); token = localStorage.yabrpCode = input.value.trim(); given = true; closeDialog() } },
      note(wrong ? 'Wrong access code' : 'The access code of your server', `${wrong ? 'It has a new one, or there is a typing error. Capitals and lines do not matter. ' : ''}${FIND_CODE}`), h('p', { style: 'height: 8px' }),
      input, h('p', { style: 'height: 12px' }), h('button', { class: 'primary' }, 'Continue'))
    openDialog(() => ({ title: 'Access code', content: [form], closed: () => given ? resolve() : reject(new Error('The server needs its access code.')) }))
  })
}

async function connect() {
  problem = null
  try {
    [server, cars] = await Promise.all([api('/status'), api('/vehicles/catalogue')])
    if (!cars.some(car => car.id === kept.car)) kept.car = cars.length === 1 ? cars[0].id : null
    await Promise.all([loadNumbers(), askCar(), loadSaved()])
  } catch (error) { problem = { title: 'No connection', text: error.message, again: connect } }
  render()
}

// ---- Consumption and battery of the car. The phone app has the same, through the server, and the newest numbers win.

let numbers = { automatic: true, changedMs: 0 }
const facts = () => cars.find(car => car.id === kept.car)?.facts
/** The values for a plan, as CarSettings.values() in the shared code. */
const carValues = () => ({
  referenceWhPerKm: (numbers.automatic ? numbers.learned?.referenceWhPerKm : numbers.referenceWhPerKm) ?? null,
  usableKwh: numbers.usableKwh ?? (numbers.automatic ? numbers.learned?.usableKwh : null) ?? null,
  chargeFactor: numbers.charge && numbers.charge.factor !== 1 ? numbers.charge.factor : null,
})
// What the car carries now, on top of its own numbers. The drives go on teaching those of the bare car. The app has the same.
const load = () => kept.loads.find(one => one.name === kept.loaded)
const loadedValues = () => {
  const values = carValues(), car = facts()
  return load() && car ? { ...values, referenceWhPerKm: Math.min((values.referenceWhPerKm ?? car.referenceWhPerKm) * (1 + load().extra / 100), car.referenceWhPerKm * 1.7) } : values
}
/** A maximum speed for the way to one destination only. */
let tripSpeed = null // { goal, kmh }
const goal = () => { const last = kept.trip.at(-1); return last && `${last.lat} ${last.lon}` }
/** Arrive by, for the way to one destination only. It ends Leave at, and Leave at ends it. */
let tripArrival = null // { goal, at }
const arriveBy = () => tripArrival?.goal === goal() ? tripArrival.at : ''
const ARRIVAL = 'yabrp plans backwards and says when to leave: with charging, stays, ferries and the weather of those hours. It arrives at the time or a few minutes before. Too late already: it leaves now and says by how much. This trip only. Leave at on the start ends it.'
const tripKmh = () => tripSpeed && tripSpeed.goal === goal() ? tripSpeed.kmh : null
/** A month or typed weather for the way to one destination only. A new trip has the forecast. */
let tripWeather = null // { goal, weather, month }
const tripWish = () => tripWeather?.goal === goal() ? tripWeather : null
const loadedSettings = () => {
  const most = Math.min(...[load()?.most, tripKmh()].filter(Boolean))
  return { ...kept.settings, ...(Number.isFinite(most) && { maxSpeedKmh: Math.min(kept.settings.maxSpeedKmh ?? most, most) }), weather: tripWish()?.weather ?? null, month: tripWish()?.month ?? null }
}
function loadCards() {
  if (!facts()) return []
  const on = load(), chip = (name, text) => { const one = button('chip', `load ${text}`, () => { kept.loaded = name; keep(); drawDialog() }, text); one.setAttribute('aria-pressed', kept.loaded === name); return one }
  const input = h('input', { class: 'box', 'aria-label': 'Something else on the car', placeholder: 'Something else, for example bicycles', maxlength: 30, required: true })
  const now = h('span'), tell = () => { now.textContent = `${consumption(loadedValues().referenceWhPerKm)} at 110 km/h` }
  if (on) tell()
  return [
    h('h2', {}, 'On the car now'),
    h('div', { class: 'chips', style: 'flex-wrap: wrap' }, chip(null, 'Nothing'), kept.loads.map(one => chip(one.name, one.name))),
    on ? card(slider('Extra consumption', on.extra, { max: 60, text: v => `+${v}%` }, v => { on.extra = v; tell() }),
      slider('Not faster than', on.most ?? 135, { min: 60, max: 135, step: 5, text: v => v === 135 ? 'No limit' : `${v} km/h` }, v => { on.most = v === 135 ? undefined : v }),
      note(now, 'The first number is a guess. Compare it with what your car shows, and change it.'),
      button('secondary', 'forget the load', () => { kept.loads = kept.loads.filter(one => one !== on); kept.loaded = null; keep(); drawDialog() }, icon('trash-2'), `Forget ${on.name}`))
      : h('form', { class: 'row', onsubmit: event => {
        event.preventDefault()
        const name = input.value.trim(), same = kept.loads.find(one => one.name.toLowerCase() === name.toLowerCase())
        if (!name) return
        if (!same) kept.loads.push({ name, extra: 10 })
        kept.loaded = same?.name ?? name
        keep()
        drawDialog()
      } }, input, h('button', { class: 'round', 'aria-label': 'Add it' }, icon('plus'))),
  ]
}
async function loadNumbers() {
  if (facts()) numbers = await api(`/vehicles/${kept.car}/settings`).catch(() => numbers)
}
let saving = 0
function setNumbers(change, redraw = true) {
  numbers = { ...numbers, ...change, changedMs: Math.max(Date.now(), numbers.changedMs + 1) }
  clearTimeout(saving)
  // A slider changes many times until the finger stops.
  saving = setTimeout(async () => {
    const newest = await api(`/vehicles/${kept.car}/settings`, numbers, undefined, 'PUT').catch(() => numbers)
    if (newest.changedMs > numbers.changedMs) { numbers = newest; drawDialog() }
  }, 400)
  if (redraw) drawDialog()
}
/** Without measured power the drives know only battery points, so what they taught moves with the size. As CarSettings.battery(). */
function setBattery(kwh, redraw) {
  const before = carValues().usableKwh ?? facts().usableKwh, { learned } = numbers
  const after = kwh ?? (numbers.automatic ? learned?.usableKwh : null) ?? facts().usableKwh
  const share = learned ? Math.min(1, Math.max(0, 1 - (learned.spread / 0.15) ** 2)) : 0
  const moved = learned && !learned.metered ? { learned: { ...learned, referenceWhPerKm: learned.referenceWhPerKm * (1 + share * (after / before - 1)), before: null } } : {}
  setNumbers({ usableKwh: kwh, ...moved }, redraw)
}
const consumption = wh => `${+(wh / 10).toFixed(1)} kWh/100 km`
/** 15.5 and 155 mean the same. No car needs more than 60 kWh/100 km or less than 60 Wh/km. */
const readConsumption = text => { const n = parseFloat(text.replace(',', '.')); return n < 60 ? n * 10 : n }

function numbersCards() {
  const car = facts()
  if (!car) return []
  const reference = carValues().referenceWhPerKm ?? car.referenceWhPerKm, size = carValues().usableKwh ?? car.usableKwh, { learned } = numbers
  const day = ms => new Date(ms).toLocaleDateString('en-GB', { day: 'numeric', month: 'long' })
  const story = !learned ? 'Profile' : learned.drives ? `${Math.round(learned.km)} km, ${count(learned.drives, 'drive')}` : `Your car, ${day(learned.sinceMs)}`
  const how = `${learned ? `${learned.drives ? `Learned from ${Math.round(learned.km)} km in ${count(learned.drives, 'drive')}, since ${day(learned.sinceMs)}` : `From what your car showed on ${day(learned.sinceMs)}`}. ` : ''}The profile says ${consumption(car.referenceWhPerKm)}. After each real drive of 20 km or more it moves a little towards what your car needed, by at most 5%.`
  const battery = numbers.usableKwh != null ? 'Set by you. The drives teach only the consumption.' : numbers.automatic && learned?.usableKwh != null ? 'Measured with the dongle.'
    : 'Without a dongle yabrp learns only the consumption, because a smaller battery and a thirstier car look the same. With the dongle it learns both.'
  const charge = `${numbers.charge ? `Learned from ${count(numbers.charge.charges, 'charge')}, since ${day(numbers.charge.sinceMs)}.` : 'Nothing learned yet.'} The server compares fast charges with the power your car tells, warm and below 80%. A slower charge moves it by at most 5%, a faster one by 2% and only after two of them.`
  const speed = Math.round((numbers.charge?.factor ?? 1) * 100), charges = numbers.charge?.charges ?? 0
  return [
    subhead('Consumption', 'What the car needs at a steady 110 km/h, on a flat road on a mild day. yabrp works out every other speed, hill and weather from it.'),
    card(segments('Consumption', [[true, 'Automatic'], [false, 'Manual']], numbers.automatic, automatic => setNumbers({ automatic, ...(!automatic && { referenceWhPerKm: numbers.referenceWhPerKm ?? reference }) })),
      h('p', { class: 'title', style: 'margin: 12px 0 4px' }, consumption(reference), h('span', { class: 'muted small' }, `  ${Math.round(reference)} Wh/km`)),
      numbers.automatic
        ? [note(story, how), learned && withLabel(button('secondary', 'reset the consumption', () => setNumbers({ learned: null }), 'Reset'), 'Reset the consumption')]
        : [slider('Your number', Math.round(reference), { min: Math.ceil(car.referenceWhPerKm * 0.6), max: Math.floor(car.referenceWhPerKm * 1.7), text: consumption }, value => setNumbers({ referenceWhPerKm: value }, false)),
          note('Stays until you change it', 'During a drive yabrp still corrects the rest of that trip.'),
          button('secondary', 'back to the default consumption', () => setNumbers({ referenceWhPerKm: car.referenceWhPerKm }), `Back to ${consumption(car.referenceWhPerKm)}`)],
      h('p', { style: 'height: 8px' }), button('secondary', 'what your car shows', () => openDialog(shownPage), 'What your car shows')),
    h('h2', {}, 'Battery'),
    card(slider('Usable', size, { min: car.usableKwh / 2, max: car.grossKwh, step: 0.1, text: v => `${+v.toFixed(1)} kWh` }, value => setBattery(value, false)),
      note(`Profile: ${car.usableKwh} kWh`, battery),
      numbers.usableKwh != null && button('secondary', 'back to the default battery', () => setBattery(null, true), 'Back to the default')),
    subhead('Charging speed', charge),
    card(h('p', { class: 'row title', role: 'img', 'aria-label': `${speed}% of the charge curve of the profile, ${count(charges, 'charge')} measured` },
      icon('zap'), h('span', { class: 'grow' }, `${speed}%`), icon('plug-zap'), h('span', { class: 'muted' }, `${charges}`)),
      numbers.charge && withLabel(button('secondary', 'reset the charging speed', () => setNumbers({ charge: null }), 'Reset'), 'Reset the charging speed')),
  ]
}

const shownPage = () => {
  const field = (label, unit, spoken, needed) => h('input', { class: 'box', inputmode: 'decimal', placeholder: `${label}, ${unit}`, 'aria-label': spoken, required: !!needed })
  const average = field('Average', 'kWh/100 km', 'Average, for example 15.5 kWh/100 km or 155 Wh/km', true), speed = field('Speed', 'km/h', 'Average speed in km/h'), km = field('Distance', 'km', 'Over how many km'), degrees = field('Outside', '°C', 'Usual outside temperature in °C')
  const number = input => input.value.trim() ? parseFloat(input.value.replace(',', '.')) : null
  const answer = h('div', { role: 'status' })
  const ask = async event => {
    event.preventDefault()
    try {
      const reply = await api(`/vehicles/${kept.car}/shown`, { whPerKm: readConsumption(average.value), averageKmh: number(speed), overKm: number(km), temperatureC: number(degrees) })
      const use = () => {
        const now = Date.now()
        setNumbers(numbers.automatic
          ? { learned: { referenceWhPerKm: reply.adviceWhPerKm, spread: Math.min(0.15, reply.doubtWhPerKm / reply.referenceWhPerKm), km: number(km) ?? 0, drives: 0, sinceMs: now, lastMs: now } }
          : { referenceWhPerKm: reply.adviceWhPerKm }, false)
        openDialog(vehiclePage)
      }
      answer.replaceChildren(h('p', { class: 'small', style: 'margin: 12px 0' }, reply.text), ...(reply.differs ? [button('primary', 'use this number', use, `Use ${consumption(reply.adviceWhPerKm)}`)] : []))
    } catch (error) { answer.replaceChildren(h('p', { class: 'small', style: 'margin: 12px 0' }, error.message)) }
  }
  return {
    title: 'What your car shows', side: true, content: [
      note('The long-term average on the display', 'It is over all your roads, so yabrp works out what it means at 110 km/h. You can leave out what you do not know.'), h('p', { style: 'height: 8px' }),
      h('form', { onsubmit: ask }, ...[average, speed, km, degrees].flatMap(input => [input, h('p', { style: 'height: 8px' })]), h('button', { class: 'primary' }, 'Work it out')), answer],
  }
}

// ---- Settings that the user can see change

function setNetwork(name, how) {
  const { settings } = kept, without = list => list.filter(other => other.toLowerCase() !== name.toLowerCase())
  settings.favoriteNetworks = without(settings.favoriteNetworks)
  settings.preferredNetworks = without(settings.preferredNetworks)
  settings.avoidedNetworks = without(settings.avoidedNetworks)
  if (how === 'favorite') settings.favoriteNetworks.push(name)
  if (how === 'prefer') settings.preferredNetworks.push(name)
  if (how === 'avoid') settings.avoidedNetworks.push(name)
  kept.networks = [...without(kept.networks), name].sort((a, b) => a.localeCompare(b))
  keep()
}
const networkChoice = name => {
  const has = list => list.some(other => other.toLowerCase() === name.toLowerCase())
  return has(kept.settings.favoriteNetworks) ? 'favorite' : has(kept.settings.preferredNetworks) ? 'prefer' : has(kept.settings.avoidedNetworks) ? 'avoid' : ''
}

function request() {
  return {
    stops: kept.trip.map(({ label, lat, lon, placeId, charger, wish }, i, { length }) => ({
      label, lat, lon, placeId,
      // The start and the destination have their own numbers.
      ...(i > 0 && i < length - 1 && {
        chargeHere: !!charger, minArrivalPercent: wish?.arrive, chargeToPercent: wish?.chargeTo,
        leaveAt: wish?.leaveAt ? new Date(wish.leaveAt).toISOString() : undefined, stayMinutes: wish?.stay, chargeNear: wish?.chargeNear, stayCharge: wish?.stayCharge,
      }),
    })),
    startBatteryPercent: kept.battery, vehicleId: kept.car,
    departure: leaveAt ? new Date(leaveAt).toISOString() : null, preferences: loadedSettings(), car: loadedValues(),
    // A server before version 11 refuses it.
    ...(arriveBy() && (server?.api ?? 0) >= 11 && { arriveBy: new Date(arriveBy()).toISOString() }),
  }
}
const changed = () => result && kept.trip.every(Boolean) && JSON.stringify(request()) !== result.asked
/** What weather the plan has when it is not the forecast: "December weather" or "-5 °C". */
function triedWeather() {
  if (!result.plan.weatherToTry) return null
  const { weather, month } = JSON.parse(result.asked).preferences
  return weather ? `${Math.round(weather.temperatureC)} °C` : month ? `${new Date(2000, month - 1).toLocaleString('en-GB', { month: 'long' })} weather` : 'Not the forecast'
}

// ---- Controls

function slider(label, value, { min = 0, max = 100, step = 1, unit = '%', text = v => v + unit }, onchange, leading) {
  const output = h('output', {}, text(value))
  const input = h('input', { type: 'range', min, max, step, value, 'aria-label': label, 'aria-valuetext': text(value) })
  const paint = () => input.style.setProperty('--part', (input.value - min) / (max - min))
  input.addEventListener('input', () => { output.textContent = text(+input.value); input.setAttribute('aria-valuetext', text(+input.value)); paint(); onchange(+input.value); keep() })
  paint()
  return h('div', { class: 'slider' }, h('div', { class: 'row' }, h('span', { class: 'row' }, leading, label), output), input)
}

function segments(label, options, value, onchange) {
  const box = h('div', { class: 'segments', role: 'group', 'aria-label': label })
  const paint = now => box.querySelectorAll('button').forEach((one, i) => one.setAttribute('aria-pressed', options[i][0] === now))
  box.append(...options.map(([key, text]) => button('', `${label} ${text}`, () => { paint(key); onchange(key); keep() }, text)))
  paint(value)
  return box
}

const set = name => value => { kept.settings[name] = value }
const chargeStops = () => segments('Charge stops', [['optimal', 'Optimal'], ['fewer', 'Fewer'], ['fewest', 'Fewest']], kept.settings.chargeStops, set('chargeStops'))
const arriveWith = () => slider('Arrive at destination with', kept.settings.minArrivalDestinationPercent, { max: 80 }, set('minArrivalDestinationPercent'))
const networkCount = () => [...kept.settings.favoriteNetworks, ...kept.settings.preferredNetworks, ...kept.settings.avoidedNetworks].length || 'None'

// ---- Dialogs. A stack of pages, so that Back goes to the page before.

let pages = [], opener = null
function openDialog(page) {
  if (!pages.length) opener = document.activeElement?.dataset.key
  else pages.at(-1).top = $('dialog').querySelector('.content').scrollTop
  pages.push(page)
  drawDialog()
  if (!$('dialog').open) freeMap() ? $('dialog').show() : $('dialog').showModal()
}
/** Closes that only change between modal and not, and so are no close. */
let switching = 0
/** A list of chargers beside the map leaves the map free, so that its pins can be tapped. On a phone the list covers the map. */
const freeMap = () => !!pages.at(-1)?.chargers && !phone.matches
/** The page that is drawn now, so that drawing it again keeps its scroll place. */
let drawn = null
function drawDialog() {
  // An answer can come after the page closed.
  if (!pages.length) return
  // The pins of a list of chargers belong to that list.
  const free = freeMap()
  if (!pages.at(-1)?.chargers) clearListPins()
  if ($('dialog').open && $('dialog').matches(':modal') === free) {
    switching++
    $('dialog').close()
    free ? $('dialog').show() : $('dialog').showModal()
  }
  const { title, content, side } = pages.at(-1)()
  const heading = h('h1', { id: 'dialog-title', tabindex: -1 }, title)
  $('dialog').classList.toggle('side', !!side)
  const top = drawn === pages.at(-1) ? $('dialog').querySelector('.content')?.scrollTop ?? 0 : 0
  $('dialog').replaceChildren(
    h('header', {}, pages.length > 1 ? round('arrow-left', 'Back', () => { pages.pop(); drawDialog(); $('dialog').querySelector('.content').scrollTop = pages.at(-1).top ?? 0 }) : h('span'), heading, round('x', 'Close', closeDialog)),
    h('div', { class: 'content' }, content))
  // A tap on a card or a button draws the page again, and the list stays where it was.
  $('dialog').querySelector('.content').scrollTop = top
  if ($('dialog').open) heading.focus()
  drawn = pages.at(-1)
}
function closeDialog() { $('dialog').close() }
$('dialog').addEventListener('close', () => {
  if (switching) return switching--
  clearListPins()
  const closed = pages.at(-1)?.().closed
  pages = []
  drawn = null
  closed?.()
  render()
  document.querySelector(`[data-key="${CSS.escape(opener ?? '')}"]`)?.focus()
})
$('dialog').addEventListener('click', event => { if (event.target === $('dialog')) closeDialog() })

const item = (name, text, value, onclick) => button('item', text, onclick, name && icon(name), h('span', { class: 'grow' }, text), h('span', { class: 'muted' }, value), icon('chevron-right'))
const card = (...children) => h('div', { class: 'card' }, children)

/** The number of drives on the server, as the app shows it in Settings. Null until the server answered. */
let driveCount = null
function openSettings() {
  openDialog(settingsPage)
  api('/drives').then(drives => { driveCount = drives.length || 'None'; if (pages.at(-1) === settingsPage) drawDialog() }).catch(() => { /* the row has no number */ })
}
const settingsPage = () => ({
  title: 'Settings', side: true, content: [
    h('div', { class: 'list' },
      item('car', 'Vehicle', '', () => openDialog(vehiclePage)),
      item('zap', 'Charging', '', () => openDialog(chargingPage)),
      item('route', 'Routing', '', () => openDialog(routingPage))),
    h('div', { class: 'list' }, item('monitor', 'Appearance', LOOKS.find(([key]) => key === kept.look)?.[1], () => openDialog(lookPage)),
      item('history', 'Your drives', driveCount ?? '', openDrives),
      item('bookmark', 'Saved places and trips', saved.places.length + saved.trips.length || 'None', () => openDialog(savedPage))),
    h('div', { class: 'list' }, item('info', 'About and data', '', () => openDialog(aboutPage))),
  ],
})
const carName = () => cars.find(car => car.id === kept.car)?.name
/** Small letters without accents, dots and spaces: "ID.4" and "id 4" are the same. */
const plainText = text => text.toLowerCase().normalize('NFD').replace(/[^a-z0-9]/g, '')
const carTitle = ({ kind, name }) => kind ? `${kind.make} ${kind.model} ${kind.version}`.trim() : name
const carYears = ({ kind }) => kind && (kind.firstYear === kind.lastYear ? `${kind.firstYear}` : `${kind.firstYear} to ${kind.lastYear}`)
/** How many letters are wrong, missing, too much, or in the place of their neighbour. The same as in Cars.kt of the app. */
function mistakes(a, b) {
  const rows = [...Array(a.length + 1)].map((_, i) => [...Array(b.length + 1)].map((_, j) => i ? j ? 0 : i : j))
  for (let i = 1; i <= a.length; i++) for (let j = 1; j <= b.length; j++) {
    rows[i][j] = Math.min(rows[i - 1][j] + 1, rows[i][j - 1] + 1, rows[i - 1][j - 1] + (a[i - 1] !== b[j - 1]))
    if (i > 1 && j > 1 && a[i - 1] === b[j - 2] && a[i - 2] === b[j - 1]) rows[i][j] = Math.min(rows[i][j], rows[i - 2][j - 2] + 1)
  }
  return rows[a.length][b.length]
}
/** The cars with every word of [text], in any order, the best first. When there is none, a small mistake in a word is fine. */
function findCars(text) {
  const words = text.split(' ').map(plainText).filter(Boolean).map(word => ({ vw: 'volkswagen', merc: 'mercedes' })[word] ?? word)
  const all = cars.map(car => {
    const title = carTitle(car), known = title.split(/[ .-]/).map(plainText).filter(Boolean), whole = plainText(title), battery = car.numbers ? `${Math.round(car.numbers.usableKwh)}kwh` : ''
    return { car, known, whole, battery, starts: [...known, whole, ...car.kind ? [plainText(car.kind.model)] : []] }
  })
  const fits = ({ car: { kind }, whole, battery, starts }, word) => starts.includes(word) ? 0 : starts.some(start => start.startsWith(word)) || word.length > 1 && battery.startsWith(word) ? 1
    : whole.includes(word) || kind && /^\d{4}$/.test(word) && +word >= kind.firstYear && +word <= kind.lastYear ? 2 : null
  const almost = (one, word) => fits(one, word) ?? (word.length > 3 && !/\d/.test(word) && one.known.some(known => known.length > 3 && [-1, 0, 1].some(more => mistakes(word, known.slice(0, word.length + more)) <= (word.length < 8 ? 1 : 2))) ? 3 : null)
  const rated = rate => all.map(one => ({ car: one.car, rates: words.map(word => rate(one, word)) })).filter(({ rates }) => !rates.includes(null))
    .map(({ car, rates }) => ({ car, sum: rates.reduce((a, b) => a + b, 0) })).sort((a, b) => a.sum - b.sum).map(({ car }) => car)
  const right = rated(fits)
  return right.length ? right : rated(almost)
}
const MOST_FOUND = 30
/** Leaves the pages of the car list, however deep the choice was. */
const leaveCars = () => { while (pages.at(-1)?.cars) pages.pop(); if (pages.length) drawDialog(); else closeDialog() }
async function chooseCar(id) {
  if (id === kept.car) return
  kept.usedCars = [...new Set([id, kept.car, ...kept.usedCars])].filter(Boolean).slice(0, 4)
  kept.car = id
  numbers = { automatic: true, changedMs: 0 }
  keep()
  await loadNumbers()
}
/**
 * The cars in steps, as in the app: your cars and the makes, then the models of a [make], then the versions of a [model]. The list follows
 * the typing, and the input stays. [then] goes on after the choice.
 */
function carPage(then, make, model) {
  const input = h('input', { class: 'box', type: 'search', placeholder: 'Model 3, ID.4', 'aria-label': 'Search a car', autocomplete: 'off' })
  const content = h('div'), found = h('p', { role: 'status', class: 'small muted', style: 'margin: 8px 0' })
  const list = (...rows) => h('div', { class: 'list' }, rows)
  const carRow = (car, title) => {
    const fact = (sign, spoken, text) => h('span', { class: 'row', style: 'gap: 6px' }, icon(sign), h('span', { class: 'sr' }, spoken), text)
    const row = button('item', car.id, async () => { await chooseCar(car.id); if (then) { closeDialog(); then() } else leaveCars() },
      h('span', { class: 'grow' }, title, h('span', { class: 'car-facts small muted' }, car.numbers && fact('battery-medium', 'Usable battery', `${Math.round(car.numbers.usableKwh)} kWh`), car.numbers && fact('zap', 'Fastest charging', `${Math.round(car.numbers.dcKw)} kW`), h('span', {}, car.own ? 'Own' : carYears(car)))),
      car.id === kept.car && icon('check'))
    row.setAttribute('aria-pressed', car.id === kept.car)
    return row
  }
  // Without accents, or Škoda comes after Zeekr. A group with one car is that car.
  const groups = (of, by, title, open) => [...of.reduce((all, car) => all.set(by(car), [...all.get(by(car)) ?? [], car]), new Map())].sort(([a], [b]) => plainText(a) < plainText(b) ? -1 : 1).map(([name, some]) => some.length === 1 ? carRow(some[0], title(some[0]))
    : withLabel(button('item', name, () => openDialog(open(name)), h('span', { class: 'grow' }, name), h('span', { class: 'muted' }, some.length), icon('chevron-right')), `${name}, ${some.length} cars`))
  const own = () => list(item('plus', 'New own car', '', () => openDialog(ownCarPage(false, !kept.car))))
  const known = cars.filter(car => car.kind)
  const steps = () => {
    if (model) return [list(...known.filter(car => car.kind.make === make && car.kind.model === model)
      .sort((a, b) => a.kind.version.localeCompare(b.kind.version) || (a.numbers?.usableKwh ?? 0) - (b.numbers?.usableKwh ?? 0) || b.kind.lastYear - a.kind.lastYear).map(car => carRow(car, car.kind.version || model)))]
    if (make) return [list(...groups(known.filter(car => car.kind.make === make), car => car.kind.model, car => `${car.kind.model} ${car.kind.version}`.trim(), name => carPage(then, make, name)))]
    const yours = [...new Set([...[kept.car, ...kept.usedCars].map(id => cars.find(car => car.id === id)).filter(Boolean), ...cars.filter(car => car.own)])]
    return [yours.length > 0 && [h('h2', {}, 'Your cars'), list(...yours.map(car => carRow(car, carTitle(car)))), h('h2', {}, 'Makes')], list(...groups(known, car => car.kind.make, carTitle, name => carPage(then, name))), own()].flat()
  }
  const show = () => {
    const text = input.value.trim(), fits = text ? findCars(text) : []
    found.textContent = !text ? '' : !fits.length ? 'No such car' : count(fits.length, 'car')
    content.replaceChildren(...(text ? [fits.length > 0 && list(...fits.slice(0, MOST_FOUND).map(car => carRow(car, carTitle(car)))), fits.length > MOST_FOUND && h('p', { class: 'small muted' }, `${fits.length - MOST_FOUND} more`), own()] : steps()).filter(Boolean))
  }
  input.addEventListener('input', show)
  return Object.assign(() => { show(); return { title: [make, model].filter(Boolean).join(' ') || 'Choose your car', side: true, content: [input, found, content] } }, { cars: true })
}
const origins = { estimate: 'Estimate', specification: 'From the maker', 'open-ev-data': 'open-ev-data', rdw: 'Dutch vehicle register', own: 'Yours' }
const PLUGS = [['TYPE2', 'Type 2'], ['CCS2', 'CCS'], ['CHADEMO', 'CHAdeMO']]
/** A new own car starts from the chosen car, or [empty]. [change] changes the chosen own car. */
function ownCarPage(change, empty) {
  const chosen = cars.find(car => car.id === kept.car), start = empty ? null : chosen?.numbers
  // A few words on the screen, the whole name for a screen reader.
  const same = text => parseFloat(text.replace(',', '.')), field = (sign, label, unit, spoken, value) => {
    const input = h('input', { inputmode: 'decimal', 'aria-label': spoken, required: true, value: value == null ? '' : +value.toFixed(1) })
    return { input, box: h('label', { class: 'box labelled' }, icon(sign), h('span', { class: 'grow', 'aria-hidden': 'true' }, h('span', { class: 'small muted' }, label), input), h('span', { class: 'muted', 'aria-hidden': 'true' }, unit)) }
  }
  const name = h('input', { class: 'box', placeholder: 'Name', 'aria-label': 'Name', maxlength: 60, required: true, value: !start ? '' : change ? start.name : `My ${start.name}` })
  const fields = [
    ['usableKwh', field('battery-medium', 'Usable', 'kWh', 'Usable battery in kWh', start?.usableKwh), same],
    ['grossKwh', field('battery-charging', 'Total', 'kWh', 'Whole battery in kWh', start?.grossKwh), same],
    ['referenceWhPerKm', field('leaf', '110 km/h', 'kWh/100 km', 'Consumption at 110 km/h in kWh per 100 km', start && start.referenceWhPerKm / 10), readConsumption],
    ['massKg', field('car', 'Weight', 'kg', 'Weight in kg', start?.massKg), same],
    ['dcKw', field('zap', 'DC', 'kW', 'Fastest charging in kW', start?.dcKw), same],
    ['acKw', field('house', 'AC', 'kW', 'Charging at home in kW', start?.acKw), same],
  ]
  const plugs = new Set(start?.plugs ?? ['TYPE2', 'CCS2']), answer = h('div', { role: 'status' })
  const chips = h('div', { class: 'chips', style: 'flex-wrap: wrap' }, PLUGS.map(([plug, text]) => {
    const chip = button('chip', `plug ${text}`, () => { plugs.has(plug) ? plugs.delete(plug) : plugs.add(plug); chip.setAttribute('aria-pressed', plugs.has(plug)) }, text)
    chip.setAttribute('aria-pressed', plugs.has(plug))
    return chip
  }))
  const after = async id => {
    cars = await api('/vehicles/catalogue')
    await chooseCar(id)
    pages.pop()
    leaveCars()
  }
  const save = async event => {
    event.preventDefault()
    const body = { name: name.value.trim(), plugs: [...plugs], from: change || empty ? null : kept.car }
    for (const [key, { input }, read] of fields) body[key] = read(input.value)
    if (fields.some(([key]) => !Number.isFinite(body[key]))) return answer.replaceChildren(message({ title: 'A number in every field' }))
    try { await after((await api(change ? `/vehicles/${kept.car}` : '/vehicles', body, undefined, change ? 'PUT' : 'POST')).id) } catch (error) { answer.replaceChildren(message({ title: 'Not saved', text: error.message })) }
  }
  const remove = async () => {
    if (!confirm(`Delete ${chosen.name}?`)) return
    try { await api(`/vehicles/${kept.car}`, undefined, undefined, 'DELETE'); await after(null) } catch (error) { answer.replaceChildren(message({ title: 'Not deleted', text: error.message })) }
  }
  const about = `${change ? 'Old plans keep the numbers they were made with. yabrp guesses what is not here.' : start ? `The numbers start as those of ${chosen.name}. yabrp guesses the rest as for that car.` : 'yabrp guesses what is not here.'} Consumption: at a steady 110 km/h on a flat road on a mild day.`
  return () => ({
    title: change ? 'Change car' : 'Own car', side: true, content: [
      h('form', { onsubmit: save }, h('div', { class: 'row' }, h('span', { class: 'grow' }, name), info(about)), h('p', { style: 'height: 8px' }),
        fields.flatMap(([, { box }]) => [box, h('p', { style: 'height: 8px' })]),
        h('h2', {}, 'Plugs'), chips, answer, h('p', { style: 'height: 8px' }), h('button', { class: 'primary' }, icon('check'), 'Save')),
      h('p', { style: 'height: 8px' }),
      change ? button('secondary', 'delete the car', remove, icon('trash-2'), 'Delete')
        : start && button('secondary', 'start empty', () => { pages[pages.length - 1] = ownCarPage(false, true); drawDialog() }, 'Start empty'),
    ],
  })
}
async function openKnown() {
  const car = await api(`/vehicles/${kept.car}`).catch(error => ({ name: carName(), values: [], failed: error.message }))
  openDialog(() => ({
    title: car.name, side: true, content: [
      car.failed ? message({ title: 'The values are missing', text: car.failed }) : note('Estimates can be wrong', 'The consumption gets better with the drives of the app, or set your own number.'),
      h('dl', { class: 'grid' }, car.values.map(({ name, value, origin }) => h('div', {}, h('dt', {}, name), h('dd', {}, value, h('span', { class: 'muted small', style: 'display: block' }, origins[origin] ?? origin))))),
      car.source && h('p', { class: 'note' }, `Data: ${car.source}.${car.source.startsWith('open-ev-data') ? ' Nobody has checked it for yabrp.' : ''}`),
    ],
  }))
}
const vehiclePage = () => ({
  title: 'Vehicle', side: true, content: [
    h('h2', {}, 'Your car'),
    h('div', { class: 'list' },
      item('car', carName() ?? 'Choose your car', '', () => openDialog(carPage())),
      kept.car && item('info', 'What yabrp knows about it', '', openKnown),
      cars.find(car => car.id === kept.car)?.own && item('settings', 'Change car', '', () => openDialog(ownCarPage(true))),
      cars.length > 0 && item('plus', 'New own car', '', () => openDialog(ownCarPage(false)))),
    ...loadCards(),
    ...numbersCards(),
    h('h2', {}, 'How you drive'),
    card(slider('Speed, 100% = the speed limit', kept.settings.speedPercent, { min: 70, max: 130 }, set('speedPercent')),
      slider('Maximum speed', kept.settings.maxSpeedKmh ?? 160, { min: 60, max: 160, step: 5, text: v => v === 160 ? 'No limit' : `${v} km/h` }, v => { kept.settings.maxSpeedKmh = v === 160 ? null : v })),
  ],
})
const chargingPage = () => ({
  title: 'Charging', side: true, content: [
    h('h2', {}, 'Chargers'),
    h('div', { class: 'list' },
      item('', 'Charging networks', networkCount(), () => openDialog(networksPage)),
      item('', 'Excluded chargers', kept.settings.excludedChargers.length || 'None', () => { excludeFind = null; openDialog(excludedPage) })),
    card(slider('Minimum charger power', kept.settings.minChargerKw, { max: 300, step: 10, text: v => v ? `${v} kW` : 'Any' }, set('minChargerKw')),
      slider('Plugs at a station', kept.settings.minPlugs, { min: 1, max: 12, text: v => v === 1 ? 'Any number' : `${v} or more` }, set('minPlugs')),
      slider('Charge to at most', kept.settings.maxChargePercent, { min: 50 }, set('maxChargePercent')),
      slider('Extra time per stop', kept.settings.stopOverheadMinutes, { max: 30, unit: ' min' }, set('stopOverheadMinutes'))),
    subhead('Stations with one plug', 'One plug can be taken or broken, so yabrp counts 3 to 6 minutes more when it chooses. That is a guess, and not in the times of the plan.'),
    segments('Stations with one plug', [[true, 'Avoid'], [false, 'Allow']], kept.settings.avoidSinglePlug, set('avoidSinglePlug')),
    subhead('Charge at my stops', NEAR_INFO), segments('Charge at my stops', STAYING, kept.settings.stayCharge, set('stayCharge')),
    h('h2', {}, 'Lowest battery on arrival'),
    card(slider('At a charger', kept.settings.minArrivalChargerPercent, { max: 50 }, set('minArrivalChargerPercent')),
      slider('At the destination', kept.settings.minArrivalDestinationPercent, { max: 80 }, set('minArrivalDestinationPercent'))),
  ],
})
const routingPage = () => ({
  title: 'Routing', side: true, content: [
    subhead('Charge stops', 'Optimal is the shortest total time. Fewer and Fewest accept a longer trip to stop less often.'), chargeStops(),
    ...weatherCards(),
  ],
})
const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec']
const WEATHER = 'Month is the usual temperature of that month along the road, from 30 years of weather, without wind and on dry roads. Own is weather to try out. Both are only for planning this trip: a drive and a new trip use the forecast.'
/** The forecast, the usual weather of a month, or weather to try out, for this trip. */
function weatherCards() {
  const weather = tripWish()?.weather, month = tripWish()?.month
  const put = (weather, month) => { tripWeather = weather || month ? { goal: goal(), weather, month } : null }
  const change = part => put({ ...weather, ...part }, null)
  return [
    subhead('Weather on this trip', WEATHER),
    segments('Weather', [['forecast', 'Forecast'], ['month', 'Month'], ['own', 'Own']], weather ? 'own' : month ? 'month' : 'forecast', how => {
      put(how === 'own' ? { temperatureC: 0, headWindMs: 0, rain: false } : null, how === 'month' ? new Date().getMonth() + 1 : null)
      setTimeout(drawDialog)
    }),
    // All twelve in sight, one tap each.
    month && h('div', { style: 'margin-top: 8px' }, withClass(segments('Month', MONTHS.map((name, i) => [i + 1, name]), month, value => put(null, value)), 'months')),
    weather && h('div', { style: 'margin-top: 12px' }, card(
      slider('Temperature', weather.temperatureC, { min: -30, max: 40, text: v => `${v} °C` }, temperatureC => change({ temperatureC })),
      slider('Wind', weather.headWindMs, { min: -20, max: 20, text: v => v ? `${Math.abs(v)} m/s ${v > 0 ? 'against you' : 'behind you'}` : 'None' }, headWindMs => change({ headWindMs })),
      segments('Road', [[false, 'Dry'], [true, 'Rain']], weather.rain, rain => change({ rain })))),
  ]
}
const EXCLUDED = 'No plan uses an excluded charger, also not in a replan. Search a place or the name of a charger, or tap Never use this charger on a charger of a plan or of a list. A second tap takes it back.'
/** The search of Excluded chargers: places for a text, then the chargers at one of them, the nearest first. */
let excludeFind = null // { text, typed, places, failed }
let excludeAsks = 0
const isExcluded = id => kept.settings.excludedChargers.includes(id)
function allow(id) {
  kept.settings.excludedChargers = kept.settings.excludedChargers.filter(other => other !== id)
  delete kept.excluded[id]
  keep()
}
/** One tap leaves it out, the next one takes it back. */
function toggleExcluded(charger) {
  if (isExcluded(charger.id)) allow(charger.id)
  else exclude(charger, true)
  drawDialog()
}
const excludedPage = () => {
  const input = h('input', { class: 'box', type: 'search', 'aria-label': 'Place or charger', placeholder: 'Gardermoen, Mer Hamar', maxlength: 200, value: excludeFind?.typed ?? '' })
  // What is typed stays when an answer draws the page again.
  input.addEventListener('input', () => { excludeFind = { ...excludeFind, typed: input.value } })
  const find = async event => {
    event.preventDefault()
    const text = input.value.trim()
    if (!text) return
    const mine = ++excludeAsks
    excludeFind = { text, typed: input.value }
    drawDialog()
    let answer
    try { answer = { places: await api('/destinations/search', { text }) } } catch (error) { answer = { failed: error.message } }
    // Only the last search counts, also when it failed, and the page may be closed by now.
    if (mine !== excludeAsks) return
    excludeFind = { ...excludeFind, ...answer }
    if (pages.at(-1) === excludedPage) drawDialog()
  }
  const list = kept.settings.excludedChargers
  return {
    title: 'Excluded chargers', side: true, content: [
      list.length ? [note('A tap uses one again', EXCLUDED), h('p', { style: 'height: 8px' }),
        h('div', { class: 'list' }, list.map(id => button('item', `allow ${id}`, () => { allow(id); drawDialog() }, icon('ban'), h('span', { class: 'grow' }, kept.excluded[id] ?? id), icon('x'))))]
        : note('No plan leaves out a charger yet.', EXCLUDED),
      h('h2', {}, 'Add charger'),
      h('form', { onsubmit: find }, input, h('p', { style: 'height: 12px' }), h('button', { class: 'secondary' }, icon('search'), 'Search')),
      excludeResults(),
    ],
  }
}
/** The places of the search. A tap lists the chargers of one, the nearest first, with their pins. */
function excludeResults() {
  const find = excludeFind
  if (!find?.text) return null
  if (find.failed) return message({ text: find.failed })
  const wait = text => h('p', { class: 'note' }, text)
  return !find.places ? wait('Searching…') : !find.places.length ? wait(`No place found for "${find.text}".`)
    : h('div', { class: 'list', style: 'margin-top: 12px' }, find.places.map(place => item('map-pin', place.label, '', () => openChargers(`Chargers near ${shortName(place.label)}`, encode([[place.lat, place.lon]]), 10000, null, 0))))
}
const LOOKS = [['dark', 'Dark'], ['light', 'Light'], ['hour', 'Day and night'], ['device', 'Device']]
const lookPage = () => ({
  title: 'Appearance', side: true, content: [
    h('div', { class: 'row' }, h('div', { class: 'grow' }, segments('Appearance', LOOKS, kept.look, value => { kept.look = value; paintLook() })),
      info('Day and night follows the sun where your trip starts. Device follows the dark or light setting of your phone or computer.')),
  ],
})
const aboutPage = () => ({
  title: 'About and data', side: true, content: [
    card(h('p', {}, 'yabrp plans trips for electric cars on your own server.'),
      h('p', { class: 'note' }, server ? `Version ${server.version}. Sources: ${server.sources}. ${server.chargers} usable charging stations.` : 'The server does not answer.')),
    card(h('p', { class: 'small' }, 'Place search: Photon by Komoot, © OpenStreetMap contributors. Map: © OpenStreetMap contributors. Icons: Lucide, ISC License.')),
    h('p', { class: 'note' }, 'Your trip, last places, settings and access code stay in this browser. Saved places and trips are on your server.'),
    h('p', { style: 'height: 12px' }),
    button('secondary', 'forget', () => { localStorage.removeItem('yabrp'); localStorage.removeItem('yabrpCode'); location.reload() }, icon('trash-2'), 'Forget them'),
  ],
})
// ---- Drives that the server followed, with what the plan expected

const when = s => new Date(s * 1000).toLocaleString('en-GB', { weekday: 'short', day: 'numeric', month: 'long', hour: '2-digit', minute: '2-digit' })
const against = n => { const p = Math.round(n); return p > 0 ? `+${p}%` : p < 0 ? `−${-p}%` : '±0%' }
const againstText = n => { const p = Math.round(n); return p ? `at the end ${count(Math.abs(p), 'point')} ${p > 0 ? 'above' : 'below'} the plan` : 'at the end as planned' }
async function openDrives() {
  const drives = await api('/drives').catch(error => ({ failed: error.message }))
  if (!drives.failed) driveCount = drives.length || 'None'
  openDialog(() => ({
    title: 'Your drives', side: true, content: drives.failed ? message({ title: 'The drives are missing', text: drives.failed })
      : [subhead(drives.length ? count(drives.length, 'drive') : 'No drives yet', 'Each drive with the app, with its battery at the end against the plan. A demo is not. The server keeps a drive a year and the live values 30 days, without any position. They are in its backup.'),
        !drives.length && planATrip(),
        drives.length > 0 && h('div', { class: 'list' }, drives.map(drive => {
          const row = item('route', `${shortName(drive.from)} – ${shortName(drive.to)}`, against(drive.endPercent - drive.endExpectedPercent), () => openDrive(drive.id))
          row.querySelector('.grow').append(h('span', { class: 'muted small', style: 'display: block' }, `${new Date(drive.startUtc * 1000).toLocaleString('en-GB', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })}–${clock(drive.endUtc * 1000)}`))
          row.setAttribute('aria-label', `${shortName(drive.from)} to ${shortName(drive.to)}, ${when(drive.startUtc)}, ${againstText(drive.endPercent - drive.endExpectedPercent)}`)
          return row
        })),
        drives.length > 0 && withLabel(button('secondary', 'forget all drives', async () => { if (!confirm('Forget all drives and live values?')) return; await api('/drives', undefined, undefined, 'DELETE').catch(() => {}); pages.pop(); openDrives() }, icon('trash-2'), 'Forget all'), 'Forget all drives and live values')],
  }))
}
async function openDrive(id) {
  const details = await api(`/drives/${encodeURIComponent(id)}`).catch(error => ({ failed: error.message }))
  openDialog(() => details.failed ? { title: 'Drive', side: true, content: message({ title: 'The drive is missing', text: details.failed }) } : {
    title: `${shortName(details.drive.from)} to ${shortName(details.drive.to)}`, side: true, content: [
      // The last values can come up to 30 minutes late, so the end says how old they are.
      h('p', { class: 'note' }, `${when(details.drive.startUtc)}–${clock(details.drive.endUtc * 1000)}`),
      h('dl', { class: 'grid' }, [['Distance', km(details.drive.metres)], ['Battery', `${percent(details.drive.startPercent)} → ${percent(details.drive.endPercent)}`],
        ['Against the plan', against(details.drive.endPercent - details.drive.endExpectedPercent), againstText(details.drive.endPercent - details.drive.endExpectedPercent)]]
        .map(([name, value, said]) => h('div', {}, h('dt', {}, name), h('dd', {}, h('span', { 'aria-hidden': said ? 'true' : null }, value), said && h('span', { class: 'hidden' }, said))))),
      subhead('Battery', 'The full line is your car, the dashed one what the plan expected. After a replan the new plan starts at the real battery.'),
      details.points.length > 1 && batteryChart(details.points.map(p => ({ distanceM: p.metres, percent: p.percent })), null, details.points.map(p => ({ distanceM: p.metres, percent: p.expectedPercent }))),
      h('p', { class: 'row small legend', 'aria-hidden': 'true' }, h('span', { class: 'car' }, '— Car'), h('span', {}, '- - Plan')),
      withLabel(button('secondary', 'forget this drive', async () => { await api(`/drives/${encodeURIComponent(id)}`, undefined, undefined, 'DELETE').catch(() => {}); pages.pop(); pages.pop(); openDrives() }, icon('trash-2'), 'Forget'), 'Forget this drive'),
    ],
  })
}
const networksPage = () => {
  const { favoriteNetworks, preferredNetworks, avoidedNetworks } = kept.settings
  const names = [...new Set([...kept.networks, ...favoriteNetworks, ...preferredNetworks, ...avoidedNetworks])]
  const input = h('input', { class: 'box', 'aria-label': 'Name of a network', placeholder: 'Name of a network', maxlength: 100, required: true })
  return {
    title: 'Charging networks', side: true, content: [
      note('Favorite, Prefer, Avoid', 'Favorite is worth a short detour. Prefer wins when two are close. Avoid counts twice the charging time.'), h('p', { style: 'height: 8px' }),
      names.length ? names.map(name => card(h('div', { class: 'title', style: 'margin-bottom: 10px' }, name), networkSwitch(name)))
        : note('None yet', 'Networks from your plans appear here. You can also add one by name.'),
      subhead('Add a network', 'Write it as the charger data does, for example Mer.'),
      h('form', { onsubmit: event => { event.preventDefault(); const name = input.value.trim(); if (name) { setNetwork(name, 'prefer'); drawDialog() } } },
        input, h('p', { style: 'height: 12px' }), h('button', { class: 'secondary' }, icon('plus'), 'Add as preferred')),
    ],
  }
}
const networkSwitch = (name, then) => segments(`Network ${name}`, [['favorite', 'Favorite'], ['prefer', 'Prefer'], ['', 'None'], ['avoid', 'Avoid']], networkChoice(name), how => { setNetwork(name, how); then?.() })

const optionsPage = () => ({
  title: 'Plan options', content: [
    h('h2', {}, 'Charge stops'), chargeStops(), h('p', { style: 'height: 16px' }), arriveWith(),
    h('h2', {}, 'Ferries'), segments('Ferries', [[false, 'When faster'], [true, 'Avoid']], kept.settings.avoidFerries, set('avoidFerries')),
    h('h2', {}, 'Chargers'),
    h('div', { class: 'list' },
      item('', 'Charging networks', networkCount(), () => openDialog(networksPage)),
      item('', 'Power, limits and time per stop', '', () => openDialog(chargingPage)),
      item('', 'Speed', kept.settings.speedPercent + '%', () => openDialog(vehiclePage))),
  ],
})

/** The menu of one place of the trip. */
const placePage = i => () => {
  const last = kept.trip.length - 1, place = kept.trip[i]
  const move = to => { kept.trip.splice(to, 0, ...kept.trip.splice(i, 1)); keep(); closeDialog(); drawMap() }
  const search = () => { closeDialog(); go('search', i) }
  const content = [h('div', { class: 'row title', style: 'margin: 4px 0 14px' }, icon(i === 0 ? 'navigation' : i === last ? 'flag' : 'map-pin'), place?.label ?? 'No place yet')]
  if (i === 0) {
    const when = h('input', { class: 'box', type: 'datetime-local', 'aria-label': 'Leave at', value: leaveAt, style: 'margin-top: 10px', oninput: event => { leaveAt = event.target.value } })
    when.hidden = !leaveAt
    const now = () => new Date(Date.now() - new Date().getTimezoneOffset() * 60000 + 3600000).toISOString().slice(0, 16)
    content.push(
      card(batterySlider('Battery when you leave'), h('div', { class: 'chips', style: 'margin: 0 -3px -3px' }, [80, 90, 100].map(value => button('chip', `battery ${value}`, () => { kept.battery = value; keep(); drawDialog() }, value + '%')))),
      h('h2', {}, 'Departure'),
      // With Arrive by neither: the plan says when to leave.
      segments('Departure', [['now', 'Leave now'], ['at', 'Leave at']], leaveAt ? 'at' : arriveBy() ? '' : 'now', how => {
        leaveAt = when.value = how === 'at' ? now() : ''
        if (how === 'at') tripArrival = null
        setTimeout(drawDialog)
      }), when,
      arriveBy() && note(`Arrive by ${dayAndTime(arriveBy())}`, 'Set at the destination. The plan says when to leave. Leave at ends it.'))
  }
  if (i === last) content.push(card(arriveWith()))
  if (i === last && (server?.api ?? 0) >= 11) {
    const when = h('input', { class: 'box', type: 'datetime-local', 'aria-label': 'Arrive by', value: arriveBy(), style: 'margin-top: 10px', oninput: event => { tripArrival = event.target.value ? { goal: goal(), at: event.target.value } : null } })
    when.hidden = !arriveBy()
    content.push(subhead('Arrival', ARRIVAL),
      segments('Arrival', [['any', 'Any time'], ['by', 'Arrive by']], arriveBy() ? 'by' : 'any', how => {
        tripArrival = how === 'by' ? { goal: goal(), at: local(Date.now() + 3 * 3600000) } : null
        if (how === 'by') leaveAt = ''
        setTimeout(drawDialog)
      }), when,
      leaveAt && note(`Leave at ${dayAndTime(leaveAt)}`, 'Set at the start. Arrive by ends it.'))
  }
  if (i > 0 && i < last && place) content.push(...wishControls(place.wish ?? {}, !!place.charger, null, change => { place.wish = change(place.wish ?? {}); keep() }, drawDialog))
  content.push(h('div', { class: 'list', style: 'margin-top: 16px' },
    item('search', 'Change this place', '', search),
    i > 0 && item('arrow-up', 'Move earlier', '', () => move(i - 1)),
    i < last && item('arrow-down', 'Move later', '', () => move(i + 1)),
    last > 1 && item('trash-2', 'Remove', '', () => { kept.trip.splice(i, 1); keep(); closeDialog(); drawMap() })))
  return { title: i === 0 ? 'Start' : i === last ? 'Destination' : `Stop ${i}`, content }
}

// ---- Wishes for one stop, and chargers to choose

/** Battery on arrival, charging and time at one stop. [redraw] shows the controls that a choice opens. */
function wishControls(wish, charges, planned, change, redraw, find) {
  const put = (part, again) => { change(old => ({ ...old, ...part })); if (again) setTimeout(redraw) }
  const usualArrival = Math.round(planned?.minimumPercent ?? kept.settings.minArrivalChargerPercent)
  const when = h('input', { class: 'box', type: 'datetime-local', 'aria-label': 'Leave this stop at', value: wish.leaveAt ?? '', style: 'margin-top: 10px', onchange: event => put({ leaveAt: event.target.value || undefined }) })
  const time = title => [
    h('h2', {}, title),
    segments(title, [['plan', 'As planned'], ['at', 'Leave at'], ['stay', 'Stay for']], wish.leaveAt ? 'at' : wish.stay != null ? 'stay' : 'plan',
      how => put({ leaveAt: how === 'at' ? local(planned?.leave ?? Date.now() + 3600000) : undefined, stay: how === 'stay' ? 45 : undefined }, true)),
    wish.leaveAt && when,
    wish.stay != null && h('div', { style: 'margin-top: 12px' }, card(slider('Stay for', wish.stay, { min: 5, max: 600, step: 5, text: minutes }, stay => put({ stay })), charges && h('p', { class: 'note' }, 'Charging is in this time.'))),
  ]
  return [
    !charges && time('How long?'),
    !charges && stayControls(wish, planned, put, change, redraw, find),
    h('h2', {}, 'Battery on arrival'),
    card(slider('Arrive with at least', wish.arrive ?? usualArrival, { max: 90 }, arrive => put({ arrive })), wish.arrive != null && button('secondary', 'arrival as planned', () => put({ arrive: undefined }, true), 'As planned')),
    charges && h('h2', {}, 'Charging'),
    charges && segments('Charging', [[false, 'As planned'], [true, 'Own target']], wish.chargeTo != null, own => put({ chargeTo: own ? Math.round(planned?.departurePercent ?? 80) : undefined }, true)),
    charges && wish.chargeTo != null && h('div', { style: 'margin-top: 12px' }, card(slider('Charge to', wish.chargeTo, { min: 10 }, chargeTo => put({ chargeTo })))),
    charges && time('Leave'),
  ].flat(Infinity)
}
const local = time => new Date(time - new Date(time).getTimezoneOffset() * 60000).toISOString().slice(0, 16)
const dayAndTime = text => new Date(text).toLocaleString('en-GB', { weekday: 'long', day: 'numeric', month: 'long', hour: '2-digit', minute: '2-digit' })
/** "Leave 14:20" at the top of a plan that arrives by a time, or "Leave now · 25 min late". An alternative leaves as much earlier as it is longer. */
function leaveLine() {
  const plan = result.plan, one = result.plans[picked]
  if (!plan.arriveBy || !plan.leaveAt) return null
  const leave = picked ? Date.parse(plan.arriveBy) - one.totals.totalMinutes * 60000 : Date.parse(plan.leaveAt)
  const late = picked ? (Date.now() - leave) / 60000 : plan.lateMinutes ?? 0
  const text = late >= 1 ? `Leave now · ${Math.round(late)} min late` : `Leave ${new Date(leave).toDateString() === new Date().toDateString() ? clock(leave) : `${new Date(leave).toLocaleDateString('en-GB', { weekday: 'short' })} ${clock(leave)}`}`
  return h('div', { class: late >= 1 ? 'row leave late' : 'row leave' }, icon('navigation'), text)
}

// ---- Charging near a stop of the user, during the stay

/** The car charges a short walk from a place of the user. Then the stop is that place, with its charger. */
const near = stop => stop.walkM != null
const NEAR_INFO = 'yabrp can charge the car at a charger up to 600 m away while you stay. When it helps: only when that makes the trip faster, and for a stay of 20 minutes or more. Always: whenever a charger is near, as full as the time allows. Without a time you wait for the charge. The walk both ways counts in the time. Only chargers with a known power that fit your filters.'
const STAYING = [['helps', 'When it helps'], ['always', 'Always'], ['never', 'No']]
/** Whether the car charges during the stay. Null when the user chose the charger himself. */
const staying = wish => wish.chargeNear?.chargerId ? null : wish.chargeNear ? 'never' : wish.stayCharge ?? kept.settings.stayCharge
/** Whether the car charges near the stop, up to how much, and the chargers there. The usual choice and limit are kept as no wish, so a later change in the settings reaches the stop. */
function stayControls(wish, planned, put, change, redraw, find) {
  const how = staying(wish), most = kept.settings.maxChargePercent, target = wish.chargeTo ?? most, usual = kept.settings.stayCharge
  const stays = wish.stay != null || wish.leaveAt || how !== 'helps' || planned && near(planned), to = value => ({ chargeTo: value === most ? undefined : value })
  return [
    subhead('Charge while you stay', NEAR_INFO),
    segments('Charge while you stay', STAYING, how, now => put({ chargeNear: now === 'never' && usual !== now ? {} : undefined, stayCharge: now === usual || now === 'never' ? undefined : now }, true)),
    how !== 'never' && (stays || wish.chargeTo != null) && h('div', { style: 'margin-top: 12px' }, card(slider('Charge to', target, { min: 10 }, value => put(to(value))),
      h('div', { class: 'chips', style: 'margin: 0 -3px -3px' }, [80, 90, 100].map(value => pressed(button('chip', `charge to ${value}`, () => put(to(value), true), `${value}%`), target === value))))),
    how !== 'never' && planned && (planned.chargersNear?.length ? nearChoice(planned, wish, change, redraw)
      : stays && find && h('div', { class: 'list', style: 'margin-top: 12px' }, item('zap', 'No charger near', 'Look further away', find))),
  ]
}
/** The charge near a stop ended at the limit of the user, or at the end of the stay. */
function endedBy(stop, wish) {
  const target = wish.chargeTo ?? kept.settings.maxChargePercent
  return stop.departurePercent >= target - .5 ? target < 100 && 'your limit' : wish.chargeTo != null && 'all the time allows'
}
const hintWords = hint => `${hint.stayMinutes ? `Stay ${minutes(hint.stayMinutes)} to save` : `${percent(hint.chargeToPercent)} here saves`} ${hint.stops === 1 ? 'a stop' : `${hint.stops} stops`}`
/** One tap on "100% here saves a stop", for this stop only, and the trip is planned with it. */
function takeHint(i, hint) {
  wishFor(i, old => ({ ...old, ...(hint.stayMinutes ? { chargeNear: undefined, stayCharge: 'always' } : { chargeTo: Math.round(hint.chargeToPercent) }) }))
  planAgain()
}
/** Power and walk, as icons with numbers. */
const nearCharge = (charger, metres) => h('div', { class: 'row battery' }, h('span', { class: 'power row', style: 'gap: 4px' }, icon('zap'), kilowatts(charger)), h('span', { class: 'muted' }, '·'), h('span', { class: 'muted row', style: 'gap: 4px' }, icon('footprints'), h('span', { class: 'hidden' }, 'Walk '), `${metres} m`))
/** The chargers near a stop, to choose one. It needs a stay, so it gets one. */
function nearChoice(stop, wish, change, redraw) {
  const put = chargeNear => { change(old => ({ ...old, chargeNear, ...(chargeNear?.chargerId && old.stay == null && !old.leaveAt && { stay: 45 }) })); setTimeout(redraw) }
  const used = one => wish.chargeNear ? wish.chargeNear.chargerId === one.charger.id && [undefined, null, one.charger.plug].includes(wish.chargeNear.plug)
    : near(stop) && stop.charger.id === one.charger.id && stop.charger.plug === one.charger.plug
  return h('div', { class: 'list', style: 'margin-top: 12px' }, stop.chargersNear.map((one, n) => pressed(button('item', `near ${n}`, () => put({ chargerId: one.charger.id, plug: one.charger.plug }),
      h('span', { class: 'grow' }, nearCharge(one.charger, one.metres), h('span', { class: 'muted small', style: 'display: block' }, [one.charger.network, one.charger.name].filter(Boolean).join(', '))),
      used(one) && icon('check')), used(one))))
}

const shownStops = () => result.plans[picked].stops
const inTrip = stop => kept.trip.findIndex(place => place?.charger && place.charger.id === stop.charger?.id)
/** Where in the trip the stop [i] of the plan is, or -1. The trip can already have chargers that this plan does not know. */
const placeOf = i => {
  const stop = shownStops()[i]
  if (stop.charger && !near(stop)) return inTrip(stop)
  const nth = shownStops().slice(0, i).filter(other => !other.charger || near(other)).length
  return kept.trip.findIndex((place, at) => !place?.charger && kept.trip.slice(0, at).filter(other => !other?.charger).length === nth)
}
/** Where in the trip the stop [i] would be: after the last one before it. */
const slot = i => { for (let j = i - 1; j >= 0; j--) { const at = placeOf(j); if (at >= 0) return at + 1 } return 1 }
/** A wish for a charger of the planner makes it a stop of the trip, and without a wish it is one of the planner again. */
function wishFor(i, change) {
  const stop = shownStops()[i]
  let at = placeOf(i)
  if (at < 0) kept.trip.splice(at = slot(i), 0, { label: stop.name, lat: stop.lat, lon: stop.lon, charger: { id: stop.charger.id } })
  const place = kept.trip[at]
  place.wish = Object.fromEntries(Object.entries(change(place.wish ?? {})).filter(([, value]) => value != null))
  if (place.charger && !place.chosen && !Object.keys(place.wish).length) kept.trip.splice(at, 1)
  keep()
  paintFoot()
}
const paintFoot = () => $('foot').replaceChildren(...(views[view]().foot ?? []))
/** No plan uses it any more. A stop of the trip at it goes. Without [stay] it goes back from the stop. */
function exclude({ id, name }, stay = false) {
  if (!kept.settings.excludedChargers.includes(id)) kept.settings.excludedChargers.push(id)
  kept.excluded[id] = name
  kept.trip = kept.trip.filter(place => place?.charger?.id !== id)
  keep()
  if (!stay) back()
}

function encode(points) {
  let text = '', before = [0, 0]
  const put = value => { value = value < 0 ? ~(value << 1) : value << 1; for (; value >= 32; value >>= 5) text += String.fromCharCode((32 | value & 31) + 63); text += String.fromCharCode(value + 63) }
  for (const point of points) { const now = point.map(v => Math.round(v * 1e5)); now.forEach((v, i) => put(v - before[i])); before = now }
  return text
}
const AMENITIES = { food: ['utensils', 'Food'], toilets: ['toilet', 'Toilets'], shop: ['shopping-basket', 'Shop'], playground: ['toy-brick', 'Playground'] }
const NEAR_CREDIT = 'Places nearby: © OpenStreetMap contributors, https://www.openstreetmap.org/copyright'
/** What is a short walk from a charger, as icons with metres. Nothing when the server does not know. */
const nearFacts = charger => {
  const known = (charger.near ?? []).filter(one => AMENITIES[one.kind])
  return known.length > 0 && h('div', { class: 'facts small' }, known.map(one => fact(AMENITIES[one.kind][0], `${one.metres} m`, AMENITIES[one.kind][1])))
}
const hasNear = found => (found ?? []).some(one => one.charger.near?.length)
/** A list of chargers near [line]. [take] gets the chosen one. */
/** The pins of the open list of chargers, and how to draw them again. */
let listPins = null, drawListPins = null, zoomWatched = false
/** A list moved the map to its chargers. With the list the map shows the trip again. */
let listMoved = false
function clearListPins() {
  listPins?.remove()
  listPins = drawListPins = null
  if (listMoved) fit()
  listMoved = false
}

/** Without [take] the list is for leaving chargers out, from Excluded chargers. */
function openChargers(title, line, withinM, take, minKw = 50, not = null) {
  let all = null, found = null, failed = null, asking = 0, minPlugs = 1, food = false, chosen = null, fitted = false
  /**
   * Every charger of the list is a pin with its kW, red when it is excluded and in the accent colour when its card is chosen. Of those
   * closer than a pin, the strongest is a pin and the others are dots, until a zoom gives them room. A tap chooses the card.
   */
  const pins = () => {
    // A timer of the page can come after it closed.
    if (pages.at(-1) !== page) return
    if (!zoomWatched) { zoomWatched = true; map.on('zoomend', () => drawListPins?.()) }
    drawListPins = pins
    const shown = found?.slice(0, 80) ?? [], style = getComputedStyle(document.documentElement), colour = name => style.getPropertyValue(name).trim()
    // First, because a zoom without animation draws the pins at once, in the middle of this. Without one, because a close in the middle
    // of the animation would end at the chargers and not at the trip.
    if (shown.length && !fitted) { fitted = listMoved = true; map.fitBounds(L.latLngBounds(shown.map(one => [one.lat, one.lon])), { maxZoom: 13, padding: [40, 40], animate: false }) }
    listPins?.remove()
    const group = listPins = L.layerGroup().addTo(map)
    const placed = []
    for (const one of [...shown].sort((a, b) => (b.charger.id === chosen) - (a.charger.id === chosen) || b.charger.powerKw - a.charger.powerKw)) {
      const { charger } = one, out = isExcluded(charger.id), at = map.latLngToContainerPoint([one.lat, one.lon]), open = () => choose(charger.id, true)
      if (charger.id === chosen || placed.every(other => at.distanceTo(other) > 56)) {
        placed.push(at)
        const label = h('span', { class: `pin charge${out ? ' fails' : ''}${charger.id === chosen ? ' chosen' : ''}`, 'data-pin': charger.id }, icon('zap'), charger.powerKnown === false ? '?' : String(Math.round(charger.powerKw)))
        L.marker([one.lat, one.lon], { icon: L.divIcon({ html: label, className: '', iconSize: [0, 0] }), title: charger.name, alt: `${charger.name} ${kilowatts(charger)}`, zIndexOffset: charger.id === chosen ? 10000 : Math.round(charger.powerKw) })
          .on('click', open).addTo(group)
      } else L.circleMarker([one.lat, one.lon], { radius: 5, color: colour('--panel'), weight: 2, fillColor: colour(out ? '--bad' : '--charge'), fillOpacity: 1 }).on('click', open).addTo(group)
    }
  }
  /** From the map the list goes to its card. From the card the map goes to its pin, and a second tap lets go. */
  const choose = (id, fromMap) => {
    if (pages.at(-1) !== page) return
    const one = found?.find(other => other.charger.id === id)
    chosen = chosen === id && !fromMap ? null : id
    drawDialog()
    if (fromMap) $('dialog').querySelector(`[data-charger="${CSS.escape(id)}"]`)?.scrollIntoView({ block: 'nearest' })
    else if (chosen && one) map.panTo([one.lat, one.lon])
  }
  const networks = new Set()
  const filter = () => { found = all && all.filter(one => (!networks.size || networks.has(one.charger.network)) && (one.charger.plugs ?? 1) >= minPlugs && (!food || one.charger.near?.some(near => near.kind === 'food'))) }
  const near = decode(line).length === 1
  const look = async () => {
    const mine = ++asking
    all = found = failed = null
    drawDialog()
    try { const got = await api('/chargers', { vehicleId: kept.car ?? cars[0]?.id, line, withinM, minKw, unknownPower: true }); if (mine !== asking) return; all = got.filter(one => one.charger.id !== not); filter() } catch (error) { if (mine !== asking) return; failed = error.message }
    if (pages.at(-1) === page) drawDialog()
  }
  const choices = () => {
    const names = {}
    for (const { charger } of all ?? []) if (charger.network) names[charger.network] = (names[charger.network] ?? 0) + 1
    const chip = (text, on, change) => { const one = button('chip', `filter ${text}`, () => { change(); filter(); drawDialog() }, text); one.setAttribute('aria-pressed', on); return one }
    return (Object.keys(names).length > 1 || hasNear(all)) && h('div', { class: 'chips', style: 'margin-top: 12px' }, hasNear(all) && (() => { const one = chip('Food nearby', food, () => { food = !food }); one.prepend(icon('utensils')); return one })(), [2, 6].map(n => chip(`${n} plugs or more`, minPlugs === n, () => { minPlugs = minPlugs === n ? 1 : n })),
      Object.entries(names).sort((a, b) => b[1] - a[1]).slice(0, 12).map(([name]) => chip(name, networks.has(name), () => networks.has(name) ? networks.delete(name) : networks.add(name))))
  }
  const page = Object.assign(() => (setTimeout(pins), {
    title, side: true, content: [
      segments('Charger power', [[0, 'Any'], [50, '50 kW'], [150, '150 kW'], [250, '250 kW']], minKw, kw => { minKw = kw; look() }), choices(), h('p', { style: 'height: 12px' }),
      failed ? message({ title: 'The list failed', text: failed, again: look }) : !found ? h('p', { class: 'note' }, 'Looking for chargers') : !found.length ? h('p', { class: 'note' }, all.length ? `0 of ${all.length} pass the filters` : `None within ${km(withinM)}`)
        : found.slice(0, 80).map(one => h('div', { class: one.charger.id === chosen ? 'card chosen' : 'card', 'data-charger': one.charger.id, onclick: event => event.target.closest('button') || choose(one.charger.id) }, h('div', { class: 'row' }, h('div', { class: 'grow' }, h('b', {}, one.charger.network ?? one.charger.name),
          one.charger.network && one.charger.network !== one.charger.name && h('div', { class: 'muted small' }, one.charger.name),
          h('div', { class: 'small' }, h('span', { class: 'power' }, kilowatts(one.charger)), h('span', { class: 'muted' }, `  ${[plugsOf(one.charger), near ? `${km(one.besideM)} away` : `after ${km(one.alongM)}`].filter(Boolean).join(' · ')}`)), nearFacts(one.charger)),
        // A second tap takes it back.
        pressed(round('ban', isExcluded(one.charger.id) ? `Use ${one.charger.name} again` : `Never use ${one.charger.name}`, () => toggleExcluded(one.charger)), isExcluded(one.charger.id)),
        take && !isExcluded(one.charger.id) && round('plus', `Use ${one.charger.name}`, () => { closeDialog(); take(one) })))),
      found?.length > 80 && note(`80 of ${found.length}`, 'More power shows fewer.'),
      found?.length > 0 && credits([...new Set(found.map(one => one.charger.attribution)), hasNear(found) && NEAR_CREDIT]),
    ],
  }), { chargers: true })
  openDialog(page)
  look()
}
const asPlace = ({ charger, lat, lon }) => ({ label: charger.name, lat, lon, charger: { id: charger.id }, chosen: true })
/** Puts a place into the trip before the first stop that comes later on the road. */
function addAlong(place, alongM) {
  let passed = 0
  const later = shownStops().findIndex(stop => (passed += stop.distanceM) > alongM), at = later < 1 ? kept.trip.length - 1 : slot(later)
  if (place.charger) kept.trip = kept.trip.filter(other => other?.charger?.id !== place.charger.id)
  kept.trip.splice(Math.min(Math.max(at, 1), kept.trip.length - 1), 0, place)
  keep()
  render(true)
  drawMap()
}
const openAlong = () => openChargers('Chargers along the road', result.plans[picked].polyline || result.plan.polyline, 3000, one => addAlong(asPlace(one), one.alongM))
const openReplace = i => {
  const stop = shownStops()[i]
  openChargers('Another charger', encode([[stop.lat, stop.lon]]), 30000, one => {
    const at = placeOf(i)
    kept.trip.splice(at < 0 ? slot(i) : at, at < 0 ? 0 : 1, asPlace(one))
    keep()
    back()
  }, 50, stop.charger.id)
}
/** A place that the user pressed long, or clicked with the right button. */
function openSpot(lat, lon) {
  const place = { label: `${lat.toFixed(4)} ${lon.toFixed(4)}`, lat, lon }
  // On the first page no trip is in sight, so nothing goes into one.
  const fresh = view === 'home'
  const page = () => ({
    title: shortName(place.label), content: [
      place.label.includes(',') && h('p', { class: 'muted', style: 'margin: 0 0 12px' }, place.label.split(', ').slice(1).join(', ')),
      !fresh && kept.trip.at(-1) && [button('primary', 'add this place', () => { closeDialog(); if (view === 'plan') return addAlong(place, alongRoad(lat, lon)); kept.trip.splice(-1, 0, place); keep(); view === 'edit' ? (render(), drawMap()) : go('edit') }, icon('plus'), 'Add to the trip'), h('p', { style: 'height: 8px' })],
      button(fresh ? 'primary' : 'secondary', 'go to this place', () => { if (fresh) { closeDialog(); return tripTo(place) } kept.trip[kept.trip.length - 1] = place; keep(); closeDialog(); go('edit') }, icon('navigation'), 'Go here'), h('p', { style: 'height: 8px' }),
      button('secondary', 'chargers near this place', () => openChargers('Chargers nearby', encode([[lat, lon]]), 10000, one => { if (fresh) return tripTo(asPlace(one)); kept.trip.splice(kept.trip.at(-1) ? -1 : kept.trip.length - 1, kept.trip.at(-1) ? 0 : 1, asPlace(one)); keep(); go('edit') }, 0), icon('zap'), 'Chargers nearby'),
      h('h2', {}, 'Save as'),
      h('div', { class: 'chips' }, ['Home', 'Work', cut(shortName(place.label), 60)].map((name, i) => {
        const on = saved.places.some(one => one.name === name && one.value.lat === lat && one.value.lon === lon)
        return pressed(button('chip', `save as ${i < 2 ? name : 'bookmark'}`, () => changeSaved('places', name, on ? null : place), icon(savedIcon(i < 2 ? name : '')), i < 2 ? name : 'Bookmark'), on)
      })),
      notSaved && message(notSaved),
    ],
  })
  openDialog(page)
  api('/places/at', { lat, lon }).then(found => { place.label = found.label; if (pages.at(-1) === page) drawDialog() }).catch(() => { /* without a name the position stays */ })
}
function alongRoad(lat, lon) {
  let passed = 0, best = [Infinity, 0]
  decode(result.plan.polyline).forEach((point, i, all) => { if (i) passed += map.distance(all[i - 1], point); const away = map.distance(point, [lat, lon]); if (away < best[0]) best = [away, passed] })
  return best[1]
}

/** What sets a plan apart from the best one. */
function tag(one) {
  const best = result.plan, stops = plan => plan.stops.filter(stop => stop.charger).length
  return one.name ?? (stops(one) < stops(best) ? 'Fewer stops' : one.totals.energyWh > 0 && one.totals.energyWh < best.totals.energyWh * .97 ? 'Saves energy'
    : one.totals.chargeMinutes < best.totals.chargeMinutes - 5 ? 'Less charging' : one.totals.distanceM < best.totals.distanceM * .98 ? 'Shorter' : null)
}
/** The chargers that only one of the two plans has. Most of them are often the same. */
function differences(best, stops) {
  const only = (of, without) => of.filter(stop => stop.charger && !without.some(other => other.charger?.id === stop.charger.id))
  const lines = (name, label, all) => all.slice(0, all.length > 2 ? 1 : 2).map(stop => h('div', { class: 'row small' }, icon(name), h('span', { class: 'hidden' }, label),
    h('span', { class: 'grow' }, `${[stop.charger.network, shortName(stop.charger.name)].filter(Boolean).join(', ')}${all.length > 2 ? ` and ${all.length - 1} more` : ''}`)))
  return h('div', { class: 'differences' }, lines('plus', 'Other charger ', only(stops, best)), lines('minus', 'Not on this way ', only(best, stops)))
}
const plugsOf = charger => freeOf(charger.now) ?? (charger.plugs ? count(charger.plugs, 'plug') : null)
/** "2 of 4 free, 3 min ago". Null when nobody knows, or when it is too old to help. */
function freeOf(now) {
  const age = now && (Date.now() - now.atMs) / 60000
  if (!now || age > 30) return null
  const what = now.broken === now.known ? 'Out of order' : `${now.free} of ${now.known} free`
  return `${what}${now.wholeStation ? ', all plugs of the station' : ''}, ${age < 1 ? 'just now' : `${minutes(age)} ago`}`
}
/** Asks for news about the plugs of the plan that is open. */
async function askPlugs() {
  if (view !== 'plan' && view !== 'stop' || !result || document.hidden) return
  const mine = result, news = await api(`/plans/${mine.id}/plugs`).catch(() => null)
  if (!news || mine !== result) return
  for (const stop of mine.plans.flatMap(one => one.stops)) if (stop.charger && news[stop.charger.id] && news[stop.charger.id].known) stop.charger.now = news[stop.charger.id]
  if (!$('dialog').open) render(true)
}
setInterval(askPlugs, 5 * 60000)

// ---- A trip inside a link. The part after # never reaches a server. The app has the same in TripLink.kt.

function tripAddress() {
  const trip = {
    stops: kept.trip.map(({ label, lat, lon, charger, wish, googleMs }) => ({ label, lat, lon, googleMs, charger: charger?.id, arrive: wish?.arrive, chargeTo: wish?.chargeTo, stay: wish?.stay, leaveAt: wish?.leaveAt ? Date.parse(wish.leaveAt) : undefined, chargeNear: wish?.chargeNear, stayCharge: wish?.stayCharge })),
    battery: kept.battery, leaveAt: leaveAt ? Date.parse(leaveAt) : undefined,
  }
  const bytes = new TextEncoder().encode(JSON.stringify(trip))
  return `${location.origin}${location.pathname}#trip=${btoa(String.fromCharCode(...bytes)).replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', '')}`
}
/** Null when there is no whole trip in it. It can come from anybody, so nothing in it counts unchecked. */
function readTrip(hash) {
  try {
    const code = /#trip=([\w-]{1,30000})/.exec(hash)[1].replaceAll('-', '+').replaceAll('_', '/')
    const trip = JSON.parse(new TextDecoder().decode(Uint8Array.from(atob(code), c => c.charCodeAt(0))))
    const number = (value, low, high) => Number.isFinite(value) ? Math.min(high, Math.max(low, value)) : undefined
    const stops = trip.stops.map((stop, i, { length }) => {
      if (!(Math.abs(stop.lat) <= 90 && Math.abs(stop.lon) <= 180)) throw new Error()
      const inside = i > 0 && i < length - 1, time = number(stop.leaveAt, 0, 4e12)
      const chargeNear = stop.chargeNear && typeof stop.chargeNear === 'object' ? (stop.chargeNear.chargerId ? { chargerId: String(stop.chargeNear.chargerId).slice(0, 200), plug: PLUGS.some(([plug]) => plug === stop.chargeNear.plug) ? stop.chargeNear.plug : undefined } : {}) : undefined
      const wish = Object.fromEntries(Object.entries({ arrive: number(stop.arrive, 0, 100), chargeTo: number(stop.chargeTo, 0, 100), stay: number(stop.stay, 0, 20160), leaveAt: time && local(time), chargeNear, stayCharge: STAYING.some(([how]) => how === stop.stayCharge) ? stop.stayCharge : undefined }).filter(([, value]) => value != null))
      return { label: String(stop.label || 'Place').slice(0, 200), lat: +stop.lat, lon: +stop.lon, googleMs: number(stop.googleMs, 0, Date.now()), ...(inside && { wish, ...(stop.charger && { charger: { id: String(stop.charger).slice(0, 200) }, chosen: true }) }) }
    })
    return stops.length > 1 && stops.length <= 27 ? { stops, battery: number(trip.battery, 0, 100), leaveAt: number(trip.leaveAt, 0, 4e12) } : null
  } catch { return null }
}
// ---- The plan for other apps, as Share.kt and PlanPages.kt in the app

/** Google Maps through the first [most] stops after the start. A browser on a phone takes three on the way, the computer nine. */
function mapsLink(stops, most) {
  const at = ({ lat, lon }) => `${lat.toFixed(6)}%2C${lon.toFixed(6)}`, sent = stops.slice(1, most + 1)
  return `https://www.google.com/maps/dir/?api=1&travelmode=driving&origin=${at(stops[0])}&destination=${at(sent.at(-1))}${sent.length > 1 ? `&waypoints=${sent.slice(0, -1).map(at).join('%7C')}` : ''}${kept.settings.avoidFerries ? '&avoid=ferries' : ''}`
}
/** One line for each stop, with [from] the stop to begin with: "22:47  Charger 41  27% to 60%, 17 min". */
function planLines(from) {
  const stops = shownStops(), times = schedule(result.plans[picked])
  return stops.slice(from).map((stop, i) => `${day(i + from ? times[i + from].arrive : times[0].leave)}  ${shortName(stop.name)}  ${stop.charger && !near(stop) ? `${charged(stop)}${stop.chargeMinutes > 0 ? `, ${chargeTime(stop)}` : ''}` : percent(stop.arrivalPercent ?? stop.departurePercent)}`)
}
function shareText(most) {
  const one = result.plans[picked], stops = shownStops()
  // Without the start, because that is often a home.
  return [`To ${shortName(stops.at(-1).name)}: ${total(one, picked)}, ${km(one.totals.distanceM)}`, ...planLines(1), mapsLink(stops, most)].join('\n')
}
/** An event in the calendar, as a file that a phone or a computer opens with its calendar. */
function calendarFile(most) {
  const stops = shownStops(), times = schedule(result.plans[picked]), stamp = time => new Date(time).toISOString().replace(/[-:]|\.\d+/g, '')
  const text = value => value.replace(/[\\;,]/g, bit => '\\' + bit).replaceAll('\n', '\\n')
  const lines = ['BEGIN:VCALENDAR', 'VERSION:2.0', 'PRODID:-//yabrp//EN', 'BEGIN:VEVENT', `UID:${Date.now()}@yabrp`, `DTSTAMP:${stamp(Date.now())}`, `DTSTART:${stamp(times[0].leave)}`, `DTEND:${stamp(times.at(-1).arrive)}`,
    `SUMMARY:${text(`Drive to ${shortName(stops.at(-1).name)}`)}`, `DESCRIPTION:${text([...planLines(0), mapsLink(stops, most)].join('\n'))}`, 'END:VEVENT', 'END:VCALENDAR']
  // Lines of at most 75 bytes, the next part after a space (RFC 5545).
  return lines.flatMap(line => line.match(/.{1,25}/gu).map((part, i) => i ? ' ' + part : part)).join('\r\n') + '\r\n'
}
const stopsText = (count, most) => count > most ? `First ${most} of ${count} stops` : count === 1 ? '1 stop' : `${count} stops`

const sharePage = () => {
  const link = h('input', { class: 'box', readonly: true, value: tripAddress(), 'aria-label': 'Link to this trip', onfocus: event => event.target.select() })
  // The clipboard needs https, which a server at home often does not have.
  const copy = async (text = link.value) => { try { await navigator.clipboard.writeText(text) } catch { const box = h('textarea', {}, text); $('dialog').append(box); box.select(); document.execCommand('copy'); box.remove() } say('Copied') }
  const most = phone.matches ? 4 : 10, planned = result?.plan.stops.length > 0
  const file = () => {
    const address = URL.createObjectURL(new Blob([calendarFile(most)], { type: 'text/calendar' })), save = h('a', { href: address, download: `${shortName(shownStops().at(-1).name)}.ics` })
    save.click()
    setTimeout(() => URL.revokeObjectURL(address), 10000)
  }
  return {
    title: 'Share this trip', content: [
      planned && h('div', { class: 'list' },
        h('a', { class: 'item', href: mapsLink(shownStops(), most), target: '_blank', rel: 'noopener' }, icon('map-pin'), h('span', { class: 'grow' }, 'Google Maps'), h('span', { class: 'muted' }, stopsText(shownStops().length - 1, most)), icon('chevron-right')),
        item('share-2', 'Copy the plan as text', '', () => copy(shareText(most))),
        item('calendar-plus', 'Calendar', '', file)),
      link, h('p', { style: 'height: 12px' }), button('primary', 'copy the link', () => copy(), 'Copy the link'), h('p', { style: 'height: 8px' }),
      /Android/.test(navigator.userAgent) && h('a', { class: 'secondary', href: `yabrp://trip/${new URL(link.value).hash}` }, 'Open in the app'),
      note('With your start and all stops', 'It opens the trip on this page. Whoever opens it needs this server, and uses their own car and settings.'),
      result?.plan.status === 'ok' && [h('h2', {}, 'For somebody without your code'), button('secondary', 'links', openLinks, 'A link that only shows this plan')],
    ],
  }
}
/** Links that open one plan in a browser, read-only. The server tells the address of a link only once. */
async function openLinks() {
  const wish = { days: 7, exactStart: false }
  let links = [], fresh = null, failed = null
  const load = async () => { try { links = await api('/links'); failed = null } catch (error) { failed = error.message } }
  const act = async work => { try { await work(); await load() } catch (error) { failed = error.message } drawDialog() }
  await load()
  openDialog(() => {
    const field = fresh && h('input', { class: 'box', readonly: true, value: new URL(fresh.path, location).href, 'aria-label': 'The new link', onfocus: event => event.target.select() })
    const copy = async () => { try { await navigator.clipboard.writeText(field.value) } catch { field.select(); document.execCommand('copy') } say('Copied') }
    return {
      title: 'Links to this plan', content: [
        failed && message({ text: failed }),
        fresh ? [field, h('p', { style: 'height: 12px' }), button('primary', 'copy', copy, 'Copy the link'), h('p', { class: 'note' }, 'Copy it now. The server does not keep it.')]
          : [segments('How long', [[1, '1 day'], [7, '7 days'], [30, '30 days']], wish.days, days => { wish.days = days; drawDialog() }), h('p', { style: 'height: 12px' }),
            h('div', { class: 'row' }, h('div', { class: 'grow' }, segments('Your start', [[false, 'Hide my start'], [true, 'Show it']], wish.exactStart, exact => { wish.exactStart = exact; drawDialog() })),
              info(wish.exactStart ? 'Whoever has the link sees where you start, to the metre.' : 'The link shows only a square of about 5 by 5 km around your start, and no road inside of it. All other stops are exact.')),
            h('p', { style: 'height: 12px' }), button('primary', 'make the link', () => act(async () => { fresh = await api(`/plans/${result.id}/links`, wish) }), 'Make the link')],
        links.length > 0 && [h('h2', {}, 'Links that work now'), h('div', { class: 'list' }, links.map(one =>
          item('trash-2', one.name, `until ${new Date(one.expiresMs).toLocaleDateString()}`, () => act(() => api(`/links/${one.id}`, undefined, undefined, 'DELETE'))))), h('p', { class: 'note' }, 'Tap one to take it back. It stops at once.')],
      ],
    }
  })
}

// ---- Home, Work, bookmarks and trips, on the server, so that every browser has them

let saved = { places: [], trips: [] }
const loadSaved = () => api('/saved').then(found => { saved = found }).catch(() => { /* the page works without them */ })
const savedIcon = name => ({ Home: 'house', Work: 'briefcase' })[name] ?? 'bookmark'
const cut = (text, most) => text.length > most ? `${text.slice(0, most - 1)}…` : text
/** At most 60 characters, as the server allows. */
const tripName = () => `${cut(shortName(kept.trip[0].label), 28)} to ${cut(shortName(kept.trip.at(-1).label), 28)}`
/** Why the last save failed, shown where it was tapped. */
let notSaved = null
/** This trip as it is now. Another one of the same name is replaced by Save. */
const tripSaved = () => saved.trips.some(one => one.name === tripName() && JSON.stringify(one.value) === JSON.stringify(kept.trip))
/** Keeps [value] under [name], or forgets it without one. */
async function changeSaved(kind, name, value) {
  try {
    await (value ? api(`/saved/${kind}`, { name, value }, undefined, 'PUT') : api(`/saved/${kind}?name=${encodeURIComponent(name)}`, undefined, undefined, 'DELETE'))
    notSaved = null
  } catch (error) { notSaved = { title: value ? 'Not saved' : 'Not forgotten', text: error.message } }
  await loadSaved()
  $('dialog').open ? drawDialog() : render(true)
  // On a phone the message is below the low sheet.
  if (notSaved && !$('dialog').open && phone.matches) sheet.set(true)
}
/** What belongs to one trip besides its places. */
const details = () => ({ leaveAt, tripArrival, tripWeather, tripSpeed, result, planned: kept.planned })
function setDetails(all = {}) {
  ({ leaveAt = '', tripArrival = null, tripWeather = null, tripSpeed = null, result = null } = all)
  kept.planned = !!all.planned
  picked = 0
}
/** The details of the trip before. A reload forgets them, as it does for this one. */
let detailsBefore = {}
const whole = trip => trip[0] && trip.at(-1)
/**
 * Every new trip begins here, with nothing of the one before, which stays on the first page. A trip that only was chosen, without stops and
 * never planned, does not push a better one out. The app has the same in Model.begin.
 */
function begin(trip) {
  const old = kept.trip
  if (whole(old) && JSON.stringify(old) !== JSON.stringify(trip) && (kept.planned || old.length > 2 || !kept.before)) { kept.before = old; detailsBefore = details() }
  kept.trip = trip
  setDetails()
  keep()
}
/** The trip before and this one change places. */
function openBefore() {
  const [trip, all] = [kept.before, detailsBefore]
  kept.before = whole(kept.trip) ? kept.trip : null
  detailsBefore = details()
  kept.trip = trip
  setDetails({ planned: true, ...all })
  keep()
  go('edit')
}
/** "Where to?": until a place is chosen the old trip stays as it is. */
const newTrip = () => go('search', kept.trip.length - 1, false, true)
/**
 * A new trip to [place]. A browser does not know where the car is, so it starts where the last one did: people at a desk mostly leave from
 * the same place. The way back to that place needs another start.
 */
function beginTo(place) {
  const start = kept.trip[0]
  begin([start && !(start.lat === place.lat && start.lon === place.lon) ? bare(start) : null, bare(place)])
}
const tripTo = place => { beginTo(place); go('edit') }
/** A place of another trip without what was wished for it there. */
const bare = ({ wish, ...place }) => place
/** A position from Google goes after 29 days. Then the user searches for it again. */
const goSaved = place => place.lat == null ? newTrip() : tripTo(place)
function openTrip(places) {
  begin(places.map(place => place?.lat == null ? null : place))
  go('edit')
}
const savedRow = (name, text, open, forget) => h('div', { class: 'saved-row' }, item(name, text, '', open), round('trash-2', `Forget ${text}`, forget))
const savedPage = () => ({
  title: 'Saved', side: true, content: saved.places.length || saved.trips.length ? [
    notSaved && message(notSaved),
    saved.trips.length > 0 && [h('h2', {}, 'Trips'), h('div', { class: 'list' }, saved.trips.map(({ name, value }) => savedRow('route', name, () => { closeDialog(); openTrip(value) }, () => changeSaved('trips', name))))],
    saved.places.length > 0 && [h('h2', {}, 'Places'), h('div', { class: 'list' }, saved.places.map(({ name, value }) => savedRow(savedIcon(name), name, () => { closeDialog(); goSaved(value) }, () => changeSaved('places', name))))],
  ] : [note('None yet', 'Press long on the map, or click it with the right button, to save a place. Tap Save under a plan to save the trip. Your server keeps them for every browser.'), planATrip()],
})
/** The way out of an empty page: a trip, which brings drives and things to save. */
const planATrip = () => [h('p', { style: 'height: 12px' }), button('primary', 'plan a trip', () => { closeDialog(); newTrip() }, icon('search'), 'Plan a trip')]

// ---- The panel, one function per view

const batterySlider = label => slider(label, kept.battery, {}, value => { kept.battery = value }, icon('battery-medium'))
/** A message in the panel, red when something is wrong. The first line of [text] shows, the rest is behind an info button, as in the app. */
const message = ({ title, text = '', again, info: quiet }) => {
  const [first, ...more] = text.split('\n')
  return h('div', { class: quiet ? 'message info' : 'message', role: quiet ? null : 'alert' }, icon(quiet ? 'info' : 'triangle-alert'),
    h('div', { class: 'grow' }, title && h('b', {}, title), first, again && button('secondary', 'again', again, 'Try again')), more.length > 0 && info(more.join(' ')))
}
/** An explanation behind an info button, as Info in the app. A screen reader gets the whole text on the button. */
const info = text => round('info', text, () => { $('info-text').textContent = text; $('info').showModal() }, 'round info')
/** A heading with its explanation behind an info button. */
const subhead = (title, more) => h('div', { class: 'row subhead' }, h('h2', { class: 'grow' }, title), info(more))
/** A few words, and the explanation behind an info button. */
const note = (text, more) => h('div', { class: 'row note' }, h('span', { class: 'grow' }, text), info(more))
const withLabel = (element, label) => { element.setAttribute('aria-label', label); return element }
const withClass = (element, name) => { element.classList.add(name); return element }
const optionsButton = () => round('sliders-horizontal', 'Plan options', () => openDialog(optionsPage))
const heading = text => h('h1', { tabindex: -1 }, text)
const vehicleCard = () => card(
  h('div', { class: 'row' }, icon('car'), h('span', { class: 'grow title car' }, [carName() ?? 'Choose your car', load()?.name.toLowerCase()].filter(Boolean).join(', ')), round('settings', 'Vehicle settings', () => openDialog(kept.car ? vehiclePage : carPage()))),
  batterySlider('Battery now'),
  fromCar && Math.round(fromCar.soc) !== kept.battery && (() => {
    // The phone sends its values every 30 minutes, so the value is often that old.
    const age = (Date.now() - fromCar.atMs) / 60000, ago = age < 1.5 ? 'just now' : `${minutes(age)} ago`
    return withLabel(button('secondary', 'battery from the car', () => { kept.battery = Math.round(fromCar.soc); keep(); render(true) }, icon('car'), `${percent(fromCar.soc)} · ${ago}`), `Use ${percent(fromCar.soc)}, read from the car ${ago}`)
  })())
/** The battery that a phone or another tool has sent in the last hour. */
let fromCar = null
async function askCar() {
  const last = await api('/telemetry/latest').catch(() => null)
  fromCar = last?.sample.soc != null && last.ageS < 3600 ? { soc: last.sample.soc, atMs: Date.now() - last.ageS * 1000 } : null
}
setInterval(async () => {
  await askCar()
  if ((view === 'home' || view === 'edit') && !planning && !$('dialog').open) render(true)
}, 5 * 60000)

const views = {
  home: () => {
    /** With "via Hamar" or "3 stops", so that nobody opens a trip with stops that he forgot. */
    const old = (key, trip, open) => {
      const stops = trip.slice(1, -1).filter(Boolean)
      return button('item', key, open, icon('history'), h('span', { class: 'grow' }, `${shortName(trip[0].label)} to ${shortName(trip.at(-1).label)}`,
        stops.length > 0 && h('span', { class: 'muted small', style: 'display: block' }, stops.length > 1 ? `${stops.length} stops` : `via ${shortName(stops[0].label)}`)), icon('chevron-right'))
    }
    return {
      wide: true,
      head: [button('field', 'where', newTrip, h('span', { class: 'mark', 'aria-hidden': 'true' }, markIcon()), 'Where to?'), optionsButton()],
      body: [problem && message(problem),
        (saved.places.length > 0 || saved.trips.length > 0) && h('div', { class: 'chips' },
          saved.trips.length > 0 && button('chip', 'saved trips', () => openDialog(savedPage), icon('route'), 'Saved trips'),
          saved.places.map(({ name, value }) => button('chip', `saved ${name}`, () => goSaved(value), icon(savedIcon(name)), name))),
        vehicleCard(), (whole(kept.trip) || kept.before) && h('div', { class: 'list' }, whole(kept.trip) && old('last trip', kept.trip, () => go('edit')), kept.before && old('trip before', kept.before, openBefore))],
    }
  },

  search: () => {
    const input = h('input', { value: '', maxlength: 200, placeholder: target === 0 ? 'Where do you start?' : 'Where to?', 'aria-label': target === 0 ? 'Search a start' : 'Search a place', enterkeyhint: 'search', autocomplete: 'off' })
    const list = h('div', {})
    const pick = found => { const place = { ...bare(found), ...(server?.sources === 'google' && !found.googleMs && { googleMs: Date.now() }) }; begins ? beginTo(place) : kept.trip[target] = place; kept.recent = [{ ...place }, ...kept.recent.filter(old => old.label !== place.label)].slice(0, 6); keep(); go('edit', 0, true) }
    const show = (places, name) => list.replaceChildren(h('div', { class: 'list' }, places.map(place => button('item', place.label, () => pick(place), icon(name),
      h('span', { class: 'grow' }, shortName(place.label), h('span', { class: 'muted small', style: 'display: block' }, place.label.split(', ').slice(1).join(', ')))))))
    const recent = () => kept.recent.length ? show(kept.recent, 'history') : list.replaceChildren(h('p', { class: 'note', style: 'text-align: center; padding: 16px' }, 'Your last places appear here.'))
    let timer, shown = '', found = []
    // Waits until the typing stops, because the search server is often a free one.
    const look = async () => {
      clearTimeout(timer)
      const text = input.value.trim()
      if (!text) { shown = ''; return recent() }
      if (text === shown) return
      shown = text
      found = []
      list.replaceChildren(h('p', { class: 'note', style: 'text-align: center; padding: 16px' }, 'Searching…'))
      try {
        const places = (await api('/destinations/search', { text })).filter(place => place.label).map(place => place.placeId ? { ...place, googleMs: Date.now() } : place)
        if (shown !== text) return
        found = places
        if (found.length) show(found, 'map-pin')
        else list.replaceChildren(message({ info: true, text: `No place found for "${text}".` }))
        say(found.length ? `${count(found.length, 'place')} found` : 'No place found')
      } catch (error) {
        if (shown !== text) return
        shown = ''
        list.replaceChildren(message({ title: 'The search failed', text: error.message, again: look }))
      }
    }
    input.addEventListener('input', () => { clearTimeout(timer); timer = setTimeout(look, input.value.trim().length > 2 || !input.value ? 700 : 2000) })
    input.addEventListener('keydown', event => { if (event.key === 'Enter') found.length && input.value.trim() === shown ? pick(found[0]) : look() })
    recent()
    return { wide: true, full: true, focus: input, head: [h('div', { class: 'field' }, icon('search'), input), round('x', 'Close the search', back)], body: [list] }
  },

  edit: () => {
    const last = kept.trip.length - 1
    const rows = kept.trip.map((place, i) => {
      const special = i === 0 && (leaveAt || kept.battery !== 90) || i === last && arriveBy() || Object.keys(place?.wish ?? {}).length > 0
      return h('div', { class: 'stop-row' },
        h('span', { class: 'grip', 'aria-hidden': 'true', onpointerdown: event => drag(event, i) }, icon('grip-horizontal')),
        button('item', `place ${i}`, () => go('search', i), icon(place?.charger ? 'zap' : i === 0 ? 'navigation' : i === last ? 'flag' : 'map-pin'),
          h('span', { class: place ? 'grow one-line' : 'grow one-line muted' }, place?.label ?? (i === 0 ? 'Choose a start' : 'Choose a place'))),
        round('ellipsis-vertical', `More for ${i === 0 ? 'the start' : i === last ? 'the destination' : `stop ${i}`}`, () => openDialog(placePage(i)), special ? 'round dot' : 'round'))
    })
    const body = h('div', {}, problem && message(problem), h('div', { class: 'list', id: 'trip' }, rows),
      h('div', { class: 'row', style: 'justify-content: space-between; flex-wrap: wrap; gap: 0; margin: -6px 0 6px' },
        last < 26 && button('plain', 'add', () => { kept.trip.splice(last, 0, null); go('search', last) }, icon('plus'), 'Add stop'),
        button('plain', 'swap', () => { kept.trip.reverse(); keep(); render(); drawMap() }, icon('arrow-up-down'), 'Reverse')),
      road && road.asked === roadWish() && h('div', { style: 'margin: -8px 0 8px' }, note(`${minutes(road.minutes)} · ${km(road.distanceM)}`, `Without charging. ${phone.matches ? 'Press long on the map to add a place.' : 'Pull the road on the map to go another way.'}`)),
      vehicleCard())
    body.inert = !!planning
    return {
      low: 390 + 49 * kept.trip.length, title: 'Your trip', head: [round('arrow-left', 'Back', back), heading('Your trip'), optionsButton()], body: [body],
      foot: planning
        ? [h('div', { class: 'row' }, h('b', { class: 'grow' }, 'Planning'), h('span', { id: 'passed', class: 'muted', 'aria-hidden': 'true' })),
          h('div', { class: 'busy' }), h('p', { id: 'waits', class: 'note', role: 'status', style: 'margin: -4px 0 12px' }, 'A new long trip can take over a minute.'), button('secondary', 'plan', () => planning.abort(), icon('x'), 'Cancel')]
        : [button('primary', 'plan', plan, 'Plan')],
    }
  },

  plan: () => {
    const { plans, plan } = result, { stops, estimated } = plans[picked], times = schedule(plans[picked]), note = (guessed(plans[picked], picked) ? plan : plans[picked]).note
    const select = i => { if (i !== picked) { picked = i; render(true); drawMap() } }
    const cards = h('div', { class: 'plans', role: 'group', 'aria-label': 'Plans' }, plans.map((one, i) => {
      const box = card(h('div', { class: 'row' }, h('span', { class: 'grow title' }, total(one, i)),
        h('span', { class: i || plan.status === 'ok' ? 'badge' : 'badge fails' }, i ? tag(one) ?? 'Estimate' : plan.status === 'ok' ? 'Best plan' : 'Does not work')),
      h('div', { class: 'facts' }, fact('car', minutes(one.totals.driveMinutes - ferryMinutes(one)), 'Driving'), ferryMinutes(one) > 0 && fact('ship', minutes(ferryMinutes(one)), 'Ferry'), fact('battery-charging', minutes(one.totals.chargeMinutes), 'Charging'),
        fact('route', km(one.totals.distanceM - sum(ferriesOf(one), ferry => ferry.distanceM)), 'Distance'), fact('plug-zap', count(one.stops.filter(stop => stop.charger).length, 'charge stop'), ''),
        one.totals.energyWh > 0 && fact('zap', `${Math.round(one.totals.energyWh / 1000)} kWh`, 'Energy')),
      // Brighter than the numbers above, because they are not those of a drive today.
      triedWeather() && h('div', { class: 'row tried' }, icon('cloud-sun'), h('span', { class: 'hidden' }, 'Weather'), triedWeather()))
      if (i !== picked) box.classList.add('phone')
      return box
    }))
    let settle
    cards.addEventListener('scroll', () => { clearTimeout(settle); settle = setTimeout(() => { if (phone.matches && cards.clientWidth) select(Math.min(plans.length - 1, Math.round(cards.scrollLeft / (cards.clientWidth + 12)))) }, 120) })
    const list = h('div', { class: 'stops' }, stops.flatMap((stop, i) => [
      i > 0 && drive(stop, times[i - 1].leave),
      stopCard(stop, i, times[i], stops.length),
      stop.stayHint && i < stops.length - 1 && button('chip row hint-chip', `hint ${i}`, () => takeHint(i, stop.stayHint), icon('zap'), hintWords(stop.stayHint))]).filter(Boolean))
    return {
      // The bar with Use comes on top of it, or it would cover the arrows.
      low: (plans.length > 1 ? 276 : 206) + (guessed(plans[picked], picked) && !changed() ? 74 : 0),
      title: 'Plan', head: [round('arrow-left', 'Back to the trip', back), heading(shortName(stops.at(-1).name)), optionsButton()],
      body: [
        leaveLine(),
        plans.length > 1 && h('div', { class: 'chips desk', role: 'group', 'aria-label': 'Plans' }, plans.map((one, i) => {
          const chip = button('chip', `plan ${i}`, () => select(i), i && tag(one) ? `${total(one, i)}, ${tag(one)[0].toLowerCase()}${tag(one).slice(1)}` : total(one, i))
          chip.setAttribute('aria-pressed', i === picked)
          return chip
        })),
        cards,
        plans.length > 1 && h('div', { class: 'row phone', style: 'justify-content: space-between; margin-top: 8px' },
          round('chevron-left', 'Previous plan', () => select((picked + plans.length - 1) % plans.length), 'round'),
          h('div', { class: 'dots', 'aria-hidden': 'true' }, plans.map((_, i) => h('i', { class: i === picked ? 'on' : '' }))),
          round('chevron-right', 'Next plan', () => select((picked + 1) % plans.length), 'round')),
        picked > 0 && differences(plan.stops, stops),
        !changed() && !picked && plan.slower && h('div', { class: 'list', style: 'margin-top: 12px' }, button('item', 'slower', () => { tripSpeed = { goal: goal(), kmh: plan.slower.maxSpeedKmh }; planAgain() }, icon('turtle'),
          h('span', { class: 'grow' }, `Max ${plan.slower.maxSpeedKmh} km/h, ${minutes(plan.slower.savedMinutes)} faster`, h('span', { class: 'muted small', style: 'display: block' }, `${minutes(plan.slower.totalMinutes)} · ${count(plan.slower.chargeStops, 'charge stop')}`)), icon('chevron-right'))),
        !changed() && tripKmh() && h('div', { class: 'list', style: 'margin-top: 12px' }, button('item', 'no limit', () => { tripSpeed = null; planAgain() }, icon('turtle'),
          h('span', { class: 'grow' }, `Max ${tripKmh()} km/h on this trip`), icon('x'))),
        h('div', { class: 'chips', style: 'margin-top: 12px' }, button('chip', 'chargers along', openAlong, 'Chargers on the way'), button('chip', 'share', () => openDialog(sharePage), 'Share'),
          pressed(button('chip', 'save trip', () => changeSaved('trips', tripName(), tripSaved() ? null : kept.trip), icon('bookmark'), 'Save'), tripSaved())),
        notSaved && message(notSaved),
        plan.status !== 'ok' && message({ title: 'This trip does not work', text: plan.reason + '.' }),
        note && message({ info: true, text: note + '.' }),
        picked > 0 ? guessed(plans[picked], picked) && message({ info: true, text: '~ Estimate\nUse checks its road, time and battery.' })
          : estimated && message({ info: true, text: '~ Estimate\nThe road to the chargers was not checked.' }),
        list, phone.matches && h('div', {}, h('h2', {}, 'Battery along the way'), chart(), h('h2', {}, 'All numbers'), table()),
        credits(plan.sources),
      ],
      foot: changed() ? [button('primary', 'plan', planAgain, 'Plan again')] : guessed(plans[picked], picked) ? [button('primary', 'use', useShown, 'Use')] : [],
    }
  },

  stop: () => {
    const { stops } = result.plans[picked], stop = stops[chosenStop], { charger } = stop, time = schedule(result.plans[picked])[chosenStop]
    const at = placeOf(chosenStop), inner = chosenStop > 0 && chosenStop < stops.length - 1
    // A place of the user where the car charges nearby is still that place.
    const own = near(stop) ? null : charger
    const line = (name, value) => value != null && h('div', {}, h('dt', {}, name), h('dd', {}, value))
    return {
      low: 410, title: stop.name, head: [h('span'), heading(own?.network ?? shortName(stop.name)), round('x', 'Close this stop', back)],
      body: [
        h('p', { class: 'title' }, stop.name),
        charger && h('p', { class: 'row', style: 'margin-top: 6px' }, h('span', { class: 'power row', style: 'gap: 4px' }, icon('zap'), kilowatts(charger)), h('span', { class: 'muted' }, [{ CCS2: 'CCS', CHADEMO: 'CHAdeMO', TYPE2: 'Type 2' }[charger.plug], plugsOf(charger)].filter(Boolean).join(' · '))),
        near(stop) && h('div', { class: 'facts small' }, fact('footprints', `${stop.walkM} m · ${charger.network ?? charger.name}`, 'Walk')),
        charger && nearFacts(charger),
        !stop.validStep && h('div', { style: 'margin-top: 12px' }, message({ text: 'Battery too low here.\nThe battery does not reach this stop with enough left.' })),
        h('dl', { class: 'grid' },
          line('Arrive', stop.arrivalPercent != null ? `${percent(stop.arrivalPercent)}, ${day(time.arrive)}` : null),
          line('Leave', stop.departurePercent != null ? `${percent(stop.departurePercent)}, ${day(time.leave)}` : null),
          line('Charging', charger ? chargeTime(stop) : null),
          line('From the start', km(stops.slice(0, chosenStop + 1).reduce((sum, one) => sum + one.distanceM, 0)))),
        inner && stop.stayHint && h('div', { class: 'list', style: 'margin-top: 16px' }, item('zap', hintWords(stop.stayHint), `About ${minutes(stop.stayHint.minutes)} faster`, () => takeHint(chosenStop, stop.stayHint))),
        inner && wishControls(kept.trip[at]?.wish ?? {}, !!own, { ...stop, leave: time.leave }, change => wishFor(chosenStop, change), () => render(true),
          () => openChargers('Chargers nearby', encode([[stop.lat, stop.lon]]), 10000, one => { kept.trip.splice((at < 0 ? slot(chosenStop) : at) + 1, 0, asPlace(one)); keep(); back() }, 0)),
        inner && own && h('div', { class: 'list', style: 'margin-top: 16px' },
          item('replace', 'Use another charger here', '', () => openReplace(chosenStop)),
          item('ban', 'Never use this charger', '', () => exclude(own)),
          at > 0 && item('trash-2', 'Take it out of the trip', '', () => { kept.trip.splice(at, 1); keep(); back() })),
        charger?.network && [h('h2', {}, `${charger.network} in your plans`), networkSwitch(charger.network, () => render(true))],
        charger && credits([charger.attribution, charger.near?.length && NEAR_CREDIT]),
      ],
      foot: changed() ? [button('primary', 'plan', planAgain, 'Plan again')] : [],
    }
  },
}
const markIcon = () => drawing('svg', { viewBox: '0 0 28 28', fill: 'none', stroke: 'currentColor', 'stroke-width': 3.5, 'stroke-linecap': 'round', 'stroke-linejoin': 'round' }, drawing('path', { d: 'M8 7l6 8 6-8M14 15v7' }))
const fact = (name, text, label) => h('span', {}, icon(name), label && h('span', { class: 'hidden' }, label), text)

/** The way to a stop, with each ferry as a step of its own. */
function drive(stop, left) {
  const leg = (time, metres) => h('div', { class: stop.validStep ? 'leg' : 'leg fails' }, `${minutes(time)} · ${km(metres)}${stop.validStep ? '' : ' · the battery does not reach'}`)
  const steps = []
  let time = 0, metres = 0
  for (const ferry of stop.ferries) {
    steps.push(leg(ferry.afterMinutes - time, ferry.afterM - metres), card(
      h('div', { class: 'row' }, icon('ship'), h('span', { class: 'grow name', style: 'margin: 0' }, ferry.name ?? 'Ferry'), h('span', { class: 'muted' }, day(left + ferry.afterMinutes * 60000))),
      h('div', { class: 'muted small' }, `${ferry.boardingMinutes ? `${minutes(ferry.boardingMinutes)} for boarding, ` : ''}${minutes(ferry.crossingMinutes)} at sea`),
      h('div', { class: 'row battery' }, icon('battery-medium'), h('b', {}, percent(ferry.batteryPercent)), h('span', { class: 'muted' }, 'stays the same on board')),
      h('div', { class: 'small' }, 'The timetable is not known. Check the departure.')))
    time = ferry.afterMinutes + ferry.boardingMinutes + ferry.crossingMinutes
    metres = ferry.afterM + ferry.distanceM
  }
  return h('div', {}, ...steps, leg(stop.driveMinutes - time, stop.distanceM - metres))
}

function stopCard(stop, i, time, length) {
  const { charger } = stop, open = () => { chosenStop = i; go('stop') }
  if (!charger || near(stop)) {
    const stay = stop.stayMinutes ?? stop.waitMinutes ?? 0, wish = kept.trip[placeOf(i)]?.wish ?? {}, how = staying(wish)
    const free = !charger && i > 0 && i < length - 1 && how !== 'never', hint = free && stop.chargersNear?.length, ended = charger && endedBy(stop, wish)
    return button(stop.validStep ? 'card stop' : 'card stop fails', `stop ${i}`, open,
      h('div', { class: 'row' }, icon(i === 0 ? 'navigation' : i === length - 1 ? 'flag' : 'map-pin'), h('span', { class: 'grow name', style: 'margin: 0' }, shortName(stop.name)), h('span', { class: 'muted' }, day(i ? time.arrive : time.leave))),
      (!charger || stay >= 1) && h('div', { class: 'row battery' }, !charger && icon('battery-medium'), !charger && h('b', {}, percent(stop.arrivalPercent ?? stop.departurePercent)),
        stay >= 1 && h('span', { class: 'muted row', style: 'gap: 6px' }, icon('clock'), `stay ${minutes(stay)}`),
        hint ? h('span', { class: 'hint' }, icon('zap'), hint, h('span', { class: 'hidden' }, ` chargers near. ${stay >= 1 ? 'The car does not charge' : 'Choose a stay'}`))
          : free && (stay >= 20 || how === 'always') && h('span', { class: 'hint' }, icon('zap'), 'No charger near')),
      // Light on the card, because a charge in the middle of a stay is easy to miss.
      charger && h('div', { class: 'charges' }, h('div', { class: 'row' }, icon('battery-charging'), h('b', {}, charged(stop)), ended && h('span', {}, ended)), nearCharge(charger, stop.walkM)))
  }
  return button(stop.validStep ? 'card stop' : 'card stop fails', `stop ${i}`, open,
    h('div', { class: 'row' }, h('span', { class: 'power row', style: 'gap: 4px' }, icon('zap'), kilowatts(charger)), h('span', { class: 'grow muted small' }, plugsOf(charger)), h('span', { class: 'muted' }, day(time.arrive))),
    h('div', { class: 'name' }, charger.network ?? stop.name),
    charger.network && charger.network !== stop.name && h('div', { class: 'muted small' }, stop.name),
    h('div', { class: 'row battery' }, icon('battery-charging'), h('b', {}, charged(stop)), h('span', { class: 'muted' }, chargeTime(stop))))
}

/** When the car arrives and leaves. The extra time of a charge stop is what the total has more than driving and charging. */
function schedule({ stops, totals }) {
  // During a stay the car is parked anyway.
  const extra = (totals.totalMinutes - totals.driveMinutes - totals.chargeMinutes - sum(stops, stop => stop.waitMinutes ?? 0)) / (stops.filter(stop => stop.charger && !near(stop)).length || 1)
  let time = result.start
  return stops.map(stop => {
    const arrive = time += stop.driveMinutes * 60000
    if (stop.charger) time += (stop.chargeMinutes + (near(stop) ? 0 : extra)) * 60000
    time += (stop.waitMinutes ?? 0) * 60000
    return { arrive, leave: time }
  })
}

function chart() {
  const { stops } = result.plans[picked]
  let passed = 0
  // An alternative has no battery line, so this one is straight between its stops.
  const line = picked ? stops.flatMap(stop => { passed += stop.distanceM; return [stop.arrivalPercent, stop.departurePercent].filter(p => p != null).map(p => ({ distanceM: passed, percent: p })) }) : result.plan.battery
  return batteryChart(line, JSON.parse(result.asked).preferences.minArrivalChargerPercent)
}
/** [floor] is a red dashed line, [planned] a dashed line of what a plan expected. */
function batteryChart(line, floor, planned) {
  // Large text needs more room for the numbers, and fewer of them below.
  const big = parseFloat(getComputedStyle(document.body).fontSize) / 16
  const width = phone.matches ? 380 : Math.max(420, innerWidth - 570), height = 170 * big, left = 40 * big, bottom = 24 * big, top = 8 * big, right = 8, end = line.at(-1).distanceM || 1
  const x = m => left + m / end * (width - left - right), y = p => height - bottom - p / 100 * (height - bottom - top)
  const points = line.map(p => `${x(p.distanceM).toFixed(1)},${y(p.percent).toFixed(1)}`).join(' ')
  const label = `Battery from ${percent(line[0].percent)} to ${percent(line.at(-1).percent)}, lowest ${percent(Math.min(...line.map(p => p.percent)))}`
  const svg = drawing('svg', { class: 'chart', viewBox: `0 0 ${width} ${height}`, role: 'img', 'aria-label': label })
  for (const p of [0, 25, 50, 75, 100]) svg.append(drawing('line', { class: 'rule', x1: left, x2: width - right, y1: y(p), y2: y(p) }), drawing('text', { x: left - 6, y: y(p) + 4 * big, 'text-anchor': 'end' }, p + '%'))
  if (floor != null) svg.append(drawing('line', { class: 'floor', x1: left, x2: width - right, y1: y(floor), y2: y(floor) }))
  for (const part of big > 1.4 ? [0, .5, 1] : [0, .25, .5, .75, 1]) svg.append(drawing('text', { x: x(end * part), y: height - 6, 'text-anchor': part === 1 ? 'end' : part ? 'middle' : 'start' }, `${Math.round(end * part / 1000)} km`))
  svg.append(drawing('polygon', { class: 'under', points: `${x(0)},${y(0)} ${points} ${x(end)},${y(0)}` }), drawing('polyline', { class: 'curve', points }))
  if (planned) svg.append(drawing('polyline', { class: 'planned', points: planned.map(p => `${x(p.distanceM).toFixed(1)},${y(p.percent).toFixed(1)}`).join(' ') }))
  return svg
}

function table() {
  const one = result.plans[picked], times = schedule(one), { totals } = one
  const cells = (tag, values) => h('tr', {}, values.map((value, i) => h(i ? tag : 'th', { scope: i ? (tag === 'th' ? 'col' : null) : tag === 'th' ? 'col' : 'row' }, value ?? '')))
  return h('div', { class: 'scroll', tabindex: 0, role: 'region', 'aria-label': 'All numbers' }, h('table', {},
    h('thead', {}, cells('th', ['Stop', 'Arrive', 'Leave', 'Charging', 'Next leg', 'Driving', 'Arrival', 'Departure'])),
    h('tbody', {}, one.stops.map((stop, i) => cells('td', [
      shortName(stop.name), stop.arrivalPercent != null ? percent(stop.arrivalPercent) : '', stop.departurePercent != null ? percent(stop.departurePercent) : '', stop.charger ? chargeTime(stop) : '',
      one.stops[i + 1] ? km(one.stops[i + 1].distanceM) : '', one.stops[i + 1] ? minutes(one.stops[i + 1].driveMinutes) : '', i ? day(times[i].arrive) : '', i < one.stops.length - 1 ? day(times[i].leave) : '']))),
    h('tfoot', {}, cells('td', ['Total', '', '', minutes(totals.chargeMinutes), km(totals.distanceM), minutes(totals.driveMinutes), minutes(totals.totalMinutes), '']))))
}

// ---- Drawing the page

/** [stay] keeps the scroll position, for a change inside the same view. */
function render(stay) {
  const key = document.activeElement?.dataset?.key, scroll = stay ? $('body').scrollTop : 0
  const { head, body, foot = [], wide, low, full, focus } = views[view]()
  $('head').className = wide ? 'wide' : ''
  $('head').replaceChildren(...head)
  $('body').replaceChildren(...body.flat().filter(Boolean))
  $('foot').replaceChildren(...foot)
  $('panel').dataset.view = view
  sheet.low = low
  sheet.set(full ? true : sheet.high)
  $('body').scrollTop = scroll
  const cards = document.querySelector('.plans')
  if (cards && phone.matches) cards.scrollLeft = picked * (cards.clientWidth + 12)
  const showMore = (view === 'plan' || view === 'stop') && moreOpen && !phone.matches
  $('more').hidden = !showMore
  if (showMore) $('more').replaceChildren(h('div', { class: 'row', style: 'margin-bottom: 8px' }, h('span', { class: 'grow title' }, 'Battery and table'), round('x', 'Close battery and table', () => { moreOpen = false; render(true); drawMap() })), chart(), h('div', { style: 'height: 8px' }), table())
  const planned = view === 'plan' || view === 'stop'
  $('tools').replaceChildren(round('menu', 'Settings', openSettings),
    ...(planned || view === 'edit' ? [round('maximize', 'Show the whole trip', () => { if (view === 'stop') bounds = L.latLngBounds(decode(result.plan.polyline)); fit() })] : []),
    ...(planned && !phone.matches ? [round('chart-spline', 'Battery and table', () => { moreOpen = !moreOpen; render(true); drawMap() })] : []))
  if (key) document.querySelector(`[data-key="${CSS.escape(key)}"]`)?.focus({ preventScroll: true })
  return focus
}

/** Moves to another view. Every step is in the browser history, so the back gesture of a phone works. */
function go(next, i, replace, fresh = false) {
  view = next
  begins = fresh
  if (i != null) target = i
  history[replace ? 'replaceState' : 'pushState']({ view, target, chosenStop, begins }, '')
  enter()
}
const back = () => history.back()
addEventListener('popstate', event => {
  const { state } = event
  if ($('dialog').open) closeDialog()
  if (view === 'edit') planning?.abort()
  view = state?.view ?? 'home'
  if ((view === 'plan' || view === 'stop') && !result) view = 'edit'
  target = state?.target ?? 1
  begins = !!state?.begins
  chosenStop = state?.chosenStop ?? 0
  enter()
})
function enter() {
  // Without a choice, an added stop goes away again.
  if (view !== 'search') kept.trip = kept.trip.filter((place, i, all) => place || i === 0 || i === all.length - 1)
  target = Math.min(target, kept.trip.length - 1)
  if (view !== 'edit' && view !== 'search') problem = null
  sheet.high = false
  const focus = render()
  ;(focus ?? $('head').querySelector('h1'))?.focus()
  drawMap()
}
// A dialog that leaves the map free does not close with Escape by itself.
// One Escape does one thing: it closes that list, or it goes back.
addEventListener('keydown', event => {
  if (event.key !== 'Escape') return
  if ($('dialog').open && !$('dialog').matches(':modal')) closeDialog()
  else if (!$('dialog').open && !$('info').open && !planning && view !== 'home') back()
})
$('info').addEventListener('click', event => { if (event.target === $('info')) $('info').close() })

/** The sheet of the phone: low, high, or as tall as its content when [low] is not set. */
const sheet = {
  low: null, high: false,
  top: () => innerHeight - 56,
  set(high) {
    sheet.high = !!high
    const height = high ? sheet.top() : sheet.low && Math.min(sheet.low, innerHeight * .6)
    $('panel').style.setProperty('--sheet', height ? height + 'px' : 'auto')
    $('handle').setAttribute('aria-expanded', sheet.high)
  },
  height: () => sheet.high ? sheet.top() : sheet.low ? Math.min(sheet.low, innerHeight * .6) : $('panel').offsetHeight,
  drag(event) {
    if (!phone.matches || event.button) return
    const from = event.clientY, before = $('panel').offsetHeight, panel = $('panel'), at = event.currentTarget
    let now = before
    at.setPointerCapture(event.pointerId)
    const move = e => { now = Math.max(120, Math.min(sheet.top(), before + from - e.clientY)); panel.classList.add('dragging'); panel.style.setProperty('--sheet', now + 'px') }
    const end = () => {
      at.removeEventListener('pointermove', move)
      panel.classList.remove('dragging')
      const moved = now - before
      if (Math.abs(moved) > 8) sheet.set(Math.abs(moved) > 50 ? moved > 0 : sheet.high)
      else if (at === $('handle')) sheet.set(!sheet.high)
    }
    at.addEventListener('pointermove', move)
    at.addEventListener('pointerup', end, { once: true })
    at.addEventListener('pointercancel', end, { once: true })
  },
}
$('handle').addEventListener('pointerdown', event => sheet.drag(event))
$('handle').addEventListener('click', event => { if (!event.detail) sheet.set(!sheet.high) }) // the keyboard
$('head').addEventListener('pointerdown', event => { if (event.target.tagName === 'H1') sheet.drag({ ...pick(event), currentTarget: event.target }) })
const pick = ({ clientY, pointerId, button }) => ({ clientY, pointerId, button })

/** Moves a place of the trip up or down by its grip. */
function drag(event, from) {
  event.preventDefault()
  const rows = [...$('trip').children], row = rows[from], start = event.clientY, height = row.offsetHeight
  let to = from
  row.classList.add('moving')
  const move = e => {
    to = Math.max(0, Math.min(rows.length - 1, from + Math.round((e.clientY - start) / height)))
    rows.forEach((other, i) => { other.style.transform = i === from ? `translateY(${e.clientY - start}px)` : i > from && i <= to ? `translateY(${-height}px)` : i < from && i >= to ? `translateY(${height}px)` : '' })
  }
  const end = () => { removeEventListener('pointermove', move); kept.trip.splice(to, 0, ...kept.trip.splice(from, 1)); keep(); render(true); drawMap() }
  addEventListener('pointermove', move)
  addEventListener('pointerup', end, { once: true })
}

// ---- Map

const map = L.map('map', { zoomControl: false }).setView([62, 10], 5)
map.attributionControl.setPrefix('<a href="https://leafletjs.com">Leaflet</a>')
L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
  maxZoom: 19, attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors, <a href="https://www.openstreetmap.org/fixthemap">report a mistake</a>',
}).addTo(map)
const layer = L.layerGroup().addTo(map)
// The rules of OpenStreetMap: the credit may fold after five seconds when an (i) on the map still tells it, as in the app.
const creditButton = L.control({ position: 'bottomright' })
creditButton.onAdd = () => {
  const one = round('info', 'Map data', () => foldCredit(!map.attributionControl.getContainer().hidden), 'round credit leaflet-control')
  L.DomEvent.disableClickPropagation(one)
  return one
}
creditButton.addTo(map)
function foldCredit(fold) {
  map.attributionControl.getContainer().hidden = fold
  creditButton.getContainer().setAttribute('aria-expanded', !fold)
}
foldCredit(false)
setTimeout(() => foldCredit(true), 5000)
// Leaflet makes this from the right button and from a long press.
map.on('contextmenu', ({ latlng }) => openSpot(latlng.lat, latlng.wrap().lng))
let bounds = null

function decode(line) {
  const points = []
  let i = 0, lat = 0, lon = 0
  const next = () => {
    let value = 0, shift = 0, byte
    do { byte = line.charCodeAt(i++) - 63; value |= (byte & 31) << shift; shift += 5 } while (byte >= 32)
    return value & 1 ? ~(value >> 1) : value >> 1
  }
  while (i < line.length) points.push([(lat += next()) / 1e5, (lon += next()) / 1e5])
  return points
}

/** The part of the road between two distances. */
/** How far along the line each stop is, in metres of the plan as [part] counts them. The place next to the stop counts, because the way in is often the way out too. */
function cuts(points, stops, turns) {
  const at = [0]
  points.forEach((point, i) => { if (i) at.push(at[i - 1] + map.distance(points[i - 1], point)) })
  // The plan knows it best, with one arrival for each stop.
  const arrivals = turns.filter(turn => turn.type === 'arrive').map(turn => turn.lineM), whole = turns.at(-1)?.lineM
  if (arrivals.length === stops.length - 1) return [0, ...arrivals.slice(0, -1).map(metres => metres * at.at(-1) / whole), Infinity]
  let planned = 0, last = 0
  return stops.map((stop, i) => {
    planned += stop.distanceM
    if (!i || i === stops.length - 1) return i ? Infinity : 0
    let best = [Infinity, planned]
    points.forEach((point, k) => { if (at[k] >= last && Math.abs(at[k] - planned) < 1000 + planned * .005) { const away = map.distance(point, [stop.lat, stop.lon]); if (away < best[0]) best = [away, at[k]] } })
    return last = best[1]
  })
}
function part(points, from, to) {
  let passed = 0
  return points.filter((point, i) => { if (i) passed += map.distance(points[i - 1], point); return passed >= from && passed <= to })
}

// ---- The road before there is a plan, and pulling it

let road = null, roadTimer = 0 // { asked, line, distanceM, minutes }
/** What to ask for the road of the trip. Null when a place is missing, or when a road costs money. */
function roadWish() {
  if (!server || server.sources === 'google' || !kept.trip.every(Boolean)) return null
  return JSON.stringify({ places: kept.trip.map(({ lat, lon }) => ({ lat, lon })), avoidFerries: kept.settings.avoidFerries })
}
/** Quiet: without it the map only has no line. */
function loadRoad() {
  clearTimeout(roadTimer)
  const wish = roadWish()
  if (view !== 'edit' || planning || !wish || road?.asked === wish) return
  roadTimer = setTimeout(async () => {
    const reply = await api('/road', JSON.parse(wish)).catch(() => null)
    if (!reply || roadWish() !== wish) return
    road = { asked: wish, line: decode(reply.polyline), distanceM: reply.distanceM, minutes: reply.minutes }
    if (view === 'edit') { render(true); drawMap() }
  }, 600)
}
/** The place in the trip for a stop out of the road at [from]: before the first one that lies further along [line]. */
function gap(line, from) {
  let passed = 0
  const sums = line.map((point, i) => i ? passed += map.distance(line[i - 1], point) : 0)
  const along = at => sums[line.reduce((best, point, i) => { const away = map.distance(point, at); return away < best[0] ? [away, i] : best }, [Infinity, 0])[1]]
  const grabbed = along(from), later = kept.trip.findIndex((place, i) => i > 0 && i < kept.trip.length - 1 && place && along([place.lat, place.lon]) > grabbed)
  return later < 0 ? kept.trip.length - 1 : later
}
/** A wide line that nobody sees over the road, to take it with the mouse. A finger adds a place with a long press. */
function grip(line) {
  const wide = L.polyline(line, { weight: 22, opacity: 0, className: 'grip-road' }).addTo(layer)
  wide.on('mousedown', event => {
    if (event.originalEvent.button) return
    L.DomEvent.stop(event)
    map.dragging.disable()
    const dot = L.circleMarker(event.latlng, { radius: 9, weight: 3, color: '#fff', fillColor: getComputedStyle(document.documentElement).getPropertyValue('--accent').trim(), fillOpacity: 1, interactive: false }).addTo(layer)
    const from = event.latlng, start = event.containerPoint
    const move = ({ latlng }) => dot.setLatLng(latlng)
    map.on('mousemove', move)
    // On the window, because the button can come up outside the map.
    addEventListener('mouseup', up => {
      map.off('mousemove', move)
      map.dragging.enable()
      const to = dot.getLatLng()
      dot.remove()
      if (map.latLngToContainerPoint(to).distanceTo(start) < 8) return
      const { lat, lng: lon } = to.wrap(), place = { label: `Via ${lat.toFixed(3)} ${lon.toFixed(3)}`, lat, lon }
      kept.trip.splice(gap(line, [from.lat, from.lng]), 0, place)
      keep()
      view === 'edit' ? (render(true), drawMap()) : go('edit')
      api('/places/at', { lat, lon }).then(found => { place.label = `Via ${found.label}`; keep(); if (view === 'edit') { render(true); drawMap() } }).catch(() => { /* without a name the position stays */ })
    }, { once: true })
  })
}

/** Quiet: the road of the estimate on the screen, once for each, and only for one that the user stays with. Its time and battery stay estimates. */
function loadWay() {
  clearTimeout(wayTimer)
  const one = result.plans[picked], { plan } = result, ferry = stops => stops.some(stop => stop.ferries.length)
  if (!guessed(one, picked) || one.polyline || one.asked || planning || !server || server.sources === 'google') return
  wayTimer = setTimeout(async () => {
    if (view !== 'plan' || result.plans[picked] !== one) return
    if (document.hidden) return document.addEventListener('visibilitychange', () => { if (result?.plans[picked] === one) loadWay() }, { once: true })
    one.asked = true
    const reply = await api('/road', { places: one.stops.map(({ lat, lon }) => ({ lat, lon })), avoidFerries: kept.settings.avoidFerries || !ferry(one.stops) && ferry(plan.stops) }).catch(() => null)
    // This call cannot name a long ferry, so the road can be the one around the sea.
    if (!reply || ferry(one.stops) && Math.abs(reply.distanceM / one.totals.distanceM - 1) > .1) return
    one.polyline = reply.polyline
    if (view === 'plan' && result?.plans.includes(one)) drawMap()
  }, 600)
}
let wayTimer

/** The other plans: their road when a source checked it, and a label where it covers no other pin. */
function otherPlans(stops, line, pin) {
  const taken = stops.map(({ lat, lon }) => [lat, lon]), away = (a, b) => [map.distance([a[0], 0], [b[0], 0]), map.distance([a[0], a[1]], [a[0], b[1]])]
  const whole = Math.max(...taken.flatMap(a => taken.flatMap(b => away(a, b)))), now = result.plans[picked].totals.totalMinutes
  const colour = getComputedStyle(document.documentElement).getPropertyValue('--accent').trim()
  result.plans.forEach((one, i) => {
    if (i === picked) return
    const road = one.polyline && one.polyline !== result.plans[picked].polyline ? decode(one.polyline) : null
    const choose = () => { picked = i; render(true); drawMap() }
    if (road) {
      line(road, colour, { opacity: .4 }).bringToBack()
      // Wide enough for a finger, and nobody sees it.
      line(road, colour, { opacity: 0, weight: 22, interactive: true, className: 'other-road' }).on('click', event => { L.DomEvent.stop(event); choose() })
    }
    const spots = [...one.stops.filter(stop => stop.charger).map(({ lat, lon }) => [lat, lon]), ...(road ? [1, 2, 3].map(n => road[Math.floor(road.length * n / 4)]) : [])]
    const place = spots.find(spot => taken.every(other => { const [up, side] = away(spot, other); return up >= whole / 9 || side >= whole / 4 }))
    if (!place) return
    taken.push(place)
    const more = Math.round(one.totals.totalMinutes - now)
    pin({ lat: place[0], lon: place[1], name: 'Another plan' }, 'split', more ? `${more > 0 ? '+' : '-'}${minutes(Math.abs(more))}` : 'Same time', 'other', i, choose)
  })
}

function drawMap() {
  layer.clearLayers()
  const style = getComputedStyle(document.documentElement), colour = name => style.getPropertyValue(name).trim()
  const pin = (place, name, text, className, i, open) => {
    const label = h('span', { class: `pin ${className}` }, icon(name), text)
    const marker = L.marker([place.lat, place.lon], { icon: L.divIcon({ html: label, className: '', iconSize: [0, 0] }), title: shortName(place.name ?? place.label), alt: `${shortName(place.name ?? place.label)} ${text}`, zIndexOffset: className.includes('chosen') ? 1000 : i, keyboard: !!open, interactive: !!open })
    if (open) marker.on('click', open)
    marker.addTo(layer)
  }
  if ((view === 'plan' || view === 'stop') && result) {
    const { stops } = result.plans[picked], own = picked && result.plans[picked].polyline, points = decode(own || result.plan.polyline)
    const line = (track, color, options) => L.polyline(track, { color, weight: 6, interactive: false, ...options }).addTo(layer)
    // Neighbouring parts have two shades, as in the app, and where the road into a charger is also the road out of it, both can be seen.
    const legs = stops.length > 2 && (own || !picked) && !(result.plan.estimated && !picked) ? cuts(points, stops, picked ? [] : result.plan.turns ?? []).map((to, i, all) => part(points, i ? all[i - 1] : 0, to)).slice(1) : []
    // Every part has a light edge, below all of them, so that it stands out from the roads and the part beside it.
    if (legs.length) for (const fill of [false, true]) for (const odd of [1, 0]) legs.forEach((leg, i) => i % 2 === odd && line(leg, fill ? colour(odd ? '--route-next' : '--route') : colour('--route-edge'), { weight: (odd ? 8 : 4) + (fill ? 0 : 4) }))
    // Nobody worked out the road of an estimate, so it has none here.
    else if (own || !picked) {
      line(points, colour('--panel'), { weight: 10, opacity: .8 })
      line(points, colour('--accent'), result.plan.estimated && !picked ? { dashArray: '1 9' } : {})
    }
    let passed = 0
    stops.forEach((stop, i) => {
      for (const { name, fromLat, fromLon, toLat, toLon } of stop.ferries) {
        const sea = [[fromLat, fromLon], [toLat, toLon]]
        line(sea, colour('--panel'), { weight: 10 })
        line(sea, colour('--accent'), { weight: 4, dashArray: '1 9' })
        pin({ lat: (fromLat + toLat) / 2, lon: (fromLon + toLon) / 2, name: name ?? 'Ferry' }, 'ship', '', '', i)
      }
      if (!stop.validStep && !picked) line(part(points, passed, passed + stop.distanceM), colour('--bad'))
      passed += stop.distanceM
      const kind = `${stop.charger ? 'charge' : ''} ${stop.validStep ? '' : 'fails'} ${view === 'stop' && chosenStop === i ? 'chosen' : ''}`
      pin(stop, stop.charger ? 'zap' : i === 0 ? 'navigation' : i === stops.length - 1 ? 'flag' : 'map-pin', near(stop) ? charged(stop) : stop.charger ? (guessed(result.plans[picked], picked) && !unknown(stop) ? '~' : '') + chargeTime(stop) : percent(stop.arrivalPercent ?? stop.departurePercent), kind, i, () => { const replace = view === 'stop'; chosenStop = i; go('stop', null, replace) })
    })
    if (view === 'plan') { otherPlans(stops, line, pin); loadWay() }
    if (view === 'plan' && (own || !picked)) grip(points)
    bounds = L.latLngBounds([...points, ...stops.map(stop => [stop.lat, stop.lon])])
  } else {
    const places = kept.trip.filter(Boolean)
    if (view === 'edit') kept.trip.forEach((place, i) => place && pin(place, i === 0 ? 'navigation' : i === kept.trip.length - 1 ? 'flag' : 'map-pin', shortName(place.label), '', i))
    bounds = places.length ? L.latLngBounds(places.map(place => [place.lat, place.lon])) : null
    if (view === 'edit') {
      loadRoad()
      if (road && road.asked === roadWish()) {
        L.polyline(road.line, { color: colour('--accent'), weight: 6, opacity: .5, interactive: false }).addTo(layer)
        grip(road.line)
      }
    }
  }
  const shown = `${view === 'stop' ? 'plan' : view} ${picked} ${moreOpen} ${JSON.stringify(view === 'edit' ? kept.trip : result?.asked)}`
  if (view === 'stop') { const stop = result.plans[picked].stops[chosenStop]; bounds = L.latLngBounds([[stop.lat, stop.lon]]); fitted = ''; fit(11) }
  else if (shown !== fitted && (view === 'edit' || view === 'plan')) { fitted = shown; fit() }
}
let fitted = ''
/** Shows the whole trip in the part of the map that nothing covers. */
function fit(maxZoom = 13) {
  if (!bounds) return
  map.invalidateSize({ animate: false })
  const wide = !phone.matches
  // On a phone the credit is at the top. It folds into its (i) after five seconds, so only the (i) counts.
  map.fitBounds(bounds, { animate: false, maxZoom, paddingTopLeft: wide ? [490, 60] : [70, 80],
    paddingBottomRight: wide ? [110, $('more').hidden ? 50 : $('more').offsetHeight + 50] : [90, Math.min(sheet.height(), innerHeight - 200) + 20] })
}

/** The height of the sun over the horizon in degrees, as sunHeight() in the app. */
function sunHeight(lat, lon, ms) {
  const rad = Math.PI / 180, days = ms / 864e5 - 10957.5, year = (357.5 + 0.98560028 * days) * rad, sun = (280.46 + 0.9856474 * days + 1.915 * Math.sin(year)) * rad
  const north = Math.asin(Math.sin(23.44 * rad) * Math.sin(sun)), east = Math.atan2(Math.cos(23.44 * rad) * Math.sin(sun), Math.cos(sun))
  const hour = ((280.46061837 + 360.98564737 * days + lon) % 360 + 360) % 360 * rad - east
  return Math.asin(Math.sin(lat * rad) * Math.sin(north) + Math.cos(lat * rad) * Math.cos(north) * Math.cos(hour)) / rad
}
function theme() {
  const { lat, lon } = kept.trip.find(Boolean) ?? { lat: 60, lon: 10 }
  return kept.look === 'device' ? (deviceDark.matches ? 'dark' : 'light') : kept.look === 'hour' ? (sunHeight(lat, lon, Date.now()) < 0 ? 'dark' : 'light') : kept.look
}
setInterval(() => { if (theme() !== document.documentElement.dataset.theme) paintLook() }, 60000)
function paintLook() {
  document.documentElement.dataset.theme = theme()
  document.querySelector('meta[name=theme-color]').content = getComputedStyle(document.documentElement).getPropertyValue('--panel').trim()
  drawMap()
}
deviceDark.addEventListener('change', paintLook)
function paintSize() {
  map.attributionControl.setPosition(phone.matches ? 'topleft' : 'bottomright')
  creditButton.setPosition(phone.matches ? 'topleft' : 'bottomright')
  map.invalidateSize()
  render(true)
  fit()
}
phone.addEventListener('change', paintSize)
let resizing
addEventListener('resize', () => { clearTimeout(resizing); resizing = setTimeout(() => { sheet.set(sheet.high); if (!$('more').hidden) render(true) }, 150) })

// ---- Planning

/** Plans again with the chargers of the shown way fixed, so that its road and numbers are worked out like those of any plan. */
function useShown() {
  kept.trip = shownStops().map((stop, i) => kept.trip[placeOf(i)] ?? asPlace(stop))
  keep()
  planAgain()
}
function planAgain() {
  view = 'edit'
  history.pushState({ view, target, chosenStop }, '')
  enter()
  plan()
}

const pause = (seconds, signal) => new Promise((resolve, reject) => {
  const timer = setTimeout(resolve, seconds * 1000)
  signal.addEventListener('abort', () => { clearTimeout(timer); reject(new DOMException('Cancelled', 'AbortError')) }, { once: true })
})
/** What the server loads for the first time, in words. Empty when nothing. */
function loadingText(loading) {
  if (!loading?.length) return ''
  const left = Math.max(...loading.map(one => one.aboutS - one.sinceS))
  return `Loading the chargers of ${loading.map(one => one.name).join(' and ')}, ${left > 15 ? `about ${left < 90 ? `${Math.round(left / 10) * 10} seconds` : minutes(left / 60)} more` : 'almost done'}.`
}

async function plan() {
  notSaved = null
  const missing = kept.trip.findIndex(place => !place)
  if (missing >= 0) return go('search', missing)
  if (!kept.car) return openDialog(carPage(plan))
  problem = null
  const mine = planning = new AbortController(), began = Date.now(), asked = request()
  render()
  sheet.set(false)
  say('Planning. This can take over a minute.')
  const ticking = setInterval(() => { if ($('passed')) $('passed').textContent = `${Math.round((Date.now() - began) / 1000)} s` }, 500)
  const telling = setInterval(async () => {
    const text = loadingText((await api('/status', undefined, mine.signal).catch(() => null))?.loading)
    if (text && $('waits') && $('waits').textContent !== text) $('waits').textContent = text
  }, 4000)
  try {
    let reply = await api('/plans', asked, mine.signal)
    // The chargers of a country are still on their way. Asks again when they should be there.
    for (let tries = 0; reply.retryAfterS && reply.plan.status !== 'ok' && tries < 5; tries++) {
      await pause(reply.retryAfterS, mine.signal)
      reply = await api('/plans', asked, mine.signal)
    }
    const { plan, id } = reply
    planning = null
    if (plan.stops.length) {
      result = { id, plan, plans: [plan, ...plan.alternatives], asked: JSON.stringify(asked), start: Date.parse(plan.leaveAt ?? asked.departure ?? '') || Date.now() }
      for (const stop of result.plans.flatMap(one => one.stops)) if (stop.charger?.network && !kept.networks.includes(stop.charger.network)) kept.networks.push(stop.charger.network)
      kept.networks.sort((a, b) => a.localeCompare(b))
      keep()
      picked = 0
      kept.planned = true
      keep()
      go('plan')
      // The reason is below the summary, so a phone opens the sheet (docs/ui.md).
      if (plan.status !== 'ok' && phone.matches) sheet.set(true)
      // The first plan in a country can be faster than its news about free plugs.
      setTimeout(askPlugs, 10000)
      say(plan.status === 'ok' ? `Plan ready. ${minutes(plan.totals.totalMinutes)}, ${count(plan.stops.filter(stop => stop.charger).length, 'charge stop')}.` : `This trip does not work. ${plan.reason}`)
      return
    }
    problem = { title: plan.status === 'error' ? 'The plan failed' : 'No plan found', text: `${plan.reason}${plan.code ? `\nError code ${plan.code}.` : ''}` }
  } catch (error) {
    planning = null
    if (error.name === 'AbortError') say('Planning cancelled')
    else problem = { title: 'The plan failed', text: error.message }
  } finally {
    clearInterval(ticking)
    clearInterval(telling)
  }
  if (view === 'edit') { render(); if (problem && phone.matches) sheet.set(true) }
}

// ---- Start

const linked = location.hash.startsWith('#trip=') && (readTrip(location.hash) ?? 'broken')
// Without the link in the address, so that a reload does not bring the trip back over a changed one.
history.replaceState({ view: 'home' }, '', location.pathname)
paintLook()
paintSize()
connect().then(() => {
  if (!linked) return
  if (linked !== 'broken') {
    begin(linked.stops)
    kept.battery = linked.battery ?? kept.battery
    leaveAt = linked.leaveAt > Date.now() ? local(linked.leaveAt) : ''
    keep()
  }
  go('edit')
  if (linked === 'broken') { problem = { title: 'This link has no whole trip in it', text: 'Ask for a new one.' }; render() } else if (!problem) plan()
})
