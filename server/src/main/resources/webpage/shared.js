// The page behind a link to one plan. It knows only what is in the link, and never the access code.
const box = document.getElementById('trip')
/** Makes an element. Text stays text, never HTML, because names come from people and open data. */
function h(tag, props, ...children) {
  const element = document.createElement(tag)
  for (const [name, value] of Object.entries(props ?? {})) {
    if (name.startsWith('on')) element.addEventListener(name.slice(2), value)
    else element.setAttribute(name, value)
  }
  element.append(...children.flat(Infinity).filter(child => child != null && child !== false))
  return element
}
function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg'), use = document.createElementNS('http://www.w3.org/2000/svg', 'use')
  svg.setAttribute('class', 'icon')
  svg.setAttribute('aria-hidden', 'true')
  use.setAttribute('href', '#i-' + name)
  svg.append(use)
  return svg
}
/** An explanation behind an info button, as on the planning page. A screen reader gets the whole text on the button. */
const info = text => h('button', { type: 'button', class: 'round info', 'aria-label': text, title: text, onclick: () => { document.getElementById('info-text').textContent = text; document.getElementById('info').showModal() } }, icon('info'))
const say = (title, text, more) => box.replaceChildren(h('div', { class: 'row' }, h('h1', { class: 'grow' }, title), info(more)), h('p', { class: 'note', role: 'alert' }, text))
const minutes = m => { m = Math.round(m); return m < 60 ? `${m} min` : `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, '0')} min` }
const km = m => `${Math.round(m / 1000)} km`
const percent = p => `${Math.round(p)}%`
const fact = (name, text, label) => h('span', {}, icon(name), h('span', { class: 'hidden' }, label), text)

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

