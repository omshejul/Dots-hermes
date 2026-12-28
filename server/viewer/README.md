# Chat viewer

View saved chats in a browser, styled like the Android app (`/`) and Instagram (`/instagram`). It can't send, react or mark anything as read.

```
while ! ssh -t -o ServerAliveInterval=15 -L 8130:localhost:8130 shruti-eu 'python3 -I -B ~/.local/share/menaka-viewer/viewer.py'; do sleep 2 || break; done
```

Open the link it prints. If the connection drops, it reconnects and the open tab carries on. Ctrl+C closes the viewer. Nothing keeps running on the server and no chats are saved on the computer.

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
