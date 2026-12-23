"""Private owner topics. Hold locked(home) for each read or compare-and-write batch."""
from contextlib import contextmanager, suppress
import fcntl
import os
import re
import secrets
import stat


_SLUG = re.compile(r"[a-z0-9][a-z0-9_-]{0,47}")
_INDEX = re.compile(r"INDEX(?:-[0-9]+)?\.md")
_TEMP = re.compile(r"\.menaka-writing-[a-f0-9]{32}")
_DIRECTORY = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
_MAX_BYTES = 49 * (240 * 4 + 1)


@contextmanager
def _directory(home, *parts, create=False, optional=False):
    # Resolve every component relative to an already open directory, including on writes.
    fd = os.open(home, _DIRECTORY)
    try:
        for name in ("memories", *parts):
            if create:
                with suppress(FileExistsError):
                    os.mkdir(name, 0o700, dir_fd=fd)
            try:
                child = os.open(name, _DIRECTORY, dir_fd=fd)
            except FileNotFoundError:
                if not optional:
                    raise
                yield None
                return
            os.close(fd)
            fd = child
            info = os.fstat(fd)
            if info.st_uid != os.geteuid() or info.st_mode & 0o022:
                raise ValueError("Unsafe memory directory")
        yield fd
    finally:
        os.close(fd)


@contextmanager
def locked(home):
    with _directory(home, create=True) as fd:
        # A backup must never stall the gateway's event loop. Retry on the next check.
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        for name in os.listdir(fd):
            if name == ".forget-epoch" or _TEMP.fullmatch(name):
                _private(os.stat(name, dir_fd=fd, follow_symlinks=False))
                if name != ".forget-epoch":  # An interrupted atomic replacement.
                    os.unlink(name, dir_fd=fd)
        yield


def _private(info):
    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid() or info.st_nlink != 1:
        raise ValueError("Unsafe memory file")


def _read(fd, name):
    handle = os.open(name, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW, dir_fd=fd)
    with os.fdopen(handle, "rb") as stream:
        _private(os.fstat(handle))
        data = stream.read(_MAX_BYTES + 1)
        if len(data) > _MAX_BYTES:
            raise ValueError("Oversize memory note")
        return data


def _write(fd, name, data):
    if len(data) > _MAX_BYTES:
        raise ValueError("Oversize memory note")
    with suppress(FileNotFoundError):
        _private(os.stat(name, dir_fd=fd, follow_symlinks=False))
        if _read(fd, name) == data:
            return
    temp = ".menaka-writing-" + secrets.token_hex(16)
    handle = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600, dir_fd=fd)
    try:
        with os.fdopen(handle, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fsync(handle)
        os.replace(temp, name, src_dir_fd=fd, dst_dir_fd=fd)
        if _read(fd, name) != data:
            raise OSError("Memory write could not be verified")
    finally:
        with suppress(FileNotFoundError):
            os.unlink(temp, dir_fd=fd)


def rotate_epoch(home):
    """Invalidate previous backups without retaining what was forgotten."""
    with _directory(home, create=True) as fd:
        _write(fd, ".forget-epoch", (secrets.token_hex(16) + "\n").encode())


def _path(key):
    parts = tuple(key.split("/")) if isinstance(key, str) else ()
    if (not 1 <= len(parts) <= 4 or not parts[-1].endswith(".md") or re.fullmatch(r"index(-[0-9]+)?\.md", parts[-1])
            or not all(_SLUG.fullmatch(s) for s in (*parts[:-1], parts[-1][:-3]))):
        raise ValueError("Invalid topic path")
    return key


def _lines(lines):
    if (not isinstance(lines, list) or len(lines) > 49 or
            any(not isinstance(s, str) or not s.strip() or not s.isprintable() or len(s) > 240 for s in lines)):
        raise ValueError("Invalid topic lines")
    return [s.strip() for s in lines]


def validate(changes):
    if not isinstance(changes, dict):
        raise ValueError("Invalid topic edits")
    return {_path(k): _lines(v) for k, v in changes.items()}


def _tree(home, *, read=False):
    files, directories = {}, []

    def visit(parts):
        with _directory(home, "topics", *parts, optional=not parts) as fd:
            if fd is None:
                return
            for name in sorted(os.listdir(fd)):
                path = (*parts, name)
                info = os.stat(name, dir_fd=fd, follow_symlinks=False)
                if stat.S_ISDIR(info.st_mode):
                    if len(path) >= 4 or not _SLUG.fullmatch(name):
                        raise ValueError("Invalid topic directory")
                    visit(path)
                    continue
                _private(info)
                if _INDEX.fullmatch(name) or _TEMP.fullmatch(name):
                    files[path] = None
                else:
                    _path("/".join(path))
                    files[path] = _lines(_read(fd, name).decode().splitlines()) if read else []
            directories.append(parts)  # Children first, for removal.

    visit(())
    return files, directories


def snapshot(home):
    files, _ = _tree(home, read=True)
    return {"/".join(path): lines for path, lines in files.items() if lines is not None}


def _indexes(paths):
    links = {}
    for parts in paths:
        for i, name in enumerate(parts):
            target = name if name.endswith(".md") else name + "/INDEX.md"
            links.setdefault(parts[:i], set()).add(f"- [{name}]({target})")
    pages = {}
    for folder, entries in links.items():
        lines = sorted(entries)
        page = "INDEX.md"
        for i in range(0, len(lines), 48):
            more = f"INDEX-{i//48 + 2}.md"
            pages[(*folder, page)] = lines[i:i+48] + ([f"[More]({more})"] if i+48 < len(lines) else [])
            page = more
    return pages


def _remove(home, files, directories):
    for path in files:
        with _directory(home, "topics", *path[:-1]) as fd:
            os.unlink(path[-1], dir_fd=fd)
    for parts in directories:
        path = ("topics", *parts)
        with _directory(home, *path[:-1]) as fd:
            os.rmdir(path[-1], dir_fd=fd)


def apply(home, changes):
    """Validate before writing. A missing key is unchanged, an empty list deletes."""
    edits = {tuple(k.split("/")): v for k, v in validate(changes).items()}
    files, directories = _tree(home)
    topics = {p for p, lines in files.items() if lines is not None and p not in edits}
    topics.update(p for p, lines in edits.items() if lines)
    pages = _indexes(topics)
    for path, lines in {**edits, **pages}.items():
        if lines:
            with _directory(home, "topics", *path[:-1], create=True) as fd:
                _write(fd, path[-1], ("\n".join(lines) + "\n").encode())
    keep = {p[:-1] for p in pages}
    _remove(home, files.keys() - topics - pages.keys(), (p for p in directories if p not in keep))


def clear(home):
    files, directories = _tree(home)
    rotate_epoch(home)
    _remove(home, files, directories)
