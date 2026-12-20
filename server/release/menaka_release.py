"""Locked Menaka release job. Only the coordinator touches the OTA directory."""

from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import pwd
import re
import secrets
import shutil
import stat
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

SCRIPT = "/opt/menaka/menaka_release.py"
REPO = "https://github.com/omshejul/Dots-hermes.git"
BUILDER = "menaka-build"
SIGNER = "menaka-sign"
BUILD = Path("/var/lib/menaka-build")
SIGN = Path("/var/lib/menaka-sign")
INPUTS = Path("/etc/menaka-build")
OTA = Path("/srv/menaka-ota")
SDK = Path("/opt/menaka/android-sdk")
TOOLS = SDK / "build-tools/36.0.0"
APP = "com.omshejul.dots"
MAX_APK = 200_000_000  # AppUpdater's download limit
HEX = r"[0-9a-f]{64}"
VERSION = r"(?:0|[1-9][0-9]{0,9})(?:\.(?:0|[1-9][0-9]{0,9})){2}"
OPTIONS = {"MENAKA_MAPS_KEY", "UPDATE_REPO", "DEFAULT_GATEWAY_URL"}
CREDENTIALS = {"SIGNING_STORE_PASSWORD", "SIGNING_KEY_PASSWORD", "SIGNING_KEY_ALIAS"}


class ReleaseError(Exception):
    """Only fixed, non-sensitive messages may be reported."""


def require(ok, message):
    if not ok:
        raise ReleaseError(message)


def version(name):
    require(re.fullmatch(VERSION, name), "invalid version")
    parts = tuple(map(int, name.split(".")))
    require(max(parts) <= 2_147_483_647, "invalid version")
    return parts


def code(value):
    require(re.fullmatch(r"[1-9][0-9]{0,9}", value) and int(value) <= 2_100_000_000,
            "invalid version code")
    return int(value)


def check_order(mode, name, number, old_name, old_number):
    if mode == "check" and (name, number) == (old_name, old_number):
        return
    require(version(name) > version(old_name) and code(number) > code(old_number),
            "version and code must both increase")


def protected(info):
    return info.st_uid == os.geteuid() and not info.st_mode & 0o022


def regular(path, *, trusted=False):
    # Never follow a last-component symlink or block on a FIFO.
    stream = os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb")
    info = os.fstat(stream.fileno())
    if not stat.S_ISREG(info.st_mode) or (trusted and not protected(info)):
        stream.close()
        raise ReleaseError("unsafe file")
    return stream


def settings(path, allowed):
    with regular(path) as src:
        data = json.load(src)
    require(isinstance(data, dict) and data.keys() <= allowed and
            all(isinstance(v, str) and "\x00" not in v for v in data.values()),
            "invalid settings")
    return data


def command(*args, cwd=None, extra=None, capture=True):
    # Run only in an unprivileged worker. Never relay arbitrary tool output.
    require(os.geteuid() != 0, "privileged command refused")
    result = subprocess.run(args, cwd=cwd, env={**os.environ, **(extra or {})},
                            stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                            stdout=subprocess.PIPE if capture else subprocess.DEVNULL,
                            check=True)
    return result.stdout.decode() if capture else None


def clean_main(repo):
    def git(*args):
        return command("/usr/bin/git", *args, cwd=repo).strip()

    git("fetch", "--no-tags", REPO, "+refs/heads/main:refs/remotes/origin/main")
    head = git("rev-parse", "HEAD")
    require(re.fullmatch(r"[0-9a-f]{40}", head) and head == git("rev-parse", "refs/remotes/origin/main")
            and not git("status", "--porcelain", "--untracked-files=all"), "main changed")
    return head


def test_count(folder):
    total = 0
    for report in folder.glob("TEST-*.xml"):
        with regular(report) as src:
            suite = ET.parse(src).getroot()
        cases = suite.findall("testcase")
        require(suite.tag == "testsuite" and len(cases) == int(suite.attrib["tests"])
                and all(suite.get(k) == "0" for k in ("skipped", "errors", "failures"))
                and not any(suite.find(".//" + k) is not None
                            for k in ("failure", "error", "skipped")), "tests incomplete")
        total += len(cases)
    require(total, "no unit tests")
    return total


def check_config(source, name, number, maps):
    fields = {"APPLICATION_ID": f'"{APP}"', "VERSION_NAME": f'"{name}"',
              "VERSION_CODE": number, "PHONE_INVITE": '""'}
    if maps:
        fields["MAPS_CONFIGURED"] = "true"
    for key, expected in fields.items():
        values = re.findall(rf"(?m)^\s*public static final \w+ {key}\s*=\s*(.*?);\s*$", source)
        require(values == [expected], "invalid release BuildConfig")


