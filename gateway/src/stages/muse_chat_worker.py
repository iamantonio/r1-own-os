#!/usr/bin/env python3
"""Persistent Meta Muse Noise/WebSocket chat + bidirectional R1 skills worker.

Reads NDJSON on stdin:
  {"id":"req1","text":"...","jpeg_b64":"...","mode":"ask"}
  {"cmd":"cancel","id":"req1"}
  {"cmd":"cmd_result","rpc_id":"rpc1","result":{"ok":true,"payload":{...}}}
  {"cmd":"reload"}

Emits NDJSON on stdout:
  {"event":"status","connected":true,"muse_name":"Edison"}
  {"event":"turn_status","id":"req1","code":"working","label":"Opening Starbucks..."}
  {"event":"cmd_invoke","rpc_id":"rpc1","name":"r1.buzz","params":{"pattern":"double"}}
  {"event":"proactive","id":"m1","muse_name":"Edison","reply":"...","speak":true}
  {"id":"req1","ok":true,"delivered":true,"pending":false,"reply":"...","muse_name":"Edison"}
"""

from __future__ import annotations

import asyncio
import base64
from collections import OrderedDict
import json
import logging
import os
import sys
import threading
import time
import uuid
from pathlib import Path

STATE_DIR = Path(os.environ.get("MUSEGADGET_STATE_DIR", "/opt/r1-gateway/muse-state"))
os.environ["MUSEGADGET_STATE_DIR"] = str(STATE_DIR)

from musegadget import __version__, config, identity, muse_api, tls
from musegadget.link_client import DeviceDescription, LinkSession, Outcome, acknowledgement
from musegadget.muse_turn import AgentStatus, MuseTurn, Reply, TaskFinished, transcript_text

logging.basicConfig(level=logging.INFO, stream=sys.stderr, format="[muse-chat] %(message)s")
log = logging.getLogger("muse-chat")

_emit_lock = threading.Lock()

BASE_TURN_TIMEOUT_S = float(os.environ.get("MUSE_TURN_TIMEOUT_S", "60"))
MAX_TURN_TIMEOUT_S = float(os.environ.get("MUSE_TURN_MAX_TIMEOUT_S", "90"))
ACTIVITY_EXTEND_WINDOW_S = 25.0
APPROVAL_GRACE_S = 3.0
PENDING_FOLLOWUP_SPEAK_WINDOW_S = 15 * 60.0

_KNOWN_CHAT_EVENTS = frozenset((
    "delta.message_start",
    "delta.text_append",
    "delta.message_done",
    "message.assistant",
    "message.user",
    "agent.status",
    "task.status",
))

_APPROVAL_EVENT_TOKENS = (
    "approv",
    "confirm",
    "consent",
    "permission",
    "action_required",
    "input_required",
    "human_input",
    "hitl",
    "waiting_for_user",
    "awaiting_user",
)

_APPROVAL_STATUS_CODES = frozenset((
    "awaiting_approval",
    "waiting_approval",
    "waiting_for_approval",
    "needs_approval",
    "approval_required",
    "pending_approval",
    "awaiting_confirmation",
    "waiting_confirmation",
    "waiting_for_confirmation",
    "confirmation_required",
    "input_required",
    "action_required",
    "waiting_for_user",
    "awaiting_user",
    "requires_action",
))

_APPROVAL_TEXT_PHRASES = (
    "waiting for approval",
    "awaiting approval",
    "waiting for your approval",
    "needs your approval",
    "need your approval",
    "approve in the muse app",
    "approve on your phone",
    "check the muse app",
    "waiting for confirmation",
    "waiting for your confirmation",
    "awaiting confirmation",
)


def emit(obj: dict) -> None:
    line = json.dumps(obj, separators=(",", ":")) + "\n"
    with _emit_lock:
        sys.stdout.write(line)
        sys.stdout.flush()


def _ack_user_ids(ack: dict) -> set[str]:
    result = ack.get("result", ack) if isinstance(ack, dict) else {}
    if not isinstance(result, dict):
        return set()
    return {
        result[k]
        for k in ("message_id", "reply_to_message_id")
        if isinstance(result.get(k), str) and result[k]
    }


def _reply_text(turn: MuseTurn) -> str:
    return "\n\n".join(r.text.strip() for r in turn.replies.values() if r.text.strip())


