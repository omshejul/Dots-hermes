import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { lookup } from 'node:dns/promises'
import { existsSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import ipaddr from 'ipaddr.js'
import { LivePage } from './live-browser/page.mjs'

const vps = process.platform === 'linux'
const chromePath = process.env.MENAKA_CHROME

const profile = resolve('Profile')
const owned = new Map()
let browser, opening, disposable, epoch = 0

function requireThat(ok, status = 403) {
  if (!ok) throw Object.assign(new Error('refused'), { status })
}

export async function publicSite(raw, resolveName = lookup) {
  const url = new URL(raw)
  requireThat(url.protocol === 'https:' && !url.port && !url.username && !url.password)
  const host = url.hostname.replace(/\.$/, '')
  requireThat(host.includes('.') && !/(^|\.)(localhost|local|internal|home|lan|onion)$/i.test(host))
  const records = await resolveName(host, { all: true })
  requireThat(records.length && records.every(r => ipaddr.process(r.address).range() === 'unicast'))
}

// Only the dedicated profile can supply the randomly chosen DevTools endpoint.
// Never discover, enumerate or fall back to other Chrome instances.
async function connect() {
  const { chromium } = await import('playwright-core')
  if (vps) {
    requireThat(chromePath?.startsWith('/'), 503)
    browser = await chromium.launch({ executablePath: chromePath, chromiumSandbox: true, headless: true })
    browser.once('disconnected', () => { browser = null; owned.clear() })
    return browser
  }
  const portFile = resolve(profile, 'DevToolsActivePort')
  async function attach() {
    if (!existsSync(portFile)) return
    const [port, path] = readFileSync(portFile, 'utf8').trim().split('\n')
    if (!/^\d{1,5}$/.test(port) || !/^\/devtools\/browser\/[a-f0-9-]{36}$/.test(path)) return
    return chromium.connectOverCDP('ws://127.0.0.1:' + port + path, {
      noDefaults: true, timeout: 2500
    }).catch(() => null)
  }
  browser = await attach()
  if (!browser) {
    execFileSync('/usr/bin/open', ['-n', '/Applications/Google Chrome.app', '--args',
      '--user-data-dir=' + profile, '--remote-debugging-port=0', '--no-first-run',
      '--no-default-browser-check', '--disable-sync', 'about:blank'], { timeout: 8000 })
    for (let i = 0; i < 50 && !browser; i++) {
      await delay(200)
      browser = await attach()
    }
    requireThat(browser, 503)
    const initial = browser.contexts()[0].pages()
    if (initial.length === 1 && initial[0].url() === 'about:blank') {
      disposable = initial[0]
      disposable.once('framenavigated', () => { disposable = null })
    }
  }
  browser.once('disconnected', () => { browser = disposable = null; owned.clear() })
  return browser
}

async function getBrowser() {
  if (opening) return opening
  if (browser?.isConnected()) return browser
  opening = connect().finally(() => { opening = null })
  return opening
}

async function close(entry) {
  owned.delete(entry.id)
  if (entry.guest) await entry.page.context().close().catch(() => {})
  else await entry.page.close().catch(() => {})
  if (vps && browser && !owned.size) {
    await browser.close().catch(() => {})
    return
  }
  // Quit only a browser we started, with just our untouched blank tab left.
  if (disposable && !owned.size && browser?.contexts().flatMap(c => c.pages()).length === 1
      && !disposable.isClosed() && disposable.url() === 'about:blank') {
    const cdp = await browser.newBrowserCDPSession().catch(() => null)
    if (disposable && !owned.size && browser?.contexts().flatMap(c => c.pages()).length === 1
        && !disposable.isClosed() && disposable.url() === 'about:blank') {
      await cdp?.send('Browser.close').catch(() => {})
    }
    await delay(300)
  }
}

export async function pause() {
  epoch++
  disposable = null
  for (const entry of [...owned.values()]) await close(entry)
  await browser?.close().catch(() => {}) // disconnect the CDP client only
}

async function openTab(url, guest, job, desktop) {
  requireThat(!vps || guest)
  requireThat(job === undefined || (typeof job === 'string' && /^[a-f0-9]{32}$/.test(job)))
  requireThat(desktop === undefined || typeof desktop === 'boolean')
  const generation = epoch
  const active = () => requireThat(epoch === generation && !existsSync('paused'), 423)
  requireThat(typeof url === 'string' && url.length <= 4096)
  await publicSite(url)
  active()
  const chrome = await getBrowser()
  active()
  const context = guest ? await chrome.newContext({ acceptDownloads: false, permissions: [],
    serviceWorkers: 'block' }) : chrome.contexts()[0]
  let page
  try {
    active()
    page = await context.newPage()
  } catch (error) {
    if (guest) await context.close().catch(() => {})
    throw error
  }
  const id = (vps ? 'v_' : '') + randomUUID()
  const entry = { id, page, guest, job, ready: false, touched: Date.now() }
  owned.set(id, entry)
  page.on('close', () => {
    if (owned.delete(id) && guest) context.close().catch(() => {})
  })
  try {
    active()
    page.on('filechooser', () => {})
    page.setDefaultTimeout(7000)
    page.on('framenavigated', frame => { if (frame === page.mainFrame()) entry.refs = null })
    page.on('popup', popup => popup.close().catch(() => {}))
    page.on('dialog', dialog => dialog.dismiss().catch(() => {}))
    const cdp = await context.newCDPSession(page)
    const { devices } = await import('playwright-core')
    entry.live = new LivePage(page, cdp, devices['Pixel 7'], () => { entry.refs = null })
    await entry.live.layout(!!desktop)
    await cdp.send('Page.setDownloadBehavior', { behavior: 'deny' })
    await cdp.send('Network.setBypassServiceWorker', { bypass: true })
    // Intercept each request, including redirect hops, on this tab only.
    cdp.on('Fetch.requestPaused', async ({ requestId, request }) => {
      try {
        await publicSite(request.url)
        active()
        await cdp.send('Fetch.continueRequest', { requestId })
      } catch {
        await cdp.send('Fetch.failRequest', { requestId, errorReason: 'BlockedByClient' }).catch(() => {})
      }
    })
    await cdp.send('Fetch.enable', { patterns: [{ urlPattern: '*' }] })
    active()
    await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 22000 })
    await publicSite(page.url())
    await entry.live.adapt()
    entry.ready = true
    return { tabId: id }
  } catch (err) { await close(entry); throw err }
}

