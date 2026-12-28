import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { lookup } from 'node:dns/promises'
import { existsSync } from 'node:fs'
import { resolve } from 'node:path'
import ipaddr from 'ipaddr.js'
import { LivePage } from './live-browser/page.mjs'

const vps = process.platform === 'linux'
const chromePath = process.env.MENAKA_CHROME

const profile = resolve('Profile')
const owned = new Map()
let workRelay, workBrowser, publicBrowser, epoch = 0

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

export function setWorkRelay(relay) {
  workRelay = relay
}

async function getBrowser(guest) {
  const { chromium } = await import('playwright-core')
  if (guest) {
    if (publicBrowser?.isConnected()) return publicBrowser
    const executablePath = vps ? chromePath : '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
    requireThat(executablePath?.startsWith('/'), 503)
    const browser = await chromium.launch({ executablePath, chromiumSandbox: true, headless: true })
    browser.once('disconnected', () => {
      if (publicBrowser === browser) publicBrowser = null
    })
    return publicBrowser = browser
  }
  requireThat(!vps && workRelay, 503)
  if (workBrowser?.isConnected()) return workBrowser
  if (!workRelay.connected) {
    requireThat(existsSync('extension.paired'), 503)
    execFileSync('/usr/bin/open', ['-gn', '/Applications/Google Chrome.app', '--args',
      '--user-data-dir=' + profile, '--profile-directory=Default', '--no-first-run', '--no-default-browser-check',
      '--disable-sync', 'chrome://newtab/'], { timeout: 8000 })
  }
  const browser = await workRelay.connect(chromium)
  browser.once('disconnected', () => {
    if (workBrowser === browser) workBrowser = null
  })
  return workBrowser = browser
}

async function releaseGuest() {
  if (publicBrowser && ![...owned.values()].some(tab => tab.guest))
    await publicBrowser.close().catch(() => {})
}

async function close(entry) {
  owned.delete(entry.id)
  if (entry.guest) {
    await entry.page.context().close().catch(() => {})
    await releaseGuest()
  } else await entry.page.close().catch(() => {})
}

