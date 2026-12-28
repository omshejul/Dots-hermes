# Menaka Work

The Mac opens regular Google Chrome in a dedicated work directory, without a debugging port. Work tabs share the work window's sign-ins. The public Mac and VPS browsers start on demand with fresh contexts. Only tagged automated tabs appear on the phone. Keep personal accounts out of this profile.

The [standalone live viewer](live-browser/README.md) adapts T3's MIT handoff code and Playwright's mobile emulation and JPEG screencast. Only a foreground phone watcher receives images. The Mac maintains one outbound SSH session. The VPS starts its own sandboxed Chromium only on demand. No browser ports are forwarded. The owner-only Unix sockets are accessible to the VPS account and its administrators. Use trusted hosts.

Install from tested fresh main checkouts, starting on the VPS. Use Node 20+ and npm on both hosts. Run `sh server/work-browser/install-vps.sh /absolute/path/to/chrome-headless-shell`. The binary must support the Chromium sandbox. This installs the user service menaka-browser.service and the owner-only CLI and SSH helper.

On the Mac with signed Chrome and a noninteractive SSH alias with verified host key, run `python3 server/work-browser/install-mac.py HOST_ALIAS`. Keep the Mac awake and the user logged in.

1. Save your work and quit the old work instance once. Open Menaka Work from Applications in your home folder.
2. Open Browser lets you sign in directly on the sites. Chrome Sync stays off.
3. Click Set Up and add [OpenClaw](https://chromewebstore.google.com/detail/openclaw/kcdjddhmeafeomebliikmbpblkmkfoig) in that window. Chrome asks for permission once. Pairing happens locally.
4. In the OpenClaw extension choose Settings → Selected tabs. Reopen Menaka Work for Pause or Resume. Pause closes Menaka's tabs and disconnects remote Mac access. The VPS guest stays available.

The native messaging host is registered inside the work directory only. The local relay uses OpenClaw's [MIT bridge](openclaw/LICENSE) and mutual authentication on loopback. Keep extension.pair private. The helper discards manual tab listings even under OpenClaw's default All tabs setting. It grants control only for new blank tabs it requested. Chrome may show its debugger indicator during use. To undo an extension disconnect, open the extension's Settings and choose Use local OpenClaw.

Use trusted work sites. Requests intercepted in Menaka's tabs must pass public HTTPS checks. The extension cannot override service workers or set a browser-wide download policy. It blocks common downloads in those tabs. The profile shares the Mac user account and is not a security sandbox.

From the VPS, try `menaka-work public-open https://example.org`, `menaka-work text TAB` and `menaka-work close TAB` with the returned ID. Use vps-open for the VPS and open only for authorized work tasks. Use --job JOB from the current delegation to show a tab in the app. Untagged checks stay private. Agents can use desktop TAB, mobile TAB and --desktop on open. Use fill TAB REF TEXT for nonsecret fields, press TAB KEY for Enter, arrows and shortcuts, look TAB to save a picture of the page (delete the file after viewing), click TAB X Y for a point in that picture, scroll TAB down|up, select TAB REF LABEL for a native dropdown, and click TAB REF for buttons. Keep background jobs read-only. Only submit when explicitly authorized, then check the result without repeating an uncertain action. Leave sign-in and human verification to the owner. Phone takeover requires a fresh look at the page before continuing. Inactive automation tabs expire after 15 minutes.

Run `npm ci --ignore-scripts`, `node --test --test-concurrency=1 test-*.mjs` and `python3 -IB -m unittest discover -s .` here. For the live tests on macOS set MENAKA_TEST_CHROME to Chrome for Testing and MENAKA_TEST_EXTENSION to the absolute path of an unpacked OpenClaw 2.3.2 store build. Tests use disposable profiles and public fixtures.

Stop the Mac service with `launchctl bootout gui/$(id -u)/app.menaka.work-browser` and remove its plist from the user LaunchAgents folder to prevent restart. Stop the VPS service with `systemctl --user disable --now menaka-browser`.