def _extract_completed_text(payload: dict, message_id: str | None) -> str | None:
    display_text = payload.get("display_text")
    if isinstance(display_text, str) and display_text.strip():
        return display_text
    transcript = payload.get("transcript")
    if isinstance(transcript, str) and transcript.strip():
        return transcript
    if isinstance(transcript, dict):
        t = transcript_text(transcript, message_id)
        if t and t.strip():
            return t
    content = payload.get("content")
    if isinstance(content, str) and content.strip():
        return content
    text = payload.get("text")
    if isinstance(text, str) and text.strip():
        return text
    return None


def _extract_approval_item_label(item: object) -> str:
    if isinstance(item, dict):
        for key in ("title", "summary", "prompt", "description", "action", "tool_name", "name"):
            val = item.get(key)
            if isinstance(val, str) and val.strip():
                return val.strip()[:120]
    return "Approval needed in Muse app"


def _extract_approval_item_id(item: object) -> str:
    if isinstance(item, dict):
        for key in ("id", "approval_id", "request_id", "tool_call_id"):
            val = item.get(key)
            if isinstance(val, str) and val.strip():
                return val.strip()
    return str(hash(json.dumps(item, sort_keys=True, default=str)))


def _looks_like_approval(event_name: str, payload: dict, known_approval_ids: set[str] | None = None) -> str | None:
    """Return a concise status label if a chat event indicates an active approval/confirmation gate."""
    lower_name = event_name.lower()

    # Muse emits `approvals.snapshot` (and similar list-bearing events) even when empty.
    if isinstance(payload.get("pending_approvals"), list):
        pending = payload["pending_approvals"]
        if not pending:
            return None
        for item in pending:
            item_id = _extract_approval_item_id(item)
            if known_approval_ids is not None and item_id in known_approval_ids:
                continue
            return _extract_approval_item_label(item)
        return None

    # Ignore terminal approval resolution events (approved/denied/expired/resolved).
    if any(tok in lower_name for tok in ("resolved", "approved", "denied", "rejected", "expired", "dismissed", "cancelled", "canceled")):
        return None

    if event_name not in _KNOWN_CHAT_EVENTS and any(tok in lower_name for tok in _APPROVAL_EVENT_TOKENS):
        status = str(payload.get("status") or payload.get("state") or "").strip().lower()
        if status in ("approved", "denied", "rejected", "expired", "resolved", "completed", "cancelled", "canceled"):
            return None
        label = (
            payload.get("activity_text")
            or payload.get("title")
            or payload.get("summary")
            or payload.get("prompt")
            or payload.get("description")
            or "Approval needed in Muse app"
        )
        return str(label).strip()[:120]

    for key in ("status", "state", "activity_code", "action_type", "type"):
        val = payload.get(key)
        if isinstance(val, str) and val.strip().lower() in _APPROVAL_STATUS_CODES:
            text = payload.get("activity_text") or payload.get("title") or "Approval needed in Muse app"
            return str(text).strip()[:120]

    activity_text = payload.get("activity_text")
    if isinstance(activity_text, str):
        low = activity_text.lower()
        if any(phrase in low for phrase in _APPROVAL_TEXT_PHRASES):
            return activity_text.strip()[:120]
    return None


