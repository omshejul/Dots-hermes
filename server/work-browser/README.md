# Menaka Work

The Mac runs signed Google Chrome with a separate data directory. Work pages share sessions with the work window. Public pages get clean temporary contexts on Mac or VPS. Only explicitly tagged automated tabs can be viewed remotely. Manual tabs and personal Chrome remain separate. The user handles sign-in on the Mac. Use dedicated work accounts. This is profile separation, not OS isolation.

The [standalone live viewer](live-browser/README.md) adapts T3's MIT handoff code and Playwright's mobile emulation and JPEG screencast. Only a foreground phone watcher receives images. The Mac maintains one outbound SSH session. The VPS starts its own sandboxed Chromium only on demand. No browser ports are forwarded. The owner-only Unix sockets are accessible to the VPS account and its administrators. Use trusted hosts.

Install from tested fresh main checkouts, starting on the VPS. Use Node 20+ and npm on both hosts. Run `sh server/work-browser/install-vps.sh /absolute/path/to/chrome-headless-shell`. The binary must support the Chromium sandbox. This installs the user service menaka-browser.service and the owner-only CLI and SSH helper.

On the Mac with signed Chrome and an existing noninteractive SSH alias with verified host key, run `python3 server/work-browser/install-mac.py HOST_ALIAS`. Open Menaka Work from user Applications. Pause closes automated tabs and disconnects remote work access. Resume restores it. The Mac must be awake and the user logged in. Pause has no effect on the independent VPS guest browser.

From the VPS, try `menaka-work public-open https://example.org`, `menaka-work text TAB` and `menaka-work close TAB` with the returned ID. Use vps-open for the VPS and open only for authorized work lookups. Use --job JOB from the current delegation to show a tab in the app. Untagged checks stay private. Agents can use desktop TAB, mobile TAB and --desktop on open. Phone takeover requires a fresh look at the page before continuing. Inactive automation tabs expire after 15 minutes.

For tests run `npm ci --ignore-scripts`, `MENAKA_TEST_CHROME=/absolute/path/to/chrome node --test --test-concurrency=1 test-*.mjs` and `python3 -IB -m unittest discover -s .` here. Stop the Mac service with `launchctl bootout gui/$(id -u)/app.menaka.work-browser` and remove its plist from the user LaunchAgents folder to prevent restart. Stop the VPS service with `systemctl --user disable --now menaka-browser`. Keep the profile private.
