# Menaka Test

Open an HTTPS address and tap **Take over**. The new tab shares Menaka Work’s sign-ins on the Mac mini. Signing out or changing an account affects the live browser too. **Hand back** returns to viewing. Closing the viewer closes only that tab. **Demo chat** stays local.

- Run `python3 tools/browser-demo/android/build.py test` from a clean Android checkout with the SDK and Gradle dependencies available.
- From a fresh checkout matching GitHub main, run the same command with `release` instead of `test`. Supply a random 64-character lowercase hex value in MENAKA_BROWSER_TEST_TOKEN and the existing demo signing files in ~/.config/dots-android/demo-only. Keep the APK private. It contains that test credential.
- The VPS uses its installed Dots plugin and existing Mac relay. Run `python -B -m unittest -v test_bridge` from the bridge directory with the Hermes interpreter. Install bridge.py and a mode 0600 token file in the paths named by the service, each under a private directory. Install the systemd units, enable only the socket, and include the Caddy handler in the Menaka site before the fallback.
- The signed-in profile requires the previously paired installation. Keep its verified installation UUID in the adjacent mode 0600 token.device file, without a newline. A missing file denies access. Disabling the test socket and stopping its service revokes access. The regular gateway needs no restart.
