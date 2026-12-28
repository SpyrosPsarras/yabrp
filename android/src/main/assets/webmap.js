// PROTOTYPE. Runs inside Google's public maps page, in the WebView of yabrp. It reads where the map pictures are on the
// screen and draws the route on a canvas above them. It calls nothing of Google's and clicks nothing.
// It relies on four things of the page: the map is made of square pictures with blob: addresses, the first ancestor of a picture
// that clips is the map area, its middle is the middle of the view, and the address bar gets "@lat,lon,zoomz" after a move.
(() => {
  if (window.yabrp) return
  const SIZE = 256
  const world = (lat, lon) => {
    const s = Math.sin(lat * Math.PI / 180)
    return [(lon + 180) / 360, 0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)]
  }
  const canvas = document.createElement('canvas')
  canvas.style.cssText = 'position:fixed;left:0;top:0;pointer-events:none;z-index:2147483647'
  const pen = canvas.getContext('2d')
  // A picture stays the same place on earth while the map moves, however far it jumps in one frame.
  // Sometimes the page makes all of them new in one frame. Then their addresses tell, but one empty picture can be in many places.
  let known = new WeakMap(), places = new Map()
  let stillAt = 0, mark = ''
  let view = null // the picture nearest to the middle: zoom, column, row, and where it is on the screen
  let middle = null // where the page shows the place of the address bar, from the middle of the map box
  let pane = null
  let lines = [], pins = [], car = null, dark = false
  let version = 0, drawn = '', told = '', href = '', lastMove = 0
  const stats = { moves: 0, slow: 0, worst: 0, drawMs: 0, checks: [], breaks: 0, lost: 0, from: Date.now() }

  const paneOf = (e) => {
    while (e && !(e.offsetWidth > SIZE && /hidden|clip/.test(getComputedStyle(e).overflow))) e = e.parentElement
    return e
  }
  const at = (p) => { // a place on earth, 0 to 1, in pixels of the page
    const n = 2 ** view.z
    return [view.l + (p[0] * n - view.x) * view.w, view.t + (p[1] * n - view.y) * view.w]
  }
  const address = () => {
    const m = location.href.match(/@(-?[\d.]+),(-?[\d.]+),([\d.]+)z/)
    return m && { p: world(+m[1], +m[2]), z: +m[3] }
  }

  function look() {
    const pics = []
    for (const i of document.images) {
      if (!i.src.startsWith('blob:')) continue
      const r = i.getBoundingClientRect()
      if (r.width >= 100 && Math.abs(r.width - r.height) < 1) pics.push({ src: i.src, l: r.left, t: r.top, w: r.width, e: i })
    }
    if (!pics.length) { pane = view = null; return }
    if (!pane || !pane.isConnected || !pane.contains(pics[0].e)) pane = paneOf(pics[0].e)
    if (!pane) { view = null; return }
    const box = pane.getBoundingClientRect()
    const cx = box.left + box.width / 2, cy = box.top + box.height / 2
    const far = (p) => Math.hypot(p.l + p.w / 2 - cx, p.t + p.w / 2 - cy)
    const now = performance.now(), sign = pics[0].l + ' ' + pics[0].t + ' ' + pics[0].w
    if (sign !== mark) { mark = sign; stillAt = now }
    let old = []
    for (const p of pics) { const k = known.get(p.e); if (k && k.src === p.src) old.push({ ...p, ...k }) }
    const sure = old.length > 0
    if (!sure) for (const p of pics) for (const k of places.get(p.src) || []) old.push({ ...p, ...k })
    old = old.slice(0, 80)
    old.sort((a, b) => far(a) - far(b))
    // The page may use a picture again in another place. So the known ones vote.
    let most = 0, best = null
    for (const a of old) {
      let votes = 0
      for (const b of old) {
        const f = 2 ** (b.z - a.z)
        if (Math.abs(a.l + (b.x / f - a.x) * a.w - b.l) < 2 && Math.abs(a.t + (b.y / f - a.y) * a.w - b.t) < 2) votes++
      }
      if (votes > most) { most = votes; best = a }
    }
    if (best && (sure ? most * 2 >= old.length : most > 1)) view = { z: best.z, x: best.x, y: best.y, l: best.l, t: best.t, w: best.w }
    else {
      // Nothing known: take the address bar. It is right only while the map stands still.
      const bar = address()
      view = null
      if (!bar || !Number.isInteger(bar.z) || (middle && now - stillAt < 6000)) return
      const n = 2 ** bar.z, wx = bar.p[0] * n, wy = bar.p[1] * n
      const c = middle ? [cx + middle[0], cy + middle[1]] : [cx, cy]
      const p = pics.filter((p) => Math.abs(p.w - SIZE) < 1).sort((a, b) => far(a) - far(b))[0]
      if (!p) return
      const x = Math.round(wx + (p.l - c[0]) / SIZE), y = Math.round(wy + (p.t - c[1]) / SIZE)
      view = { z: bar.z, x, y, l: p.l, t: p.t, w: p.w }
      const seen = at(bar.p)
      // The page was moving. Try again in the next frame.
      if (Math.hypot(seen[0] - c[0], seen[1] - c[1]) > (middle ? 3 : 12)) { view = null; return }
      if (middle) stats.lost++
      middle = [seen[0] - cx, seen[1] - cy]
      href = location.href
    }
    if (places.size > 2000) places = new Map()
    for (const p of pics) {
      const z = view.z + Math.round(Math.log2(view.w / p.w)), f = 2 ** (z - view.z)
      const x = (view.x + (p.l - view.l) / view.w) * f, y = (view.y + (p.t - view.t) / view.w) * f
      if (Math.abs(x - Math.round(x)) < 0.1 && Math.abs(y - Math.round(y)) < 0.1) {
        const k = { src: p.src, z, x: Math.round(x), y: Math.round(y) }
        known.set(p.e, k)
        const all = places.get(p.src) || []
        if (all.length < 4 && !all.some((o) => o.z === k.z && o.x === k.x && o.y === k.y)) places.set(p.src, [...all, k])
      }
    }
    // The address bar follows up to 5 seconds later. After that it says whether our line is still in its place.
    if (location.href !== href && now - stillAt > 6000 && middle) {
      href = location.href
      const bar = address()
      if (bar && bar.z === view.z && Math.abs(view.w - SIZE) < 0.5) {
        const seen = at(bar.p), off = Math.hypot(seen[0] - cx - middle[0], seen[1] - cy - middle[1])
        stats.checks.push(+off.toFixed(2))
        // A wrong place is wrong by whole pictures. Less is the page moving its middle, when its sheet changes.
        if (off < SIZE / 2) middle = [seen[0] - cx, seen[1] - cy]
        else { stats.breaks++; known = new WeakMap(); places = new Map(); view = null }
      }
    }
  }

  function draw(box) {
    const scale = devicePixelRatio, w = innerWidth, h = innerHeight
    if (canvas.width !== Math.round(w * scale) || canvas.height !== Math.round(h * scale)) {
      canvas.width = Math.round(w * scale); canvas.height = Math.round(h * scale)
      canvas.style.width = w + 'px'; canvas.style.height = h + 'px'
    }
    pen.setTransform(scale, 0, 0, scale, 0, 0)
    pen.clearRect(0, 0, w, h)
    if (!box) return
    pen.save()
    pen.beginPath(); pen.rect(box.left, box.top, box.width, box.height); pen.clip()
    pen.lineJoin = pen.lineCap = 'round'
    for (const line of lines) {
      const path = new Path2D()
      let px = 0, py = 0, was = false, first = true
      for (const p of line.points) {
        const [x, y] = at(p)
        const inside = x > -200 && y > -200 && x < w + 200 && y < h + 200
        if (first) path.moveTo(x, y)
        else if (!inside && !was && line.points.length > 9) path.moveTo(x, y)
        else if (inside && was && Math.abs(x - px) + Math.abs(y - py) < 1.5) continue
        else path.lineTo(x, y)
        first = false; was = inside; px = x; py = y
      }
      for (const s of line.strokes) { pen.strokeStyle = s.color; pen.lineWidth = s.width; pen.setLineDash(s.dash || []); pen.stroke(path) }
    }
    pen.setLineDash([])
    if (car) {
      const [x, y] = at(car.p)
      for (const [r, color] of [[12, car.edge], [8, car.color]]) { pen.beginPath(); pen.arc(x, y, r, 0, 7); pen.fillStyle = color; pen.fill() }
    }
    for (const pin of pins) {
      const [x, y] = at(pin.p)
      pin.box = [x - pin.w / 2, y - pin.h, pin.w, pin.h]
      if (pin.image.complete) pen.drawImage(pin.image, ...pin.box)
    }
    pen.restore()
  }

  let before = 0
  // A size change is told after the page's own work of a frame and before the picture goes out. So our line is never a frame late.
  const bell = document.createElement('div')
  bell.style.cssText = 'position:fixed;left:-9px;top:0;height:1px;width:1px;visibility:hidden'
  new ResizeObserver(() => work(performance.now())).observe(bell)
  function frame() {
    requestAnimationFrame(frame)
    bell.style.width = bell.style.width === '1px' ? '2px' : '1px'
  }

  function work(now) {
    const gap = now - before
    before = now
    look()
    const box = pane && pane.getBoundingClientRect()
    // Consent, "open the app?" and place cards lie above the map. Then the person at the screen answers, not we.
    const top = box && document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2)
    const clear = !!top && pane.contains(top)
    const ready = !!view && clear
    const night = clear && dark ? 'invert(0.93) hue-rotate(180deg) saturate(0.75) brightness(1.15)' : ''
    if (pane && pane.style.filter !== night) pane.style.filter = night
    const key = ready ? [view.z, view.x, view.y, view.l, view.t, view.w, box.top, box.height, innerWidth, innerHeight, version].join() : 'no'
    if (key !== drawn) {
      if (drawn !== 'no' && key !== 'no') {
        lastMove = now
        if (gap < 1000) { stats.moves++; if (gap > 50) stats.slow++; stats.worst = Math.max(stats.worst, gap) }
      }
      drawn = key
      const start = performance.now()
      draw(ready && box)
      stats.drawMs += performance.now() - start
    }
    const tell = JSON.stringify({
      // Once the map was found, a lost place is no question of Google. It comes back when the map rests.
      ready: clear && (!!view || !!middle), pictures: !!pane, width: innerWidth, height: innerHeight, box: box ? [box.left, box.top, box.right, box.bottom] : [0, 0, 0, 0],
      z: view ? view.z : 0, x: view ? view.x : 0, y: view ? view.y : 0, l: view ? view.l : 0, t: view ? view.t : 0, w: view ? view.w : 0,
    })
    if (tell !== told) { told = tell; yabrpApp.view(tell) }
  }

  window.yabrp = {
    scene(s) {
      lines = s.lines.map((line) => ({ strokes: line.strokes, points: line.points.map((p) => world(p[0], p[1])) }))
      pins = s.pins.map((pin) => {
        const image = new Image()
        image.onload = () => version++
        image.src = 'data:image/png;base64,' + pin.png
        return { p: world(pin.lat, pin.lon), w: pin.w, h: pin.h, image }
      })
      dark = s.dark
      version++
    },
    car(c) { car = c && { p: world(c.lat, c.lon), color: c.color, edge: c.edge }; version++ },
    hit(x, y) {
      for (let i = pins.length - 1; i >= 0; i--) {
        const b = pins[i].box
        if (b && x > b[0] - 8 && x < b[0] + b[2] + 8 && y > b[1] - 8 && y < b[1] + b[3] + 8) return i
      }
      return -1
    },
    stats,
    at: (lat, lon) => view && at(world(lat, lon)),
  }
  document.documentElement.append(canvas, bell)
  requestAnimationFrame(frame)
})()
