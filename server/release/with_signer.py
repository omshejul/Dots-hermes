"""Unseal signing inputs only in the release unit's temporary filesystem."""
import base64
import json
import os
from pathlib import Path
import pwd
import subprocess
import sys

HOME = Path("/var/lib/menaka-sign")


def provision():
    kind = subprocess.check_output(["/usr/bin/findmnt", "-n", "-M", str(HOME), "-o", "FSTYPE"])
    if os.geteuid() or kind.strip() != b"tmpfs" or HOME.stat().st_uid != 0:
        sys.exit("Missing private signing mount")
    os.umask(0o077)
    who = pwd.getpwnam("menaka-sign")
    raw = subprocess.check_output(["/usr/bin/systemd-creds", "decrypt", "--name=menaka-signing",
                                   "/etc/menaka-release/signing.cred", "-"])
    bundle = json.loads(raw)
    for name, data in (("release.jks", base64.b64decode(bundle["release.jks"], validate=True)),
                       ("credentials.json", json.dumps(bundle["credentials.json"]).encode())):
        with (HOME / name).open("xb") as target:
            target.write(data)
            os.fchown(target.fileno(), who.pw_uid, who.pw_gid)
    os.chown(HOME, who.pw_uid, who.pw_gid)


if __name__ == "__main__":
    provision()
    os.execv("/usr/bin/python3", ["python3", "-I", "/opt/menaka/menaka_release.py", *sys.argv[1:]])
