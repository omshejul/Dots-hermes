"""Offline release checks. No SDK, checkout, credentials, root or network needed."""

import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch

import menaka_release as r


HEAD = "a" * 40
CERT = "b" * 64
NAME = "0.3.53"
CODE = "353"
CONFIG = f"""
public static final String APPLICATION_ID = "{r.APP}";
public static final String VERSION_NAME = "{NAME}";
public static final int VERSION_CODE = {CODE};
public static final String PHONE_INVITE = "";
public static final boolean MAPS_CONFIGURED = true;
"""
BADGING = f"package: name='{r.APP}' versionCode='{CODE}' versionName='{NAME}'"
TREE = """  E: meta-data (line=57)
    A: android:name(0x01010003)="com.google.android.geo.API_KEY"
    A: android:value(0x01010024)="example"
"""
REPORT = '<testsuite tests="1" failures="0" skipped="0" errors="0"><testcase/></testsuite>'


def manifest(name, payload):
    return f"{name} {len(payload)} {hashlib.sha256(payload).hexdigest()}\n"


class WorkerTests(unittest.TestCase):
    def test_build_and_sign_handoff(self):
        tmp = Path(self.enterContext(tempfile.TemporaryDirectory()))
        for name, value in (("SIGN", tmp / "sign"), ("INPUTS", tmp / "inputs")):
            value.mkdir(mode=0o700)
            self.enterContext(patch.object(r, name, value))
        (r.INPUTS / "google-services.json").write_text("{}")
        (r.INPUTS / "build.json").write_text('{"MENAKA_MAPS_KEY": "example"}')
        repo = tmp / "repo"
        app = repo / "app/build"
        (repo / "app").mkdir(parents=True)

        def run(tool, *args, **kwargs):
            if tool == "/usr/bin/git":
                return HEAD if args[0] == "rev-parse" else ""
            if tool == "/bin/sh":
                self.assertEqual(kwargs["cwd"], repo)
                self.assertEqual(args[-2:], ("testDebugUnitTest", "assembleRelease"))
                self.assertEqual(kwargs["extra"], {"VERSION_NAME": NAME, "VERSION_CODE": CODE,
                                                  "MENAKA_MAPS_KEY": "example", "MENAKA_INVITE": ""})
                for path, text in (("test-results/testDebugUnitTest/TEST-ok.xml", REPORT),
                                   ("generated/source/buildConfig/release/app/dotshermes/BuildConfig.java", CONFIG),
                                   ("outputs/apk/release/app-release.apk", "candidate")):
                    (app / path).parent.mkdir(parents=True)
                    (app / path).write_text(text)
                return
            if tool == r.TOOLS / "aapt":
                return TREE if args[1] == "xmltree" else BADGING
            self.assertEqual((tool, args[:2]), (r.TOOLS / "apksigner", ("verify", "--print-certs")))
            self.assertEqual(args[-1].read_bytes(), b"signed")
            return f"Signer #1 certificate DN: CN=Test\nSigner #1 certificate SHA-256 digest: {CERT}\n"

        def sign(src, dst):
            self.assertEqual(src.read_bytes(), b"candidate")
            dst.write_bytes(b"signed")

        self.enterContext(patch.object(r, "command", side_effect=run))
        self.enterContext(patch.object(r, "sign", side_effect=sign))
        raw = io.BytesIO()
        with contextlib.redirect_stdout(io.TextIOWrapper(raw)) as out:
            r.build(repo, NAME, CODE)
            out.detach()
        raw.seek(0)
        self.assertEqual(raw.readline().decode(), manifest(f"{HEAD} 1", b"candidate"))
        signed = io.BytesIO()
        with patch.object(sys, "stdin", io.TextIOWrapper(raw)), \
                contextlib.redirect_stdout(io.TextIOWrapper(signed)) as out:
            r.signing_worker(NAME, CODE)
            out.detach()
        self.assertEqual(signed.getvalue(), manifest(f"{CODE} {CERT}", b"signed").encode() + b"signed")
        self.assertEqual(list(r.SIGN.iterdir()), [])

    def test_numeric_versions_and_codes(self):
        for name in ("v0.3.53", "0.03.53", "0.3", "0.3.53.1", "../latest", "0.3.53\n", "0.1.2147483648"):
            with self.subTest(name=name), self.assertRaises(r.ReleaseError):
                r.version(name)
        for value in ("", "00", "01", "-1", "+353", "353 ", "１２", "2100000001"):
            with self.subTest(value=value), self.assertRaises(r.ReleaseError):
                r.code(value)
        r.check_order("publish", "0.3.10", "10", "0.3.9", "9")
        for mode, name, number in (("publish", NAME, CODE), ("check", NAME, "354"),
                                   ("publish", "0.4.0", CODE), ("publish", "0.3.52", "354")):
            with self.assertRaises(r.ReleaseError):
                r.check_order(mode, name, number, NAME, CODE)

    def test_public_cli_refuses_untrusted_options_before_any_job(self):
        with patch.object(os, "geteuid", return_value=0), patch.object(os, "umask"), \
                patch.object(r, "job") as job, contextlib.redirect_stderr(io.StringIO()) as errors:
            for args in (["sign", NAME, CODE], ["check", NAME, CODE, "/other"],
                         ["publish", "../private", CODE]):
                self.assertEqual(r.main(args), 1)
            job.assert_not_called()
            self.assertNotIn("../private", errors.getvalue())

    def test_requires_actual_passing_tests(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            with self.assertRaises(r.ReleaseError):
                r.test_count(folder)
            (folder / "TEST-first.xml").write_text(REPORT)
            other = folder / "TEST-second.xml"
            other.write_text(REPORT)
            self.assertEqual(r.test_count(folder), 2)
            for xml in (REPORT.replace("testcase/", "testcase><skipped/></testcase"),
                        REPORT.replace('errors="0"', 'errors="1"'), REPORT.replace('skipped="0"', 'skipped="1"'),
                        REPORT.replace('failures="0"', 'failures="1"'), REPORT.replace('tests="1"', 'tests="2"')):
                other.write_text(xml)
                with self.assertRaises(r.ReleaseError):
                    r.test_count(folder)

    def test_generated_release_and_manifest(self):
        r.check_config(CONFIG, NAME, CODE, "example")
        for item in (r.APP, CODE, NAME, '""', "true"):
            with self.assertRaises(r.ReleaseError):
                r.check_config(CONFIG.replace(item, "wrong"), NAME, CODE, "example")
        with patch.object(r, "command", side_effect=[BADGING, TREE]):
            self.assertEqual(r.check_apk("test.apk", NAME, "example"), CODE)
        for badging in (BADGING.replace(r.APP, "wrong"), BADGING.replace(NAME, "wrong"),
                        BADGING + "\napplication-debuggable"):
            with patch.object(r, "command", return_value=badging), self.assertRaises(r.ReleaseError):
                r.check_apk("test.apk", NAME)
        with patch.object(r, "command", side_effect=[BADGING, TREE]), self.assertRaises(r.ReleaseError):
            r.check_apk("test.apk", NAME, "wrong")

    def test_only_one_non_debug_certificate(self):
        report = f"Signer #1 certificate DN: CN=Test\nSigner #1 certificate SHA-256 digest: {CERT}\n"
        self.assertEqual(r.certificate(report), CERT)
        for invalid in ("", report.replace("Test", "Android Debug"), report * 2, report.replace(CERT, "bad")):
            with self.assertRaises(r.ReleaseError):
                r.certificate(invalid)

    def test_fetch_checks_clean_remote_head(self):
        for ref, status in (("c" * 40, ""), (HEAD, "?? untracked")):
            with patch.object(r, "command", side_effect=["", HEAD, ref, status]) as cmd:
                with self.assertRaises(r.ReleaseError):
                    r.clean_main("repo")
                self.assertIn("fetch", cmd.call_args_list[0].args)

    def test_build_inputs_cannot_inject_signing_settings_or_invites(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "build.json"
            for key in (*r.CREDENTIALS, "SIGNING_KEYSTORE", "MENAKA_INVITE", "PATH"):
                config.write_text(json.dumps({key: "test"}))
                with self.assertRaises(r.ReleaseError):
                    r.settings(config, r.OPTIONS)

    def test_passwords_never_in_command_arguments(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(r, "SIGN", Path(tmp)), \
                patch.object(r, "command") as cmd:
            values = {k: "placeholder-" + k for k in r.CREDENTIALS}
            for name, data in (("credentials.json", json.dumps(values)), ("release.jks", "fixture")):
                path = Path(tmp) / name
                path.write_text(data)
                path.chmod(0o600)
            r.sign("test.apk", "signed.apk")
            for key in ("SIGNING_KEY_PASSWORD", "SIGNING_STORE_PASSWORD"):
                self.assertNotIn(values[key], cmd.call_args.args)
                self.assertIn("env:" + key, cmd.call_args.args)
            self.assertEqual(cmd.call_args.kwargs["extra"], values)

    def test_rejects_short_transfer_and_nonzero_worker_after_valid_output(self):
        for status, data in ((0, b"short"), (1, b"complete")):
            proc = MagicMock()
            proc.stdout = io.BytesIO(manifest("ok", b"complete").encode() + data)
            proc.wait.return_value = status
            with patch.object(subprocess, "Popen") as start, self.assertRaises(r.ReleaseError):
                start.return_value.__enter__.return_value = proc
                r.job("build", dst=io.BytesIO())
            command = start.call_args.args[0]
            self.assertEqual(command[:3], ["/usr/sbin/runuser", "-u", r.BUILDER])
            self.assertIn("-i", command)
            self.assertFalse(any("SIGNING_" in value for value in command))


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        tmp = self.enterContext(tempfile.TemporaryDirectory())
        self.ota = Path(tmp)
        self.enterContext(patch.object(r, "OTA", self.ota))
        self.latest = self.ota / "latest.txt"
        self.current = self.ota / "Menaka-0.3.52.apk"
        self.current.write_bytes(b"previous")
        self.before = manifest("0.3.52", b"previous")
        self.latest.write_text(self.before)
        self.latest.chmod(0o644)
        self.current.chmod(0o644)
        self.target = self.ota / f"Menaka-{NAME}.apk"
        self.log = self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.actions = []
        self.head = HEAD
        self.cert = CERT
        self.enterContext(patch.object(r, "job", side_effect=self.job))

    def job(self, action, *args, src=None, dst=None):
        self.actions.append(action)
        if action == "verify":
            src.seek(0)
            self.assertEqual(src.read(), b"previous")
            return "352 " + CERT
        if action == "build":
            dst.write(b"candidate")
            return HEAD + " 17"
        if action == "sign":
            dst.write(b"signed")
            return args[1] + " " + self.cert
        if action == "main":
            return self.head
        self.assertEqual(action, "clean")

    def test_check_runs_full_pipeline_without_publishing(self):
        r.release("check", "0.3.52", "352")
        self.assertEqual(self.actions, ["verify", "build", "sign", "main", "clean"])
        self.assertEqual(self.latest.read_text(), self.before)
        self.assertEqual(self.current.read_bytes(), b"previous")
        self.assertEqual(set(self.ota.iterdir()), {self.current, self.latest})

    def test_publish_manifest_last_preserves_history(self):
        replace = os.replace

        def install(src, dst):
            self.assertEqual(self.target.read_bytes(), b"signed")
            self.assertEqual(self.latest.read_text(), self.before)
            replace(src, dst)

        with patch.object(os, "replace", side_effect=install):
            r.release("publish", NAME, CODE)
        self.assertEqual(self.current.read_bytes(), b"previous")
        self.assertEqual(self.latest.read_text(), manifest(NAME, b"signed"))
        for path in (self.latest, self.target):
            self.assertEqual(path.stat().st_mode & 0o777, 0o644)
        self.assertIn(f"tests=17 commit={HEAD}", self.log.getvalue())
        self.assertNotIn(CERT, self.log.getvalue())

    def test_different_certificate_or_changed_head_stops_release(self):
        for self.cert, self.head in (("d" * 64, HEAD), (CERT, "c" * 40)):
            with self.assertRaises(r.ReleaseError):
                r.release("publish", NAME, CODE)
            self.assertEqual(self.actions[-1], "clean")
            self.assertEqual(self.latest.read_text(), self.before)
            self.assertFalse(self.target.exists())

    def test_live_file_must_stay_unchanged(self):
        previous = r.live()
        self.latest.write_text(self.before.rstrip())
        with self.assertRaises(r.ReleaseError):
            r.publish(NAME, io.BytesIO(b"signed"), previous, "workspace", HEAD)
        self.current.write_bytes(b"tampered")
        with self.assertRaises(r.ReleaseError):
            r.live()
        self.assertFalse(self.target.exists())

    def test_refuses_symlinks_and_preserves_existing_files(self):
        self.target.symlink_to(self.current)
        with self.assertRaises(FileExistsError):
            r.release("publish", NAME, CODE)
        self.assertEqual(self.current.read_bytes(), b"previous")
        self.assertEqual(self.latest.read_text(), self.before)
        self.latest.unlink()
        self.latest.symlink_to(self.current)
        with self.assertRaises(OSError):
            r.live()

    def test_refuses_writable_baseline_before_signing(self):
        self.current.chmod(0o666)
        with self.assertRaises(r.ReleaseError):
            r.release("publish", NAME, CODE)
        self.assertEqual(self.actions, [])

    def test_failed_manifest_replace_rolls_back_new_apk(self):
        with patch.object(os, "replace", side_effect=OSError), self.assertRaises(OSError):
            r.release("publish", NAME, CODE)
        self.assertEqual(self.latest.read_text(), self.before)
        self.assertEqual(set(self.ota.iterdir()), {self.current, self.latest})


if __name__ == "__main__":
    unittest.main()
