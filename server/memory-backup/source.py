"""Private memory snapshot and manual staging. Sent over SSH, never installed in Hermes."""
import fcntl
import json
import os
from pathlib import Path
import re
import stat
import sys
import tempfile

CORE = {"PROFILE.md", "CONTINUITY.md", "REFLECTION.md", "MEMORY.md", "USER.md"}
SLUG = r"[a-z0-9][a-z0-9_-]{0,47}"
TOPIC = re.compile(rf"topics/(?:{SLUG}/){{0,3}}(?:(?!index(?:-[0-9]+)?\.md){SLUG}|INDEX(?:-[0-9]+)?)\.md")
LIMIT = 16 * 1024 * 1024


def require(ok):
    if not ok:
        raise ValueError("Invalid private snapshot")


def validate(data):
    require(set(data) == {"epoch", "files"} and re.fullmatch("[0-9a-f]{32}", data["epoch"]))
    require(isinstance(data["files"], dict))
    for name, text in data["files"].items():
        require(name in CORE or TOPIC.fullmatch(name))
        require(isinstance(text, str) and "\x00" not in text)
    return data


def read_file(directory, name, limit):
    fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_uid == os.getuid())
        require(info.st_size <= limit)
        raw = stream.read(limit + 1)
        require(len(raw) == info.st_size)
        return raw.decode("utf-8")


def capture(root, recovery=None):
    files, remaining = {}, LIMIT
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY

    def visit(directory, prefix=""):
        nonlocal remaining
        for name in sorted(os.listdir(directory)):
            path = prefix + name
            if path in CORE or TOPIC.fullmatch(path):
                text = read_file(directory, name, remaining)
                remaining -= len(text.encode())
                files[path] = text
            elif (path == "topics" or (prefix and re.fullmatch(SLUG, name)
                                        and prefix.count("/") < 4)):
                sub = os.open(name, flags, dir_fd=directory)
                try:
                    info = os.fstat(sub)
                    require(info.st_uid == os.getuid() and not info.st_mode & 0o022)
                    visit(sub, path + "/")
                finally:
                    os.close(sub)

    require(root.resolve() == root)
    directory = os.open(root, flags)
    try:
        fcntl.flock(directory, fcntl.LOCK_SH)
        info = os.fstat(directory)
        require(info.st_uid == os.getuid() and not info.st_mode & 0o077)
        marker = read_file(directory, ".forget-epoch", 33)
        require(re.fullmatch("[a-f0-9]{32}\n", marker))
        if recovery is None:
            visit(directory)
            current = validate({"epoch": marker.strip(), "files": files})
            raw = json.dumps(current, ensure_ascii=False).encode()
            require(len(raw) <= LIMIT)
            return raw
        # Never restore to live memory. A forgotten generation is ineligible even for review.
        saved = validate(json.loads(recovery))
        require(saved["epoch"] == marker.strip())
        folder = root.parent.parent / ".codex"
        require(folder.resolve() == folder)
        dest = Path(tempfile.mkdtemp(prefix="menaka-recovery.", dir=folder))
        try:
            for name, text in saved["files"].items():
                target = dest / name
                target.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
                with target.open("x", encoding="utf-8") as f:
                    f.write(text)
            return str(dest).encode()
        except Exception:
            import shutil
            shutil.rmtree(dest)
            raise
    finally:
        os.close(directory)


if __name__ == "__main__":
    os.umask(0o077)
    require(sys.argv[1] in ("save", "recover"))
    raw = sys.stdin.buffer.read(LIMIT + 1) if sys.argv[1] == "recover" else None
    require(raw is None or len(raw) <= LIMIT)
    sys.stdout.buffer.write(capture(Path.home() / ".hermes/memories", raw))
