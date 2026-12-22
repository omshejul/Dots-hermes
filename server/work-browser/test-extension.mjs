import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash, randomUUID } from 'node:crypto'
import { setTimeout as delay } from 'node:timers/promises'
import { dispatch, pause, setWorkRelay, workHeaders } from './browser.mjs'

import { mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { execFileSync } from 'node:child_process'
import { resolve } from 'node:path'
import { homedir } from 'node:os'
import { chromium } from 'playwright-core'
import WebSocket from 'ws'
import { BROWSER_RELAY_EXTENSION_SUBPROTOCOL as protocol } from './openclaw/bridge.mjs'
import { startExtension, tabScope } from './extension.mjs'

const extension = process.env.MENAKA_TEST_EXTENSION
const executablePath = process.env.MENAKA_TEST_CHROME
const launch = () => chromium.launchPersistentContext(resolve('Profile'), {
  executablePath, headless:true, chromiumSandbox:true,
  args: ['--disable-extensions-except=' + extension, '--load-extension=' + extension]
})

test('loopback rejects web pages and requires proof even from the extension', async t => {
  const prior = process.cwd()
  const dir = mkdtempSync(resolve(homedir(), '.codex/relay-qa-'))
  process.chdir(dir)
  const relay = await startExtension()
  t.after(() => {
    relay.stop()
    process.chdir(prior)
    rmSync(dir, {recursive:true, force:true})
  })
  const endpoint = readFileSync('extension.pair','utf8').split('#')[0]
  const attempt = origin => new Promise(resolve => {
    const socket = new WebSocket(endpoint, protocol,{origin})
    socket.on('error', () => {})
    socket.on('open', () => socket.send(JSON.stringify({type:'hello',tabs:[]})))
    socket.on('close', code => resolve(code))
  })
  assert.equal(await attempt('https://example.org'),1006)
  assert.equal(await attempt('chrome-extension://kcdjddhmeafeomebliikmbpblkmkfoig'),4003)
  assert.equal(relay.connected,false)
})

test('only newly granted work tabs pass through, even with sharing set to All tabs', () => {
  const scope = tabScope()
  const incoming = msg => scope.inbound(JSON.stringify(msg))
  const outgoing = msg => scope.outbound(JSON.stringify(msg))
  const tabs = [{tabId:8, title:'Private'}, {tabId:9, title:'Agent'}]
  assert.deepEqual(JSON.parse(incoming({type:'hello', tabs})).tabs, [])
  assert.throws(() => outgoing({type:'createTab',url:'https://example.org'}))
  assert.throws(() => outgoing({type:'attach',tabId:8}))
  assert.equal(incoming({type:'cdpEvent', tabId:8}), null)
  assert.equal(JSON.parse(outgoing({type:'createTab',url:'about:blank',seq:2})).background, true)
  incoming({type:'result',seq:1,result:{tabId:8}})
  incoming({type:'result',seq:2,result:{tabId:9}})
  assert.deepEqual(JSON.parse(incoming({type:'tabs',tabs})).tabs,[tabs[1]])
  outgoing({type:'attach',tabId:9})
  incoming({type:'detached',tabId:9})
  assert.throws(() => outgoing({type:'attach',tabId:9}))
})

test('work responses block attachments and add download restrictions alongside site policies', () => {
  const html = {name:'Content-Type',value:'text/html; charset=UTF-8'}
  const csp = {name:'Content-Security-Policy',value:"img-src 'self'"}
  const safe = workHeaders([html,csp],200)
  assert.equal(safe[1],csp)
  assert.match(safe[2].value,/^sandbox /)
  assert.doesNotMatch(safe[2].value,/allow-downloads|allow-popups/)
  assert.throws(() => workHeaders([html,{name:'Content-Disposition',value:'attachment'}],200))
  assert.throws(() => workHeaders([{name:'Content-Type',value:'application/octet-stream'}],200))
})

async function setup(t) {
  const prior = process.cwd()
  const dir = mkdtempSync(resolve(homedir(), '.codex/work-qa-'))
  process.chdir(dir)
  let context, relay
  t.after(async () => {
    relay?.stop()
    await context?.close()
    process.chdir(prior)
    rmSync(dir, {recursive:true, force:true})
  })
  // Chrome gives an unpacked extension an ID derived from its path.
  const id = createHash('sha256').update(extension).digest('hex').slice(0,32)
    .replace(/./g, c => String.fromCharCode(97 + parseInt(c,16)))
  relay = await startExtension(id)
  setWorkRelay(relay)
  const host = readFileSync(new URL('./pair.py', import.meta.url),'utf8')
  writeFileSync('pair.py', host.replace('kcdjddhmeafeomebliikmbpblkmkfoig',id), {mode:0o700})
  execFileSync('./pair.py',['--install'])
  context = await launch()
  const worker = context.serviceWorkers()[0] || await context.waitForEvent('serviceworker', {timeout:8000})
  assert.equal(new URL(worker.url()).hostname,id)
  const connected = async () => {
    for(let i=0;i<80 && !relay.connected;i++) await delay(100)
    assert.ok(relay.connected, 'Chrome extension must authenticate')
  }
  await connected()
  assert.equal(statSync('extension.pair').mode & 0o777,0o600)
  const page = await context.newPage()
  await page.goto('chrome-extension://' + id + '/options.html')
  await page.locator('#accessMode:enabled').waitFor({timeout:4000})
  await page.locator('#accessMode').selectOption('selected')
  await page.locator('#message').filter({hasText:'Access mode updated'}).waitFor({timeout:4000})
  const manual = await context.newPage()
  await manual.goto('https://www.selenium.dev/selenium/web/dynamic.html')
  await manual.evaluate(() => localStorage.setItem('session-qa','test-login'))
  await context.close()
  context = await launch()
  await connected()
  return {context, id}
}

test('work extension hands a live tab to a phone and back to the agent',
  {skip: !extension || !executablePath, timeout: 60000}, async t => {
    const {context, id} = await setup(t)
    const url = 'https://www.selenium.dev/selenium/web/dynamic.html'
    const job = randomUUID().replaceAll('-', '')
    const tabs = async () => (await dispatch('GET', '/live')).tabs.filter(t => t.job === job)
    try {
      const userTab = await context.newPage()
      await userTab.goto(url)
      const worker = context.serviceWorkers().find(w => w.url().includes(id))
      const active = () => worker.evaluate(async () => (await chrome.tabs.query({active:true}))[0].id)
      const own = await active()
      await assert.rejects(dispatch('POST', '/navigate', {url: 'http://example.org', job}), {status:403})
      const {tabId} = await dispatch('POST', '/navigate', {url, job})
      assert.equal(await active(), own)
      const automated = context.pages().find(p => p !== userTab && p.url() === url)
      assert.equal(await automated.evaluate(() => localStorage.getItem('session-qa')), 'test-login')
      let downloaded = false
      automated.on('download', () => { downloaded = true })
      await automated.evaluate(() => {
        const a = document.createElement('a')
        a.download = 'test.txt'
        a.href = 'data:text/plain,fixture'
        a.click()
        document.body.appendChild(a)
        a.dispatchEvent(new MouseEvent('click',{bubbles:true, cancelable:true}))
      })
      const path = '/tabs/' + tabId + '/'
      const get = op => dispatch('GET', path + op)
      const post = (op, body) => dispatch('POST', path + op, body)
      const live = (action, epoch, extra) =>
        post('live', {action, owner:'phone', epoch, expires:Date.now() + 3500, ...extra})
      assert.deepEqual((await tabs()).map(t => [t.id, t.work]), [[tabId, true]])
      const {nodes} = await get('snapshot')
      const reveal = nodes.find(n => n.role === 'button' && n.name === 'Reveal a new input')
      assert.ok(reveal)
      assert.ok(!nodes.some(n => n.role === 'textbox'))

      const initial = await live('watch')
      const held = await live('take', initial.epoch)
      assert.equal(held.owner, 'phone')
      await assert.rejects(get('snapshot'), {status:423})
      await assert.rejects(post('close'), {status:423})
      await assert.rejects(live('watch', held.epoch, {owner:'other'}), {status:423})
      await assert.rejects(live('click', initial.epoch, {x:0.04, y:0.012}), {status:409})

      // This fixture lacks a mobile viewport tag, so explicitly exercise both layouts.
      await live('viewport', held.epoch, {desktop:false})
      const mobile = await live('watch')
      assert.deepEqual([mobile.width, mobile.height], [412, 838])
      const jpeg = Buffer.from(mobile.data, 'base64')
      assert.equal(jpeg.readUInt16BE(0), 0xffd8)
      assert.equal(jpeg.readUInt16BE(jpeg.length - 2), 0xffd9)
      await live('click', mobile.epoch, {x:0.04, y:0.012}) // Add a box!
      await delay(1250)
      const updated = await live('watch')
      assert.ok(updated.frame > mobile.frame && updated.data !== mobile.data)
      const desktop = await live('viewport', updated.epoch, {desktop:true})
      const point = {x:136 / desktop.width, y:18 / desktop.height} // Reveal a new input
      await assert.rejects(live('click', mobile.epoch, point), {status:409})
      await live('click', desktop.epoch, point)
      await live('release', desktop.epoch)
      await live('stop')
      assert.equal((await get('status')).held, false)
      await assert.rejects(post('action', {kind:'click', ref:reveal.ref}), {status:403})
      const deadline = Date.now() + 6000
      while (!(await get('snapshot')).nodes.some(n => n.role === 'textbox')) {
        assert.ok(Date.now() < deadline, 'The phone click did not reveal the textbox')
        await delay(250)
      }
      const field = (await get('snapshot')).nodes.find(n => n.role === 'textbox')
      await post('action', {kind:'fill', ref:field.ref, text:'resumed'})
      assert.equal(await automated.locator('#revealed').inputValue(), 'resumed')
      assert.equal(downloaded, false)
      await post('close')
      await assert.rejects(get('snapshot'), {status:404})
      assert.deepEqual(await tabs(), [])
      assert.equal(userTab.isClosed(), false)
      const revoked = await dispatch('POST', '/navigate', {url, job})
      await worker.evaluate(async () => {
        const tab = (await chrome.tabs.query({})).find(t => t.groupId >= 0)
        await chrome.tabs.ungroup(tab.id)
      })
      for (let i=0;i<35 && (await tabs()).length;i++) await delay(100)
      assert.deepEqual(await tabs(), [])
      await assert.rejects(dispatch('GET','/tabs/' + revoked.tabId + '/snapshot'), {status:404})
      await dispatch('POST', '/navigate', {url, job})
      await pause()
      assert.equal(userTab.isClosed(), false)
      assert.deepEqual(await tabs(), [])
      await dispatch('POST', '/navigate', {url, job})
      await context.close()
      for (let i=0;i<30 && (await tabs()).length;i++) await delay(100)
      assert.deepEqual(await tabs(), [])
    } finally {
      await pause()
    }
  })
