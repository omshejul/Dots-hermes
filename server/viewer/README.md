# Chat viewer

View saved chats in a browser, styled like the Android app (`/`) and Instagram (`/instagram`). It can't send, react or mark anything as read.

```
while ! ssh -t -o ServerAliveInterval=15 -L 8130:localhost:8130 shruti-eu 'python3 -I -B ~/.local/share/menaka-viewer/viewer.py'; do sleep 2 || break; done
```

Open the link it prints. If the connection drops, it reconnects and the open tab carries on. Ctrl+C closes the viewer. No chats are saved on the computer.

## Phone and laptop

The Mac mini keeps the same SSH command open with [app.menaka.viewer.plist](app.menaka.viewer.plist) and shares it on the private Tailscale network with `tailscale serve --bg --https=8444 http://127.0.0.1:8131`. Never use Funnel. Only devices in `devices.json` beside `viewer.py` get in, and they still need the key:

```
{"host": "<mini name>.ts.net:8444", "devices": {"<Tailscale IPv4>": "iPhone", "<Tailscale IPv6>": "iPhone"}}
```

Restart after changing it: `launchctl kickstart -k gui/$(id -u)/app.menaka.viewer`. To stop sharing: `launchctl bootout gui/$(id -u)/app.menaka.viewer` and `tailscale serve --https=8444 off`.

## Notes

- `viewer.py` reads `~/.hermes/platforms/dots/history.db` and `~/.hermes/instagram.db` in SQLite read-only mode. The pages check for changes every four seconds while visible.
- The VPS blocks forwarding Unix sockets for this account, so it uses a localhost port and a random key. Delete `key` beside `viewer.py` to change the link.
- Reel and post pictures are the public previews Instagram gives anyone, fetched by the VPS without cookies or an account and kept in `previews`. Private or deleted posts show only their caption and link. A saved reaction doesn't record which message it was on.
- The pages live in `web/viewer` and reuse the web client's bubbles.

To update it, from a clean checkout of main:

```
cd web && npm ci && npm run build:viewer && cd ..
rsync -a --delete web/dist-viewer/ shruti-eu:.local/share/menaka-viewer/site/
rsync -a server/viewer/viewer.py shruti-eu:.local/share/menaka-viewer/
```

Test with `python3 -I -B server/viewer/test_viewer.py`.
