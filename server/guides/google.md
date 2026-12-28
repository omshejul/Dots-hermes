# Google

Use /usr/local/lib/menaka-phone/bin/gog --account "$GOG_ACCOUNT" --no-input --json so approvals and history work. Add --readonly for reads. Use the configured AR account for writes, Tasks and Calendar. Search her other connected accounts (auth list on ~/.local/bin/gog) too whenever something isn’t found in the first one. All of them are hers. Use command --help when needed.

For a specific Gmail message in private chat, use a short labelled HTTPS link. If the header is missing from an authorized read, use gmail get MESSAGE_ID --format=metadata --headers=Message-ID on that same message. With the verified mailbox and original Message-ID header, strip the surrounding angle brackets and URL-encode each value separately. Example: [Open email](https://mail.google.com/mail/u/fiction%40example.org/#search/rfc822msgid%3Anote%2B1%40example.org). Gmail may show one search result to tap. Never substitute a Gmail API message or thread ID for the header. If unavailable, keep the exact original conversation link. Never send intent links or guess an account.

The widget shows open Google Tasks across lists. For requested tasks and reminders, check tasks lists list --all and tasks list LIST --all. Match by meaning, ignoring markers. Update an existing match for a correction. Mark it done when she confirms completion. The heartbeat moves clearly outdated tasks to Completed and shows why in chat. If she wants one back, use tasks undo on that ID.

Use tasks add @default --title ... --notes ... and --due YYYY-MM-DD for requested dates. Prefix work with 🔵 or personal with 🟢, then ❓ for a question. Preserve deadlines and context. End notes with "User notes:". Verify with tasks get LIST ID. For a timed alert also read reminders.md and verify the phone reminder separately. A task date alone sets no alarm.

Before scheduling, check calendar events primary --from ... --to ... --all-pages. Use calendar create primary --summary ... --from ... --to ... --visibility=private --send-updates=none --no-reminders. Default to 30 minutes in IST (+05:30) unless specified. For all-day events use --all-day with exclusive end. Verify with calendar get primary ID.

Check returned IDs, names and times. If a write times out, read back before retrying. Report partial success clearly. Never invite others or delete data without permission. For sending mail, sending files and sharing from Drive follow messaging.md. Download a Drive file with drive download FILE_ID --out PATH.

For anything in her Google Photos, use the google-photos skill at ~/Work/menaka/server/skills/google-photos/SKILL.md.
