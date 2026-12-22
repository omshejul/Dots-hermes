// Only the signed OpenClaw extension connects over loopback. Playwright's
// browser transport is in-process, with no CDP socket or HTTP control API.
import { createServer } from 'node:http'
import { once } from 'node:events'
import { randomBytes } from 'node:crypto'
import { existsSync, readFileSync, writeFileSync, rmSync } from 'node:fs'
import { WebSocketServer } from 'ws'
import { ExtensionRelayBridge, BrowserRelayAuthV2Authority, authenticateExtensionWebSocket,
  BROWSER_RELAY_EXTENSION_SUBPROTOCOL as protocol } from './openclaw/bridge.mjs'

const official = 'kcdjddhmeafeomebliikmbpblkmkfoig'
const config = 'extension.pair'

// A user may share extra tabs in OpenClaw settings. Never expose those to
// Playwright. Only allow IDs acknowledged for our own new, blank tabs.
export function tabScope() {
  const pending = new Set(), granted = new Set()
  return {
    outbound(raw) {
      const m = JSON.parse(raw)
      if (m.type === 'createTab') {
        if (m.url !== 'about:blank') throw new Error('Expected an empty work tab')
        pending.add(m.seq)
        return JSON.stringify({ ...m, background: true, focus: false })
      }
      if ('tabId' in m && !granted.has(m.tabId)) throw new Error('Tab unavailable')
      return raw
    },
    inbound(raw) {
      const m = JSON.parse(raw)
      if (m.type === 'hello' || m.type === 'tabs') {
        m.tabs = m.tabs.filter(tab => granted.has(tab.tabId))
        const present = new Set(m.tabs.map(tab => tab.tabId))
        for (const id of granted) if (!present.has(id)) granted.delete(id)
        return JSON.stringify(m)
      }
      if ((m.type === 'result' || m.type === 'error') && pending.delete(m.seq) &&
          m.type === 'result' && Number.isSafeInteger(m.result?.tabId)) granted.add(m.result.tabId)
      if ('tabId' in m && !granted.has(m.tabId)) return null
      if (m.type === 'detached') granted.delete(m.tabId)
      return raw
    }
  }
}

function transport(bridge) {
  let closed = false
  const pipe = {
    send(msg) { if (!closed) client.onMessage(JSON.stringify(msg)) },
    close() {
      if (closed) return
      closed = true
      client.onClose().catch(() => {})
      pipe.onclose?.('Work connection ended')
    }
  }
  const client = bridge.attachCdpClientSocket({
    bufferedAmount: 0, close: pipe.close,
    send(raw) { queueMicrotask(() => { if (!closed) pipe.onmessage?.(JSON.parse(raw)) }) }
  })
  return pipe
}

export async function startExtension(extensionId = official) {
  const saved = existsSync(config) ? readFileSync(config, 'utf8').trim() : ''
  const match = saved.match(/^ws:\/\/127\.0\.0\.1:(\d+)\/extension#([a-f0-9]{64})$/)
  if (saved && !match) throw new Error('Invalid local pairing file')
  const token = match?.[2] ?? randomBytes(32).toString('hex')
  const authority = new BrowserRelayAuthV2Authority(token)
  const server = createServer((_, res) => res.writeHead(404).end())
  const wss = new WebSocketServer({ noServer: true, maxPayload: 8 * 1024 * 1024, perMessageDeflate: false })
  const bridge = new ExtensionRelayBridge()
  rmSync('extension.connected', { force: true })
  let current, client
  server.on('upgrade', (req, socket, head) => {
    if (req.url !== '/extension' || req.headers.host !== '127.0.0.1:' + server.address().port ||
        req.headers.origin !== 'chrome-extension://' + extensionId ||
        req.headers['sec-websocket-protocol'] !== protocol || wss.clients.size >= 4) {
      socket.destroy()
      return
    }
    wss.handleUpgrade(req, socket, head, ws => {
      authenticateExtensionWebSocket({ ws, authority, source: '127.0.0.1', resource: '/extension',
        prepareAuthenticated: async () => () => {
          if (current) { ws.close(4000, 'Already paired'); return }
          current = ws
          let ready = false
          const scope = tabScope()
          const ext = bridge.attachExtensionSocket({
            get bufferedAmount() { return ws.bufferedAmount },
            send(raw) { ws.send(scope.outbound(raw)) },
            close(code, reason) { ws.close(code, reason) }
          }, () => ws.terminate())
          ws.once('close', () => {
            current = undefined
            rmSync('extension.connected', { force: true })
            ext.onClose()
            client?.close()
            client = undefined
          })
          ws.on('message', (bytes, binary) => {
            if (binary) { ws.terminate(); return }
            try {
              const raw = scope.inbound(bytes.toString())
              if (raw) ext.onMessage(raw)
              if (!ready && bridge.extensionConnected) {
                ready = true
                writeFileSync('extension.connected', '', {mode: 0o600})
                writeFileSync('extension.paired', '', {mode: 0o600})
              }
            } catch { ws.terminate() }
          })
        }
      })
    })
  })
  server.listen(Number(match?.[1] ?? 0), '127.0.0.1')
  await once(server, 'listening')
  if (!saved) writeFileSync(config, 'ws://127.0.0.1:' + server.address().port + '/extension#' + token,
    {flag:'wx', mode:0o600})
  return {
    get connected() { return bridge.extensionConnected },
    async connect(chromium) {
      if (!await bridge.waitForExtensionConnection(new AbortController().signal, 11000))
        throw Object.assign(new Error('Work extension offline'), {status:503})
      const pipe = client = transport(bridge)
      try {
        return await chromium.connectOverCDP(pipe, { noDefaults: true, timeout: 6000 })
      } catch (error) { pipe.close(); throw error }
    },
    stop() {
      for (const ws of wss.clients) ws.terminate()
      client?.close()
      bridge.dispose()
      authority.dispose()
      wss.close()
      server.close()
    }
  }
}
