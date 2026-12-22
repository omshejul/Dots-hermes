# Live browser

Use the controller for one Playwright Chromium page in an isolated context. It depends on Playwright Core 1.66.1, has no app imports and needs no server, display recorder or public port. Copy this folder and retain LICENSE-t3. The host owns authentication, navigation policy, tab discovery and page cleanup.

```js
import { devices } from 'playwright-core'
import { LivePage } from './live-browser/page.mjs'

const cdp = await page.context().newCDPSession(page)
const tab = new LivePage(page, cdp, devices['Pixel 7'], invalidateRefs)
await tab.layout(false)
await page.goto(publicUrl)
await tab.adapt()
const frame = await tab.live({ action: 'watch', owner })
const grant = await tab.live({ action: 'take', owner, epoch: frame.epoch, expires: Date.now()+3500 })
await tab.live({ action: 'click', owner, epoch: grant.epoch, expires: Date.now()+3500, x: 0.5, y: 0.3 })
await tab.live({ action: 'release', owner, epoch: grant.epoch })
await tab.live({ action: 'stop', owner })
await tab.control.agent(null, () => page.close())
```

Wrap **all** automation, including reads, resize and close, in control.agent. On an interruption check a fresh snapshot before another action. Track ownership with a private random connection ID. Never forward a raw owner token or debug endpoint to a client. Stop immediately on disconnect. Inactivity releases control after 15 seconds. Closing the page invalidates queued work.

Call watch while visible, passing optional lastFrame. Replies include host, viewport width and height, desktop, epoch, owner and, when changed, frame and base64 JPEG data. Replies carry no page title or URL. Only the latest frame is held. Keep displayed image and input coordinates aligned. Width and height are even for video. Frames above 180 KiB fall back to reduced JPEG quality.

Use current epoch for take, release, click, scroll, type, key and viewport. Take and input require expires in Unix milliseconds, up to 5 seconds ahead. New top-level documents invalidate pending actions and frames. Click and scroll send x and y as fractions of the image, scroll adds dy as a viewport fraction. Type uses text. Key accepts navigation/editing keys. Viewport uses desktop boolean, changes epoch and avoids refreshing the document. Automatic desktop detection only inspects initial persistent overflow. Server-rendered desktop versions may require opening with desktop selected.

Based on [T3 SessionControl](https://github.com/pingdotgg/t3code/blob/7d71ff4045cd6de1496a5296b903b09c7f2451f6/apps/server/src/preview/SessionControl.ts) under MIT. Uses [Playwright screencasting](https://playwright.dev/docs/api/class-screencast) and [agent-browser’s latest-frame approach](https://github.com/vercel-labs/agent-browser/blob/main/docs/content/docs/streaming.mdx).
