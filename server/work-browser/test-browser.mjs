import test from 'node:test'
import assert from 'node:assert/strict'
import { controls, publicSite, dispatch } from './browser.mjs'

const resolveTo = (...addresses) => async () => addresses.map(address => ({ address }))
test('only public HTTPS with a public DNS answer', async () => {
  for (const url of ['file:///etc/hosts', 'data:,test', 'http://example.org', 'https://localhost',
    'https://localhost.', 'https://service.local', 'https://user:pass@example.org', 'https://example.org:8443']) {
    await assert.rejects(publicSite(url, resolveTo('8.8.8.8')))
  }
  for (const ip of ['127.0.0.1', '10.0.0.1', '192.168.1.2', '169.254.169.254', '::1', '::ffff:127.0.0.1', 'fd00::1']) {
    await assert.rejects(publicSite('https://example.org', resolveTo('8.8.8.8', ip)))
  }
  await publicSite('https://example.org', resolveTo('8.8.8.8'))
})
test('no listing, arbitrary scripts, private tabs or unknown methods', async () => {
  for (const path of ['/tabs', '/cookies', '/clipboard', '/upload', '/evaluate', '/admin',
    '/tabs/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa/text', '/tabs/current/close']) {
    await assert.rejects(dispatch('GET', path, {}), { status: 404 })
  }
  await assert.rejects(dispatch('POST', '/navigate', {url: 'file:///etc/hosts'}))
})
test('control labels exclude the value, links and non-actionable text', () => {
  const snapshot = '- textbox "Find" [ref=e6]: private input\n- link "Details" [ref=e7]\n'
    + '    - /url: /private\n- text "private" [ref=e8]'
  assert.deepEqual(controls(snapshot).nodes, [
    { role:'textbox', name:'Find', ref:'e6' }, { role:'link', name:'Details', ref:'e7' }
  ])
})
