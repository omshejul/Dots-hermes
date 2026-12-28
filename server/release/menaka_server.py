#!/usr/bin/python3 -I
"""Root-owned Linux helper. Run under the locked launcher with check|publish TESTED_MAIN_SHA.

The caller attests the SHA passed the full suite. This host has no isolated Hermes
environment. Its own checks use stdlib Python 3.11+, never the live environment.
"""

import hashlib
import http.client
import json
import os
from pathlib import Path
import pwd
import re
import secrets
import socket
import stat
import subprocess
import sys
import tempfile
import time


REPO = "https://github.com/omshejul/Dots-hermes.git"
INITIAL = "3ee9be4de2e1c78f91650c799e6b00771d39e679"
BUILD = "menaka-build"
USER = "shruti-codex"
WORK = Path("/var/lib/menaka-build")
STATE = Path("/var/lib/menaka-server")
PHONE = Path("/usr/local/lib/menaka-phone")
HOME = Path("/home/shruti-codex")
PLUGIN = HOME / ".hermes/plugins/dots"
PLUGIN_FILES = """
    plugin.yaml __init__.py adapter.py album.py care.py clear_main.py commitments.py delegation.py dictation.py voice_call.py followups.py
    conversation_search.py heartbeat.py initiative.py instagram_bridge.py instagram_media.py instagram_video.py map_links.py messaging_diagnostics.py morning.py personal_tools.py place_bridge.py topic_memory.py
    reminder_voice.py reminders.py steering.py unlock.py voice_notes.py widget_tasks.py specialists.py TEAM.md PERSONAL.md WORK.md WELLBEING.md AUDITOR.md PLANNING.md CARE.md HEARTBEAT.md REFLECT.md ROUTINES.md
""".split()
BROKER = {f"server/phone-only/{name}": (PHONE / name, 0o755)
          for name in ("dispatch.py", "technical_repairs.py", "reader.py", "gateway")}
GATEWAY = {f"server/hermes-plugin-dots/{name}": (PLUGIN / name, 0o600) for name in PLUGIN_FILES}
GATEWAY["server/skills/whatsapp/SKILL.md"] = (HOME / ".codex/skills/whatsapp/SKILL.md", 0o600)
FILES = {**BROKER, **GATEWAY}
LIMIT = 1024 * 1024
PATH = "/usr/bin:/bin"


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def check_sha(value):
    require(re.fullmatch("[0-9a-f]{40}", value), "expected a tested 40-character lowercase main SHA")
    return value


def run(user, *args, home=HOME, offline=False, data=b"", capture=False):
    require(user in (BUILD, USER) and pwd.getpwnam(user).pw_uid != 0, "invalid service account")
    env = [f"HOME={home}", f"PATH={PATH}", "LANG=C.UTF-8"]
    if user == BUILD:
        env += [f"TMPDIR={home}", "GIT_CONFIG_GLOBAL=/dev/null", "GIT_CONFIG_NOSYSTEM=1",
                "GIT_TERMINAL_PROMPT=0", "GIT_ALLOW_PROTOCOL=https", "GIT_NO_REPLACE_OBJECTS=1"]
    else:
        env += [f"XDG_RUNTIME_DIR=/run/user/{pwd.getpwnam(USER).pw_uid}"]
    prefix = ["/usr/bin/unshare", "--net", "--"] if offline else []
    command = [*prefix, "/usr/sbin/runuser", "-u", user, "--", "/usr/bin/env", "-i", *env, *args]
    # No inherited stdin, Git settings, application environment or repository output in logs.
    result = subprocess.run(command, cwd="/", env={"PATH": PATH}, input=data, timeout=180,
                            stdout=subprocess.PIPE if capture else subprocess.DEVNULL,
                            stderr=subprocess.DEVNULL, check=True)
    return result.stdout


# Executed only in the network namespace as menaka-build, in the fresh temporary HOME.
TESTS = """
from pathlib import Path
import os, subprocess, sys, unittest
os.chdir(Path.home())
server = Path(sys.argv[1]) / 'server'
for path in server.rglob('*.py'):
    compile(path.read_bytes(), str(path), 'exec')
subprocess.run(['/bin/sh', '-n', server / 'phone-only/gateway'], check=True)
sys.path[:0] = [str(server / 'phone-only'), str(server / 'hermes-plugin-dots')]
suite = unittest.TestSuite()
for name in ('test_technical_repairs', 'test_reader', 'test_dispatch', 'test_messaging_diagnostics'):
    cases = unittest.defaultTestLoader.loadTestsFromName(name)
    if not cases.countTestCases():
        raise SystemExit(1)
    suite.addTests(cases)
result = unittest.TextTestRunner().run(suite)
raise SystemExit(not result.wasSuccessful() or bool(result.skipped))
"""


