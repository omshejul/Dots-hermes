# One-time messaging

Use the existing Menaka reader socket with the matching reader.py and dispatch.py installed together under /usr/local/lib/menaka-phone. The gateway runs directly as the VPS user. Phone approvals govern the normal messaging tools. They cannot isolate secrets from a process with root access.

The reader runs the dispatch helper under the Hermes 3.14 environment. Its private directory is ~/.local/state/wacli/.menaka, mode 0700, owned by the service account. Provision mode 0600 files before enabling messaging.

- phone holds the verified owner's Firebase registration token. Pin it during provisioning. Never accept an enrollment destination from a chat or socket frame.
- account is the configured personal Gmail account.
- fcm.json is the corresponding Firebase service account.
- device.key is a random 32-byte secret encoded as 64 lowercase hex characters. Never include it in chat, logs or an APK.

On first approval, a data-only push pairs the installation. The app signs only a fresh review decision, cancellation or Android region event. The server authenticates requests, stores the approved message and condition, and consumes the approval before calling a provider or returning a signed SMS handoff to that request. The phone has no send action in the push receiver. Timeouts do not repeat a send.

The phone monitors both directions at the selected place. Coordinates stay local. Location approvals expire after 24 hours. A WhatsApp message uses the linked wacli account, email uses gog, and SMS requires Android permission and the same default SIM at approval and dispatch.

After replacing the phone, verify its new registration out of band. Revoke outstanding approvals, rotate the device key and pin the replacement installation before pairing. Never repoint a live key automatically.

Run python3 -B -m unittest test_reader test_dispatch from this directory for isolated checks. Tests use fake recipients and mock the providers. Use Firebase validation mode for deployment checks. Never exercise a live send to test connectivity.

## Local gateway and T3

- Background work, assignments and technical help require included usage by default. To allow credits and skip usage checks, create an empty `~/.config/menaka/allow-credits` file as the VPS service user. Remove it to restore checks for new work.
- Install the root-owned gateway launcher alongside reader.py. Link `bin/gog` and `bin/wacli` there to `../reader.py` for normal chat queries and action history. Install phone.conf as the user service drop-in and reload systemd. Keep the phone socket for account operations.
- Append menaka.profile once at the end of the service account’s ~/.profile so login shells retain the same command selection. Verify ordinary sessions keep the original PATH.
- Install server/menaka_t3.py as `~/.local/bin/menaka-t3` (0700) and the t3-projects skill in `~/.hermes/skills`. Remove the old shruti_t3 MCP entry from the Hermes profile. Keep menaka_personal for phone tools and technical_consult.
- The gateway and T3 share the host session. Project reads use the local CLI. Handoffs check for pending questions and track the returned thread for heartbeat. Signed reports and consultations call technical_repairs.py directly.
- Verify `sudo -n id -u`, a read-only T3 lookup, the gateway health endpoint and the paired account commands in the gateway environment. Never send a real message as a probe.

## Private input

The paired phone submits signed vault operations outside chat. Phone operations return only the name and a fixed outcome. When the owner asks for a saved value in her private app chat, Menaka reads it with `dispatch.py reveal NAME`. A new value runs once in memory or is encrypted with Fernet for later approved use. The key lives in ~/.config/menaka-vault.key and the encrypted store in ~/.local/state/menaka-secrets/. Protect both. Shared host root access can read either. Do not export secrets from login scripts or log request bodies.

GITHUB_TOKEN and OPENAI_API_KEY can check access directly. Other names support storage until an administrator installs a reviewed, single-purpose executable in /usr/local/lib/menaka-secrets/ named exactly after the variable, plus NAME.txt describing the action and destination in one line. The directory and both files must be root-owned without group or other write access. Avoid symlinks. The executable must be world-executable. Changes invalidate pending reviews.

Each execution requires a fresh phone choice. The consumer receives only PATH and the named variable, no arguments or standard input. Its exit status is the only result. Use the variable only for the disclosed service. Do not invoke a shell with tracing, send values in arguments or URLs, start background tasks, log credentials or include them in errors. Use a synthetic credential for offline tests.
