"""Private owner topics. The phone browser takes a shared lock. Other batches require locked(home)."""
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
_CORE_NOTES = {"PROFILE.md", "CONTINUITY.md", "REFLECTION.md", "USER.md", "MEMORY.md"}
_PAGE_SIZE = 50
_MAX_PATH = len("topics/") + 3 * (48 + 1) + 48 + len(".md")


def _private_folder(info):
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o022:
        raise ValueError("Unsafe memory directory")


@contextmanager
def _directory(home, *parts, create=False, optional=False, shared=False):
    # Resolve every component relative to an already open directory, including on writes.
    root_lock = None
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
            _private_folder(os.fstat(fd))
            if shared and root_lock is None:
                # Keep the memories descriptor locked while descending into topics.
                root_lock = os.dup(fd)
                fcntl.flock(root_lock, fcntl.LOCK_SH | fcntl.LOCK_NB)
        yield fd
    finally:
        os.close(fd)
        if root_lock is not None:
            os.close(root_lock)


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


def _entry_kind(parts):
    """Allow the same names for a direct read as for a visible directory entry."""
    if not parts:
        return "folder"
    if parts[0] == "topics":
        if len(parts) <= 4 and all(_SLUG.fullmatch(p) for p in parts[1:]):
            return "folder"
        _path("/".join(parts[1:]))
    elif len(parts) != 1 or parts[0] not in _CORE_NOTES:
        raise ValueError("Unknown memory entry")
    return "file"


def browse(home, action, path, offset=0):
    """Read one note or one level of names. Never create files or clean up interrupted writes."""
    try:
        if (not isinstance(path, str) or len(path) > _MAX_PATH or type(offset) is not int or offset < 0
                or action not in ("list", "read")):
            raise ValueError
        parts = tuple(path.split("/")) if path else ()
        kind = _entry_kind(parts)
        if action == "read":
            if kind != "file" or offset:
                raise ValueError
            with _directory(home, *parts[:-1], shared=True) as fd:
                info = os.stat(parts[-1], dir_fd=fd, follow_symlinks=False)
                _private(info)
                if info.st_size > _MAX_BYTES:
                    return dict(ok=False, error="too_large")
                text = _read(fd, parts[-1]).decode("utf-8")
                if "\x00" in text:
                    raise ValueError
                return dict(ok=True, text=text)
        if kind != "folder":
            raise ValueError
        with _directory(home, *parts, optional=not parts, shared=True) as fd:
            if fd is None:
                return dict(ok=True, entries=[])
            entries = []
            with os.scandir(fd) as children:
                for child in children:
                    try:
                        child_kind = _entry_kind((*parts, child.name))
                        info = child.stat(follow_symlinks=False)
                        if child_kind == "folder":
                            _private_folder(info)
                        else:
                            _private(info)
                    except (FileNotFoundError, ValueError):
                        continue
                    entries.append(dict(name=child.name, kind=child_kind))
        entries.sort(key=lambda e: (e["kind"] != "folder", e["name"]))
        end = offset + _PAGE_SIZE
        page = dict(ok=True, entries=entries[offset:end])
        if end < len(entries):
            page["next_offset"] = end
        return page
    except BlockingIOError:
        return dict(ok=False, error="busy")
    except (FileNotFoundError, NotADirectoryError):
        return dict(ok=False, error="missing")
    except (OSError, ValueError):
        return dict(ok=False, error="unavailable")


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
