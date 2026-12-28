# Chat viewer

View saved chats in a browser, styled like the Android app (`/`) and Instagram (`/instagram`). It can't send, react or mark anything as read.

It runs on the EU server as the user service [menaka-viewer.service](menaka-viewer.service), shared inside the private Tailscale network on port 8444. Never use Funnel. Only devices in `devices.json` get in, and they need the key once, through `https://<host>/open?<key>`.

It lives in `~/.local/share/menaka-viewer-eu` with `viewer.py`, `site`, `key` and `devices.json`:

```
{"host": "<server name>.ts.net:8444", "devices": {"<Tailscale IPv4>": "iPhone", "<Tailscale IPv6>": "iPhone"}}
```

On the server, with `ts` as `sudo /opt/shruti-tailscale/usr/bin/tailscale --socket=/run/shruti-ts/tailscaled.sock`:

- Share: `ts serve --bg --https=8444 http://127.0.0.1:8132`. Stop sharing: `ts serve --https=8444 off`. Never `serve reset`, since T3 uses the same Tailscale.
- After changing devices or the key: `systemctl --user restart menaka-viewer`.

## Notes

- `viewer.py` reads `~/.hermes/platforms/dots/history.db` and `~/.hermes/instagram.db` in SQLite read-only mode. The pages check for changes every four seconds while visible.
- Tailscale replaces `X-Forwarded-For` with the real device address. Programs on the server itself could fake it, so the key is still needed. Delete `key` to change the link.
- Browsers share cookies between ports. The key cookie only covers `/chats/`, so T3 on the same host never receives it.
- Without `--stay`, `viewer.py` still runs for the length of an SSH command that forwards port 8130.
- Reel and post pictures are the public previews Instagram gives anyone, fetched by the VPS without cookies or an account and kept in `previews`. Private or deleted posts show only their caption and link. A saved reaction doesn't record which message it was on.
- The pages live in `web/viewer` and reuse the web client's bubbles.

To update it, from a clean checkout of main:

```
cd web && npm ci && npm run build:viewer && cd ..
rsync -a --delete web/dist-viewer/ shruti-eu:.local/share/menaka-viewer-eu/site/
rsync -a server/viewer/viewer.py shruti-eu:.local/share/menaka-viewer-eu/
ssh shruti-eu systemctl --user restart menaka-viewer
```

Test with `python3 -I -B server/viewer/test_viewer.py`.
