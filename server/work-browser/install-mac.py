"""Install under the current GUI account, using an existing SSH host alias."""
import os
import plistlib
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path
from tempfile import TemporaryDirectory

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
# Finish network access and compilation before stopping the current helper.
with TemporaryDirectory(dir=base) as folder:
    stage = Path(folder)
    for name in ("browser.mjs", "relay.mjs", "extension.mjs", "package.json", "package-lock.json"):
        shutil.copyfile(source / name, stage / name)
    for name in ("live-browser", "openclaw"):
        shutil.copytree(source / name, stage / name)
    subprocess.run(["npm", "ci", "--omit=dev", "--ignore-scripts", "--no-audit", "--no-fund"],
                   cwd=stage, check=True)
    subprocess.run(["node", "--input-type=module", "-e", "import './extension.mjs'; import './browser.mjs'"],
                   cwd=stage, check=True)
    compiled = stage / app.name
    subprocess.run(["osacompile", "-o", compiled, source / "launcher.applescript"], check=True)
    shutil.copyfile(source / "pair.py", base / "pair.py")
    (base / "pair.py").chmod(0o700)
    subprocess.run([base / "pair.py", "--install"], check=True)
    if agent.exists():
        subprocess.run(["launchctl", "bootout", f"{domain}/{label}"], capture_output=True)
    for item in list(stage.iterdir()):
        dest = app if item == compiled else base / item.name
        if dest.is_dir():
            dest.rename(stage / ("previous-" + item.name))
        item.replace(dest)
agent.write_bytes(plistlib.dumps(dict(Label=label, RunAtLoad=True, KeepAlive=True,
    WorkingDirectory=str(base), ThrottleInterval=15,
    ProgramArguments=[shutil.which("node"), str(base / "relay.mjs"), host])))
# launchd refuses a new start until the previous helper has fully stopped.
for attempt in range(10):
    if subprocess.run(["launchctl", "bootstrap", domain, agent], capture_output=attempt < 9).returncode == 0:
        break
    time.sleep(1)
else:
    raise SystemExit("The helper did not start. Run launchctl bootstrap again.")