function show(plan) {
  // A start in the hidden square has no time.
  const start = plan.stops[0].leaveMs, first = start ?? plan.stops[1]?.arriveMs
  // The clock, with the day only when it is another one than that of the start.
  const clock = ms => new Date(ms).toLocaleString([], { ...(new Date(ms).toDateString() !== new Date(first).toDateString() && { weekday: 'short' }), hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
  const kw = charger => charger.powerKnown === false ? '? kW' : `${Math.round(charger.powerKw)} kW`
  // A charger chosen by hand can need a few seconds, or nothing at all.
  const charging = stop => stop.chargeMinutes <= 0 ? 'No charge' : (stop.charger.powerKnown === false ? '~' : '') + (stop.chargeMinutes < 1 ? '< 1 min' : minutes(stop.chargeMinutes))
  const sign = (stop, i) => stop.charger ? 'zap' : i === 0 ? 'navigation' : i === plan.stops.length - 1 ? 'flag' : 'map-pin'
  const card = (stop, i) => {
    const { charger } = stop, time = stop.arriveMs ?? stop.leaveMs
    const alone = stop.arrivalPercent ?? stop.departurePercent
    const battery = charger && stop.chargeMinutes > 0 ? `${percent(stop.arrivalPercent)} to ${percent(stop.departurePercent)}` : alone != null ? percent(alone) : null
    return h('div', { class: 'card stop' },
      h('div', { class: 'row' }, charger ? h('span', { class: 'power row', style: 'gap: 4px' }, icon('zap'), kw(charger)) : [icon(sign(stop, i)), h('span', { class: 'grow name', style: 'margin: 0' }, stop.name)],
        charger && h('span', { class: 'grow' }), time && h('span', { class: 'muted' }, clock(time))),
      charger && h('div', { class: 'name' }, charger.network ?? stop.name),
      charger && charger.network && charger.network !== stop.name && h('div', { class: 'muted small' }, stop.name),
      battery != null && h('div', { class: 'row battery' }, icon(charger ? 'battery-charging' : 'battery-medium'), h('b', {}, battery), charger && h('span', { class: 'muted' }, charging(stop))))
  }
  const leg = stop => h('div', { class: 'leg row' }, km(stop.distanceM), stop.ferries.map(name => h('span', { class: 'row', style: 'gap: 4px' }, icon('ship'), name)))
  const last = plan.stops.at(-1), charges = plan.stops.filter(stop => stop.charger).length
  const ends = new Date(plan.expiresMs).toLocaleString([], { weekday: 'short', day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
  document.title = plan.name
  box.replaceChildren(
    h('div', { class: 'row' }, h('h1', { class: 'grow' }, plan.name),
      info(`Times and battery are those of the plan, not where the car is now.${plan.exactStart ? '' : ' The start is somewhere in the square.'} The link works until ${ends}.`)),
    h('div', { class: 'facts' }, start && last.arriveMs && fact('car', minutes((last.arriveMs - start) / 60000), 'Trip'),
      fact('route', km(plan.stops.reduce((all, stop) => all + stop.distanceM, 0)), 'Distance'), fact('plug-zap', `${charges}`, charges === 1 ? 'charge stop' : 'charge stops')),
    h('div', { class: 'stops' }, plan.stops.map((stop, i) => [i > 0 && leg(stop), card(stop, i)])),
    h('p', { class: 'note credits' }, 'Data: ', plan.sources.join('. ')))
  const map = L.map('map', { zoomControl: false }).setView([62, 10], 5)
  // The panel covers the bottom on a phone, and the credit is at the top until it folds into its (i).
  const wide = innerWidth > 800, corner = wide ? 'bottomright' : 'topleft'
  map.attributionControl.setPosition(corner)
  map.attributionControl.setPrefix('<a href="https://leafletjs.com">Leaflet</a>')
  L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', { maxZoom: 19, attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors, <a href="https://www.openstreetmap.org/fixthemap">report a mistake</a>' }).addTo(map)
  // The rules of OpenStreetMap: the credit may fold after five seconds when an (i) on the map still tells it, as on the planning page.
  const credit = map.attributionControl.getContainer(), fold = L.control({ position: corner })
  fold.onAdd = () => {
    const one = h('button', { type: 'button', class: 'round credit leaflet-control', 'aria-label': 'Map data', title: 'Map data', 'aria-expanded': 'true', onclick: () => folded(!credit.hidden) }, icon('info'))
    L.DomEvent.disableClickPropagation(one)
    return one
  }
  fold.addTo(map)
  const folded = on => { credit.hidden = on; fold.getContainer().setAttribute('aria-expanded', !on) }
  setTimeout(() => folded(true), 5000)
  const style = getComputedStyle(document.documentElement), colour = name => style.getPropertyValue(name).trim(), lines = plan.lines.map(decode)
  for (const line of lines) {
    L.polyline(line, { color: colour('--route-edge'), weight: 10, interactive: false }).addTo(map)
    L.polyline(line, { color: colour('--route'), weight: 6, interactive: false }).addTo(map)
  }
  plan.stops.forEach((stop, i) => {
    if (i === 0 && !plan.exactStart) {
      const half = [.025, .025 / Math.cos(stop.lat * Math.PI / 180)]
      return L.rectangle([[stop.lat - half[0], stop.lon - half[1]], [stop.lat + half[0], stop.lon + half[1]]], { color: colour('--route'), weight: 2, interactive: false }).addTo(map)
    }
    // As on the planning page: minutes at a charger, the battery elsewhere.
    const text = stop.charger ? charging(stop) : percent(stop.arrivalPercent ?? stop.departurePercent ?? 0)
    const label = h('span', { class: `pin${stop.charger ? ' charge' : ''}` }, icon(sign(stop, i)), text)
    L.marker([stop.lat, stop.lon], { icon: L.divIcon({ html: label, className: '', iconSize: [0, 0] }), title: stop.name, alt: `${stop.name} ${text}`, keyboard: false, interactive: false }).addTo(map)
  })
  map.fitBounds(L.latLngBounds([...lines.flat(), ...plan.stops.map(stop => [stop.lat, stop.lon])]), { paddingTopLeft: [wide ? 480 : 80, wide ? 60 : 90], paddingBottomRight: [60, wide ? 30 : innerHeight * .55 + 20], animate: false })
}

const secret = location.hash.slice(1)
document.querySelector('#info button').addEventListener('click', () => document.getElementById('info').close())
fetch('/shared/plan', { headers: { Authorization: 'Bearer ' + secret } }).then(async reply => {
  if (reply.ok) show(await reply.json())
  else say('Link ended', 'Ask for a new one.', 'It ran out, or its owner took it back.')
}).catch(() => say('No connection', 'Try again later.', 'The server of the owner does not answer. Perhaps it is only in the network at home.'))
