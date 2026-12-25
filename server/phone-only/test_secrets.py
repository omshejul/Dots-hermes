"""Fictional credentials only. No external services or live key material."""
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import time
import unittest
from unittest.mock import patch
from uuid import uuid4

import dispatch as d


class VaultTest(unittest.TestCase):
    def setUp(self):
        self.home = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.object(d, "HOME", self.home))
        self.enterContext(patch.object(d, "PRIVATE", self.home))
        self.enterContext(patch.object(d, "CONSUMERS", self.home / "unconfigured"))
        self.key = "b"*64
        (self.home / "device.key").write_text(self.key)
        self.marker = "fictional-'$(echo hello) 🦋 $@;"
        self.label = "ACME_API_KEY"

    def signed(self, action, **extra):
        body = dict(action=action, name=self.label, value="", version="", target="", request="",
                    ts=int(time.time()*1000), nonce=uuid4().hex)
        body.update(extra)
        raw = json.dumps(body)
        return dict(action="secret", payload=raw, proof=d.mac(self.key, "vault:" + raw))

    def send(self, request):
        answer = d.handle(request)
        self.assertNotIn(self.marker, json.dumps(answer, ensure_ascii=False))
        self.assertEqual(d.mac(self.key, "vault-reply:" + request["payload"] + "\n" + answer["answer"]), answer["proof"])
        return json.loads(answer["answer"])

    def test_storage_replace_delete_no_plaintext_or_implicit_use(self):
        with patch.object(d, "use_credential") as use:
            write = self.signed("save", value=self.marker)
            self.assertEqual(self.send(write), dict(status="saved"))
            self.assertEqual(self.send(write), dict(status="expired"))
            self.assertEqual(self.send(self.signed("list", name=""))["names"], [self.label])
            generation = self.send(self.signed("inspect"))["version"]
            self.assertEqual(self.send(self.signed("save", value="other")), dict(status="changed"))
            self.assertEqual(self.send(self.signed("save", version=generation, value="new")), dict(status="replaced"))
            self.assertEqual(self.send(self.signed("delete", version=generation)), dict(status="changed"))
            current = self.send(self.signed("inspect"))["version"]
            self.assertEqual(self.send(self.signed("delete", version=current)), dict(status="deleted"))
            self.assertEqual(self.send(self.signed("list", name=""))["names"], [])
            use.assert_not_called()
        for file in self.home.rglob("*"):
            if file.is_file():
                self.assertNotIn(self.marker.encode(), file.read_bytes())
                self.assertNotIn(b"fictional-", file.read_bytes())
                if file.name != "device.key":
                    self.assertEqual(file.stat().st_mode & 0o777, 0o600)

    def test_binding_and_expiry(self):
        for fields in ({"ts": 0}, {"nonce": "wrong"}, {"name": "PATH"}, {"name": "BASH_ENV"},
                       {"name": "../../FILE_KEY"}, {"name": "a_KEY"}, {"name": "X_SECRET\n"},
                       {"value": ""}, {"value": "x"*4097}, {"value": "x\ny"}, {"value": "a\x00b"},
                       {"extra": True}, {"ts": float("nan")}):
            with self.subTest(fields=list(fields)), self.assertRaises(ValueError):
                self.send(self.signed("save", **{"value": self.marker, **fields}))
        with self.assertRaises(ValueError):
            self.send(self.signed("delete", request="a"*32))
        request = self.signed("save", value=self.marker)
        for prefix in ("phone:", "support:"):
            with self.assertRaises(ValueError):
                d.handle(dict(request, proof=d.mac(self.key, prefix + request["payload"])))
        self.assertEqual(d.handle(dict(request, action="phone"))["status"], "rejected")

    def test_use_once_no_value_stored_or_retried_and_no_leaked_exception(self):
        with patch.object(d, "consumer", return_value=("Test connection", "id")), \
                patch.object(d, "use_credential", side_effect=RuntimeError(self.marker)) as call:
            once = self.signed("once", target="id", value=self.marker)
            self.assertEqual(self.send(once), dict(status="unconfirmed"))
            self.assertEqual(self.send(once), dict(status="expired"))
            call.assert_called_once_with(self.label, self.marker, "id")
            self.assertEqual(self.send(self.signed("list", name=""))["names"], [])
            self.assertFalse((self.home / ".config/menaka-vault.key").exists())

    def test_saved_use_requires_current_review_and_only_named_child_gets_value(self):
        with patch.object(d, "consumer", return_value=("Test connection", "id")), \
                patch.object(d.subprocess, "run") as run:
            run.return_value.returncode = 0
            self.send(self.signed("save", target="id", value=self.marker))
            version = self.send(self.signed("inspect"))["version"]
            self.assertEqual(self.send(self.signed("use", version=version, target="different")), dict(status="changed"))
            run.assert_not_called()
            self.assertEqual(self.send(self.signed("use", version=version, target="id")), dict(status="used"))
            args, opts = run.call_args
            self.assertEqual(args[0], [str(d.CONSUMERS / self.label)])
            self.assertEqual(opts["env"], {"PATH": "/usr/bin:/bin", self.label: self.marker})
            self.assertFalse(opts.get("shell"))
            self.assertEqual(opts["stdout"], d.subprocess.DEVNULL)
            self.assertEqual(opts["stderr"], d.subprocess.DEVNULL)
            self.assertNotIn(self.label, os.environ)
            (self.home / ".config/menaka-vault.key").chmod(0o644)
            with self.assertRaises(ValueError):
                self.send(self.signed("use", version=version, target="id"))
            run.assert_called_once()

    def test_owner_can_read_back_a_saved_value(self):
        self.send(self.signed("save", value=self.marker))
        self.assertEqual(d.reveal(self.label), self.marker)
        self.assertIsNone(d.reveal("OTHER_API_KEY"))
        with self.assertRaises(ValueError):
            d.reveal("../key")

    def test_provider_bound_and_ignores_redirects_and_untrusted_errors(self):
        for name, (host, url) in d.CHECKS.items():
            with patch("http.client.HTTPSConnection") as connection:
                status = connection.return_value.getresponse.return_value.__enter__.return_value
                for code, expected in ((200,"verified"), (302,"unconfirmed"), (401,"denied"), (500,"unconfirmed")):
                    status.status = code
                    once = self.signed("once", name=name, target=host+url, value="example")
                    self.assertEqual(self.send(once), dict(status=expected))
                    connection.assert_called_with(host, timeout=8)
                    self.assertEqual(connection.return_value.request.call_args.args, ("GET", url))
                self.assertEqual(connection.return_value.request.call_count, 4)
                status.read.assert_not_called()