def check_apk(apk, name, maps=""):
    badging = command(TOOLS / "aapt", "dump", "badging", apk)
    match = re.match(r"package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'", badging)
    require(match and match[1] == APP and match[3] == name and "application-debuggable" not in badging,
            "invalid APK identity")
    code(match[2])
    if maps:
        tree = command(TOOLS / "aapt", "dump", "xmltree", apk, "AndroidManifest.xml")
        entries = re.findall(r"(?m)^ *E: meta-data[^\n]*\n((?: *A: [^\n]*\n?)+)", tree)
        keys = [entry for entry in entries if '="com.google.android.geo.API_KEY"' in entry]
        require(len(keys) == 1 and re.search(r'android:value(?:\(0x[\da-f]+\))?="'
                                            + re.escape(maps) + '"', keys[0]), "missing Maps key")
    return match[2]


def output(header, apk):
    with regular(apk) as src:
        size, digest = copy_apk(src)
        src.seek(0)
        print(f"{header} {size} {digest}", flush=True)
        shutil.copyfileobj(src, sys.stdout.buffer)


def build(repo, name, number):
    command("/usr/bin/git", "clone", "--branch", "main", "--single-branch", REPO, repo)
    with regular(INPUTS / "google-services.json") as src, (repo / "app/google-services.json").open("xb") as dst:
        shutil.copyfileobj(src, dst)
    config = settings(INPUTS / "build.json", OPTIONS)
    head = clean_main(repo)
    command("/bin/sh", "gradlew", "--no-daemon", "--max-workers=2", "--no-build-cache",
            "-Dorg.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8",
            "-Pkotlin.compiler.execution.strategy=in-process", "testDebugUnitTest", "assembleRelease",
            cwd=repo, capture=False,
            extra={**config, "VERSION_NAME": name, "VERSION_CODE": number, "MENAKA_INVITE": ""})
    app = repo / "app/build"
    count = test_count(app / "test-results/testDebugUnitTest")
    maps = config.get("MENAKA_MAPS_KEY", "")
    with regular(app / "generated/source/buildConfig/release/app/dotshermes/BuildConfig.java") as src:
        check_config(src.read().decode(), name, number, maps)
    apk = app / "outputs/apk/release/app-release.apk"
    require(check_apk(apk, name, maps) == number, "wrong build code")
    output(f"{head} {count}", apk)


def certificate(report):
    digests = re.findall(r"(?m)^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$", report)
    subjects = re.findall(r"(?m)^Signer #\d+ certificate DN: (.*)$", report)
    require(len(digests) == len(subjects) == 1 and "debug" not in subjects[0].lower(),
            "invalid signer")
    return digests[0].lower()


def sign(src, dst):
    keystore = SIGN / "release.jks"
    creds = SIGN / "credentials.json"
    for path in (keystore, creds):
        info = path.lstat()
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid()
                and not info.st_mode & 0o077, "insecure signing files")
    values = settings(creds, CREDENTIALS)
    require(values.keys() == CREDENTIALS and all(values.values()), "missing credentials")
    command(TOOLS / "apksigner", "sign", "--ks", keystore, "--ks-key-alias", values["SIGNING_KEY_ALIAS"],
            "--ks-pass", "env:SIGNING_STORE_PASSWORD", "--key-pass", "env:SIGNING_KEY_PASSWORD",
            "--v4-signing-enabled", "false", "--out", dst, src, extra=values, capture=False)


def signing_worker(name, number=None):
    info = SIGN.lstat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid == os.geteuid()
            and stat.S_IMODE(info.st_mode) == 0o700, "insecure signing home")
    with tempfile.TemporaryDirectory(dir=SIGN) as folder:
        apk = Path(folder) / "input.apk"
        with apk.open("xb") as dst:
            shutil.copyfileobj(sys.stdin.buffer, dst)
        if number:
            signed = Path(folder) / "signed.apk"
            sign(apk, signed)
            apk = signed
        cert = certificate(command(TOOLS / "apksigner", "verify", "--print-certs", apk))
        actual = check_apk(apk, name)
        require(not number or number == actual, "wrong signed code")
        if number:
            output(f"{actual} {cert}", apk)
        else:
            print(f"{actual} {cert}")


def worker(action, *args):
    if os.geteuid() == pwd.getpwnam(SIGNER).pw_uid:
        require((action, len(args)) in (("verify", 1), ("sign", 2)), "invalid signing job")
        signing_worker(*args)
        return
    require(os.geteuid() == pwd.getpwnam(BUILDER).pw_uid and re.fullmatch("[0-9a-f]{32}", args[0]),
            "invalid build job")
    repo = BUILD / ("release-" + args[0])
    if action == "build":
        build(repo, *args[1:])
    elif action == "main":
        print(clean_main(repo))
    elif action == "clean":
        if repo.is_symlink():
            repo.unlink()
        elif repo.exists():
            shutil.rmtree(repo)
        print("ok")
    else:
        raise ReleaseError("invalid job")


def copy_apk(src, dst=None):
    size = 0
    digest = hashlib.sha256()
    while data := src.read(1024 * 1024):
        size += len(data)
        require(size <= MAX_APK, "APK too large")
        digest.update(data)
        if dst:
            dst.write(data)
    require(size, "empty APK")
    return size, digest.hexdigest()