class _ActiveTurnState:
    """Tracks one in-flight R1 -> Muse request on the shared chat subscription."""

    def __init__(self, req_id: str, known_approval_ids: set[str] | None = None) -> None:
        self.req_id = req_id
        self.turn = MuseTurn()
        self.changed = asyncio.Event()
        self.cancelled = False
        self.user_ids: set[str] | None = None
        self.after_note = False
        self.last_seq = 0
        self.last_row_seq = 0
        self.held: list[dict] = []
        self.last_activity_ts = time.monotonic()
        self.last_status_label = ""
        self.awaiting_approval = False
        self.approval_detected_ts = 0.0
        self.known_approval_ids: set[str] = set(known_approval_ids or ())

    def take(self, event: dict) -> list[tuple[str, str]]:
        """Feed one raw chat event; returns status updates [(code, label), ...] to emit."""
        if not isinstance(event, dict) or event.get("type") != "event":
            return []
        seq = event.get("seq")
        event_name = str(event.get("event") or "")
        if isinstance(seq, int) and not isinstance(seq, bool):
            if event_name in ("message.user", "message.assistant"):
                if seq <= self.last_row_seq:
                    return []
                self.last_row_seq = seq
            else:
                if seq <= self.last_seq:
                    return []
                self.last_seq = seq

        if self.user_ids is None:
            if len(self.held) < 64:
                self.held.append(event)
            return []

        statuses = self._route(event)
        self.changed.set()
        return statuses

    def acknowledge(self, ack: dict) -> list[tuple[str, str]]:
        self.turn.acknowledge(ack)
        self.user_ids = _ack_user_ids(ack)
        held, self.held = self.held, []
        statuses: list[tuple[str, str]] = []
        for ev in held:
            statuses.extend(self._route(ev))
        self.changed.set()
        return statuses

    def _route(self, event: dict) -> list[tuple[str, str]]:
        payload = event.get("payload")
        if not isinstance(payload, dict):
            return []
        chat = payload.get("session_id") or event.get("session_id")
        if chat and self.turn.session_id and chat != self.turn.session_id:
            return []

        event_name = str(event.get("event") or "")
        message_id = payload.get("message_id") or event.get("message_id") or payload.get("id")
        message_id = message_id if isinstance(message_id, str) else None

        if event_name == "message.user":
            self.after_note = bool(message_id and self.user_ids and message_id in self.user_ids)
            return []

        parent = payload.get("reply_to_message_id") or payload.get("parent_message_id")
        parent = parent if isinstance(parent, str) else None
        relevant = bool(
            self.after_note
            or (self.user_ids and parent in self.user_ids)
            or (message_id and message_id in self.turn.replies)
            or (parent and parent in self.turn.replies)
        )

        statuses: list[tuple[str, str]] = []

        if event_name and event_name not in _KNOWN_CHAT_EVENTS:
            log.info("Muse chat event during turn: event=%s keys=%s", event_name, sorted(payload.keys()))

        approval_label = _looks_like_approval(event_name, payload, self.known_approval_ids)
        if approval_label and (relevant or not parent):
            if isinstance(payload.get("pending_approvals"), list):
                for item in payload["pending_approvals"]:
                    self.known_approval_ids.add(_extract_approval_item_id(item))
            else:
                aid = payload.get("id") or payload.get("approval_id")
                if isinstance(aid, str) and aid:
                    self.known_approval_ids.add(aid)
            self.last_activity_ts = time.monotonic()
            self.last_status_label = approval_label
            if not self.awaiting_approval:
                self.awaiting_approval = True
                self.approval_detected_ts = self.last_activity_ts
                log.info("Detected Muse approval prompt during turn %s: %s", self.req_id, approval_label)
            statuses.append(("approval", approval_label))

        if not relevant:
            return statuses

        try:
            items = self.turn.feed(event)
        except ValueError as exc:
            log.warning("MuseTurn feed error: %s", exc)
            return statuses

        if items or event_name in ("agent.status", "task.status"):
            self.last_activity_ts = time.monotonic()

        for item in items:
            if isinstance(item, AgentStatus):
                code = item.activity_code or ""
                label = (item.activity_text or item.activity_code or "").strip()
                if label and label.lower() not in ("idle", "online"):
                    self.last_status_label = label[:80]
                    statuses.append((code, self.last_status_label))
            elif isinstance(item, (Reply, TaskFinished)):
                self.last_activity_ts = time.monotonic()

        return statuses


R1_COMMANDS: dict = {
    "r1.notify": {
        "description": "Show a notification card on the user's Rabbit R1 pocket screen and optionally speak it aloud.",
        "required": {
            "title": {"type": "string", "description": "Short 2-5 word card title"},
            "body": {"type": "string", "description": "Concise notification text for the 2.88-inch screen"},
        },
        "optional": {
            "speak": {"type": "boolean", "description": "Also read the notification aloud on the R1 speaker"},
            "emotion": {"type": "string", "description": "Edison 3D expression: neutral, happy, curious, surprised, empathetic, focused, warning, amused"},
        },
        "timeout_ms": 10000,
    },
    "r1.buzz": {
        "description": "Vibrate the Rabbit R1's tactile haptic motor to get the user's attention.",
        "optional": {
            "pattern": {"type": "string", "description": "Haptic effect: tick, click, double, or heavy (default: double)"},
        },
        "timeout_ms": 5000,
    },
    "r1.set_timer": {
        "description": "Set a native countdown timer or timed reminder on the Rabbit R1 hardware.",
        "required": {
            "label": {"type": "string", "description": "Short timer label"},
            "duration_seconds": {"type": "integer", "description": "Countdown length in seconds"},
        },
        "timeout_ms": 8000,
    },
    "vault.search": {
        "description": "Search the user's personal Rabbit R1 Markdown/SQLite Vault (memos, lists, vision receipts, daily digests).",
        "required": {
            "query": {"type": "string", "description": "Keywords or topic to search"},
        },
        "optional": {
            "limit": {"type": "integer", "description": "Max matching notes (1-10, default 5)"},
        },
        "timeout_ms": 10000,
    },
    "vault.append": {
        "description": "Append checklist items or lines to a list or note in the user's Rabbit R1 Markdown Vault.",
        "required": {
            "title": {"type": "string", "description": "List or note name, e.g. Groceries"},
            "items": {"type": "array", "description": "Array of strings to append"},
        },
        "optional": {
            "folder": {"type": "string", "description": "Folder: lists, memos, or memory (default: lists)"},
            "checklist": {"type": "boolean", "description": "Format as interactive checkboxes (default: true)"},
        },
        "timeout_ms": 10000,
    },
}


