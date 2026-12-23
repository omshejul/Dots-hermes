# Menaka Test

Open a public HTTPS address and tap **Take over** to try the Mac mini browser. **Hand back** returns to viewing. Closing the page ends the guest session. **Demo chat** uses local examples. This build never pairs with the owner chat or the signed-in browser.

- Run `python3 tools/browser-demo/android/build.py test` from a clean Android checkout with the SDK and Gradle dependencies available.
- From a fresh checkout matching GitHub main, run the same command with `release` instead of `test`. Supply a random 64-character lowercase hex value in MENAKA_BROWSER_TEST_TOKEN and the existing demo signing files in ~/.config/dots-android/demo-only. Keep the APK private. It contains that test credential.
- The VPS uses its installed Dots plugin and existing Mac relay. Run `python -B -m unittest -v test_bridge` from the bridge directory with the Hermes interpreter. Install bridge.py and a mode 0600 token file in the paths named by the service, each under a private directory. Install the systemd units, enable only the socket, and include the Caddy handler in the Menaka site before the fallback.
- First use binds access to one installation. To replace it, stop the test socket and service, rotate the token, clear the adjacent token.device and start the socket again. Disabling the test socket and stopping its service revokes access. The regular gateway needs no restart.
