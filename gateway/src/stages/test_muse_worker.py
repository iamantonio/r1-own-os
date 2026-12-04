"""Unit tests for gateway/src/stages/muse_chat_worker.py (Phase 1+ Muse SDK parity)."""

from __future__ import annotations

import os
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

# Ensure both musegadget and stages dir are importable
ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "muse-sdk" / "linux" / "src"))
sys.path.insert(0, str(ROOT / "gateway" / "src" / "stages"))


class TestMuseChatWorkerPhase1(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.state_dir = Path(self._tmp.name)
        os.environ["MUSEGADGET_STATE_DIR"] = str(self.state_dir)
        import muse_chat_worker as w
        self.w = w
        self.w.STATE_DIR = self.state_dir

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_device_description_and_guide_valid(self) -> None:
        from musegadget.link_client import DeviceDescription

        desc = DeviceDescription(
            node_id="homelink-a1b2c3",
            display_name="Rabbit R1",
            version="0.1.0",
            commands=self.w.R1_COMMANDS,
            model_id=self.w.R1_MODEL_ID,
            model_name=self.w.R1_MODEL_NAME,
            guide=self.w.R1_DEVICE_GUIDE,
        )
        params = desc.register_params()
        self.assertEqual(params["device_family"], "gadget")
        self.assertEqual(params["model_id"], "rabbit-r1")
        self.assertEqual(params["metadata"]["model_name"], "Rabbit R1")
        self.assertIn("device.guide", params["commands_v2"])

    def test_load_vm_proactive_refresh_unpacks_tuple_and_picks_default(self) -> None:
        from musegadget import config, identity

        ident = identity.load_or_create(self.state_dir)
        old_pairing = {
            "access_token": "old_access",
            "refresh_token": "hatch_refresh:old_ref",
            "api_url_v2": "https://api.muse.ai",
            "noise_host": "hatch.metaaivm.com",
            "node_id": ident.node_id,
            "access_token_saved_at": int(time.time()) - (4 * 3600),
            "username": "tony",
        }
        config.save_json(config.PAIRING_FILE, old_pairing, self.state_dir)
        worker = self.w.MuseChatWorker()

        refresh_calls: list[tuple] = []

        def fake_refresh(ref_tok, device_id, root, sdk_token=None):
            refresh_calls.append((ref_tok, device_id, root, sdk_token))
            return ({"access_token": "new_access", "refresh_token": "hatch_refresh:new_ref"}, 200)

        def fake_fetch(access_tok, root):
            self.assertEqual(access_tok, "new_access")
            return (
                [
                    {"vm_id": "vm-secondary", "vm_auth_token": "tok2", "is_default": False},
                    {"vm_id": "vm-primary", "vm_auth_token": "tok1", "is_default": True},
                ],
                200,
            )

        with (
            mock.patch.object(self.w.muse_api, "refresh_device_token", side_effect=fake_refresh),
            mock.patch.object(self.w.muse_api, "fetch_vms_with_status", side_effect=fake_fetch),
        ):
            noise_host, vm_id, vm_token, user, bound_ident = worker._load_vm()

        self.assertEqual(len(refresh_calls), 1)
        self.assertEqual(refresh_calls[0][1], ident.node_id)
        self.assertEqual(refresh_calls[0][2], "https://api.muse.ai")
        self.assertEqual(noise_host, "hatch.metaaivm.com")
        self.assertEqual(vm_id, "vm-primary")
        self.assertEqual(vm_token, "tok1")
        self.assertEqual(user, "tony")
        self.assertEqual(bound_ident.node_id, ident.node_id)

        saved = config.load_json(config.PAIRING_FILE, self.state_dir)
        self.assertEqual(saved["access_token"], "new_access")
        self.assertEqual(saved["refresh_token"], "hatch_refresh:new_ref")

    def test_refresh_401_clears_pairing_and_emits_unpaired(self) -> None:
        from musegadget import config, identity

        ident = identity.load_or_create(self.state_dir)
        config.save_json(
            config.PAIRING_FILE,
            {
                "access_token": "expired",
                "refresh_token": "bad_ref",
                "api_url_v2": "https://api.muse.ai",
                "node_id": ident.node_id,
                "access_token_saved_at": 0,
            },
            self.state_dir,
        )
        worker = self.w.MuseChatWorker()
        emitted: list[dict] = []
        with (
            mock.patch.object(self.w, "emit", side_effect=emitted.append),
            mock.patch.object(self.w.muse_api, "refresh_device_token", return_value=(None, 401)),
        ):
            with self.assertRaises(RuntimeError):
                worker._load_vm()

        self.assertIsNone(config.load_json(config.PAIRING_FILE, self.state_dir))
        self.assertTrue(any(e.get("event") == "unpaired" for e in emitted))

    def test_streaming_deltas_and_voice_tts_trigger(self) -> None:
        state = self.w._ActiveTurnState("req1", output_modality="voice")
        state.acknowledge({"message_id": "u1", "session_id": "s1"})
        state.take({
            "type": "event",
            "seq": 1,
            "event": "delta.message_start",
            "payload": {"session_id": "s1", "message_id": "a1", "reply_to_message_id": "u1"},
        })
        state.take({
            "type": "event",
            "seq": 2,
            "event": "delta.text_append",
            "payload": {"session_id": "s1", "message_id": "a1", "reply_to_message_id": "u1", "text": "Hello "},
        })
        state.take({
            "type": "event",
            "seq": 3,
            "event": "delta.text_append",
            "payload": {"session_id": "s1", "message_id": "a1", "reply_to_message_id": "u1", "text": "Tony!"},
        })
        deltas = state.drain_deltas()
        self.assertEqual([d[1] for d in deltas], ["Hello ", "Tony!"])
        self.assertEqual(deltas[-1][2], "Hello Tony!")
        self.assertEqual(state.drain_tts_ids(), ["a1"])

    def test_phase2_commands_and_option_widget_extraction(self) -> None:
        names = set(self.w.R1_COMMANDS.keys())
        for expected in (
            "device.health",
            "r1.set_volume",
            "r1.camera_capture",
            "display.show_image",
            "vault.search",
            "vault.read",
            "vault.save",
            "vault.append",
            "vault.daily_digest",
            "vault.profile_remember",
            "agents.dispatch",
            "agents.status",
            "agents.list",
        ):
            self.assertIn(expected, names)

        widget_payload = {
            "widgets": [
                {
                    "id": "w_1",
                    "kind": "option",
                    "state_version": 2,
                    "data": {
                        "question": "Pick a roast?",
                        "options": ["Light", "Medium", "Dark"],
                    },
                }
            ]
        }
        extracted = self.w._extract_option_widget(widget_payload)
        self.assertIsNotNone(extracted)
        assert extracted is not None
        self.assertEqual(extracted["widget_id"], "w_1")
        self.assertEqual(extracted["question"], "Pick a roast?")
        self.assertEqual(extracted["options"], ["Light", "Medium", "Dark"])
        self.assertEqual(extracted["state_version"], 2)

    def test_phase3_call_worker_audio_queue_and_video_output(self) -> None:
        import asyncio
        import base64
        import muse_call_worker as cw

        async def _run() -> None:
            src = cw._QueueAudioSource()
            frame1 = b"\x01\x02" * 960
            frame2 = b"\x03\x04" * 960
            src.push(frame1 + frame2)
            src.close()
            got = [chunk async for chunk in src]
            self.assertEqual(got, [frame1, frame2])

        asyncio.run(_run())

        emitted: list[dict] = []
        with mock.patch.object(cw, "emit", side_effect=emitted.append):
            aout = cw._StdoutAudioOutput()
            aout.write(b"\x00\x01" * 10)
            aout.flush()
            vout = cw._StdoutVideoOutput()
            vout.needs_keyframe = True
            vout.write_unit(b"\x00\x00\x00\x01\x65\x88")
            self.assertFalse(vout.needs_keyframe)

        events = [e["event"] for e in emitted]
        self.assertEqual(events, ["audio_down", "playback_flushed", "video_unit"])
        self.assertEqual(base64.b64decode(emitted[2]["h264_b64"]), b"\x00\x00\x00\x01\x65\x88")


class TestApprovalEventLogging(unittest.TestCase):
    def setUp(self) -> None:
        import muse_chat_worker as w
        self.w = w
        w._approval_dumps_logged.clear()

    def _logged(self, where, event, payload):
        with self.assertLogs(self.w.log, level="INFO") as cm:
            self.w._log_approval_event(where, event, payload)
        return cm.output

    def test_logs_whole_item_with_secrets_removed(self) -> None:
        payload = {
            "schema_version": 1,
            "pending_approvals": [{
                "id": "ap_123", "status": "pending", "title": "Send a text to Tony",
                "auth_token": "abc", "Authorization": "Bearer x",
                "blob": "A" * 80, "note": "word " * 100,
                "payload": {"browser_checkout_payload": {
                    "card_last4": "1111", "payment_options": [{"payment_id": "pm_x"}], "amount": "$5.00",
                }},
            }],
            "recent_approvals": [],
        }
        out = "\n".join(self._logged("idle", "approvals.snapshot", payload))
        self.assertIn('"id": "ap_123"', out)
        self.assertIn("Send a text to Tony", out)
        self.assertNotIn('"abc"', out)
        self.assertNotIn("Bearer", out)
        self.assertIn("<redacted opaque 80 chars>", out)
        self.assertIn("<100 more chars>", out)
        self.assertNotIn("1111", out)
        self.assertNotIn("pm_x", out)
        self.assertIn("$5.00", out)

    def test_logs_once_until_status_changes(self) -> None:
        pending = {"pending_approvals": [{"id": "ap_1", "status": "pending"}], "recent_approvals": []}
        self._logged("idle", "approvals.snapshot", pending)
        with self.assertNoLogs(self.w.log, level="INFO"):
            self.w._log_approval_event("turn", "approvals.snapshot", pending)
        denied = {"pending_approvals": [], "recent_approvals": [{"id": "ap_1", "status": "denied"}]}
        self.assertTrue(self._logged("idle", "approvals.snapshot", denied))

    def test_skips_empty_snapshots_and_other_events(self) -> None:
        with self.assertNoLogs(self.w.log, level="INFO"):
            self.w._log_approval_event("idle", "approvals.snapshot", {"pending_approvals": [], "recent_approvals": []})
            self.w._log_approval_event("idle", "tasks.updated", {"job_id": "j", "status": "done"})


if __name__ == "__main__":
    unittest.main()
