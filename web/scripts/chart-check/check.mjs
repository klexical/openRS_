// Real-browser check of a drive's page on the chart engine (#416 ticket 5; docs/adr/0002-sapphire-chart-engine-uplot.md),
// for what jsdom cannot show: it has no canvas, so the charts are drawn and timed here. A production build in a
// disposable Chromium profile; an invented one-hour drive (invented-drive.mjs) imported through the list's Import button;
// every .png and web-font request aborted (no tiles or fonts needed).
// Checks: the first visit stays under 300 kB and does not load the engine; Overview draws the strip and its charts; Engine
// draws its two charts and sweep table (screenshot <profile>-engine.png); a drag
// across the strip sets the range in the address and every chart; the keyboard zooms and Escape returns to the whole
// drive; dragging the range keeps 30 animation frames a second in mobile emulation with the CPU slowed 4× (labelled
// emulation). The figure counts the browser's animation frames while one pointer move is sent each frame and the page
// handles it; it is not a count of chart redraws.
// Playwright is not a project dependency: install it outside the repo, as for scripts/range-check:
//   T=$(mktemp -d) && (cd $T && npm i playwright@1.48.2 && PLAYWRIGHT_BROWSERS_PATH=$T/b npx playwright install chromium)
//   node_modules/.bin/vite build --outDir $T/dist                                                     # from web/
//   PLAYWRIGHT_BROWSERS_PATH=$T/b PLAYWRIGHT_MODULE=$T/node_modules/playwright/index.mjs \
//     node scripts/chart-check/check.mjs $T/dist $T/profile
// Exit 0 = every check passed.
import http from 'node:http'
import { readFile } from 'node:fs/promises'
import { join, extname } from 'node:path'
import { inventedDriveZip } from './invented-drive.mjs'
const { chromium, devices } = await import(process.env.PLAYWRIGHT_MODULE ?? 'playwright')
const [dist, profile] = process.argv.slice(2)
const zip = join(profile + '-drive.zip')
await inventedDriveZip(zip, 60)
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml' }
const server = http.createServer(async (req, res) => {
  try {
    const path = new URL(req.url, 'http://x').pathname.replace(/^\/openRS_/, '').replace(/\/$/, '/index.html')
    const p = join(dist, decodeURIComponent(path))
    res.writeHead(200, { 'content-type': types[extname(p)] ?? 'application/octet-stream' }).end(await readFile(p))
  } catch { res.writeHead(404).end() }
})
await new Promise((r) => server.listen(0, '127.0.0.1', r))
const origin = `http://127.0.0.1:${server.address().port}`
let failures = 0
const check = (ok, what) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${what}`); if (!ok) failures++ }
const engineIn = (src) => /uPlot|u-over|valToPos/.test(src)

// ── the first visit, then the drive's page on a desktop ──
const context = await chromium.launchPersistentContext(profile, { viewport: { width: 1280, height: 900 } })
await context.route(/\.(png|woff2?|ttf)(\?|$)/, (r) => r.abort())
const page = context.pages()[0] ?? await context.newPage()
const loaded = []
page.on('response', async (r) => { try { const b = await r.body(); loaded.push({ url: r.url(), bytes: b.length, text: /\.js$/.test(r.url()) ? b.toString() : '' }) } catch { /* aborted */ } })
await page.goto(origin + '/openRS_/')
await page.waitForSelector('#file-input', { state: 'attached' })
await page.waitForLoadState('networkidle')
const first = loaded.reduce((n, r) => n + r.bytes, 0)
console.log(`first visit: ${(first / 1024).toFixed(1)} kB uncompressed in ${loaded.length} responses`)
check(first < 300 * 1024, 'the first visit stays under 300 kB')
check(!loaded.some((r) => engineIn(r.text)), 'the first visit does not load the chart engine')

await page.setInputFiles('#file-input', zip)
await page.waitForFunction(() => location.hash.startsWith('#/drive/'), null, { timeout: 120000 })
await page.waitForFunction(() => document.querySelectorAll('.a-chart-plot canvas').length >= 3 && document.querySelector('.a-strip-plot canvas'), null, { timeout: 60000 })
check(loaded.some((r) => engineIn(r.text)), "the engine loads on the drive's page")
check(await page.locator('.a-chart').count() === 3, 'Overview draws speed, RPM and boost')
check((await page.locator('.a-chart .sr-only').allTextContents()).every((t) => /whole drive: lowest/.test(t)), 'each chart carries its text summary')

// a drag across the strip, from 10% to 30% of the drive: the range in the address, the line and every chart
const strip = await page.locator('.a-strip-plot').boundingBox()
const y = strip.y + strip.height / 2
await page.mouse.move(strip.x + strip.width * 0.1, y)
await page.mouse.down()
await page.mouse.move(strip.x + strip.width * 0.3, y, { steps: 8 })
await page.mouse.up()
await page.waitForFunction(() => /range=\d+-\d+/.test(location.hash), null, { timeout: 10000 })
const hash = await page.evaluate(() => location.hash)
const [, from, to] = /range=(\d+)-(\d+)/.exec(hash).map(Number)
console.log(`range after the drag: ${hash}`)
check(Math.abs(from - 360_000) < 30_000 && Math.abs(to - 1_080_000) < 30_000, 'a drag across the strip sets about 6:00 – 18:00')
check((await page.locator('.a-chart .sr-only').allTextContents()).every((t) => /^[^,]+, (\d+:\d\d) – (\d+:\d\d)/.test(t)), 'every chart summary follows the range')
check(await page.textContent('[role=status][aria-label=Range]').then((t) => t.startsWith('Range: 6:') || t.startsWith('Range: 5:')), 'the range line follows')

// keyboard: + zooms in about the middle, Escape is the whole drive
await page.locator('.a-strip-plot').focus()
await page.keyboard.press('+')
await page.waitForFunction((h) => location.hash !== h, hash)
const zoomed = /range=(\d+)-(\d+)/.exec(await page.evaluate(() => location.hash)).slice(1).map(Number)
check(Math.abs((zoomed[1] - zoomed[0]) - (to - from) / 2) < 2000, 'plus halves the range')
await page.keyboard.press('Escape')
await page.waitForFunction(() => !/range=/.test(location.hash))
check(true, 'Escape returns to the whole drive')

// Engine (#416 ticket 7): actual against target and wastegate duty, the sweep table; the polled lines are drawn across
// their one-point gaps (a screenshot is kept beside the profile for a look)
await page.evaluate(() => { location.hash = `${location.hash.split('?')[0]}/engine` })
await page.waitForFunction(() => document.querySelectorAll('.a-engine .a-chart-plot canvas').length >= 2, null, { timeout: 30000 })
check(await page.locator('.a-engine .a-chart').count() === 2, 'Engine draws boost against target and wastegate duty')
check(await page.locator('.a-sweep tbody tr').count() >= 3, 'Engine shows the boost sweep, a row per gear')
await page.waitForTimeout(500)
await page.locator('.a-engine').screenshot({ path: profile + '-engine.png' })
await context.close()

// ── the decisive figure: a drag of the range on a phone, CPU slowed 4× (emulation) ──
const browser = await chromium.launch()
const phone = await browser.newContext({ ...devices['Pixel 7'] })
await phone.route(/\.(png|woff2?|ttf)(\?|$)/, (r) => r.abort())
const p = await phone.newPage()
await p.goto(origin + '/openRS_/')
await p.setInputFiles('#file-input', zip)
await p.waitForFunction(() => location.hash.startsWith('#/drive/'), null, { timeout: 120000 })
await p.evaluate(() => { location.hash = `${location.hash.split('?')[0]}?range=0-600000` })
await p.waitForFunction(() => document.querySelectorAll('.a-chart-plot canvas').length >= 3, null, { timeout: 60000 })
const cdp = await phone.newCDPSession(p)
await cdp.send('Emulation.setCPUThrottlingRate', { rate: 4 })
const runs = []
for (let i = 0; i < 3; i++) {
  runs.push(await p.evaluate(() => new Promise((done) => {
    // a finger on the range's window, moved a little every frame for 8 s: the page's own gesture handlers do the work
    const el = document.querySelector('.a-strip-plot'), box = el.getBoundingClientRect()
    const y = box.top + box.height / 2
    let x = box.left + box.width * 0.05, dir = 1, frames = 0, start = null, long = 0, prev = null
    const fire = (type) => el.dispatchEvent(new PointerEvent(type, { pointerId: 7, clientX: x, clientY: y, bubbles: true, pointerType: 'touch', isPrimary: true }))
    fire('pointerdown')
    const step = (t) => {
      if (start === null) start = t
      if (prev !== null && t - prev > 50) long++
      prev = t
      x += dir * box.width * 0.004
      if (x > box.left + box.width * 0.75) dir = -1
      if (x < box.left + box.width * 0.05) dir = 1
      fire('pointermove'); frames++
      if (t - start < 8000) requestAnimationFrame(step)
      else { fire('pointerup'); done({ fps: +(frames / ((t - start) / 1000)).toFixed(1), longFrames: long }) }
    }
    requestAnimationFrame(step)
  })))
}
console.log(`drag on a one-hour drive, Pixel 7 emulation, CPU 4× (emulation), animation frames a second: ${JSON.stringify(runs)}`)
check(runs.every((r) => r.fps >= 30), 'dragging the range keeps 30 animation frames a second (emulation)')
await browser.close()
server.close()
process.exit(failures ? 1 : 0)
