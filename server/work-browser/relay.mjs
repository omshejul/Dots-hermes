import { spawn } from 'node:child_process'
import { existsSync, watch } from 'node:fs'
import { createInterface } from 'node:readline'
import { dispatch, expire, pause, setWorkRelay } from './browser.mjs'
import { startExtension } from './extension.mjs'

process.umask(0o077)
const workRelay = await startExtension()
setWorkRelay(workRelay)
const host = process.argv[2]
if (!/^[a-zA-Z0-9][\w.-]+$/.test(host)) process.exit(2)
let tunnel, busy = false, stopping = false
const paused = () => existsSync('paused')

// Only the existing non-interactive SSH login is needed. No incoming Mac
// connection, port forwarding, remote shell on the Mac or browser port on VPS.
function link() {
  if (paused() || stopping || tunnel) return
  const child = spawn('/usr/bin/ssh', ['-a', '-x', '-T', '-S', 'none', '-oBatchMode=yes',
    '-oStrictHostKeyChecking=yes', '-oClearAllForwardings=yes', '-oConnectTimeout=10',
    '-oServerAliveInterval=20', '-oServerAliveCountMax=3', host,
    'exec ~/.local/lib/menaka/serve-work-browser'], { stdio: ['pipe','pipe','ignore'] })
  tunnel = child
  child.stdin.on('error', () => child.kill())
  child.once('exit', () => {
    if (child === tunnel) tunnel = null
    if (!stopping) setTimeout(link, 10000)
  })
  // The VPS helper submits one request at a time. Never replay a failed action.
  createInterface({ input: child.stdout }).on('line', async line => {
    if (busy || paused() || stopping || child !== tunnel || line.length > 16384) return child.kill()
    busy = true
    let reply
    try {
      const { method, path, body } = JSON.parse(line)
      reply = { status: 200, data: await dispatch(method, path.split('?')[0], body) }
    } catch (error) {
      reply = { status: error.status || 503, data: error.reason === 'humanControl' ? { held: true } : {} }
    } finally {
      busy = false
    }
    if (!paused() && !stopping && child === tunnel) child.stdin.write(JSON.stringify(reply) + '\n')
  })
}

watch('.', (_, file) => {
  if (file !== 'paused') return
  if (paused()) {
    tunnel?.kill()
    pause().catch(() => {})
  } else link()
})
process.on('SIGTERM', async () => {
  stopping = true
  tunnel?.kill()
  await pause().catch(() => {})
  workRelay.stop()
  process.exit()
})
setInterval(() => { link(); if (!busy) expire().catch(() => {}) }, 60000)
link()
