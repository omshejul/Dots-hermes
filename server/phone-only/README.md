# One-time messaging

Use the existing Menaka reader socket with the matching reader.py and dispatch.py installed together under /usr/local/lib/menaka-phone. The gateway keeps its restricted view of the linked accounts. Do not grant the model a general send command.

The reader runs the dispatch helper under the Hermes 3.14 environment. Its private directory is ~/.local/state/wacli/.menaka, mode 0700, outside the gateway mount. Provision mode 0600 files before enabling messaging.

- phone holds the verified owner's Firebase registration token. Pin it during provisioning. Never accept an enrollment destination from a chat or socket frame.
- account is the configured personal Gmail account.
- fcm.json is the corresponding Firebase service account.
- device.key is a random 32-byte secret encoded as 64 lowercase hex characters. Never include it in chat, logs or an APK.

On first approval, a data-only push pairs the installation. The app signs only a fresh review decision, cancellation or Android region event. The server authenticates requests, stores the approved message and condition, and consumes the approval before calling a provider or returning a signed SMS handoff to that request. The phone has no send action in the push receiver. Timeouts do not repeat a send.

The phone monitors both directions at the selected place. Coordinates stay local. Location approvals expire after 24 hours. A WhatsApp message uses the linked wacli account, email uses gog, and SMS requires Android permission and the same default SIM at approval and dispatch.

After replacing the phone, verify its new registration out of band. Revoke outstanding approvals, rotate the device key and pin the replacement installation before pairing. Never repoint a live key automatically.

Run python3 -B -m unittest test_reader test_dispatch from this directory for isolated checks. Tests use fake recipients and mock the providers. Use Firebase validation mode for deployment checks. Never exercise a live send to test connectivity.
