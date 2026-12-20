import json
from pathlib import Path
from subprocess import TimeoutExpired
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import patch
from uuid import uuid4

import dispatch


class DispatchTest(TestCase):
    def setUp(self):
        folder = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.object(dispatch, "PRIVATE", folder))
        (folder / "account").write_text("owner@example.org")
        self.key = "a" * 64
        (folder / "device.key").write_text(self.key)
        self.push = self.enterContext(patch.object(dispatch, "challenge"))
        self.cli = self.enterContext(patch.object(dispatch.subprocess, "run"))
        self.cli.return_value = SimpleNamespace(returncode=0, stdout=b'{"success":true}')
        self.uid = str(uuid4())
        self.clock = self.enterContext(patch.object(dispatch.time, "time", return_value=10000))
        self.phone = dict(action="approve", delivery="arrive", place="home", channel="whatsapp",
                          recipient="+12025550101", body="I'm home 🏡", subject="")

    def signed(self, **fields):
        raw = json.dumps(dict(id=self.uid, ts=self.clock()*1000, nonce=str(uuid4()), **fields), ensure_ascii=False)
        return dict(payload=raw, proof=dispatch.mac(self.key, "phone:" + raw))

    def call(self, **fields):
        request = self.signed(**fields)
        response = dispatch.handle(request)
        self.assertEqual(dispatch.mac(self.key, "server:" + request["payload"] + "\n" + response["answer"]), response["proof"])
        return json.loads(response["answer"])

    def event(self, name, **fields):
        return self.call(action="event", event=name, crossing=self.clock()*1000, **fields)["status"]

    def test_pairing_key_only_over_pinned_channel(self):
        digest = "e"*64
        self.assertEqual({"status":"review"}, dispatch.handle(dict(action="review", digest=digest, token="forged")))
        self.push.assert_called_once_with(digest, self.key)
        self.cli.assert_not_called()

    def test_only_exact_approved_payload_at_arrival(self):
        request = self.signed(**self.phone)
        for key in self.phone:
            other = json.dumps(dict(self.phone, **{key: "changed"}))
            self.assertEqual("rejected", dispatch.handle(dict(request, payload=other))["status"])
        self.assertEqual("scheduled", self.call(**self.phone)["status"])
        self.assertEqual("waiting", self.event("leave"))
        self.assertEqual("waiting", self.event("dwell"))
        self.assertEqual("waiting", self.event("enter"))
        self.cli.assert_not_called()
        self.clock.return_value += 120
        self.assertEqual("submitted", self.event("dwell", body="tampered", recipient="+12025550202", channel="sms"))
        self.assertEqual("closed", self.event("dwell"))
        self.assertEqual("closed", self.call(**self.phone)["status"])
        self.cli.assert_called_once()
        argv = self.cli.call_args.args[0]
        self.assertIn("12025550101@s.whatsapp.net", argv)
        self.assertIn("--message=I'm home 🏡", argv)

    def test_unknown_outcome_is_consumed(self):
        self.cli.side_effect = TimeoutExpired("provider", 35)
        request = dict(self.phone, delivery="now", place="")
        self.assertEqual("unknown", self.call(**request)["status"])
        self.assertEqual("closed", self.call(**request)["status"])
        self.cli.assert_called_once()

    def test_cancel_and_expiry_prevent_delivery(self):
        for mode in ("cancel", "expire"):
            self.uid = str(uuid4())
            self.call(**dict(self.phone, delivery="leave"))
            if mode == "cancel":
                self.assertEqual("cancelled", self.call(action="cancel")["status"])
            else:
                self.clock.return_value += 86401
            self.assertEqual("closed", self.event("leave"))
        self.cli.assert_not_called()

    def test_sms_is_released_once_only_to_mobile_and_never_to_cli(self):
        self.assertEqual("scheduled", self.call(**dict(self.phone, channel="sms", delivery="leave", sim=1))["status"])
        self.assertEqual("waiting", self.event("enter"))
        self.assertEqual("waiting", self.call(action="event", event="leave", crossing=self.clock()*1000 - 999999)["status"])
        answer = self.call(action="event", event="leave", crossing=self.clock()*1000)
        self.assertEqual({"status":"sms", "recipient":self.phone["recipient"], "body":self.phone["body"], "sim":1}, answer)
        self.assertEqual("closed", self.event("leave"))
        self.cli.assert_not_called()

    def test_exact_email_account_and_fields(self):
        email = dict(self.phone, delivery="now", place="", channel="email", recipient="user@example.org", subject="Hi")
        self.cli.return_value = SimpleNamespace(returncode=0, stdout=b'{"messageId":"123"}')
        self.assertEqual("submitted", self.call(**email)["status"])
        argv = self.cli.call_args.args[0]
        self.assertIn("owner@example.org", argv)
        self.assertIn("--to=user@example.org", argv)
        with self.assertRaises(ValueError):
            dispatch.command(dict(email, recipient="one@a.com,two@a.com"))
        with self.assertRaises(ValueError):
            dispatch.command(dict(email, subject="hi\nBcc:other@a.com"))

    def test_no_group_or_second_channel(self):
        for recipient in ("123@g.us", "123@lid", "+12025550101,123", "Om", "-help"):
            with self.assertRaises(ValueError):
                dispatch.command(dict(self.phone, recipient=recipient))
        with self.assertRaises(ValueError):
            dispatch.command(dict(self.phone, channel="sms"))

    def test_concurrent_crossing_reports_can_only_claim_once(self):
        from concurrent.futures import ThreadPoolExecutor
        self.call(**dict(self.phone, delivery="leave"))
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(self.event, ["leave", "leave"]))
        self.assertCountEqual(["submitted", "closed"], results)
        self.cli.assert_called_once()

    def pending_sms(self):
        sms = dict(self.phone, channel="sms", sim=2)
        self.assertEqual("scheduled", self.call(**sms)["status"])
        preview = self.call(action="inspect", monitors=[self.uid], replace_id=self.uid)
        self.assertEqual("pending", preview["status"])
        return dict(self.phone, action="replace", version=preview["version"], change=str(uuid4()))

    def test_switch_preserves_the_monitor_enter_event_and_exact_message(self):
        replacement = self.pending_sms()
        self.assertEqual("waiting", self.event("enter"))
        self.assertEqual("scheduled", self.call(**replacement)["status"])
        self.assertEqual("scheduled", self.call(**replacement)["status"])
        self.clock.return_value += 125
        self.assertEqual("submitted", self.event("dwell"))
        self.assertEqual("closed", self.event("dwell"))
        self.assertEqual("closed", self.call(**replacement)["status"])
        self.cli.assert_called_once()
        self.assertIn("--message=" + self.phone["body"], self.cli.call_args.args[0])

    def test_switch_race_never_recreates_a_spent_or_cancelled_approval(self):
        for reason in ("spent", "cancelled", "expired"):
            self.uid = str(uuid4())
            replacement = self.pending_sms()
            if reason == "spent":
                self.event("enter")
                self.assertEqual("sms", self.event("dwell"))
            elif reason == "cancelled":
                self.assertEqual("cancelled", self.call(action="cancel")["status"])
            else:
                self.clock.return_value += 86401
            self.assertEqual("closed", self.call(**replacement)["status"])
            self.assertEqual("closed", self.event("dwell"))
        self.cli.assert_not_called()

    def test_switch_failure_or_decline_keeps_old_send(self):
        replacement = self.pending_sms()
        for key in ("version", "recipient", "body", "place", "delivery"):
            self.assertNotEqual("scheduled", self.call(**dict(replacement, **{key:"wrong"}))["status"])
        self.assertEqual("waiting", self.event("enter"))
        self.assertEqual("sms", self.event("dwell"))
        self.cli.assert_not_called()

    def test_two_switches_only_one_wins_and_lifetime_never_extends(self):
        from concurrent.futures import ThreadPoolExecutor
        replacement = self.pending_sms()
        self.clock.return_value += 86399
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda change: self.call(**dict(replacement, change=change))["status"],
                                    [str(uuid4()), str(uuid4())]))
        self.assertCountEqual(["scheduled", "changed"], results)
        self.clock.return_value += 2
        self.assertEqual("closed", self.event("enter"))
        self.cli.assert_not_called()

    def test_resolve_missing_reference_without_guessing_between_recipients(self):
        first = self.uid
        self.pending_sms()
        self.uid = str(uuid4())
        self.assertEqual("pending", self.call(action="inspect", monitors=[first])["status"])
        self.call(**dict(self.phone, recipient="+12025550102"))
        self.assertEqual("ambiguous", self.call(action="inspect", monitors=[first, self.uid])["status"])
        self.assertEqual("closed", self.call(action="inspect", monitors=[first], replace_id=str(uuid4()))["status"])
        self.assertEqual("pending", self.call(action="inspect", monitors=[first, self.uid], recipient="+12025550102")["status"])
        self.cli.assert_not_called()

    def test_simultaneous_dwell_and_switch_use_exactly_one_channel(self):
        from concurrent.futures import ThreadPoolExecutor
        replacement = self.pending_sms()
        self.assertEqual("waiting", self.event("enter"))
        with ThreadPoolExecutor(max_workers=2) as pool:
            dwell = pool.submit(self.event, "dwell")
            change = pool.submit(self.call, **replacement)
        self.assertIn((dwell.result(), change.result()["status"]),
                      [("sms", "closed"), ("submitted", "scheduled")])
        self.assertEqual(int(dwell.result() == "submitted"), self.cli.call_count)
        self.assertEqual("closed", self.event("dwell"))
        self.assertEqual("closed", self.call(**replacement)["status"])

    def test_revert_whatsapp_to_sms_requires_new_version_and_default_sim(self):
        forward = self.pending_sms()
        self.assertEqual("scheduled", self.call(**forward)["status"])
        current = self.call(action="inspect", monitors=[self.uid])
        self.assertEqual(forward["change"], current["change"])
        back = dict(forward, channel="sms", change=str(uuid4()), version=current["version"])
        self.assertEqual("rejected", self.call(**back)["status"])
        self.assertEqual("scheduled", self.call(**back, sim=2)["status"])
        self.assertEqual("changed", self.call(**forward)["status"])
        self.assertEqual("waiting", self.event("enter"))
        self.assertEqual("sms", self.event("dwell"))
        self.cli.assert_not_called()