export async function pause() {
  epoch++
  for (const entry of [...owned.values()]) await close(entry)
  await workBrowser?.close().catch(() => {})
  await publicBrowser?.close().catch(() => {})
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
  const chrome = await getBrowser(guest)
  if (generation !== epoch || existsSync('paused')) {
    await chrome.close().catch(() => {})
    active()
  }
  let page, context
  try {
    active()
    context = guest ? await chrome.newContext({ acceptDownloads: false, permissions: [],
      serviceWorkers: 'block' }) : chrome.contexts()[0]
    page = await context.newPage()
  } catch (error) {
    if (guest) {
      await context?.close().catch(() => {})
      await releaseGuest()
    }
    throw error
  }
  const id = (vps ? 'v_' : '') + randomUUID()
  const entry = { id, page, guest, job, ready: false, touched: Date.now() }
  owned.set(id, entry)
  page.on('close', () => {
    if (owned.delete(id) && guest) context.close().catch(() => {}).then(releaseGuest)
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
    if (!guest) await page.addInitScript(suppressDownloadLinks)
    if (guest) {
      await cdp.send('Page.setDownloadBehavior', { behavior: 'deny' })
      await cdp.send('Network.setBypassServiceWorker', { bypass: true })
    }
    // Check intercepted requests and redirect hops on this tab. Work
    // sites can have their own service workers outside this session.
    cdp.on('Fetch.requestPaused', async ({ requestId, request, resourceType, responseStatusCode, responseHeaders }) => {
      try {
        await publicSite(request.url)
        active()
        if (responseStatusCode) {
          const headers = workHeaders(responseHeaders, responseStatusCode)
          await cdp.send('Fetch.continueResponse', {requestId, responseCode: responseStatusCode, responseHeaders: headers})
          return
        }
        await cdp.send('Fetch.continueRequest', { requestId, interceptResponse: !guest && resourceType === 'Document' })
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

// Chrome's extension API has no per-tab download policy. File links and
// downloads generated by a site can skip the HTTP response hook entirely.
function suppressDownloadLinks() {
  const download = el => (el instanceof HTMLAnchorElement || el instanceof HTMLAreaElement) &&
    (el.hasAttribute('download') || /^(blob|data):/i.test(el.href))
  for (const event of ['click', 'auxclick']) {
    window.addEventListener(event, e => {
      if (e.composedPath().some(download)) e.preventDefault()
    }, true)
  }
  // A detached download link never bubbles to the document.
  for (const {prototype} of [HTMLAnchorElement, HTMLAreaElement]) {
    const click = prototype.click
    prototype.click = function () {
      if (!download(this)) return click.call(this)
    }
  }
}

export function workHeaders(headers, status) {
  if (status >= 300 && status < 400 && status !== 304) return headers
  const values = name => headers.filter(h => h.name.toLowerCase() === name).map(h => h.value.trim())
  requireThat(values('content-disposition').every(v => /^inline(?:\s*;|$)/i.test(v)))
  const types = values('content-type')
  requireThat(status === 204 || status === 304 || (types.length === 1 &&
    /^(?:text\/(?:html|plain|xml)|application\/(?:xhtml\+xml|xml|json)|image\/(?:png|gif|jpeg|webp|avif|svg\+xml))(?:\s*;|$)/i.test(types[0])))
  return [...headers, {name:'Content-Security-Policy',
    value:'sandbox allow-scripts allow-same-origin allow-forms allow-top-navigation'}]
}

export function controls(snapshot) {
  const nodes = []
  for (const line of snapshot.split('\n')) {
    const match = line.match(/^\s*- '?([a-z]+)(?: "((?:[^"\\]|\\.)*)")?[^\n]*?\[ref=(e\d+)\]/)
    if (!match) continue
    const [, role, name, ref] = match
    if (/^(button|link|textbox|searchbox|combobox|listbox|spinbutton|option|tab|menuitem|radio|checkbox|switch)$/.test(role)) {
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
  const match = path.match(/^\/tabs\/((?:v_)?[a-f0-9-]{36})\/(snapshot|text|look|scroll|press|point|action|close|live|viewport|status)$/)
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
  if (method === 'GET' && op === 'look') {
    // The reply is one line of at most 256 KB, so lower the quality until it fits.
    for (const quality of [70, 45, 25, 10]) {
      const jpeg = (await page.screenshot({ type: 'jpeg', quality, scale: 'css' })).toString('base64')
      if (jpeg.length < 240_000) return { jpeg }
    }
    requireThat(false, 413)
  }
  if (method === 'POST' && op === 'scroll') {
    requireThat(['down', 'up'].includes(body.to))
    const { width, height } = await page.evaluate(() => ({ width: innerWidth, height: innerHeight }))
    await page.mouse.move(width / 2, height / 2)
    await page.mouse.wheel(0, (body.to === 'down' ? 0.8 : -0.8) * height)
    await page.waitForTimeout(1200)
    return {}
  }
  if (method === 'POST' && op === 'press') {
    // Named keys and shortcuts only. Text goes through fill, which refuses passwords and codes.
    requireThat(typeof body.key === 'string' && /^(?:(?:Shift|Control|Alt|Meta)\+)*[A-Z][A-Za-z]+[0-9]*$/.test(body.key))
    await page.keyboard.press(body.key)
    await publicSite(page.url())
    return {}
  }
  if (method === 'POST' && op === 'point') {
    requireThat([body.x, body.y].every(n => Number.isInteger(n) && n >= 0 && n < 10000))
    await page.mouse.click(body.x, body.y)
    await publicSite(page.url())
    return {}
  }
  requireThat(method === 'POST' && op === 'action' && typeof body.ref === 'string'
    && entry.refs?.has(body.ref))
  const item = page.locator('aria-ref=' + body.ref)
  await performAction(item, body)
  await publicSite(page.url())
  return {}
}

export async function performAction(item, body) {
  if (body.kind === 'click') return item.click()
  requireThat(['fill', 'select'].includes(body.kind) && typeof body.text === 'string' && body.text.length <= 500)
  requireThat(await item.evaluate((el, kind) => {
    const hint = [el.autocomplete, el.id, el.name, el.placeholder, el.getAttribute('aria-label')].join(' ')
    if (/password|username|one-time-code|cc-|otp\b|cvv|cvc|passcode|verification code|card number/i.test(hint)) return false
    if (kind === 'select') return el.tagName === 'SELECT' && !el.multiple
    return el.tagName === 'TEXTAREA' || (el.tagName === 'INPUT' &&
      ['search', 'text', 'email', 'tel', 'url', 'number', 'date', 'time', 'datetime-local', 'month', 'week'].includes(el.type))
  }, body.kind))
  if (body.kind === 'select') return item.selectOption({label: body.text})
  await item.fill(body.text)
}

export async function expire() {
  for (const entry of owned.values()) {
    if (Date.now() - entry.touched > 15 * 60_000) await close(entry)
  }
}