class MuseChatWorker:
    def __init__(self) -> None:
        self.session: LinkSession | None = None
        self.connected = asyncio.Event()
        self.active_turn: _ActiveTurnState | None = None
        self.turn_lock = asyncio.Lock()
        self.stop_event = asyncio.Event()

        # Thread-safe bidirectional RPC table for Muse -> Gateway command invocations
        self._rpc_lock = threading.Lock()
        self._rpc_waiters: dict[str, tuple[threading.Event, list]] = {}

        # State for unsolicited / post-timeout Muse replies on subscribe_chat
        self._seen_reply_ids: OrderedDict[str, None] = OrderedDict()
        self._proactive_buffers: OrderedDict[str, str] = OrderedDict()
        self._seen_approval_ids: set[str] = set()
        self._last_pending_ts = 0.0

    def _remember_reply_id(self, msg_id: str) -> None:
        if not msg_id:
            return
        self._seen_reply_ids[msg_id] = None
        self._seen_reply_ids.move_to_end(msg_id)
        while len(self._seen_reply_ids) > 256:
            self._seen_reply_ids.popitem(last=False)

    def _run_command_sync(self, name: str, params: dict, timeout_ms: int | None) -> dict:
        if name not in R1_COMMANDS:
            return {"ok": False, "error": {"code": "unknown_skill", "message": f"Unknown command: {name}"}}
        rpc_id = f"rpc_{uuid.uuid4().hex[:10]}"
        ev = threading.Event()
        box: list = []
        with self._rpc_lock:
            self._rpc_waiters[rpc_id] = (ev, box)
        emit({"event": "cmd_invoke", "rpc_id": rpc_id, "name": name, "params": params or {}})
        wait_s = max(2.0, min(25.0, (timeout_ms or 10000) / 1000.0))
        ok = ev.wait(timeout=wait_s)
        with self._rpc_lock:
            self._rpc_waiters.pop(rpc_id, None)
        if not ok or not box:
            return {"ok": False, "error": {"code": "timeout", "message": f"{name} timed out on R1 Gateway"}}
        return box[0]

    def _load_vm(self) -> tuple[str, str, str, str]:
        pairing = config.load_json(config.PAIRING_FILE, STATE_DIR)
        if not pairing:
            raise RuntimeError("not_paired")
        api_root = muse_api.api_root(pairing.get("api_url_v2", ""))
        access = pairing.get("access_token", "")
        vms, status = muse_api.fetch_vms_with_status(access, api_root)
        if not vms and pairing.get("refresh_token"):
            log.info("Refreshing Muse device token (status=%s)...", status)
            refreshed = muse_api.refresh_device_token(pairing["refresh_token"], api_root)
            if refreshed and refreshed.get("access_token"):
                pairing["access_token"] = refreshed["access_token"]
                if refreshed.get("refresh_token"):
                    pairing["refresh_token"] = refreshed["refresh_token"]
                pairing["access_token_saved_at"] = int(time.time())
                config.save_json(config.PAIRING_FILE, pairing, STATE_DIR)
                vms, status = muse_api.fetch_vms_with_status(pairing["access_token"], api_root)
        if not vms:
            raise RuntimeError(f"no_vm_available (HTTP {status})")
        vm = vms[0]
        vm_id = vm.get("vm_id") or vm.get("id") or ""
        vm_token = vm.get("auth_token") or vm.get("vm_auth_token") or vm.get("token") or ""
        noise_host = pairing.get("noise_host") or "hatch.metaaivm.com"
        return noise_host, vm_id, vm_token, pairing.get("username", "")

    async def connection_loop(self) -> None:
        backoff = 2.0
        while not self.stop_event.is_set():
            try:
                pairing = config.load_json(config.PAIRING_FILE, STATE_DIR)
                if not pairing:
                    emit({"event": "status", "connected": False, "paired": False})
                    await asyncio.sleep(3.0)
                    continue

                noise_host, vm_id, vm_token, _ = await asyncio.to_thread(self._load_vm)
                ident = identity.load_or_create(STATE_DIR)
                desc = DeviceDescription(
                    node_id=ident.node_id,
                    display_name="Rabbit R1",
                    version=__version__,
                    commands=R1_COMMANDS,
                )

                session = LinkSession(
                    noise_host=noise_host,
                    vm_id=vm_id,
                    vm_auth_token=vm_token,
                    device=desc,
                    run_command=self._run_command_sync,
                )
                self.session = session
                run_task = asyncio.create_task(session.run(self.stop_event))
                sub_task = asyncio.create_task(self._subscribe_loop(session))
                outcome = None

                try:
                    await session.wait_registered(timeout=25.0)
                    await asyncio.sleep(0.6)
                    backoff = 2.0
                    self.connected.set()
                    emit({
                        "event": "status",
                        "connected": True,
                        "paired": True,
                        "muse_name": session.muse_name or "Muse",
                        "skills": sorted(R1_COMMANDS.keys()),
                    })
                    outcome = await run_task
                    log.warning("Muse session ended: %s", outcome)
                finally:
                    self.connected.clear()
                    self.session = None
                    sub_task.cancel()
                    try:
                        await sub_task
                    except BaseException:
                        pass
                    emit({"event": "status", "connected": False, "paired": True})
                    if outcome == Outcome.UNPAIRED:
                        await asyncio.sleep(10.0)
            except Exception as exc:
                log.warning("Muse reconnect error: %s", exc)
                emit({"event": "status", "connected": False, "error": str(exc)})
            await asyncio.sleep(backoff)
            backoff = min(backoff * 1.6, 20.0)

    async def _subscribe_loop(self, session: LinkSession) -> None:
        await session.wait_registered(timeout=25.0)
        while not self.stop_event.is_set():
            try:
                async for ev in session.subscribe_chat():
                    state = self.active_turn
                    if state is not None:
                        for code, label in state.take(ev):
                            emit({
                                "event": "turn_status",
                                "id": state.req_id,
                                "code": code,
                                "label": label,
                            })
                    else:
                        self._maybe_emit_proactive(session, ev)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                log.warning("subscribe_chat error: %s", exc)
                await asyncio.sleep(1.5)

    def _maybe_emit_proactive(self, session: LinkSession, ev: object) -> None:
        """Forward unsolicited / post-timeout completed assistant replies to R1."""
        if not isinstance(ev, dict) or ev.get("type") != "event":
            return
        payload = ev.get("payload")
        if not isinstance(payload, dict):
            return

        event_name = str(ev.get("event") or "")
        if event_name == "message.user" or payload.get("role") == "user":
            return

        if event_name not in ("delta.message_start", "delta.text_append", "delta.message_done", "message.assistant"):
            if event_name and event_name not in _KNOWN_CHAT_EVENTS:
                log.info("Muse idle chat event: event=%s keys=%s", event_name, sorted(payload.keys()))
            # Track pre-existing approvals from snapshots so stale ones don't re-trigger later turns.
            if event_name == "approvals.snapshot" and isinstance(payload.get("pending_approvals"), list):
                new_items = []
                for item in payload["pending_approvals"]:
                    aid = _extract_approval_item_id(item)
                    if aid not in self._seen_approval_ids:
                        self._seen_approval_ids.add(aid)
                        new_items.append((aid, _extract_approval_item_label(item)))
                if new_items and (time.monotonic() - self._last_pending_ts < PENDING_FOLLOWUP_SPEAK_WINDOW_S):
                    muse_name = session.muse_name or "Muse"
                    for aid, label in new_items:
                        emit({
                            "event": "proactive",
                            "id": f"ap_{aid}",
                            "muse_name": muse_name,
                            "reply": f"{muse_name} needs your approval in the Muse app: {label}",
                            "speak": True,
                        })
                return
            # Forward late approval events if a previous R1 request is still pending.
            approval_label = _looks_like_approval(event_name, payload, self._seen_approval_ids)
            if approval_label and (time.monotonic() - self._last_pending_ts < PENDING_FOLLOWUP_SPEAK_WINDOW_S):
                ap_id = str(payload.get("id") or payload.get("approval_id") or payload.get("message_id") or f"ap_{hash(approval_label)}")
                if ap_id not in self._seen_reply_ids:
                    self._remember_reply_id(ap_id)
                    self._seen_approval_ids.add(ap_id)
                    muse_name = session.muse_name or "Muse"
                    emit({
                        "event": "proactive",
                        "id": ap_id,
                        "muse_name": muse_name,
                        "reply": f"{muse_name} needs your approval in the Muse app: {approval_label}",
                        "speak": True,
                    })
            return

        msg_id = payload.get("message_id") or ev.get("message_id") or payload.get("id")
        if not isinstance(msg_id, str) or not msg_id:
            return
        if msg_id in self._seen_reply_ids:
            return

        if event_name == "delta.message_start":
            self._proactive_buffers.setdefault(msg_id, "")
            while len(self._proactive_buffers) > 32:
                self._proactive_buffers.popitem(last=False)
            return

        if event_name == "delta.text_append":
            delta = payload.get("text")
            if isinstance(delta, str) and delta:
                buf = self._proactive_buffers.get(msg_id, "") + delta
                self._proactive_buffers[msg_id] = buf[:16384]
                self._proactive_buffers.move_to_end(msg_id)
                while len(self._proactive_buffers) > 32:
                    self._proactive_buffers.popitem(last=False)
            return

        if event_name == "message.assistant" and payload.get("display_text_ready") is False:
            return

        # delta.message_done or ready message.assistant
        completed = _extract_completed_text(payload, msg_id)
        buffered = self._proactive_buffers.pop(msg_id, "")
        text = (completed if completed is not None and completed.strip() else buffered).strip()
        if not text:
            return

        self._remember_reply_id(msg_id)
        is_pending_followup = (time.monotonic() - self._last_pending_ts) < PENDING_FOLLOWUP_SPEAK_WINDOW_S
        log.info("Forwarding proactive Muse message id=%s len=%d speak=%s", msg_id, len(text), is_pending_followup)
        emit({
            "event": "proactive",
            "id": msg_id,
            "muse_name": session.muse_name or "Muse",
            "reply": text[:2400],
            "speak": is_pending_followup,
        })

    async def handle_request(self, req: dict) -> None:
        req_id = str(req.get("id") or "")
        text = (req.get("text") or "").strip()
        jpeg_b64 = req.get("jpeg_b64") or ""

        async with self.turn_lock:
            delivered = False
            state: _ActiveTurnState | None = None
            session: LinkSession | None = None
            try:
                await asyncio.wait_for(self.connected.wait(), timeout=12.0)
                session = self.session
                if session is None:
                    raise RuntimeError("Muse not connected")

                if not session.chat_subscribed.is_set():
                    try:
                        await asyncio.wait_for(session.chat_subscribed.wait(), timeout=5.0)
                    except asyncio.TimeoutError:
                        pass

                state = _ActiveTurnState(req_id, known_approval_ids=self._seen_approval_ids)
                self.active_turn = state

                try:
                    if jpeg_b64:
                        img_bytes = base64.b64decode(jpeg_b64)
                        resp = await session.send_image(
                            img_bytes,
                            "image/jpeg",
                            message=text or "What is in this photo? Answer concisely for voice.",
                            output_modality="text",
                        )
                    else:
                        resp = await session.send_chat(
                            text or "Hello",
                            output_modality="text",
                            device="mcu-wearable",
                        )
                except asyncio.TimeoutError as exc:
                    # Request may already have reached Muse; mark delivered conservatively.
                    delivered = True
                    raise RuntimeError("Muse did not acknowledge the message in time") from exc

                if isinstance(resp, dict) and resp.get("ok") is False:
                    raise RuntimeError(f"Muse rejected chat request (HTTP {resp.get('status')})")

                delivered = True
                for code, label in state.acknowledge(acknowledgement(resp)):
                    emit({"event": "turn_status", "id": req_id, "code": code, "label": label})

                started = time.monotonic()
                while True:
                    now = time.monotonic()
                    if state.cancelled:
                        break
                    reply_now = _reply_text(state.turn)
                    if state.turn.settled(now) or (reply_now and state.turn.complete(now)):
                        break
                    if (
                        state.awaiting_approval
                        and not reply_now
                        and (now - state.approval_detected_ts) >= APPROVAL_GRACE_S
                    ):
                        break

                    actively_working = state.turn.busy or (now - state.last_activity_ts < ACTIVITY_EXTEND_WINDOW_S)
                    deadline = started + (MAX_TURN_TIMEOUT_S if actively_working else BASE_TURN_TIMEOUT_S)
                    remaining = deadline - now
                    if remaining <= 0:
                        break

                    state.changed.clear()
                    try:
                        await asyncio.wait_for(state.changed.wait(), timeout=min(remaining, 0.25))
                    except asyncio.TimeoutError:
                        pass

                muse_name = (session.muse_name if session else None) or "Muse"
                reply = _reply_text(state.turn)

                for mid, r in state.turn.replies.items():
                    if r.done and r.text.strip():
                        self._remember_reply_id(mid)
                    elif r.text:
                        self._proactive_buffers[mid] = r.text
                self._seen_approval_ids.update(state.known_approval_ids)

                if state.cancelled:
                    self._last_pending_ts = time.monotonic()
                    emit({
                        "id": req_id,
                        "ok": False,
                        "delivered": True,
                        "cancelled": True,
                        "error": "cancelled",
                    })
                    return

                turn_finished_with_reply = bool(reply) and (
                    state.turn.complete(time.monotonic()) or not state.turn.busy
                )
                if turn_finished_with_reply:
                    emit({
                        "id": req_id,
                        "ok": True,
                        "delivered": True,
                        "pending": False,
                        "reply": reply,
                        "muse_name": muse_name,
                    })
                else:
                    # Muse acknowledged the request, and is still running or awaiting iPhone approval.
                    # Never report this as a pre-delivery error so Gateway won't fall back to Gemini.
                    self._last_pending_ts = time.monotonic()
                    reason = "awaiting_approval" if state.awaiting_approval else "still_working"
                    log.info(
                        "Muse turn %s pending after %.1fs (reason=%s, busy=%s, status=%r)",
                        req_id,
                        time.monotonic() - started,
                        reason,
                        state.turn.busy,
                        state.last_status_label,
                    )
                    emit({
                        "id": req_id,
                        "ok": True,
                        "delivered": True,
                        "pending": True,
                        "reason": reason,
                        "reply": reply,
                        "last_status": state.last_status_label,
                        "muse_name": muse_name,
                    })
            except Exception as exc:
                emit({
                    "id": req_id,
                    "ok": False,
                    "delivered": delivered,
                    "error": str(exc),
                })
            finally:
                self.active_turn = None

    async def stdin_loop(self) -> None:
        loop = asyncio.get_running_loop()
        reader = asyncio.StreamReader()
        proto = asyncio.StreamReaderProtocol(reader)
        await loop.connect_read_pipe(lambda: proto, sys.stdin)

        while not self.stop_event.is_set():
            line_b = await reader.readline()
            if not line_b:
                self.stop_event.set()
                break
            line = line_b.decode("utf-8", errors="ignore").strip()
            if not line:
                continue
            try:
                req = json.loads(line)
            except Exception:
                continue
            cmd = req.get("cmd")
            if cmd == "cmd_result":
                rpc_id = str(req.get("rpc_id") or "")
                res = req.get("result") or {"ok": False, "error": {"code": "failed", "message": "empty"}}
                with self._rpc_lock:
                    waiter = self._rpc_waiters.get(rpc_id)
                    if waiter:
                        ev, box = waiter
                        box.append(res)
                        ev.set()
            elif cmd == "cancel":
                cancel_id = str(req.get("id") or "")
                state = self.active_turn
                if state is not None and (not cancel_id or state.req_id == cancel_id):
                    state.cancelled = True
                    state.changed.set()
            elif cmd == "reload":
                if self.session:
                    self.stop_event.set()
                    break
            elif req.get("id"):
                asyncio.create_task(self.handle_request(req))

    async def run(self) -> None:
        tls.client_context()
        await asyncio.gather(self.connection_loop(), self.stdin_loop())


if __name__ == "__main__":
    asyncio.run(MuseChatWorker().run())