def changes(git, previous, target):
    # Read immutable Git blobs, never paths in a build user's checkout as root.
    def tree(commit):
        entries = {}
        for row in git("ls-tree", "-lz", commit, "--", *FILES, "server/install.sh").split(b"\0"):
            if not row:
                continue
            info, path = row.split(b"\t", 1)
            mode, kind, oid, size = info.split()
            require(mode in (b"100644", b"100755") and kind == b"blob" and int(size) <= LIMIT,
                    "invalid release file type or size")
            entries[path.decode()] = check_sha(oid.decode())
        return entries

    def blob(oid):
        data = git("cat-file", "blob", oid)
        require(len(data) <= LIMIT, "oversize release file")
        return data

    before, after = tree(previous), tree(target)
    installer = blob(after["server/install.sh"])
    names = re.search(rb"^PLUGIN_FILES=\(([^)]*)\)", installer, re.M)
    require(names and set(names[1].decode().split()) == set(PLUGIN_FILES),
            "installer and trusted helper plugin allowlists differ")
    result = {}
    for src, (dest, _) in FILES.items():
        require(src in after, f"missing release file {src}")
        if before.get(src) == after[src]:
            continue
        require(src in before or dest.parent == PLUGIN, f"missing baseline file {src}")
        result[src] = (blob(before[src]) if src in before else None, blob(after[src]))
    return result


def tested_changes(previous, target):
    uid = pwd.getpwnam(BUILD).pw_uid
    info = WORK.lstat()
    require(uid != 0 and uid != pwd.getpwnam(USER).pw_uid and stat.S_ISDIR(info.st_mode)
            and info.st_uid == uid and not info.st_mode & 0o022, "invalid build user or directory")
    tmp = WORK / ("server-" + secrets.token_hex(16))
    repo = tmp / "src"

    def build(*args, **kwargs):
        return run(BUILD, *args, home=tmp, **kwargs)

    def git(*args):
        return build("/usr/bin/git", "-C", repo, "-c", "core.hooksPath=/dev/null", *args, capture=True)

    def verify():
        require(git("rev-parse", "HEAD", "refs/remotes/origin/main").decode().splitlines()
                == [target, target], "tested SHA must match HEAD and fetched origin/main")
        require(not git("status", "--porcelain", "--untracked-files=all", "--ignored"), "dirty checkout")

    build("/usr/bin/mkdir", "-m", "700", tmp)
    try:
        build("/usr/bin/git", "clone", "--single-branch", "--branch", "main", "--no-tags", REPO, repo)
        verify()
        git("merge-base", "--is-ancestor", previous, target)
        plan = changes(git, previous, target)
        try:
            build("/usr/bin/python3", "-I", "-B", "-S", "-c", TESTS, repo, offline=True)
        except subprocess.CalledProcessError:
            raise RuntimeError("isolated syntax or offline test checks failed") from None
        git("fetch", "--no-tags", REPO, "+refs/heads/main:refs/remotes/origin/main")
        verify()
        return plan
    finally:
        build("/usr/bin/rm", "-rf", "--", tmp)


def directory(path, owner):
    # Reject symlink components. Privileged writes require a root-controlled chain.
    for parent in (*reversed(path.parents), path):
        info = parent.lstat()
        require(stat.S_ISDIR(info.st_mode) and info.st_uid in (0, owner)
                and (owner != 0 or not info.st_mode & 0o022), f"unsafe directory {parent}")
    require(info.st_uid == owner, f"wrong owner {path}")


def read(path):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return None, 0
    with os.fdopen(fd, "rb") as file:
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid() and info.st_nlink == 1
                and not info.st_mode & 0o7000, f"unsafe file {path}")
        data = file.read(LIMIT + 1)
        require(len(data) <= LIMIT, f"oversize file {path}")
        return data, stat.S_IMODE(info.st_mode)


def atomic(path, data, mode):
    if data is None:
        path.unlink()  # Rollback of a newly added plugin.
        return
    fd, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as file:
            file.write(data)
            file.flush()
            os.fchmod(file.fileno(), mode)
            os.fsync(file.fileno())
        os.replace(name, path)
    except BaseException:
        Path(name).unlink(missing_ok=True)
        raise


def digest(data):
    return "-" if data is None else hashlib.sha256(data).hexdigest()


def local_file(path, expected, data, mode, rollback=False):
    directory(path.parent, os.geteuid())
    current, old_mode = read(path)
    if rollback and current == data:
        return old_mode  # The failed worker may have stopped before the rename.
    require(digest(current) == expected, f"local drift at {path}")
    if mode is not None:
        atomic(path, data, mode)
    return old_mode


