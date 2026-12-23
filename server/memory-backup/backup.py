"""Pull a bounded snapshot over SSH. The Mac writes only signed ciphertext."""
from datetime import date, datetime, timedelta, timezone
import fcntl
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import tempfile

from source import LIMIT, require, validate

IST = timezone(timedelta(hours=5, minutes=30))
NAME = re.compile(r"(\d{4}-\d{2}-\d{2})\.([a-f0-9]{32})\.gpg")


def private(folder):
    require(folder.is_absolute() and folder.resolve() == folder and folder.is_dir())
    info = folder.stat()
    require(info.st_uid == os.getuid() and not info.st_mode & 0o077)


def run(args, data):
    return subprocess.run(args, input=data, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          timeout=90, check=True).stdout


def remote(action, data=b""):
    # Only public program text is passed as a command. All private data travels via stdin/out.
    script = Path(__file__).with_name("source.py").read_text()
    return run(["/usr/bin/ssh", "-T", "-oBatchMode=yes", "-oConnectTimeout=10",
                "-oStrictHostKeyChecking=yes", "-oClearAllForwardings=yes", "shruti-eu",
                "/usr/bin/python3 -I -B -S -c " + shlex.quote(script) + " " + action], data)


def gpg(key, data, decrypt=False):
    args = ["/opt/homebrew/bin/gpg", "--no-options", "--batch", "--no-tty",
            "--pinentry-mode", "error", "--no-auto-key-retrieve", "--output", "-"]
    if decrypt:
        args += ["--assert-signer", key, "--max-output", str(LIMIT + 11), "--decrypt"]
    else:
        args += ["--trust-model", "always", "--local-user", key, "--recipient", key,
                 "--sign", "--encrypt"]
    return run(args, data)


def read_snapshot(path, key):
    spec = NAME.fullmatch(path.name)
    require(spec and not path.is_symlink() and path.is_file() and path.stat().st_nlink == 1)
    require(path.stat().st_size <= LIMIT * 2)
    day, _, plain = gpg(key, path.read_bytes(), decrypt=True).partition(b"\n")
    require(day == spec[1].encode())
    data = validate(json.loads(plain))
    require(data["epoch"] == spec[2])
    return plain


def save(folder, key, today):
    pending = []
    for path in folder.iterdir():
        spec = NAME.fullmatch(path.name)
        if not spec:
            continue
        try:
            day = date.fromisoformat(spec[1])
        except ValueError:
            continue
        if day <= today - timedelta(days=7):
            path.unlink()  # Expire old copies even when the server is offline.
        else:
            pending.append(path)
    plain = remote("save")
    require(len(plain) <= LIMIT)
    current = validate(json.loads(plain))
    epoch = current["epoch"]
    target = folder / f"{today}.{epoch}.gpg"
    for path in pending:
        if NAME.fullmatch(path.name)[2] != epoch:
            path.unlink()
    plain = today.isoformat().encode() + b"\n" + plain
    encrypted = gpg(key, plain)
    # Verify the exact encrypted file before replacing the last good copy.
    f = tempfile.NamedTemporaryFile(dir=folder, delete=False)
    stage = Path(f.name)
    try:
        with f:
            f.write(encrypted)
            f.flush()
            os.fsync(f.fileno())
        require(gpg(key, stage.read_bytes(), decrypt=True) == plain)
        os.replace(stage, target)
    finally:
        stage.unlink(missing_ok=True)


def main(action, location, key):
    os.umask(0o077)
    require(action in ("save", "recover") and re.fullmatch("[A-Fa-f0-9]{40,64}", key))
    private(Path(os.environ["GNUPGHOME"]))
    path = Path(location)
    folder = path if action == "save" else path.parent
    if action == "save":
        require(folder.resolve() == folder)
        folder.mkdir(mode=0o700, exist_ok=True)
    private(folder)
    today = datetime.now(IST).date()
    lock = os.open(folder, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if action == "save":
            save(folder, key, today)
            print("Encrypted snapshot verified", today)
        else:
            spec = NAME.fullmatch(path.name)
            require(spec and timedelta() <= today - date.fromisoformat(spec[1]) < timedelta(days=7))
            print("Review on VPS:", remote(action, read_snapshot(path, key)).decode())
    finally:
        os.close(lock)


if __name__ == "__main__":
    try:
        main(*sys.argv[1:])
    except Exception:
        sys.exit("Private memory backup operation failed")
