import test from 'node:test'
import assert from 'node:assert/strict'
import { setTimeout as delay } from 'node:timers/promises'
import { SessionControl } from './live-browser/session-control.mjs'
import { LivePage } from './live-browser/page.mjs'

test('T3 reserves immediately, drains running input and drops a queued agent close', async () => {
  const s = new SessionControl('worker')
  let finished = false
  const running = s.agent('worker', async () => { await delay(25); finished = true })
  await delay(1)
  const close = assert.rejects(s.agent('worker', () => assert.fail('stale close')), {status:409})
  const take = s.take('phone')
  assert.equal(s.controller, 'phone')
  await assert.rejects(s.agent('worker', () => {}), {status:423})
  await Promise.all([take, close, running])
  assert(finished)
  const release = s.release('phone')
  await release
  await s.agent('worker', async () => {})
  await s.close()
})

function size(base64) {
  const data = Buffer.from(base64, 'base64')
  for (let i=2; i<data.length; i+=2 + data.readUInt16BE(i+2)) {
    const marker = data.readUInt16BE(i)
    if ([0xffc0, 0xffc1, 0xffc2].includes(marker)) return [data.readUInt16BE(i+7),data.readUInt16BE(i+5)]
  }
  throw new Error('missing JPEG size')
}

test('Chromium mobile, live JPEG, controls, handback, viewport, and fixed-width fallback',
  {skip: !process.env.MENAKA_TEST_CHROME, timeout: 45000}, async () => {
  const {chromium,devices} = await import('playwright-core')
  const chrome = await chromium.launch({executablePath: process.env.MENAKA_TEST_CHROME,
    chromiumSandbox:true,headless:true})
  try {
    const context = await chrome.newContext({viewport:null, acceptDownloads:false})
    const page = await context.newPage()
    const cdp = await context.newCDPSession(page)
    const live = new LivePage(page, cdp, devices['Pixel 7'])
    await live.layout(false)
    await page.setContent('<meta name="viewport" content="width=device-width, initial-scale=1"><style>button{position:fixed;top:71%;left:75%;width:20%;height:20%}body{height:300vh}</style><input id="text"><button onclick="this.textContent=Number(this.textContent)+1;document.body.style.background=\'green\'">0</button>')
    await live.adapt()
    assert.equal(live.desktop,false)
    const owner='phone'
    const send = (action, body={}) => live.live({action, owner, epoch:live.control.generation, expires:Date.now()+3500, ...body})
    const first = await send('watch')
    assert.deepEqual(size(first.data), [412,838])
    await assert.rejects(send('take',{expires:Date.now()-1}), {status:409})
    const taken = await send('take')
    assert.equal(taken.owner,'phone')
    await assert.rejects(send('watch',{owner:'other'}), {status:423})
    await assert.rejects(send('click',{epoch:first.epoch,x:0.85,y:0.8}), {status:409})
    await assert.rejects(send('type',{text:'abc',owner:'other'}), {status:423})
    await assert.rejects(live.control.agent(null,() => {}), {status:423})
    const pending=live.control.system(()=>delay(120))
    await assert.rejects(send('click',{x:0.85,y:0.8,expires:Date.now()+55}),{status:409})
    await pending
    assert.equal(await page.locator('button').innerText(),'0')
    await send('click',{x:0.85,y:0.8})
    await delay(450)
    assert.equal(await page.locator('button').innerText(),'1')
    const changed=await send('watch',{lastFrame:first.frame})
    assert(changed.frame > first.frame && changed.data && changed.data !== first.data)
    assert.deepEqual(size(changed.data), [412,838])
    await send('scroll',{x:0.5,y:0.6,dy:0.5})
    await delay(180)
    assert(await page.evaluate(()=>window.scrollY>10))
    const switched=await send('viewport',{desktop:true})
    assert(switched.epoch > taken.epoch)
    await assert.rejects(send('click',{x:0.85,y:0.8,epoch:taken.epoch}), {status:409})
    await delay(180)
    const desktop=await send('watch')
    assert.deepEqual(size(desktop.data),[1280,800])
    await send('click',{x:0.85,y:0.8})
    assert.equal(await page.locator('button').innerText(),'2')
    await send('viewport',{desktop:false})
    await page.evaluate(()=>window.scrollTo(0,0))
    await delay(240)
    await send('click',{x:0.11,y:0.023})
    await send('type',{text:'café'})
    await send('key',{key:'Backspace'})
    assert.equal(await page.locator('input').inputValue(),'caf')
    const reset=await send('watch')
    assert.deepEqual(size(reset.data), [412,838])
    await send('release')
    assert.equal(live.latest,null)
    assert.equal(live.control.controller,null)
    await assert.rejects(send('type',{text:'abc'}), {status:403})
    await send('take')
    await send('stop')
    assert.equal(live.casting,false)
    assert.equal(live.latest,null)
    assert.equal(live.control.controller,null)
    await page.setContent('<main style="width:1250px">Desktop only</main>')
    await live.adapt()
    assert.equal(live.desktop,true)
    await page.route('https://fixture.test/**', route => route.fulfill({
      contentType:'text/html',
      body:'<body style="background:'+(route.request().url().endsWith('/next')?'red':'blue')+'"></body>'
    }))
    await page.goto('https://fixture.test/first')
    await send('take')
    const old=await send('watch')
    await page.evaluate(()=>{ location.hash='same-document' })
    await delay(60)
    assert.equal(live.control.generation,old.epoch)
    await page.evaluate(()=>{ setTimeout(()=>location.replace('/next'),100) })
    await page.waitForURL('https://fixture.test/next')
    await delay(80)
    assert(live.control.generation > old.epoch)
    assert.equal(live.latest,null)
    await assert.rejects(send('click',{x:0.8,y:0.9,epoch:old.epoch}),{status:409})
    const fresh=await send('watch')
    assert(fresh.data && fresh.data !== old.data)
    await send('stop')
  } finally { await chrome.close() }
})

test('a document change during a tap refreshes the view without replaying input', async () => {
  const events = []
  const page = { once() {}, url: () => 'https://example.org/' }
  const cdp = { on() {}, async send(method, params) {
    if (method === 'Page.getLayoutMetrics') return {cssVisualViewport: {clientWidth: 412, clientHeight: 838}}
    events.push(params.type)
    if (params.type === 'touchEnd') throw new Error('tab 1 document changed while the command was in flight; inspect the current page before retrying')
  }}
  const live = new LivePage(page, cdp, {viewport: {width:412, height:838}})
  const send = (action, epoch) => live.live({action, epoch, owner:'phone', expires:Date.now()+3500, x:.25, y:.5})
  const held = await send('take', 0)
  live.latest = {frame: 1}
  const result = await send('click', held.epoch)
  assert.equal(result.owner, 'phone')
  assert.ok(result.epoch > held.epoch)
  assert.equal(live.latest, null)
  await assert.rejects(send('click', held.epoch), {status:409})
  assert.deepEqual(events, ['touchStart','touchEnd'])
  cdp.send = async () => { throw new Error('access revoked') }
  await assert.rejects(send('click', result.epoch), /access revoked/)
  await send('stop', result.epoch)
})
