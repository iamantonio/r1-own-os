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
        self.assertIn("r1.location", params["commands_v2"])

    def test_command_descriptions_fit_muse_limit(self) -> None:
        # The Muse protocol caps a command description at 300 bytes; a longer one
        # is dropped without an error and Muse never sees the command.
        for name, spec in self.w.R1_COMMANDS.items():
            size = len(spec["description"].encode("utf-8"))
            self.assertLessEqual(size, 300, f"{name} description is {size} bytes")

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
            "r1.location",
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

    def test_logs_summary_without_details(self) -> None:
        payload = {
            "schema_version": 1,
            "pending_approvals": [{
                "approval_id": "ap_123", "status": "pending", "approval_type": "purchase_preapproval",
                "title": "Send a text to Tony", "auth_token": "abc",
                "display": {"detail_rows": [{"label": "Website", "value": "shop.example"}]},
                "payload": {"browser_checkout_payload": {"card_last4": "1111", "amount": "$5.00"}},
            }],
            "recent_approvals": [{
                "approval_id": "ap_9", "status": "approved", "decision": "allow_always",
                "payload": {"type": "connector", "connector_payload": {"path": "/page.credential_fill?target=https://x.example"}},
            }],
        }
        out = "\n".join(self._logged("idle", "approvals.snapshot", payload))
        self.assertIn("pending=1 recent=1", out)
        self.assertIn("pending:purchase_preapproval", out)
        self.assertIn("approved:connector:allow_always", out)
        for leaked in ("ap_123", "ap_9", "Tony", "abc", "shop.example", "1111", "$5.00", "x.example"):
            self.assertNotIn(leaked, out)

    def test_logs_status_of_other_approval_events(self) -> None:
        out = "\n".join(self._logged("turn", "approval.resolved", {"status": "denied", "title": "Secret plan"}))
        self.assertIn("approval.resolved status=denied", out)
        self.assertNotIn("Secret plan", out)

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


class TestApprovalDetails(unittest.TestCase):
    """Shapes taken from real approvals.snapshot items (2026-12-04), cards removed."""

    PREAPPROVAL = {
        "approval_id": "purchase-preapproval-00a7", "approval_type": "purchase_preapproval",
        "request_expires_at_ms": 1_000_000 + 59 * 60_000 + 30_000,
        "display": {
            "card_title": "Allow {assistant} to make a purchase?",
            "summary_title": "Approve a future purchase",
            "purpose_summary": "Buy one Grande coffee at Starbucks for 5:30 AM pickup.",
            "purchase_preapproval": {"max_total": {"label": "Max total", "value": "USD 3.25"}},
        },
        "payload": {"purchase_preapproval_payload": {
            "intent": "Buy one Grande coffee at Starbucks for 5:30 AM pickup.", "scheduled": True}},
    }
    CHECKOUT = {
        "approval_id": "browser-checkout-1", "approval_type": "browser_checkout_approval",
        "display": {
            "card_title": "{assistant} wants to place an order at www.example.com",
            "purpose_summary": "Verify the details and terms of your order carefully before approving.",
            "short_explanation": "Edison wants to buy one glove spray for $19.99.",
        },
        "payload": {"browser_checkout_payload": {"amount": "$21.64"}},
    }

    def setUp(self) -> None:
        import muse_chat_worker as w
        self.w = w

    def test_preapproval(self) -> None:
        d = self.w._approval_details(self.PREAPPROVAL, "Edison", now_ms=1_000_000)
        self.assertEqual(d["title"], "Allow Edison to make a purchase?")
        self.assertEqual(d["amount"], "$3.25")
        self.assertEqual(d["expires_in_min"], 59)
        self.assertEqual(
            d["spoken"],
            "Edison needs your approval in the Muse app on your phone: Buy one Grande coffee at "
            "Starbucks for 5:30 AM pickup. Up to $3.25. The request expires in 59 minutes.",
        )
        self.assertEqual(d["card"].splitlines(), [
            "Buy one Grande coffee at Starbucks for 5:30 AM pickup.",
            "Up to $3.25",
            "Expires in 59 minutes",
            "Approve or deny it in the Muse app on your phone.",
        ])

    def test_checkout_prefers_the_specific_explanation(self) -> None:
        d = self.w._approval_details(self.CHECKOUT, "Edison")
        self.assertTrue(d["spoken"].startswith("Edison needs your approval in the Muse app on your phone: Edison wants to buy"))
        self.assertIn("Total $21.64", d["card"])
        self.assertIsNone(d["expires_in_min"])
        self.assertNotIn("Expires", d["card"])

    def test_non_purchase_has_no_amount_and_unknown_shapes_give_none(self) -> None:
        d = self.w._approval_details({"approval_type": "connector_auth", "display": {"reason": "Allow access to Calendar?"},
                                      "payload": {"x": {"amount": "$5"}}}, "Edison")
        self.assertEqual(d["amount"], "")
        self.assertEqual(d["title"], "Allow access to Calendar?")
        self.assertIsNone(self.w._approval_details({"approval_id": "a"}, "Edison"))
        self.assertIsNone(self.w._approval_details("nope", "Edison"))

    def test_first_new_approval_skips_known_ids(self) -> None:
        snap = {"pending_approvals": [self.CHECKOUT, self.PREAPPROVAL]}
        self.assertIs(self.w._first_new_approval(snap, {"browser-checkout-1"}), self.PREAPPROVAL)
        self.assertIsNone(self.w._first_new_approval(snap, {"browser-checkout-1", "purchase-preapproval-00a7"}))


if __name__ == "__main__":
    unittest.main()
