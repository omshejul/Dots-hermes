# Private memory recovery

The Mac pulls the five core notes and topic Markdown over SSH from the VPS.
It checks the server's identity, encrypts and signs with GPG, then decrypts
and compares the result in memory before replacing that day's snapshot.
Only ciphertext, a date and a random reset marker go in the snapshot folder.
Keep the dedicated signing and encryption key in a separate private GPG home.
Protect the Mac account and disk. Access to both the key and backups allows reading them.

Install `source.py` beside `backup.py`. Use Python 3.9+ and Homebrew GnuPG 2.4+.
Set `GNUPGHOME` to the absolute private key directory and `KEY` to the full
fingerprint. Use absolute paths and directories owned by the account, mode 0700.
The Mac launch agent runs `daily` at 09:15 local time after morning review.
Install the three scripts under ~/Library/Application Support/Menaka/MemoryBackup/bin.
The folder beside bin named snapshots is private. The keyring lives under
~/.config/menaka-memory/backup-key with the public fingerprint in recipient.
The launcher checks the project usage guard before work and before transfer.

```sh
/usr/bin/python3 -B backup.py save "$SNAPSHOTS" "$KEY"
```

The Mac retains today and the previous six Indian calendar days.
An attempted save removes expired files even if the VPS is offline.
After a reset or explicit forget, the next successful pull removes all copies
from earlier generations. A same-generation snapshot may save a lost file.
A paused or offline Mac cannot purge files until a subsequent run.

For authorized manual recovery, set `SNAPSHOT` to one encrypted file.

```sh
/usr/bin/python3 -B backup.py recover "$SNAPSHOT" "$KEY"
```

Recovery requires the original live reset marker and a valid signed date.
A missing, expired, tampered or forgotten snapshot cannot
be staged through this command. A lost VPS with no marker cannot be restored
by this procedure. Recovery only stages a new private folder on the VPS.
Review the intended notes individually. Never bulk restore, put them into Git,
or copy old data back over a correction. Remove the review folder after use.
