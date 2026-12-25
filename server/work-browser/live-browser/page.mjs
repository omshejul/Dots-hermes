// One controller per explicitly owned Playwright page. No discovery, storage or transport.
import { SessionControl } from './session-control.mjs'

const desktopSize = { width: 1280, height: 800 }
const maxFrame = 180 * 1024 // 240 KiB base64, below the relay's JSON line limit
const keys = new Set(['Enter','Backspace','Delete','Tab','Escape','ArrowUp','ArrowDown','ArrowLeft','ArrowRight'])
const valid = (condition, status = 400) => {
  if (!condition) throw Object.assign(new Error('Invalid live request'), { status })
}
// A command can be queued behind navigation on SSH or behind another input.
// Reject it at execution time too, before the gateway's four-second timeout.
function fresh(expires) {
  const remaining = expires - Date.now()
  valid(Number.isSafeInteger(expires) && remaining > 0 && remaining <= 5000, 409)
}
const fraction = n => Number.isFinite(n) && n >= 0 && n <= 1

export class LivePage {
  constructor(page, cdp, phone, invalidate = () => {}) {
    this.page = page
    this.cdp = cdp
    this.phone = phone
    this.control = new SessionControl(null, () => {
      this.latest = null
      this.lastFrame = 0
      invalidate()
    })
    this.watchers = new Map()
    this.serial = 0
    this.casting = false
    this.latest = null
    this.desktop = false
    this.viewport = phone.viewport
    this.lastFrame = 0
    this.stream = 0
    // Chrome reports pushState / hash changes separately. Only a real
    // document commit replaces the control generation and invalidates refs.
    cdp.on('Page.frameNavigated', ({frame}) => {
      if (!frame.parentId && !this.control.closed) this.control.changeOwner(this.control.controller)
    })
    page.once('close', () => {
      this.latest = null
      this.casting = false
      this.stream++
      for (const timer of this.watchers.values()) clearTimeout(timer)
      this.control.close().catch(() => {})
    })
  }

  async layout(desktop, resize = false) {
    const epoch = this.control.generation
    if (!this.enabled) {
      await this.cdp.send('Page.enable')
      this.enabled = true
    }
    valid(typeof desktop === 'boolean')
    // Playwright screencasts round dimensions down to the next even pixel.
    const {width, height} = desktop ? desktopSize : this.phone.viewport
    const size = {width: width & ~1, height: height & ~1}
    await this.stopCast()
    await this.cdp.send('Emulation.setDeviceMetricsOverride', {
      ...size, mobile: !desktop, screenWidth: size.width, screenHeight: size.height,
      deviceScaleFactor: 1
    })
    await this.cdp.send('Emulation.setTouchEmulationEnabled', { enabled: !desktop })
    await this.cdp.send('Emulation.setUserAgentOverride', {
      userAgent: desktop ? '' : this.phone.userAgent
    })
    this.desktop = desktop
    this.viewport = size
    if (resize && epoch === this.control.generation) this.control.changeOwner(this.control.controller)
  }

  // Check only on initial navigation. Never reload or lose a form on handoff.
  async adapt() {
    if (this.desktop) return
    const wide = async () => {
      const {cssLayoutViewport, cssContentSize} = await this.cdp.send('Page.getLayoutMetrics')
      return cssLayoutViewport.clientWidth > this.viewport.width * 1.25
        || cssContentSize.width > this.viewport.width * 1.5
    }
    if (await wide()) {
      await new Promise(resolve => setTimeout(resolve, 300))
      if (await wide()) await this.layout(true)
    }
  }

  status() {
    const host = new URL(this.page.url()).hostname
    return { host, desktop: this.desktop, epoch: this.control.generation,
      owner: this.control.controller, ...this.viewport }
  }

  async capture() {
    const generation = this.control.generation
    if (this.casting && this.castGeneration !== generation) await this.stopCast()
    if (!this.casting) {
      this.castGeneration = generation
      this.casting = true
      const stream = ++this.stream
      const onFrame = ({data}) => {
        if (!this.casting || stream !== this.stream || generation !== this.control.generation
            || data.length > maxFrame || Date.now() - this.lastFrame < 90) return
        // Like agent-browser, hold only the latest JPEG. Do not enqueue a video.
        const encoded = data.toString('base64')
        this.lastFrame = Date.now()
        if (encoded !== this.latest?.data) this.latest = { data: encoded, frame: ++this.serial }
      }
      try {
        await this.page.screencast.start({
          onFrame, quality: 56, fps: 8, size: this.viewport
        })
      } catch {
        this.casting = false
      }
    }
    // Static or background pages may not emit a frame until the next paint.
    if (!this.latest || Date.now() - this.lastFrame > 1800) {
      for (const quality of [54, 24, 10]) {
        const {data} = await this.cdp.send('Page.captureScreenshot', {
          format: 'jpeg', quality, captureBeyondViewport: false
        })
        if (generation !== this.control.generation) return
        if (data.length <= maxFrame * 4 / 3) {
          if (this.latest?.data !== data) this.latest = { data, frame: ++this.serial }
          this.lastFrame = Date.now()
          break
        }
      }
    }
  }

