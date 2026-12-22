// Owner-only, guest-only loopback over a Unix socket. No listener on a network interface.
import { chmodSync, existsSync, lstatSync, mkdirSync, unlinkSync } from 'node:fs'
import { createServer } from 'node:http'
import { homedir } from 'node:os'
import { join } from 'node:path'
import { dispatch, expire, pause } from './browser.mjs'

process.umask(0o077)
if (process.platform !== 'linux' || !process.env.MENAKA_CHROME) process.exit(2)
const directory = join(homedir(), '.config', 'menaka-work')
mkdirSync(directory, { mode: 0o700, recursive: true })
const dir = lstatSync(directory)
if (!dir.isDirectory() || dir.uid !== process.getuid() || (dir.mode & 0o077)) process.exit(2)
const path = join(directory, 'vps.sock')
if (existsSync(path)) {
  if (!lstatSync(path).isSocket()) process.exit(2)
  unlinkSync(path)
}

// T3 serializes by page. Serialize guest browser open/close so that a last tab
// cannot shut Chrome down during the next launch. A viewer can still reserve
// control while an agent action is pending.
let lifecycle = Promise.resolve()
const server = createServer({ maxHeaderSize: 4096 }, async (req, res) => {
  const done = (status, payload = {}) => {
    res.writeHead(status, { 'Content-Type': 'application/json', 'Connection': 'close' })
    res.end(JSON.stringify(payload))
  }
  if (req.headers['transfer-encoding'] || Number(req.headers['content-length']) > 12288)
    return done(413)
  try {
    let raw = ''
    for await (const chunk of req) raw += chunk
    const body = raw ? JSON.parse(raw) : {}
    const route = req.url.split('?')[0]
    const run = () => dispatch(req.method, route, body)
    let request
    if (route === '/public-navigate' || route.endsWith('/close')) {
      request = lifecycle.then(run)
      lifecycle = request.catch(() => {})
    } else request = run()
    done(200, await request)
  } catch (err) {
    done(err.status || 503, err.reason === 'humanControl' ? { held: true } : {})
  }
})
server.requestTimeout = 10000
server.setTimeout(48000, socket => socket.destroy())
server.maxConnections = 10
server.listen(path, () => chmodSync(path, 0o600))
setInterval(() => { lifecycle = lifecycle.then(expire).catch(() => {}) }, 60000)
process.on('SIGTERM', async () => {
  server.close()
  await pause()
  process.exit()
})
