"""Install under the current GUI account, using an existing SSH host alias."""
import os
import plistlib
import re
import shutil
import subprocess
import sys
from pathlib import Path

os.umask(0o077)
home = Path.home()
base = home / "Library/Application Support/Menaka Work"
label = "app.menaka.work-browser"
agent = home / f"Library/LaunchAgents/{label}.plist"
app = home / "Applications/Menaka Work.app"
domain = f"gui/{os.getuid()}"
source = Path(__file__).resolve().parent
host = sys.argv[1]
if not re.fullmatch(r"[\w][\w.-]+", host):
    raise SystemExit("Provide a configured SSH host alias")
remote = subprocess.check_output(["/usr/bin/ssh", "-aTx", "-oBatchMode=yes",
    "-oStrictHostKeyChecking=yes", host,
    'cd "$HOME/.config/menaka-work" && test "$(stat -c %a .)" = 700 && pwd -P'], text=True).strip()
if not re.fullmatch(r"/[\w./-]+", remote):
    raise SystemExit("Install the VPS client first")
for folder in (base, base / "Profile", app.parent, agent.parent):
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
base.chmod(0o700)
if agent.exists():
    subprocess.run(["launchctl", "bootout", f"{domain}/{label}"], capture_output=True)
for name in ("browser.mjs", "relay.mjs", "package.json", "package-lock.json"):
    shutil.copyfile(source / name, base / name)
shutil.copytree(source / "live-browser", base / "live-browser", dirs_exist_ok=True)
subprocess.run(["npm", "ci", "--omit=dev", "--ignore-scripts", "--no-audit", "--no-fund"],
               cwd=base, check=True)
subprocess.run(["osacompile", "-o", app, source / "launcher.applescript"], check=True)
agent.write_bytes(plistlib.dumps(dict(Label=label, RunAtLoad=True, KeepAlive=True,
    WorkingDirectory=str(base), ThrottleInterval=15,
    ProgramArguments=[shutil.which("node"), str(base / "relay.mjs"), host])))
subprocess.run(["launchctl", "bootstrap", domain, agent], check=True)
