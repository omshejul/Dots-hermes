"""No network, accounts or real recordings."""

from pathlib import Path
from subprocess import CalledProcessError
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import patch
import wave
import time

from . import voice_notes as notes


class VoiceNotes(TestCase):
    def setUp(self):
        self.source = Path(self.enterContext(TemporaryDirectory())) / "voice note.ogg"
        self.source.touch()
        self.duration = 2
        self.frame = bytes((1, 0))
        self.parts = []
        self.astra = self.enterContext(patch.object(notes, "isolated_reply"))
        self.api = self.enterContext(patch.object(notes.dictation, "transcribe_wav", return_value=""))
        self.run = self.enterContext(patch.object(notes.subprocess, "run", side_effect=self.command))

    def command(self, args, **kwargs):
        self.assertTrue(kwargs["check"] and kwargs["timeout"] and kwargs["capture_output"])
        self.assertFalse(kwargs.get("shell"))
        if args[0] == "ffmpeg":
            self.assertEqual(args[args.index("-i") + 1], self.source.resolve())
            self.assertEqual(args[args.index("-protocol_whitelist") + 1], "file")
            self.clip = args[-1]
            with wave.open(str(self.clip), "wb") as out:
                out.setparams((1, 2, 100, 0, "NONE", ""))
                out.writeframes(self.frame * (self.duration * 100))
        else:
            self.assertEqual(args[0], Path.home() / ".local/bin/sarvam-transcribe")
            self.assertEqual(args[1].parent, self.clip.parent)
            with wave.open(str(args[1]), "rb") as part:
                self.parts.append(part.getnframes())
            return SimpleNamespace(stdout=f"part{len(self.parts)}\n")

    def test_reel_uses_direct_audio_before_any_fallback(self):
        self.astra.return_value = '{"transcript":"लाल छाता"}'
        self.assertEqual(notes.transcribe(self.source, reel_deadline=time.monotonic() + 55), "लाल छाता")
        self.assertEqual(self.astra.call_args.kwargs["audio"], self.clip)
        self.api.assert_not_called()
        self.assertFalse(self.parts)

    def test_openai_api_recovers_blank_or_failed_model_for_reels_and_notes(self):
        self.astra.side_effect = ['{"transcript":" "}', TimeoutError()]
        self.api.return_value = "  लाल छाता  "
        for deadline in (time.monotonic() + 55, None):
            self.assertEqual(notes.transcribe(self.source, reel_deadline=deadline), "लाल छाता")
        self.assertEqual(self.api.await_count, 2)
        self.assertTrue(self.api.await_args.args[0].startswith(b"RIFF"))
        self.assertFalse(self.parts)

    def test_reel_sarvam_only_after_both_fail_with_one_deadline(self):
        self.duration = 31
        self.astra.side_effect = TimeoutError()
        self.api.side_effect = TimeoutError()
        self.assertEqual(notes.transcribe(self.source, reel_deadline=time.monotonic() + 35), "part1 part2")
        self.astra.assert_called_once()
        self.api.assert_awaited_once()
        with patch.object(notes, "time") as clock:
            clock.monotonic.side_effect = [0, 1, 22, 31, 36]
            with self.assertRaises(TimeoutError):
                notes.transcribe(self.source, reel_deadline=35)
        self.assertLess(self.astra.call_args.kwargs["timeout"], 34)
        self.assertLess(self.api.await_args.args[1], 13)
        self.assertEqual(len(self.parts), 3)
        self.assertFalse(self.clip.parent.exists())

    def test_reel_keeps_speech_either_side_of_a_wordless_section(self):
        self.duration = 70
        self.astra.side_effect = TimeoutError
        def middle_blank(args, **kwargs):
            result = self.command(args, **kwargs)
            if result and len(self.parts) == 2:
                result.stdout = ""
            return result
        self.run.side_effect = middle_blank
        self.assertEqual(notes.transcribe(self.source, reel_deadline=time.monotonic() + 55), "part1 […] part3")
        self.parts.clear()
        with self.assertRaises(notes.NoSpeech):
            notes.transcribe(self.source)

    def test_astra_medium_only_on_success(self):
        self.astra.return_value = '{"transcript":"सव्वा नऊला site visit आहे."}'
        self.assertEqual(notes.transcribe(self.source), "सव्वा नऊला site visit आहे.")
        self.astra.assert_called_once()
        args, kwargs = self.astra.call_args
        self.assertEqual(args[2], "gpt-6.3-astra")
        self.assertEqual(kwargs["effort"], "medium")
        self.assertEqual(kwargs["audio"], self.clip)
        self.assertFalse(self.clip.parent.exists())
        self.assertTrue(self.source.exists())
        self.api.assert_not_called()
        self.assertEqual(self.parts, [])

    def test_rejected_or_missing_transcript_uses_backup(self):
        for output in ("", "not JSON", "{}", '{"transcript":null}', '{"transcript":"  "}'):
            with self.subTest(output=output):
                self.parts.clear()
                self.astra.return_value = output
                self.api.reset_mock()
                self.assertEqual(notes.transcribe(self.source), "part1")
                self.api.assert_awaited_once()
                self.assertEqual(self.parts, [200])
                self.assertFalse(self.clip.parent.exists())

    def test_timeout_splits_backup_without_losing_the_end(self):
        self.duration = 67
        self.astra.side_effect = TimeoutError()
        self.assertEqual(notes.transcribe(self.source), "part1 part2 part3")
        self.astra.assert_called_once()
        self.assertLessEqual(max(self.parts), 2900)
        self.assertEqual(sum(self.parts), 6700)
        self.assertFalse(self.clip.parent.exists())

    def test_failed_backup_never_returns_partial_text(self):
        self.duration = 32
        self.astra.side_effect = RuntimeError()
        def fail_second(args, **kwargs):
            if self.parts:
                raise CalledProcessError(1, "backup")
            return self.command(args, **kwargs)
        self.run.side_effect = fail_second
        with self.assertRaises(CalledProcessError):
            notes.transcribe(self.source)
        self.assertEqual(len(self.parts), 1)
        self.assertFalse(self.clip.parent.exists())

    def test_silence_stays_local(self):
        self.frame = bytes(2)
        with self.assertRaises(ValueError):
            notes.transcribe(self.source)
        self.astra.assert_not_called()
        self.api.assert_not_called()
        self.assertEqual(self.parts, [])

    def test_empty_or_overlong_clips_are_not_sent_or_truncated(self):
        for self.duration in (0, 601):
            with self.assertRaises(ValueError):
                notes.transcribe(self.source)
        self.astra.assert_not_called()
        self.api.assert_not_called()
        self.assertEqual(self.parts, [])
