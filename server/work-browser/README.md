# Menaka Work

The Mac runs signed Google Chrome with a separate data directory. The work browser shares cookies with its own manual window. A public lookup gets a new disposable context. Neither exposes a tab list, shell, arbitrary script, clipboard or file tool. The owner handles login and verification. A work login may give the assistant access to that account. Use dedicated accounts and keep unrelated sessions elsewhere.

One per-user LaunchAgent maintains an outbound SSH session. No inbound Mac connection or SSH forwarding is needed. Only the VPS account and its administrators can use the Unix socket. No approval lives in a site or page. The owner chat controls what Menaka should look up. This is profile separation, not an OS sandbox. As with normal Chrome, popup and site traffic can reach the network. Use a trusted Mac and VPS account.

From a tested clean main checkout in this directory on the VPS, run

```sh
install -d -m 700 ~/.config/menaka-work ~/.local/lib/menaka
install -m 700 serve-work-browser ~/.local/lib/menaka/
install -m 700 menaka-work ~/.local/bin/
```

On a Mac with Google Chrome, Node 22+, npm and an existing noninteractive SSH alias with a verified host key, run `python3 install-mac.py HOST_ALIAS` here. Open Menaka Work in the user Applications folder. Pause ends remote access, leaving the local work browser available. Resume restores the connection. Quit Chrome from the work instance when done. The Mac must be awake with the user logged in.

For a smoke check on the VPS, use `menaka-work public-open https://example.org`, then `menaka-work text TAB` and `menaka-work close TAB` with the returned ID. Use the separate `open` command only for authorized work lookups. Only act on refs from `snapshot TAB`. Unused automation tabs expire after 15 minutes.

Check changes with `node --test --test-concurrency=1 test-browser.mjs` after `npm ci`, and `python3 -IB -m unittest discover -s .`. Stop the Mac service with `launchctl bootout gui/$(id -u)/app.menaka.work-browser` and remove its plist from the user LaunchAgents folder to prevent restart at login. Keep the profile private.