def manage(src, expected, data=None, mode=None, rollback=False):
    if src in BROKER:
        return local_file(BROKER[src][0], digest(expected), data, mode, rollback)
    require(src in GATEWAY, "unknown gateway file")
    action = "inspect" if mode is None else "remove" if data is None else str(mode)
    try:
        return int(run(USER, "/usr/bin/python3", "-I", "-B", "-S", __file__,
                       src, digest(expected), action, "rollback" if rollback else "forward",
                       data=data or b"", capture=True))
    except subprocess.CalledProcessError:
        raise RuntimeError(f"local drift or unsafe gateway file {src}") from None


def gateway_worker(args):
    # This entry point is unreachable as root. Never read or write a user path as root.
    require(os.geteuid() == pwd.getpwnam(USER).pw_uid != 0, "wrong gateway user")
    if args == ["idle"]:
        path = HOME / ".hermes/gateway_state.json"
        directory(path.parent, os.geteuid())
        state = json.loads(read(path)[0])
        require(state["gateway_state"] == "running" and state["platforms"]["dots"]["state"] == "connected"
                and type(state["active_agents"]) is int and state["active_agents"] == 0
                and not state.get("active_work"), "gateway not idle")
        return
    src, expected, action, direction = args
    mode = None if action == "inspect" else 0 if action == "remove" else int(action)
    data = None if action == "remove" else sys.stdin.buffer.read(LIMIT + 1)
    print(local_file(GATEWAY[src][0], expected, data, mode, direction == "rollback"))


def idle():
    try:
        run(USER, "/usr/bin/python3", "-I", "-B", "-S", __file__, "idle")
    except subprocess.CalledProcessError:
        raise RuntimeError("gateway busy, disconnected or missing state") from None


def healthy(attempts=1):
    for i in range(attempts):
        if i:
            time.sleep(1)
        conn = http.client.HTTPConnection("127.0.0.1", 8787, timeout=2)
        try:
            # The gateway lives in its own network namespace. Use the same
            # host-side relay as Caddy without exposing a public health route.
            conn.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            conn.sock.settimeout(conn.timeout)
            conn.sock.connect("/run/shruti-dots.sock")
            conn.request("GET", "/dots/health")
            response = conn.getresponse()
            if response.status == 200 and json.loads(response.read(4096)).get("ok") is True:
                return
        except (OSError, ValueError, AttributeError, http.client.HTTPException):
            pass
        finally:
            conn.close()
    raise RuntimeError("Dots health check failed")


def restart():
    run(USER, "/usr/bin/systemctl", "--user", "restart", "shruti-hermes.service")
    healthy(30)


def baseline():
    if not STATE.exists():
        require(not STATE.is_symlink(), "unsafe release state")
        return INITIAL
    directory(STATE, 0)
    require(stat.S_IMODE(STATE.stat().st_mode) == 0o700, "release state must be private")
    data, _ = read(STATE / "sha")
    return INITIAL if data is None else check_sha(data.decode().strip())


def publish(previous, target, plan, modes):
    directory(STATE.parent, 0)
    STATE.mkdir(mode=0o700, exist_ok=True)
    require(baseline() == previous, "release state changed")
    if plan:
        backup = Path(tempfile.mkdtemp(dir=STATE, prefix=target + "-"))
        for src, (old, _) in plan.items():
            if old is not None:  # Its digest matches the live file checked before replacing.
                atomic(backup / FILES[src][0].name, old, 0o600)
        atomic(backup / "manifest.json", json.dumps(dict(previous=previous, modes=modes)).encode(), 0o600)
        print(f"Private backup {backup}", flush=True)
    applied = []
    restarted = False
    try:
        for src, (old, new) in plan.items():
            applied.append(src)
            manage(src, old, new, FILES[src][1])
        if applied:
            idle()  # A turn may have started while files were being installed.
            restarted = True
            restart()
        atomic(STATE / "sha", (target + "\n").encode(), 0o600)
    except BaseException:
        failed = []
        for src in reversed(applied):
            old, new = plan[src]
            try:
                manage(src, new, old, modes[src], rollback=True)
            except Exception:
                failed.append(src)
        if restarted:
            try:
                restart()
            except Exception:
                failed.append("gateway restart or health")
        if failed:
            raise RuntimeError(f"rollback incomplete for {failed}") from None
        raise


def main(args):
    require(len(args) == 2 and args[0] in ("check", "publish"), "usage: check|publish TESTED_MAIN_SHA")
    target = check_sha(args[1])
    previous = baseline()
    plan = tested_changes(previous, target)
    modes = {src: manage(src, old) for src, (old, _) in plan.items()}
    healthy()
    idle()
    if args[0] == "publish" and target != previous:
        publish(previous, target, plan, modes)
    print(f"{args[0]} OK {target} from {previous}, changed {sorted(plan)}")


if __name__ == "__main__":
    os.umask(0o077)
    try:
        if os.geteuid() == 0:
            main(sys.argv[1:])
        else:
            gateway_worker(sys.argv[1:])
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
        sys.exit("Isolated command failed or timed out")
    except Exception as exc:
        sys.exit(str(exc))