export function controls(snapshot) {
  const nodes = []
  for (const line of snapshot.split('\n')) {
    const match = line.match(/^\s*- '?([a-z]+)(?: "((?:[^"\\]|\\.)*)")?[^\n]*?\[ref=(e\d+)\]/)
    if (!match) continue
    const [, role, name, ref] = match
    if (/^(button|link|textbox|searchbox|combobox|option|tab|menuitem|radio|checkbox|switch)$/.test(role)) {
      nodes.push({ role, ref, name: (name || '').slice(0, 180) })
    }
  }
  return { nodes: nodes.slice(0, 160), truncated: nodes.length > 160 }
}

export async function dispatch(method, path, body) {
  if (method === 'POST' && ['/navigate', '/public-navigate'].includes(path)) {
    requireThat(owned.size < 6, 429)
    return openTab(body.url, path === '/public-navigate', body.job, body.desktop)
  }
  if (method === 'GET' && path === '/live') {
    return {tabs: [...owned.values()].filter(e => e.ready && e.job && e.page.url().startsWith('https://'))
      .map(e => ({id: e.id, job: e.job, work: !e.guest, ...e.live.status()}))}
  }
  const match = path.match(/^\/tabs\/((?:v_)?[a-f0-9-]{36})\/(snapshot|text|action|close|live|viewport|status)$/)
  const entry = match && owned.get(match[1])
  requireThat(entry?.ready, 404)
  const op = match[2]
  if (op === 'live') {
    requireThat(method === 'POST' && entry.job && entry.page.url().startsWith('https://'), 404)
    const result = await entry.live.live(body)
    entry.touched = Date.now()
    return result
  }
  if (op === 'status' && method === 'GET') return {held: !!entry.live.control.controller}
  entry.touched = Date.now()
  return entry.live.control.agent(null, () => agent(entry, op, method, body))
}

async function agent(entry, op, method, body) {
  const { page } = entry
  if (method === 'POST' && op === 'viewport') {
    await entry.live.layout(body.desktop, true)
    return {}
  }
  if (method === 'POST' && op === 'close') { await close(entry); return {} }
  await publicSite(page.url())
  if (method === 'GET' && op === 'text') {
    const text = await page.locator('body').innerText()
    return { text: text.slice(0, 8000), truncated: text.length > 8000 }
  }
  if (method === 'GET' && op === 'snapshot') {
    const snapshot = controls(await page.locator('body').ariaSnapshot({ mode: 'ai' }))
    entry.refs = new Set(snapshot.nodes.map(n => n.ref))
    return snapshot
  }
  requireThat(method === 'POST' && op === 'action' && typeof body.ref === 'string'
    && entry.refs?.has(body.ref))
  const item = page.locator('aria-ref=' + body.ref)
  if (body.kind === 'click') {
    await item.click()
  } else {
    requireThat(body.kind === 'fill' && typeof body.text === 'string' && body.text.length <= 500)
    requireThat(await item.evaluate(el => el.tagName === 'INPUT' && ['search', 'text'].includes(el.type)
      && !/password|username|one-time-code|cc-/i.test(el.autocomplete)))
    await item.fill(body.text)
  }
  await publicSite(page.url())
  return {}
}

export async function expire() {
  for (const entry of owned.values()) {
    if (Date.now() - entry.touched > 15 * 60_000) await close(entry)
  }
}
