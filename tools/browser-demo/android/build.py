"""From an isolated Android checkout root, run build.py test or build.py release."""
import fcntl
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET


def prepare():
    # Generated launcher aliases also name MainActivity. Replace its implementation
    # in the demo source set and leave the real app and all its sources untouched.
    generated = Path("app/build/browser-demo")
    kotlin = generated / "kotlin"
    if kotlin.exists():
        shutil.rmtree(kotlin)
    shutil.copytree("app/src/main/kotlin", kotlin, ignore=shutil.ignore_patterns("MainActivity.kt"))

    android = "http://schemas.android.com/apk/res/android"
    tools = "http://schemas.android.com/tools"
    ET.register_namespace("android", android)
    ET.register_namespace("tools", tools)
    name = f"{{{android}}}name"
    doc = ET.parse("app/src/main/AndroidManifest.xml")
    root = doc.getroot()
    app = root.find("application")
    app.set(name, ".DemoApplication")
    app.set(f"{{{android}}}label", "Menaka Test")
    for node in list(app):
        if node.tag != "activity-alias" and node.get(name) not in (".MainActivity", "androidx.core.content.FileProvider"):
            app.remove(node)
    # Ignore permissions from bundled libraries that the demo doesn't need.
    for node in list(root):
        if node.tag == "uses-permission" and node.get(name) not in {
            "android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.CAMERA", "android.permission.RECORD_AUDIO",
        }:
            permission = node.get(name)
            node.attrib.clear()
            node.attrib.update({name: permission, f"{{{tools}}}node": "remove"})
    for permission in ("com.google.android.c2dm.permission.RECEIVE", "android.permission.ACCESS_ADSERVICES_AD_ID",
                       "android.permission.ACCESS_ADSERVICES_ATTRIBUTION", "android.permission.ACCESS_WIFI_STATE",
                       "android.permission.READ_CONTACTS", "android.permission.GET_ACCOUNTS"):
        root.insert(0, ET.Element("uses-permission", {name: permission, f"{{{tools}}}node": "remove"}))
    doc.write(generated / "AndroidManifest.xml", encoding="utf-8", xml_declaration=True)


def check_main():
    subprocess.run(["git", "fetch", "--quiet", "origin"], check=True)
    if (subprocess.check_output(["git", "status", "--porcelain"]) or
            subprocess.check_output(["git", "rev-parse", "HEAD"]) !=
            subprocess.check_output(["git", "rev-parse", "origin/main"])):
        sys.exit("Use a clean checkout of origin/main.")


def main():
    os.umask(0o077)
    if sys.argv[1:] not in (["test"], ["release"]):
        sys.exit("Use build.py test or build.py release")
    home = Path.home()
    demo = Path(__file__).resolve().parent
    if Path("app/google-services.json").exists():
        sys.exit("Use a clean checkout without Firebase configuration.")
    env = dict(os.environ, DEFAULT_GATEWAY_URL="demo", MENAKA_INVITE="", UPDATE_REPO="", MENAKA_MAPS_KEY="",
               MENAKA_DEMO_DIR=str(demo), VERSION_NAME="0.3.85-demo.4", VERSION_CODE="385")
    env.setdefault("JAVA_HOME", "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home")
    env.setdefault("ANDROID_HOME", str(home / "Library/Android/sdk"))
    if sys.argv[1] == "release":
        if demo != Path("tools/browser-demo/android").resolve():
            sys.exit("Release builds must use the checked-in overlay.")
        if not re.fullmatch("[0-9a-f]{64}", env.get("MENAKA_BROWSER_TEST_TOKEN", "")):
            sys.exit("Missing browser test token.")
        keydir = home / ".config/dots-android/demo-only"
        password = (keydir / "demo.pass").read_text().strip()
        env.update(SIGNING_KEYSTORE=str(keydir / "demo.p12"), SIGNING_KEY_ALIAS="demo",
                   SIGNING_STORE_PASSWORD=password, SIGNING_KEY_PASSWORD=password)
        tasks = [":app:assembleRelease"]
    else:
        env["MENAKA_BROWSER_TEST_TOKEN"] = "0" * 64
        env.pop("SIGNING_KEYSTORE", None)
        tasks = [":app:testDebugUnitTest", "--tests", "*DemoBrowserTest", "--tests", "*BrowserLauncherTest",
                 "--tests", "*LiveBrowserClientTest", "--tests", "*LiveBrowserUiTest"]
    with (home / ".codex/menaka-gradle.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if sys.argv[1] == "release":
            check_main()
        prepare()
        subprocess.run(["/bin/sh", "gradlew", "-I", str(demo / "demo.gradle"), "--offline", "--no-daemon",
                        "--max-workers=2", "--no-build-cache",
                        "-Dorg.gradle.jvmargs=-Xmx1800m -XX:ActiveProcessorCount=2 -Dfile.encoding=UTF-8",
                        "-Pkotlin.compiler.execution.strategy=in-process", *tasks], env=env, check=True)
        if sys.argv[1] == "release":
            check_main()


if __name__ == "__main__":
    main()
