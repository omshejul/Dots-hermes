# Menaka Android release runner

Install `menaka_release.py` as root-owned mode 0644 at
`/opt/menaka/menaka_release.py`. Use the locked root service with a global
lock, clean environment, private `/tmp`, and CPU, memory and time limits.
Its only commands are

```
/usr/bin/python3 -I /opt/menaka/menaka_release.py check VERSION CODE
/usr/bin/python3 -I /opt/menaka/menaka_release.py publish VERSION CODE
```

Use three decimal components without leading zeroes and a positive Android
code, for example `0.3.53 353`. Both must increase. Only `check` also accepts
the current pair. It runs the same tests, build, signing and verification,
discards the result and never changes OTA files. No emulator is needed.

- Provide Ubuntu Python 3.12, runuser, Git, JDK 17 at
  `/usr/lib/jvm/java-17-openjdk-amd64` and a root-managed SDK at
  `/opt/menaka/android-sdk` with platform 36 and build-tools 36.0.0.
- `menaka-build` owns `/var/lib/menaka-build`. It needs read access to
  `/etc/menaka-build/google-services.json` and `/etc/menaka-build/build.json`.
  The JSON object accepts only optional strings `MENAKA_MAPS_KEY`,
  `UPDATE_REPO` and `DEFAULT_GATEWAY_URL`. The phone invite is always empty.
- `menaka-sign` owns its private `/var/lib/menaka-sign` (0700), containing
  `release.jks` and `credentials.json` (0600). The latter needs
  `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_PASSWORD` and `SIGNING_KEY_ALIAS`.
  Keep the accounts separate with no privileged groups.
- Root owns `/srv/menaka-ota` and the live files with no group or other write
  access. Start with a trusted `latest.txt` and matching `Menaka-VERSION.apk`.
  The live APK pins the certificate and version code. Never use symlinks.

The runner fetches main before building and again before publishing. It
prints mode, version, code, passing test count, commit, byte count and SHA-256.
A successful publish adds the APK without overwriting existing versions,
then atomically replaces `latest.txt` with `VERSION BYTES SHA256` and a newline.
Verify the authenticated public download separately. After an interrupted
publish, check the manifest and APK before retrying. Older APKs stay intact.

Run offline tests from the repository root with
`python3.12 -I -B -m unittest discover -s server/release -v`.