  async stopCast() {
    this.latest = null
    this.lastFrame = 0
    if (!this.casting) return
    this.casting = false
    await this.page.screencast.stop().catch(() => {})
  }

  async stop(owner) {
    clearTimeout(this.watchers.get(owner))
    this.watchers.delete(owner)
    await this.control.disconnect(owner)
    if (!this.watchers.size) await this.control.system(() => this.watchers.size ? undefined : this.stopCast())
  }

  renew(owner) {
    clearTimeout(this.watchers.get(owner))
    const timer = setTimeout(() => this.stop(owner).catch(() => {}), 15000)
    this.watchers.set(owner, timer.unref())
  }

  async input({action, x, y, dy, text, key, desktop, expires, epoch}) {
    fresh(expires)
    if (action === 'viewport') {
      return this.layout(desktop, true)
    }
    if (action === 'key') {
      valid(keys.has(key))
      return this.page.keyboard.press(key)
    }
    if (action === 'type') {
      valid(typeof text === 'string' && text.length > 0 && text.length <= 2000)
      return this.page.keyboard.insertText(text)
    }
    valid(fraction(x) && fraction(y))
    const {cssVisualViewport: view} = await this.cdp.send('Page.getLayoutMetrics')
    fresh(expires)
    valid(epoch === this.control.generation, 409)
    const point = { x: Math.min(x * view.clientWidth, view.clientWidth - 1),
      y: Math.min(y * view.clientHeight, view.clientHeight - 1) }
    if (action === 'click') {
      if (this.desktop) return this.page.mouse.click(point.x, point.y)
      await this.cdp.send('Input.dispatchTouchEvent', {type:'touchStart', touchPoints:[point]})
      return this.cdp.send('Input.dispatchTouchEvent', {type:'touchEnd', touchPoints:[]})
    }
    valid(action === 'scroll' && Number.isFinite(dy) && Math.abs(dy) <= 5)
    return this.cdp.send('Input.dispatchMouseEvent', {
      type: 'mouseWheel', ...point, deltaX: 0, deltaY: dy * view.clientHeight
    })
  }

  async live(request) {
    const {action, owner, epoch, lastFrame} = request
    valid(typeof owner === 'string' && /^[a-zA-Z0-9_-]{1,128}$/.test(owner))
    if (action === 'stop') {
      await this.stop(owner)
      return this.status()
    }
    valid(!this.control.controller || this.control.controller === owner, 423)
    if (action === 'watch') {
      this.renew(owner)
      await this.control.system(async () => {
        valid(this.watchers.has(owner) && (!this.control.controller || this.control.controller === owner), 423)
        await this.capture()
      })
      valid(this.watchers.has(owner) && (!this.control.controller || this.control.controller === owner), 423)
      return { ...this.status(), ...(this.latest?.frame === lastFrame ? {} : this.latest) }
    }
    valid(epoch === this.control.generation, 409)
    if (action === 'take') {
      fresh(request.expires)
      try {
        await this.control.take(owner)
        fresh(request.expires)
      } catch (error) {
        await this.control.disconnect(owner)
        throw error
      }
      this.renew(owner)
    } else if (action === 'release') {
      await this.control.release(owner)
    } else {
      valid(this.control.controller === owner, 403)
      fresh(request.expires)
      this.renew(owner)
      try {
        await this.control.human(owner, () => this.input(request))
      } catch (error) {
        // OpenClaw can report a document change after input already took effect.
        // Discard stale pixels and queued input. Never replay the action.
        if (!error.message?.includes('document changed while the command was in flight')
            || this.control.closed || this.control.controller !== owner) throw error
        if (epoch === this.control.generation) this.control.changeOwner(owner)
      }
      this.lastFrame = 0
    }
    return this.status()
  }
}