def job(action, *args, src=None, dst=None):
    user, home = (SIGNER, SIGN) if action in ("verify", "sign") else (BUILDER, BUILD)
    args = ["/usr/sbin/runuser", "-u", user, "--", "/usr/bin/env", "-i",
            "PATH=/usr/bin:/bin", "LANG=C.UTF-8", f"HOME={home}", f"USER={user}",
            "JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64", f"ANDROID_HOME={SDK}",
            "GIT_TERMINAL_PROMPT=0", "/usr/bin/python3", "-I", SCRIPT, action, *args]
    # One bounded status line followed by optional APK bytes. Root never resolves
    # paths under either worker's home or passes a writable output fd to them.
    if src:
        src.seek(0)
    with subprocess.Popen(args, env={"PATH": "/usr/sbin:/usr/bin:/bin"}, cwd="/",
                          stdin=src or subprocess.DEVNULL, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL) as proc:
        header = proc.stdout.readline(256)
        require(header.endswith(b"\n"), f"{action} failed")
        result = header.decode("ascii").rstrip("\n")
        if re.fullmatch(r"(git|gradle|aapt|apksigner) exited -?[0-9]{1,3}", result):
            raise ReleaseError(f"{action} failed: {result}")
        if dst:
            result, size, digest = result.rsplit(" ", 2)
            require(copy_apk(proc.stdout, dst) == (int(size), digest), "APK transfer mismatch")
        else:
            require(not proc.stdout.read(1), f"{action} failed")
        require(proc.wait() == 0, f"{action} failed")
        return result


def live(dst=None):
    info = OTA.lstat()
    require(stat.S_ISDIR(info.st_mode) and protected(info), "insecure OTA directory")
    with regular(OTA / "latest.txt", trusted=True) as src:
        line = src.read(256).decode("ascii")
    match = re.fullmatch(rf"({VERSION}) ([1-9][0-9]{{0,8}}) ({HEX})\n?", line)
    require(match, "invalid live manifest")
    name, size, digest = match.groups()
    version(name)
    with regular(OTA / f"Menaka-{name}.apk", trusted=True) as src:
        require(copy_apk(src, dst) == (int(size), digest), "live APK mismatch")
    return name, line


@contextmanager
def stage(path):
    with path.open("xb") as dst:
        yield dst
        dst.flush()
        os.fchmod(dst.fileno(), 0o644)
        os.fsync(dst.fileno())


def publish(name, signed, previous, workspace, head):
    target = OTA / f"Menaka-{name}.apk"
    with tempfile.TemporaryDirectory(dir=OTA, prefix=".release-") as folder:
        apk = Path(folder) / "release.apk"
        manifest = Path(folder) / "latest.txt"
        signed.seek(0)
        with stage(apk) as dst:
            size, digest = copy_apk(signed, dst)
        with stage(manifest) as dst:
            dst.write(f"{name} {size} {digest}\n".encode())
        require(job("main", workspace) == head, "main changed")
        require(live() == previous, "live release changed")
        # link fails atomically if the version is already present, even as a symlink.
        os.link(apk, target)
        try:
            os.replace(manifest, OTA / "latest.txt")
        except OSError:
            target.unlink()
            raise
        return size, digest


def release(mode, name, number):
    require(mode in ("check", "publish"), "invalid mode")
    version(name)
    code(number)
    with tempfile.TemporaryFile(dir="/tmp") as current:
        previous = live(current)
        old_code, cert = job("verify", previous[0], src=current).split()
        require(re.fullmatch(HEX, cert), "invalid live signer")
        code(old_code)
        check_order(mode, name, number, previous[0], old_code)

    workspace = secrets.token_hex(16)
    try:
        with tempfile.TemporaryFile(dir="/tmp") as raw, tempfile.TemporaryFile(dir="/tmp") as signed:
            head, tests = job("build", workspace, name, number, dst=raw).split()
            require(re.fullmatch("[0-9a-f]{40}", head) and re.fullmatch("[1-9][0-9]*", tests),
                    "invalid build result")
            require(job("sign", name, number, src=raw, dst=signed) == f"{number} {cert}",
                    "signing certificate mismatch")
            if mode == "publish":
                size, digest = publish(name, signed, previous, workspace, head)
            else:
                require(job("main", workspace) == head and live() == previous, "release changed")
                signed.seek(0)
                size, digest = copy_apk(signed)
    finally:
        job("clean", workspace)
    print(f"{mode} {name} code={number} tests={tests} commit={head} bytes={size} sha256={digest}")


def main(args):
    os.umask(0o077)
    try:
        if os.geteuid() == 0:
            require(len(args) == 3, "usage: menaka_release.py check|publish VERSION CODE")
            release(*args)
        else:
            worker(*args)
    except ReleaseError as exc:
        print(f"release failed: {exc}", file=sys.stderr)
        return 1
    except subprocess.CalledProcessError as exc:
        tool = Path(exc.cmd[0]).name
        print(f"{'gradle' if tool == 'sh' else tool} exited {exc.returncode}")
        return 1
    except Exception:
        print("release failed: invalid input or operation failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
