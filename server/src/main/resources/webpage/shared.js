// The page behind a link to one plan. It knows only what is in the link, and never the access code.
const box = document.getElementById('trip')
/** Makes an element. Text stays text, never HTML, because names come from people and open data. */
function h(tag, props, ...children) {
  const element = document.createElement(tag)
  for (const [name, value] of Object.entries(props ?? {})) element.setAttribute(name, value)
  element.append(...children.flat(Infinity).filter(child => child != null && child !== false))
  return element
}
const say = (title, text) => box.replaceChildren(h('h1', {}, title), h('p', { class: 'note', role: 'alert' }, text))
const clock = ms => new Date(ms).toLocaleString([], { weekday: 'short', day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const minutes = m => { m = Math.round(m); return m < 60 ? `${m} min` : `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, '0')} min` }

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

function stopCard(stop) {
  const { charger } = stop
  return h('li', {},
    h('b', {}, stop.name), charger && h('p', { class: 'small' }, [charger.network !== stop.name && charger.network, charger.powerKnown === false ? '? kW' : `${Math.round(charger.powerKw)} kW`].filter(Boolean).join(', ')),
    h('p', { class: 'small' }, [stop.arriveMs && `Arrives ${clock(stop.arriveMs)}`, stop.leaveMs && `leaves ${clock(stop.leaveMs)}`].filter(Boolean).join(', ')),
    h('p', { class: 'small muted' }, [stop.arrivalPercent != null && `Battery ${stop.arrivalPercent}% on arrival`, charger && `${charger.powerKnown === false ? '~' : ''}${minutes(stop.chargeMinutes)} charging to ${stop.departurePercent}%`].filter(Boolean).join(', ')))
}

function show(plan) {
  document.title = plan.name
  box.replaceChildren(
    h('h1', {}, plan.name),
    h('p', { class: 'note' }, 'The times and the battery are those of the plan, and not where the car is now.', !plan.exactStart && ' The start is somewhere in the marked square.'),
    h('ul', {}, plan.stops.map((stop, i) => [i > 0 && h('li', { class: 'leg' }, [`${Math.round(stop.distanceM / 1000)} km`, ...stop.ferries.map(name => `ferry ${name}`)].join(', ')), stopCard(stop)])),
    h('p', { class: 'note' }, `This link ends on ${clock(plan.expiresMs)}.`),
    h('p', { class: 'note' }, 'Data: ', plan.sources.join('. ')))
  const map = L.map('map', { zoomControl: false }).setView([62, 10], 5)
  // The panel covers the bottom on a phone, and the credit at the top must stay visible without covering a stop.
  const wide = innerWidth > 800
  if (!wide) map.attributionControl.setPosition('topleft')
  map.attributionControl.setPrefix('<a href="https://leafletjs.com">Leaflet</a>')
  L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', { maxZoom: 19, attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors, <a href="https://www.openstreetmap.org/fixthemap">report a mistake</a>' }).addTo(map)
  const colour = getComputedStyle(document.documentElement).getPropertyValue('--accent').trim(), lines = plan.lines.map(decode)
  for (const line of lines) L.polyline(line, { color: colour, weight: 6, interactive: false }).addTo(map)
  plan.stops.forEach((stop, i) => {
    if (i === 0 && !plan.exactStart) {
      const half = [.025, .025 / Math.cos(stop.lat * Math.PI / 180)]
      return L.rectangle([[stop.lat - half[0], stop.lon - half[1]], [stop.lat + half[0], stop.lon + half[1]]], { color: colour, weight: 2, interactive: false }).addTo(map)
    }
    L.circleMarker([stop.lat, stop.lon], { radius: 8, weight: 3, color: '#fff', fillColor: stop.charger ? '#0c746b' : colour, fillOpacity: 1 }).bindTooltip(h('span', {}, stop.name)).addTo(map)
  })
  map.fitBounds(L.latLngBounds([...lines.flat(), ...plan.stops.map(stop => [stop.lat, stop.lon])]), { paddingTopLeft: [wide ? 440 : 20, wide ? 20 : 70], paddingBottomRight: [20, wide ? 20 : innerHeight * .55 + 20], animate: false })
}

const secret = location.hash.slice(1)
fetch('/shared/plan', { headers: { Authorization: 'Bearer ' + secret } }).then(async reply => {
  if (reply.ok) show(await reply.json())
  else say('No trip here', 'This link has ended, or its owner took it back. Ask for a new one.')
}).catch(() => say('No connection', 'The server of the owner does not answer. Perhaps it is only in the network at home.'))
