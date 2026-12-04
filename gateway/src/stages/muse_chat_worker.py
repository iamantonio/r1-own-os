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
import hashlib
import json
import logging
import os
import re
import sys
import threading
import time
from urllib.parse import quote
import uuid
from pathlib import Path

STATE_DIR = Path(os.environ.get("MUSEGADGET_STATE_DIR", "/opt/r1-gateway/muse-state"))
os.environ["MUSEGADGET_STATE_DIR"] = str(STATE_DIR)

from musegadget import __version__, commands as dropin_commands, config, error_report, identity, muse_api, server_hosts, tls
from musegadget.link_client import DeviceDescription, HttpStream, HttpStreamError, LinkSession, Outcome, acknowledgement
from musegadget.muse_turn import AgentStatus, MuseTurn, ReplayScope, Reply, TaskFinished, transcript_text
from musegadget.noise import Header

logging.basicConfig(level=logging.INFO, stream=sys.stderr, format="[muse-chat] %(message)s")
log = logging.getLogger("muse-chat")

_emit_lock = threading.Lock()

BASE_TURN_TIMEOUT_S = float(os.environ.get("MUSE_TURN_TIMEOUT_S", "60"))
MAX_TURN_TIMEOUT_S = float(os.environ.get("MUSE_TURN_MAX_TIMEOUT_S", "90"))
ACTIVITY_EXTEND_WINDOW_S = 25.0
APPROVAL_GRACE_S = 3.0
PENDING_FOLLOWUP_SPEAK_WINDOW_S = 15 * 60.0
# After an approval is announced with its details, other events about the same
# gate within this window don't announce it again.
APPROVAL_ANNOUNCE_DEDUP_S = 120.0
TOKEN_REFRESH_AGE_S = 3 * 3600

R1_MODEL_ID = "rabbit-r1"
R1_MODEL_NAME = "Rabbit R1"
R1_DEVICE_GUIDE = """# Rabbit R1 Personal AI Gadget

A pocket-sized Rabbit R1 running a custom open-source Android 13 OS, connected to Muse through a 24/7 Tailscale Gateway and optional Mac Bridge.

## Hardware & Interface
- **Display**: 2.88-inch 480x640 touchscreen with dark instrument UI, expressive 3D avatar (or synced personal Muse avatar), interactive option pickers, and full-screen image viewer.
- **Controls**: Tactile scroll wheel (switches modes/cards/options) + physical side push-to-talk (PTT) button.
- **Camera**: Motorized rotating camera (180 deg rear, 0 deg front, 90 deg physically parked for privacy). Remote capture requires explicit on-device user confirmation.
- **Audio & Haptics**: Built-in speaker, microphone, and tactile vibration motor.

## How to Use Commands
- `device.health`: Check R1 battery %, charging state, Wi-Fi signal, screen state, and Mac Bridge online status.
- `r1.notify` / `r1.speak` / `r1.buzz` / `r1.set_emotion` / `r1.set_volume`: Push concise alerts, speak aloud, trigger haptics, update avatar expression, or adjust speaker volume.
- `display.show_image`: Show an image file stored on the Muse VM (`path`, fetched via `/fs/raw/<path>`) full-screen on the R1 display for `duration_ms`.
- `r1.camera_capture`: Ask the owner on-screen to confirm taking a photo (`rear` or `front`) and upload the JPEG to the Muse VM.
- `r1.location`: Where the R1 (and so the owner) is right now: place name plus ~1 km coordinates from its GPS, else nearby Wi-Fi/cell towers. Use it for "where am I / where is the device", weather, local time and nearby places. Location sharing is on: call it rather than saying you can't see the location, even if an earlier try failed. `precision: "precise"` (street level) works only if the owner allows it and asks them on the R1 each time; pass a short `reason`.
- `r1.set_timer` / `r1.cancel_timer`: Create or cancel native hardware countdown timers.
- `vault.search` / `vault.read` / `vault.save` / `vault.append` / `vault.daily_digest` / `vault.profile_remember`: Read and write the owner's personal Markdown/SQLite Vault.
- `agents.dispatch` / `agents.status` / `agents.list`: Delegate or inspect local coding/CLI agent jobs on the owner's Mac Bridge (PIN-confirmed on the R1).

## Limits
- Keep spoken replies concise, plain-text, and scannable for a 2.88-inch screen unless details are requested.
- When the R1 is asleep or offline, `r1.notify` queues alerts for wake-up delivery.
""".strip()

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


def _approval_text(value: object, muse_name: str) -> str:
    if not isinstance(value, str):
        return ""
    return " ".join(value.replace("{assistant}", muse_name).split())


def _approval_amount(item: dict) -> str:
    """The amount on a purchase approval, as "$3.25" for dollars."""
    display = item.get("display") if isinstance(item.get("display"), dict) else {}
    pre = display.get("purchase_preapproval") if isinstance(display.get("purchase_preapproval"), dict) else {}
    max_total = pre.get("max_total") if isinstance(pre.get("max_total"), dict) else {}
    amount = max_total.get("value") if isinstance(max_total.get("value"), str) else ""
    if not amount:
        payload = item.get("payload") if isinstance(item.get("payload"), dict) else {}
        checkout = payload.get("browser_checkout_payload")
        if isinstance(checkout, dict) and isinstance(checkout.get("amount"), str):
            amount = checkout["amount"]
    amount = amount.strip()
    if amount.upper().startswith("USD "):
        amount = "$" + amount[4:].strip()
    return amount[:24]


def _approval_details(item: object, muse_name: str, now_ms: int | None = None) -> dict | None:
    """What a pending Muse approval is for, in words the R1 can show and say.

    The R1 can't answer these (only the Muse phone app can), but knowing what
    one is for tells the owner whether to reach for the phone.
    """
    if not isinstance(item, dict):
        return None
    display = item.get("display") if isinstance(item.get("display"), dict) else {}
    payload = item.get("payload") if isinstance(item.get("payload"), dict) else {}
    intent = ""
    for sub in payload.values():
        if isinstance(sub, dict) and isinstance(sub.get("intent"), str):
            intent = sub["intent"]
            break
    what = ""
    for candidate in (display.get("short_explanation"), intent, display.get("purpose_summary"),
                      display.get("rich_explanation")):
        what = _approval_text(candidate, muse_name)
        if what:
            break
    title = ""
    for candidate in (display.get("card_title"), display.get("summary_title"), display.get("reason")):
        title = _approval_text(candidate, muse_name)
        if title:
            break
    if not what and not title:
        return None
    kind = str(item.get("approval_type") or "")
    is_purchase = "purchase" in kind or "checkout" in kind
    amount = _approval_amount(item) if is_purchase else ""
    minutes = None
    expires = item.get("request_expires_at_ms")
    if isinstance(expires, (int, float)) and not isinstance(expires, bool):
        now_ms = int(time.time() * 1000) if now_ms is None else now_ms
        minutes = max(0, int((expires - now_ms) // 60000))

    title = (title or what)[:120]
    what = what[:300]
    when = ""
    if minutes is not None:
        when = "in under a minute" if minutes < 1 else f"in {minutes} minute{'s' if minutes != 1 else ''}"
    amount_text = ""
    if amount:
        amount_text = f"Up to {amount}" if display.get("purchase_preapproval") else f"Total {amount}"
    spoken = f"{muse_name} needs your approval in the Muse app on your phone"
    spoken = (f"{spoken}: {what}" if what else spoken).rstrip(".") + "."
    if amount_text:
        spoken += f" {amount_text}."
    if when:
        spoken += f" The request expires {when}."
    lines = [what] if what else []
    if amount_text:
        lines.append(amount_text)
    if when:
        lines.append(f"Expires {when}")
    lines.append("Approve or deny it in the Muse app on your phone.")
    return {"title": title, "spoken": spoken, "card": "\n".join(lines), "amount": amount,
            "expires_in_min": minutes, "is_purchase": is_purchase}


def _first_new_approval(payload: dict, known_ids: set[str]) -> dict | None:
    pending = payload.get("pending_approvals")
    if not isinstance(pending, list):
        return None
    for item in pending:
        if _extract_approval_item_id(item) not in known_ids:
            return item if isinstance(item, dict) else None
    return None


# The gadget protocol documents no way to answer one of the Muse's own approvals,
# and until now only an event's key names were logged. Logging whole approval
# events (secrets removed) shows whether an item carries an id and an answer the
# R1 could send back.
_REDACT_KEY_TOKENS = (
    "token", "secret", "password", "passwd", "cookie", "credential",
    "authorization", "api_key", "apikey", "private_key", "signature",
    # Checkout approvals list the user's saved cards.
    "payment_id", "payment_option", "payment_selection", "payment_method_label", "last4", "card_brand",
    "icon_url", "screenshot",
)
_OPAQUE_VALUE = re.compile(r"^[A-Za-z0-9_\-.=+/]{64,}$")
_APPROVAL_LOG_MAX_STR = 400
_APPROVAL_LOG_MAX_TOTAL = 6000
_APPROVAL_LOG_MAX_DUMPS = 10
_approval_dumps_logged: set[str] = set()


def _redact_for_log(value: object, depth: int = 0) -> object:
    if depth > 8:
        return "<nested too deep>"
    if isinstance(value, dict):
        return {
            str(k): "<redacted>" if any(t in str(k).lower() for t in _REDACT_KEY_TOKENS) else _redact_for_log(v, depth + 1)
            for k, v in value.items()
        }
    if isinstance(value, list):
        items = [_redact_for_log(v, depth + 1) for v in value[:20]]
        if len(value) > 20:
            items.append(f"<{len(value) - 20} more>")
        return items
    if isinstance(value, str):
        if _OPAQUE_VALUE.match(value):
            return f"<redacted opaque {len(value)} chars>"
        if len(value) > _APPROVAL_LOG_MAX_STR:
            return value[:_APPROVAL_LOG_MAX_STR] + f"<{len(value) - _APPROVAL_LOG_MAX_STR} more chars>"
    return value


def _log_approval_event(where: str, event_name: str, payload: dict) -> None:
    """Log a whole approval event once per distinct set of approvals and their statuses."""
    lists = [payload.get(k) for k in ("pending_approvals", "recent_approvals")]
    if any(isinstance(v, list) for v in lists):
        if not any(v for v in lists if isinstance(v, list)):
            return  # Snapshots arrive often and are usually empty.
    elif "approval" not in event_name.lower():
        return
    parts = []
    for v in lists:
        for item in v if isinstance(v, list) else ():
            status = item.get("status") if isinstance(item, dict) else None
            parts.append(f"{_extract_approval_item_id(item)}:{status}")
    fingerprint = event_name + "|" + ("|".join(sorted(parts)) or json.dumps(sorted(payload.keys())))
    if fingerprint in _approval_dumps_logged or len(_approval_dumps_logged) >= _APPROVAL_LOG_MAX_DUMPS:
        return
    _approval_dumps_logged.add(fingerprint)
    text = json.dumps(_redact_for_log(payload), sort_keys=True, default=str)
    if len(text) > _APPROVAL_LOG_MAX_TOTAL:
        text = text[:_APPROVAL_LOG_MAX_TOTAL] + f"<{len(text) - _APPROVAL_LOG_MAX_TOTAL} more chars>"
    log.info("Muse approval event (%s): event=%s payload=%s", where, event_name, text)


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


def _extract_option_widget(payload: dict, fallback_question: str = "") -> dict | None:
    """Parse Muse's `kind: "option"` interactive reply picker widget (reply-option-selection.md)."""
    widgets = payload.get("widgets")
    if isinstance(widgets, str):
        try:
            widgets = json.loads(widgets)
        except Exception:
            return None
    if not isinstance(widgets, list):
        return None
    for w in widgets:
        if not isinstance(w, dict):
            continue
        if str(w.get("kind") or "").lower() != "option":
            continue
        data = w.get("data")
        if isinstance(data, str):
            try:
                data = json.loads(data)
            except Exception:
                continue
        if not isinstance(data, dict):
            continue
        raw_opts = data.get("options")
        if not isinstance(raw_opts, list) or not raw_opts:
            continue
        options = [
            str(o).strip()
            for o in raw_opts[:8]
            if isinstance(o, str) and 0 < len(o.strip().encode("utf-8")) <= 191
        ]
        if not options:
            continue
        state = w.get("state")
        if isinstance(state, str):
            try:
                state = json.loads(state)
            except Exception:
                state = {}
        if isinstance(state, dict) and state.get("selectedText"):
            # Already answered on another client
            continue
        widget_id = str(w.get("id") or w.get("widget_id") or "")
        if not widget_id:
            continue
        title = str(w.get("title") or data.get("title") or data.get("question") or "").strip()
        question = title or fallback_question.strip() or "Choose an option"
        version = w.get("version") or w.get("state_version") or 0
        return {
            "widget_id": widget_id,
            "question": question[:300],
            "options": options,
            "state_version": int(version) if isinstance(version, int) else 0,
        }
    return None


class _ActiveTurnState:
    """Tracks one in-flight R1 -> Muse request on the shared chat subscription."""

    def __init__(
        self,
        req_id: str,
        known_approval_ids: set[str] | None = None,
        output_modality: str = "text",
        session_id: str | None = None,
        owns_chat: bool = False,
        replay_scope: ReplayScope | None = None,
    ) -> None:
        self.req_id = req_id
        self.turn = MuseTurn(session_id=session_id, owns_chat=owns_chat, replay_scope=replay_scope)
        self.changed = asyncio.Event()
        self.cancelled = False
        self.output_modality = output_modality
        self.user_ids: set[str] | None = None
        self.after_note = False
        self.last_seq = 0
        self.last_row_seq = 0
        self.held: list[dict] = []
        self.last_activity_ts = time.monotonic()
        self.last_status_label = ""
        self.awaiting_approval = False
        self.approval_detected_ts = 0.0
        self.approval_item: dict | None = None
        self.known_approval_ids: set[str] = set(known_approval_ids or ())
        self._emitted_streamed: dict[str, int] = {}
        self.pending_deltas: list[tuple[str, str, str]] = []
        self.tts_message_ids: list[str] = []
        self._tts_seen: set[str] = set()
        self.pending_widgets: list[dict] = []
        self._seen_widget_ids: set[str] = set()

    def drain_deltas(self) -> list[tuple[str, str, str]]:
        out, self.pending_deltas = self.pending_deltas, []
        return out

    def drain_tts_ids(self) -> list[str]:
        out, self.tts_message_ids = self.tts_message_ids, []
        return out

    def drain_widgets(self) -> list[dict]:
        out, self.pending_widgets = self.pending_widgets, []
        return out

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
        _log_approval_event("turn", event_name, payload)

        approval_label = _looks_like_approval(event_name, payload, self.known_approval_ids)
        if approval_label and (relevant or not parent):
            if self.approval_item is None:
                self.approval_item = _first_new_approval(payload, self.known_approval_ids)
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
            elif isinstance(item, Reply):
                self.last_activity_ts = time.monotonic()
                prev_len = self._emitted_streamed.get(item.message_id, 0)
                if len(item.streamed) > prev_len:
                    chunk = item.streamed[prev_len:]
                    self._emitted_streamed[item.message_id] = len(item.streamed)
                    self.pending_deltas.append((item.message_id, chunk, _reply_text(self.turn)))
                if self.output_modality == "voice" and item.message_id and item.message_id not in self._tts_seen:
                    if item.done or item.streamed:
                        self._tts_seen.add(item.message_id)
                        self.tts_message_ids.append(item.message_id)
            elif isinstance(item, TaskFinished):
                self.last_activity_ts = time.monotonic()

        if event_name in ("delta.message_done", "message.assistant"):
            opt_w = _extract_option_widget(payload, fallback_question=_reply_text(self.turn))
            if opt_w and opt_w["widget_id"] not in self._seen_widget_ids:
                self._seen_widget_ids.add(opt_w["widget_id"])
                opt_w["message_id"] = message_id or ""
                self.pending_widgets.append(opt_w)

        return statuses


R1_COMMANDS: dict = {
    "device.health": {
        "description": "Report Rabbit R1 hardware telemetry (battery %, charging, Wi-Fi RSSI, temperature, screen state, volume) and Gateway/Mac Bridge status.",
        "required": {},
        "optional": {},
        "timeout_ms": 8000,
    },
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
    "r1.speak": {
        "description": "Speak a short plain-text announcement immediately on the Rabbit R1 speaker.",
        "required": {
            "text": {"type": "string", "description": "Plain text to speak aloud (concise, max 600 chars)"},
        },
        "optional": {
            "emotion": {"type": "string", "description": "Optional avatar expression"},
        },
        "timeout_ms": 15000,
    },
    "r1.buzz": {
        "description": "Vibrate the Rabbit R1's tactile haptic motor to get the user's attention.",
        "optional": {
            "pattern": {"type": "string", "description": "Haptic effect: tick, click, double, or heavy (default: double)"},
        },
        "timeout_ms": 5000,
    },
    "r1.set_emotion": {
        "description": "Update the Rabbit R1 avatar's expression immediately.",
        "required": {
            "emotion": {"type": "string", "description": "neutral, happy, curious, surprised, empathetic, focused, warning, or amused"},
        },
        "timeout_ms": 5000,
    },
    "r1.set_volume": {
        "description": "Set the Rabbit R1 speaker volume level (0 to 100 percent).",
        "required": {
            "percent": {"type": "integer", "description": "Speaker volume percentage (0-100)"},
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
    "r1.cancel_timer": {
        "description": "Cancel an active countdown timer on the Rabbit R1 (or all timers if id is omitted).",
        "optional": {
            "id": {"type": "string", "description": "Optional timer ID to cancel; omit to cancel all"},
        },
        "timeout_ms": 5000,
    },
    "display.show_image": {
        "description": "Display an image stored on the Muse VM full-screen on the Rabbit R1's 480x640 screen.",
        "required": {
            "path": {"type": "string", "description": "Relative path on the Muse VM filesystem (read via /fs/raw/<path>)"},
        },
        "optional": {
            "duration_ms": {"type": "integer", "description": "How long to display in ms (1000-60000, default 12000)"},
            "caption": {"type": "string", "description": "Optional short caption overlay"},
        },
        "timeout_ms": 20000,
    },
    "r1.camera_capture": {
        "description": "Ask the user on the Rabbit R1 screen to confirm taking a photo with the motorized camera and upload the JPEG to the Muse VM.",
        "optional": {
            "facing": {"type": "string", "description": "rear (180 deg, default) or front (0 deg)"},
            "upload_path": {"type": "string", "description": "Destination relative path on the Muse VM (default: r1-captures/capture-<ts>.jpg)"},
            "reason": {"type": "string", "description": "Short explanation shown on the R1 confirmation prompt"},
        },
        "timeout_ms": 45000,
    },
    "r1.location": {
        "description": "Where the owner's Rabbit R1 is now: place name and ~1 km coordinates (GPS, else Wi-Fi/cell). Use for where am I, where is the device, weather, local time, nearby places. Sharing is on: call this before saying you can't locate them. precise asks the owner on the R1.",
        "optional": {
            "precision": {"type": "string", "description": "city (default) or precise"},
            "reason": {"type": "string", "description": "Why you need the exact location; shown on the R1 confirmation prompt for precise requests"},
        },
        "timeout_ms": 60000,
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
    "vault.read": {
        "description": "Read the full contents of a specific note from the user's Rabbit R1 Vault by id or title.",
        "required": {
            "id_or_title": {"type": "string", "description": "Note ID or title"},
        },
        "timeout_ms": 10000,
    },
    "vault.save": {
        "description": "Create a new Markdown note in the user's Rabbit R1 Vault.",
        "required": {
            "title": {"type": "string", "description": "Note title"},
            "body": {"type": "string", "description": "Markdown body"},
        },
        "optional": {
            "folder": {"type": "string", "description": "Folder: memos, lists, memory, or vision (default: memos)"},
            "tags": {"type": "array", "description": "Optional array of string tags"},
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
    "vault.daily_digest": {
        "description": "Generate or retrieve the Obsidian Daily Digest summarizing captures for a date (default today).",
        "optional": {
            "date": {"type": "string", "description": "Optional YYYY-MM-DD date"},
        },
        "timeout_ms": 20000,
    },
    "vault.profile_remember": {
        "description": "Persist an enduring personal fact or preference into the owner's Rabbit R1 long-term profile memory.",
        "required": {
            "fact": {"type": "string", "description": "Concise fact to remember"},
        },
        "timeout_ms": 8000,
    },
    "agents.dispatch": {
        "description": "Queue a coding, research, or local CLI/MCP agent job on the owner's Mac Bridge (requires PIN confirmation on R1).",
        "required": {
            "prompt": {"type": "string", "description": "Task prompt for the local Mac agent"},
        },
        "optional": {
            "worker": {"type": "string", "description": "Worker name (default: default)"},
            "workspace": {"type": "string", "description": "Target local workspace name"},
        },
        "timeout_ms": 45000,
    },
    "agents.status": {
        "description": "Check status and recent summary of a Mac Bridge agent job by job_id.",
        "required": {
            "job_id": {"type": "string", "description": "Job ID returned by agents.dispatch"},
        },
        "timeout_ms": 8000,
    },
    "agents.list": {
        "description": "List recent Mac Bridge agent jobs and whether the Mac Bridge is currently online.",
        "optional": {
            "limit": {"type": "integer", "description": "Max jobs to return (1-15, default 5)"},
        },
        "timeout_ms": 8000,
    },
}


class MuseChatWorker:
    def __init__(self) -> None:
        self.session: LinkSession | None = None
        self.loop: asyncio.AbstractEventLoop | None = None
        self.current_vm_id: str = ""
        self.current_node_id: str = ""
        self.connected = asyncio.Event()
        self.active_turn: _ActiveTurnState | None = None
        self.turn_lock = asyncio.Lock()
        self.stop_event = asyncio.Event()

        # Optional side-chat target (None = main chat) + replay scopes per owned chat
        self.active_session_id: str | None = None
        self._replay_scopes: dict[str, ReplayScope] = {}
        self._sub_restart_event = asyncio.Event()

        # Optional drop-in commands from MUSEGADGET_COMMANDS_DIR
        self._drop_in_specs: dict[str, dict] = {}
        self._drop_ins: dict[str, object] = {}
        self._load_drop_in_commands()

        # Thread-safe bidirectional RPC table for Muse -> Gateway command invocations
        self._rpc_lock = threading.Lock()
        self._rpc_waiters: dict[str, tuple[threading.Event, list]] = {}

        # State for unsolicited / post-timeout Muse replies on subscribe_chat
        self._seen_reply_ids: OrderedDict[str, None] = OrderedDict()
        self._proactive_buffers: OrderedDict[str, str] = OrderedDict()
        self._seen_approval_ids: set[str] = set()
        self._last_approval_push_ts = 0.0
        self._seen_widget_ids: set[str] = set()
        self._last_pending_ts = 0.0

    def _load_drop_in_commands(self) -> None:
        cmd_dir = os.environ.get("MUSEGADGET_COMMANDS_DIR", "").strip()
        if not cmd_dir:
            return
        p = Path(cmd_dir)
        if not p.is_dir():
            return
        try:
            loaded = dropin_commands.load_directory(p)
            for item in loaded:
                if item.name in R1_COMMANDS or item.name == "device.guide":
                    continue
                self._drop_ins[item.name] = item
                self._drop_in_specs[item.name] = item.spec()
            if self._drop_in_specs:
                log.info("Loaded drop-in Muse commands: %s", ", ".join(sorted(self._drop_in_specs)))
        except Exception as exc:
            log.warning("Drop-in command load skipped: %s", exc)

    def _all_command_specs(self) -> dict:
        return {**R1_COMMANDS, **self._drop_in_specs}

    def _remember_reply_id(self, msg_id: str) -> None:
        if not msg_id:
            return
        self._seen_reply_ids[msg_id] = None
        self._seen_reply_ids.move_to_end(msg_id)
        while len(self._seen_reply_ids) > 256:
            self._seen_reply_ids.popitem(last=False)

    def _run_coro_sync(self, coro, timeout: float = 25.0):
        loop = self.loop
        if loop is None:
            raise RuntimeError("event loop not running")
        fut = asyncio.run_coroutine_threadsafe(coro, loop)
        return fut.result(timeout=timeout)

    async def vm_fs_read_bytes(self, rel_path: str, max_bytes: int = 2 * 1024 * 1024) -> bytes:
        """Read a file from the paired Muse VM via GET /fs/raw/<path> using bounded Range chunks."""
        session = self.session
        if session is None:
            raise RuntimeError("Muse not connected")
        clean = rel_path.lstrip("/")
        encoded = quote(clean, safe="/-_.~")
        path_url = f"/fs/raw/{encoded}"
        out = bytearray()
        offset = 0
        chunk_size = 64 * 1024
        while offset < max_bytes:
            end = min(offset + chunk_size - 1, max_bytes - 1)
            async with session.stream_http(
                "GET",
                path_url,
                headers=[Header("Range", f"bytes={offset}-{end}")],
                max_buffer_bytes=chunk_size + 4096,
            ) as stream:
                if stream.status not in (200, 206):
                    raise HttpStreamError(stream.status, path_url)
                part = bytearray()
                async for b in stream:
                    part.extend(b)
                if not part:
                    break
                out.extend(part)
                if stream.status == 200 or len(part) < (end - offset + 1):
                    break
                offset += len(part)
        return bytes(out)

    async def vm_fs_upload(
        self,
        rel_path: str,
        data: bytes,
        *,
        overwrite: bool = True,
        create_parent: bool = True,
        content_type: str = "application/octet-stream",
    ) -> dict:
        """Upload a file to the paired Muse VM via POST /fs/upload (multipart/form-data)."""
        session = self.session
        if session is None:
            raise RuntimeError("Muse not connected")
        clean = rel_path.lstrip("/")
        filename = Path(clean).name or "upload.bin"
        boundary = f"----r1muse{uuid.uuid4().hex}"
        crlf = b"\r\n"
        parts = [
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"path\"\r\n\r\n{clean}\r\n".encode("utf-8"),
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"overwrite\"\r\n\r\n{'true' if overwrite else 'false'}\r\n".encode("utf-8"),
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"create_parent\"\r\n\r\n{'true' if create_parent else 'false'}\r\n".encode("utf-8"),
            (
                f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
                f"Content-Type: {content_type}\r\n\r\n"
            ).encode("utf-8")
            + data
            + crlf,
            f"--{boundary}--\r\n".encode("utf-8"),
        ]
        body = b"".join(parts)
        return await session.request(
            "POST",
            "/fs/upload",
            body,
            headers=[Header("Content-Type", f"multipart/form-data; boundary={boundary}")],
            timeout=30.0,
        )

    def _run_command_sync(self, name: str, params: dict, timeout_ms: int | None) -> dict:
        specs = self._all_command_specs()
        if name not in specs:
            return {"ok": False, "error": {"code": "unknown_skill", "message": f"Unknown command: {name}"}}
        params = dict(params or {})

        # Pre-fetch VM image for display.show_image into local media cache so R1 can render over HTTPS/WS
        if name == "display.show_image":
            vm_path = str(params.get("path") or "").strip()
            if not vm_path:
                return {"ok": False, "error": {"code": "invalid_params", "message": "path is required"}}
            try:
                img_bytes = self._run_coro_sync(self.vm_fs_read_bytes(vm_path), timeout=18.0)
                if not img_bytes:
                    return {"ok": False, "error": {"code": "failed", "message": "Empty image from VM"}}
                media_dir = STATE_DIR / "media"
                media_dir.mkdir(parents=True, exist_ok=True)
                ext = Path(vm_path).suffix.lower()
                if ext not in (".jpg", ".jpeg", ".png", ".webp", ".gif"):
                    ext = ".jpg"
                media_id = f"img_{uuid.uuid4().hex[:10]}{ext}"
                (media_dir / media_id).write_bytes(img_bytes)
                params["_cached_media_id"] = media_id
                params["_bytes"] = len(img_bytes)
            except Exception as exc:
                return {"ok": False, "error": {"code": "failed", "message": f"Could not fetch VM image: {exc}"}}

        rpc_id = f"rpc_{uuid.uuid4().hex[:10]}"
        ev = threading.Event()
        box: list = []
        with self._rpc_lock:
            self._rpc_waiters[rpc_id] = (ev, box)
        emit({"event": "cmd_invoke", "rpc_id": rpc_id, "name": name, "params": params})
        wait_s = max(2.0, min(55.0, (timeout_ms or 15000) / 1000.0))
        ok = ev.wait(timeout=wait_s)
        with self._rpc_lock:
            self._rpc_waiters.pop(rpc_id, None)
        if not ok or not box:
            return {"ok": False, "error": {"code": "timeout", "message": f"{name} timed out on R1 Gateway"}}

        res = box[0]
        # Post-upload captured camera JPEG to Muse VM if Gateway returned _upload_jpeg_b64
        if name == "r1.camera_capture" and isinstance(res, dict) and res.get("ok"):
            payload = res.get("payload")
            if isinstance(payload, dict) and isinstance(payload.get("_upload_jpeg_b64"), str):
                jpeg_b64 = payload.pop("_upload_jpeg_b64")
                dest_path = str(
                    params.get("upload_path")
                    or f"r1-captures/r1-{int(time.time())}.jpg"
                ).lstrip("/")
                try:
                    jpeg_bytes = base64.b64decode(jpeg_b64)
                    up_resp = self._run_coro_sync(
                        self.vm_fs_upload(dest_path, jpeg_bytes, content_type="image/jpeg"),
                        timeout=25.0,
                    )
                    if not up_resp.get("ok"):
                        return {
                            "ok": False,
                            "error": {
                                "code": "failed",
                                "message": f"VM upload failed (HTTP {up_resp.get('status')})",
                            },
                        }
                    payload["vm_path"] = dest_path
                    payload["bytes"] = len(jpeg_bytes)
                except Exception as exc:
                    return {"ok": False, "error": {"code": "failed", "message": f"VM upload error: {exc}"}}
        return res

    def _read_sdk_token(self) -> str | None:
        try:
            return config.sdk_token(STATE_DIR)
        except ValueError as exc:
            log.warning("Invalid SDK token: %s", exc)
            return None

    def _refresh_pairing_tokens(self, pairing: dict, ident: identity.Identity, api_root: str) -> dict | None:
        refresh_tok = pairing.get("refresh_token")
        if not isinstance(refresh_tok, str) or not refresh_tok:
            return None
        sdk_tok = self._read_sdk_token()
        tokens, refresh_status = muse_api.refresh_device_token(
            refresh_tok,
            ident.node_id,
            api_root,
            sdk_token=sdk_tok,
        )
        if refresh_status == 401:
            log.warning("Muse device token refresh rejected (HTTP 401); clearing pairing")
            config.delete_json(config.PAIRING_FILE, STATE_DIR)
            emit({"event": "unpaired", "reason": "token_refresh_rejected"})
            return None
        if not isinstance(tokens, dict) or not tokens.get("access_token"):
            log.warning("Muse device token refresh failed (HTTP %s)", refresh_status)
            return None
        updated = dict(pairing)
        updated["access_token"] = tokens["access_token"]
        if tokens.get("refresh_token"):
            updated["refresh_token"] = tokens["refresh_token"]
        updated["access_token_saved_at"] = int(time.time())
        config.save_json(config.PAIRING_FILE, updated, STATE_DIR)
        log.info("Rotated Muse device access token")
        return updated

    def _load_vm(self) -> tuple[str, str, str, str, identity.Identity]:
        pairing = config.load_json(config.PAIRING_FILE, STATE_DIR)
        if not pairing:
            raise RuntimeError("not_paired")
        problem = config.pairing_problem(pairing)
        if problem is not None:
            raise RuntimeError(problem)

        ident = identity.load_or_create(STATE_DIR).for_pairing(pairing)
        api_root = muse_api.api_root(pairing.get("api_url_v2", ""))

        # Proactive 3-hour device token rotation (tokens expire after ~4h).
        saved_at = pairing.get("access_token_saved_at")
        if not isinstance(saved_at, (int, float)) or (time.time() - float(saved_at)) >= TOKEN_REFRESH_AGE_S:
            refreshed = self._refresh_pairing_tokens(pairing, ident, api_root)
            if refreshed is not None:
                pairing = refreshed
            elif not config.load_json(config.PAIRING_FILE, STATE_DIR):
                raise RuntimeError("unpaired")

        access = pairing.get("access_token", "")
        vms, status = muse_api.fetch_vms_with_status(access, api_root)
        if status == 401 or (not vms and pairing.get("refresh_token")):
            log.info("Refreshing Muse device token after fetch_vms (status=%s)...", status)
            refreshed = self._refresh_pairing_tokens(pairing, ident, api_root)
            if refreshed is not None:
                pairing = refreshed
                vms, status = muse_api.fetch_vms_with_status(pairing["access_token"], api_root)
            elif not config.load_json(config.PAIRING_FILE, STATE_DIR):
                raise RuntimeError("unpaired")
        if not vms:
            raise RuntimeError(f"no_vm_available (HTTP {status})")
        vm = next((v for v in vms if v.get("is_default")), vms[0])
        vm_id = vm.get("vm_id") or vm.get("id") or vm.get("vm_name") or ""
        vm_token = vm.get("vm_auth_token") or vm.get("auth_token") or vm.get("token") or ""
        noise_host = server_hosts.noise_host(pairing.get("noise_host"))
        return noise_host, vm_id, vm_token, pairing.get("username", ""), ident

    async def _send_pending_error_report(self, session: LinkSession) -> None:
        msg = error_report.pending_message(STATE_DIR)
        if not msg:
            return
        try:
            await session.send(msg)
            error_report.mark_sent(STATE_DIR)
            log.info("Reported previous worker crash to Muse")
        except Exception as exc:
            log.warning("Could not send link.error_report: %s", type(exc).__name__)

    async def _token_rotation_loop(self) -> None:
        """Rotate device tokens proactively every ~3h even during long-lived sessions."""
        while not self.stop_event.is_set():
            await asyncio.sleep(1800.0)
            try:
                pairing = config.load_json(config.PAIRING_FILE, STATE_DIR)
                if not pairing:
                    continue
                saved_at = pairing.get("access_token_saved_at")
                if not isinstance(saved_at, (int, float)) or (time.time() - float(saved_at)) >= TOKEN_REFRESH_AGE_S:
                    ident = identity.load_or_create(STATE_DIR).for_pairing(pairing)
                    api_root = muse_api.api_root(pairing.get("api_url_v2", ""))
                    await asyncio.to_thread(self._refresh_pairing_tokens, pairing, ident, api_root)
            except Exception as exc:
                log.warning("Background token rotation check failed: %s", exc)

    async def connection_loop(self) -> None:
        backoff = 2.0
        while not self.stop_event.is_set():
            try:
                pairing = config.load_json(config.PAIRING_FILE, STATE_DIR)
                if not pairing:
                    emit({"event": "status", "connected": False, "paired": False})
                    await asyncio.sleep(3.0)
                    continue

                noise_host, vm_id, vm_token, _, ident = await asyncio.to_thread(self._load_vm)
                self.current_vm_id = vm_id
                self.current_node_id = ident.node_id
                all_cmds = self._all_command_specs()
                desc = DeviceDescription(
                    node_id=ident.node_id,
                    display_name="Rabbit R1",
                    version=__version__,
                    commands=all_cmds,
                    model_id=R1_MODEL_ID,
                    model_name=R1_MODEL_NAME,
                    guide=R1_DEVICE_GUIDE,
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
                    await self._send_pending_error_report(session)
                    await asyncio.sleep(0.6)
                    backoff = 2.0
                    self.connected.set()
                    emit({
                        "event": "status",
                        "connected": True,
                        "paired": True,
                        "muse_name": session.muse_name or "Muse",
                        "skills": sorted([*all_cmds.keys(), "device.guide"]),
                    })
                    asyncio.create_task(self.sync_avatar(force=False))
                    outcome = await run_task
                    log.warning("Muse session ended: %s", outcome)
                    if outcome == Outcome.UNPAIRED:
                        config.delete_json(config.PAIRING_FILE, STATE_DIR)
                        emit({"event": "unpaired", "reason": "link_unpaired"})
                finally:
                    self.connected.clear()
                    self.session = None
                    sub_task.cancel()
                    try:
                        await sub_task
                    except BaseException:
                        pass
                    still_paired = bool(config.load_json(config.PAIRING_FILE, STATE_DIR))
                    emit({"event": "status", "connected": False, "paired": still_paired})
                    if outcome == Outcome.UNPAIRED:
                        await asyncio.sleep(5.0)
            except Exception as exc:
                log.warning("Muse reconnect error: %s", exc)
                still_paired = bool(config.load_json(config.PAIRING_FILE, STATE_DIR))
                emit({"event": "status", "connected": False, "paired": still_paired, "error": str(exc)})
            await asyncio.sleep(backoff)
            backoff = min(backoff * 1.6, 20.0)

    def _emit_turn_updates(self, state: _ActiveTurnState, statuses: list[tuple[str, str]], session: LinkSession) -> None:
        for code, label in statuses:
            emit({
                "event": "turn_status",
                "id": state.req_id,
                "code": code,
                "label": label,
            })
        for mid, delta, full_text in state.drain_deltas():
            emit({
                "event": "turn_delta",
                "id": state.req_id,
                "message_id": mid,
                "delta": delta,
                "text": full_text,
            })
        for w in state.drain_widgets():
            self._seen_widget_ids.add(w["widget_id"])
            emit({
                "event": "option_widget",
                "prompt_id": f"opt_{uuid.uuid4().hex[:8]}",
                "message_id": w.get("message_id", ""),
                "widget_id": w["widget_id"],
                "question": w["question"],
                "options": w["options"],
                "state_version": w.get("state_version", 0),
            })
        for mid in state.drain_tts_ids():
            asyncio.create_task(self._stream_native_tts(session, state, mid))

    async def sync_avatar(self, *, force: bool = False) -> None:
        """Fetch paired Muse canonical still image via Gadget API GET /api/gadget/identity (avatar-sources.md)."""
        session = self.session
        if session is None:
            return
        avatar_dir = STATE_DIR / "avatar"
        avatar_dir.mkdir(parents=True, exist_ok=True)
        meta_file = avatar_dir / "meta.json"
        still_file = avatar_dir / "still.webp"
        prev_meta: dict = {}
        try:
            if meta_file.exists():
                prev_meta = json.loads(meta_file.read_text(encoding="utf-8"))
        except Exception:
            prev_meta = {}

        try:
            reply = await session.request(
                "GET",
                "/api/gadget/identity",
                headers=session._http_headers(),
                service="gadget",
                timeout=15.0,
            )
        except Exception as exc:
            log.warning("Avatar identity fetch error: %s", exc)
            return
        if not reply.get("ok") or not isinstance(reply.get("response"), dict):
            log.warning("Avatar identity returned HTTP %s", reply.get("status"))
            return
        result = reply["response"].get("result")
        if not isinstance(result, dict):
            return
        avatar = result.get("avatar")
        if not isinstance(avatar, dict):
            return
        img_obj = avatar.get("image")
        raw_url = ""
        if isinstance(img_obj, dict):
            raw_url = str(img_obj.get("light") or img_obj.get("dark") or "").strip()
        elif isinstance(img_obj, str):
            raw_url = img_obj.strip()
        if not raw_url.startswith("/api/gadget/identity/avatar?"):
            return

        # Prefer WebP still rendition covering 480x640 (512 px) when advertised
        renditions = avatar.get("still_renditions")
        raw_sizes = None
        raw_formats = None
        if isinstance(renditions, dict):
            raw_sizes = renditions.get("sizes")
            raw_formats = renditions.get("formats")
        elif isinstance(renditions, list):
            raw_sizes = renditions
        fetch_url = raw_url
        if isinstance(raw_sizes, list):
            sizes = sorted(int(s) for s in raw_sizes if isinstance(s, int) and s > 0)
            chosen = next((s for s in sizes if s >= 480), sizes[-1] if sizes else 0)
            fmt = "webp" if (not isinstance(raw_formats, list) or "webp" in raw_formats) else str(raw_formats[0])
            if chosen:
                sep = "&" if "?" in raw_url else "?"
                fetch_url = f"{raw_url}{sep}size={chosen}&format={fmt}"

        updated_ms = result.get("updated_ms")
        same_binding = (
            prev_meta.get("vm_id") == self.current_vm_id
            and prev_meta.get("node_id") == self.current_node_id
            and prev_meta.get("fetch_url") == fetch_url
        )
        if not force and same_binding and updated_ms and prev_meta.get("updated_ms") == updated_ms and still_file.exists():
            emit({
                "event": "avatar_updated",
                "etag": str(prev_meta.get("etag") or updated_ms),
                "has_pixel": (avatar_dir / "pixel.mspix").exists(),
                "bg_hex": prev_meta.get("bg_hex") or "",
            })
            return

        req_headers = []
        if same_binding and isinstance(prev_meta.get("etag"), str) and prev_meta["etag"]:
            req_headers.append(Header("If-None-Match", prev_meta["etag"]))

        # Fetch binary WebP over Noise `service="gadget"` stream (handle 304 and 202 Retry-After)
        img_bytes = b""
        new_etag = str(prev_meta.get("etag") or updated_ms or "")
        for _attempt in range(3):
            stream = HttpStream(2 * 1024 * 1024)
            sid = None
            try:
                def _enc_avatar():
                    nonlocal sid
                    e = session._transport.encrypt_http_request(
                        "GET", fetch_url, b"", service="gadget", headers=session._http_headers(req_headers)
                    )
                    sid = e.stream_id
                    session._streams[sid] = stream
                    return e

                await session._send_complete(_enc_avatar)
                await asyncio.wait_for(stream.ready, 20.0)
                if stream.status == 304 and still_file.exists():
                    prev_meta["updated_ms"] = updated_ms
                    meta_file.write_text(json.dumps(prev_meta), encoding="utf-8")
                    emit({
                        "event": "avatar_updated",
                        "etag": new_etag,
                        "has_pixel": (avatar_dir / "pixel.mspix").exists(),
                        "bg_hex": prev_meta.get("bg_hex") or "",
                    })
                    return
                if stream.status == 202:
                    await asyncio.sleep(3.0)
                    continue
                if not (200 <= (stream.status or 0) < 300):
                    log.warning("Avatar image fetch returned HTTP %s", stream.status)
                    break
                buf = bytearray()
                async for chunk in stream:
                    buf.extend(chunk)
                img_bytes = bytes(buf)
                for h in getattr(stream, "headers", ()) or ():
                    hk = str(getattr(h, "key", None) or getattr(h, "name", "") or "").lower()
                    if hk == "etag":
                        new_etag = str(getattr(h, "value", "") or new_etag).strip('"')
                break
            except Exception as exc:
                log.warning("Avatar image stream error: %s", exc)
                break
            finally:
                if sid is not None:
                    session._streams.pop(sid, None)
                stream.close()

        if not img_bytes:
            return

        still_file.write_bytes(img_bytes)
        etag_final = new_etag or hashlib.sha256(img_bytes).hexdigest()[:16]
        meta = {
            "vm_id": self.current_vm_id,
            "node_id": self.current_node_id,
            "fetch_url": fetch_url,
            "updated_ms": updated_ms,
            "etag": etag_final,
            "bytes": len(img_bytes),
            "synced_at": int(time.time()),
            "bg_hex": "",
        }
        meta_file.write_text(json.dumps(meta), encoding="utf-8")
        log.info("Synced personal Muse avatar (%d bytes, etag=%s)", len(img_bytes), etag_final)
        emit({
            "event": "avatar_updated",
            "etag": etag_final,
            "has_pixel": (avatar_dir / "pixel.mspix").exists(),
            "bg_hex": meta["bg_hex"],
        })

    async def _avatar_sync_loop(self) -> None:
        while not self.stop_event.is_set():
            await asyncio.sleep(900.0)  # every 15 minutes
            if self.connected.is_set() and self.active_turn is None:
                try:
                    await self.sync_avatar(force=False)
                except Exception as exc:
                    log.debug("Periodic avatar sync skipped: %s", exc)

    async def fetch_chat_history(self, limit: int = 6) -> None:
        session = self.session
        if session is None:
            return
        limit = max(1, min(20, int(limit or 6)))
        try:
            reply = await session.request("GET", f"/chat/history?limit={limit}", timeout=15.0)
        except Exception as exc:
            log.warning("GET /chat/history failed: %s", exc)
            return
        if not reply.get("ok") or not isinstance(reply.get("response"), dict):
            return
        raw = reply["response"]
        items = raw.get("messages") or (raw.get("result", {}).get("messages") if isinstance(raw.get("result"), dict) else None)
        if not isinstance(items, list):
            return
        out = []
        for m in items[-limit:]:
            if not isinstance(m, dict):
                continue
            mid = str(m.get("id") or m.get("message_id") or "")
            role = str(m.get("role") or "assistant")
            txt = _extract_completed_text(m, mid) or ""
            if txt.strip():
                out.append({
                    "id": mid,
                    "role": role,
                    "text": txt.strip()[:1200],
                    "created_at": str(m.get("created_at") or ""),
                })
        if out:
            emit({"event": "chat_history", "messages": out})

    async def handle_option_select(self, req: dict) -> None:
        session = self.session
        if session is None:
            return
        widget_id = str(req.get("widget_id") or "")
        message_id = str(req.get("message_id") or "")
        option_index = int(req.get("option_index") or 0)
        option_text = str(req.get("option_text") or "").strip()
        state_version = int(req.get("state_version") or 0)
        if not option_text:
            return
        body: dict = {
            "message": option_text,
            "output_modality": "text",
            "device_id": self.current_node_id,
            "metadata": {
                "message_origin": {
                    "kind": "options_widget",
                    "widget_id": widget_id,
                    "message_id": message_id,
                    "option_index": option_index,
                    "interaction_id": str(uuid.uuid4()),
                }
            },
        }
        if self.active_session_id:
            body["session_id"] = self.active_session_id
        try:
            await session.request(
                "POST",
                "/chat/stream",
                json.dumps(body).encode("utf-8"),
                headers=[Header("Content-Type", "application/json")],
                timeout=20.0,
            )
            if widget_id:
                state_body = {
                    "widget_id": widget_id,
                    "base_version": state_version,
                    "mutation_id": str(uuid.uuid4()),
                    "state": {"selectedText": option_text},
                }
                # Best-effort cross-client widget state persistence (403 tolerated per reply-option-selection.md)
                await session.request(
                    "POST",
                    "/widgets/state",
                    json.dumps(state_body).encode("utf-8"),
                    headers=[Header("Content-Type", "application/json")],
                    timeout=10.0,
                )
        except Exception as exc:
            log.warning("option_select failed: %s", exc)

    async def set_side_chat(self, session_id: str | None) -> None:
        clean = (session_id or "").strip() or None
        if clean and self.session is not None:
            try:
                await self.session.open_side_chat(clean)
            except Exception as exc:
                log.warning("open_side_chat(%s) failed: %s", clean, exc)
        self.active_session_id = clean
        if clean and clean not in self._replay_scopes:
            self._replay_scopes[clean] = ReplayScope()
        self._sub_restart_event.set()
        emit({"event": "side_chat_changed", "session_id": clean})

    async def _stream_native_tts(self, session: LinkSession, state: _ActiveTurnState, message_id: str) -> None:
        """Stream Muse's native MP3 TTS for a voice-modality assistant reply."""
        sent_any = False
        try:
            async for mp3_chunk in session.stream_tts(message_id):
                if state.cancelled:
                    break
                if mp3_chunk:
                    sent_any = True
                    emit({
                        "event": "tts_mp3_chunk",
                        "id": state.req_id,
                        "message_id": message_id,
                        "b64": base64.b64encode(mp3_chunk).decode("ascii"),
                        "final": False,
                    })
        except HttpStreamError as exc:
            log.warning("Muse native stream_tts HTTP %d for %s", exc.status, message_id)
        except Exception as exc:
            log.warning("Muse native stream_tts failed for %s: %s", message_id, exc)
        finally:
            emit({
                "event": "tts_mp3_chunk",
                "id": state.req_id,
                "message_id": message_id,
                "b64": "",
                "final": True,
                "ok": sent_any,
            })

    async def _subscribe_loop(self, session: LinkSession) -> None:
        await session.wait_registered(timeout=25.0)
        while not self.stop_event.is_set():
            self._sub_restart_event.clear()
            target_sid = self.active_session_id
            try:
                async for ev in session.subscribe_chat(session_id=target_sid):
                    if self._sub_restart_event.is_set():
                        break
                    state = self.active_turn
                    if state is not None:
                        statuses = state.take(ev)
                        self._emit_turn_updates(state, statuses, session)
                    else:
                        if target_sid and target_sid in self._replay_scopes:
                            self._replay_scopes[target_sid].observe_idle(ev, target_sid)
                        self._maybe_emit_proactive(session, ev)
            except asyncio.CancelledError:
                raise
            except HttpStreamError as exc:
                if target_sid and exc.status == 404:
                    # Side chat doesn't exist until the first message is sent to it
                    await asyncio.sleep(1.0)
                else:
                    log.warning("subscribe_chat HTTP %d", exc.status)
                    await asyncio.sleep(1.5)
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
            _log_approval_event("idle", event_name, payload)
            # Track pre-existing approvals from snapshots so stale ones don't re-trigger later turns.
            if event_name == "approvals.snapshot" and isinstance(payload.get("pending_approvals"), list):
                new_items = []
                for item in payload["pending_approvals"]:
                    aid = _extract_approval_item_id(item)
                    if aid not in self._seen_approval_ids:
                        self._seen_approval_ids.add(aid)
                        new_items.append((aid, item))
                if new_items and (time.monotonic() - self._last_pending_ts < PENDING_FOLLOWUP_SPEAK_WINDOW_S):
                    muse_name = session.muse_name or "Muse"
                    for aid, item in new_items:
                        details = _approval_details(item, muse_name)
                        label = _extract_approval_item_label(item)
                        msg = {
                            "event": "proactive",
                            "id": f"ap_{aid}",
                            "muse_name": muse_name,
                            "reply": details["card"] if details else f"{muse_name} needs your approval in the Muse app: {label}",
                            "speak": True,
                        }
                        if details:
                            msg["title"] = f"{muse_name} · Approval Needed"
                            msg["spoken"] = details["spoken"]
                        emit(msg)
                    self._last_approval_push_ts = time.monotonic()
                return
            # Forward late approval events if a previous R1 request is still pending.
            approval_label = _looks_like_approval(event_name, payload, self._seen_approval_ids)
            recently_announced = time.monotonic() - self._last_approval_push_ts < APPROVAL_ANNOUNCE_DEDUP_S
            if (approval_label and not recently_announced
                    and time.monotonic() - self._last_pending_ts < PENDING_FOLLOWUP_SPEAK_WINDOW_S):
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

        opt_w = _extract_option_widget(payload, fallback_question=text)
        if opt_w and opt_w["widget_id"] not in self._seen_widget_ids:
            self._seen_widget_ids.add(opt_w["widget_id"])
            emit({
                "event": "option_widget",
                "prompt_id": f"opt_{uuid.uuid4().hex[:8]}",
                "message_id": msg_id,
                "widget_id": opt_w["widget_id"],
                "question": opt_w["question"],
                "options": opt_w["options"],
                "state_version": opt_w.get("state_version", 0),
            })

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
        wav_b64 = req.get("wav_b64") or ""
        output_modality = "voice" if req.get("output_modality") == "voice" else "text"
        req_sid = (req.get("session_id") or "").strip() or self.active_session_id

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

                scope = self._replay_scopes.get(req_sid) if req_sid else None
                state = _ActiveTurnState(
                    req_id,
                    known_approval_ids=self._seen_approval_ids,
                    output_modality=output_modality,
                    session_id=req_sid,
                    owns_chat=bool(req_sid),
                    replay_scope=scope,
                )
                self.active_turn = state

                try:
                    if jpeg_b64:
                        img_bytes = base64.b64decode(jpeg_b64)
                        resp = await session.send_image(
                            img_bytes,
                            "image/jpeg",
                            session_id=req_sid,
                            message=text or "What is in this photo? Answer concisely for voice.",
                            output_modality=output_modality,
                        )
                    elif wav_b64:
                        wav_bytes = base64.b64decode(wav_b64)
                        resp = await session.send_voice(
                            wav_bytes,
                            session_id=req_sid,
                            message=text,
                            output_modality=output_modality,
                            device="mcu-wearable",
                        )
                    else:
                        resp = await session.send_chat(
                            text or "Hello",
                            session_id=req_sid,
                            output_modality=output_modality,
                            device="mcu-wearable",
                        )
                except asyncio.TimeoutError as exc:
                    # Request may already have reached Muse; mark delivered conservatively.
                    delivered = True
                    raise RuntimeError("Muse did not acknowledge the message in time") from exc

                if isinstance(resp, dict) and resp.get("ok") is False:
                    raise RuntimeError(f"Muse rejected chat request (HTTP {resp.get('status')})")

                delivered = True
                statuses = state.acknowledge(acknowledgement(resp))
                self._emit_turn_updates(state, statuses, session)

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
                    result = {
                        "id": req_id,
                        "ok": True,
                        "delivered": True,
                        "pending": True,
                        "reason": reason,
                        "reply": reply,
                        "last_status": state.last_status_label,
                        "muse_name": muse_name,
                    }
                    details = _approval_details(state.approval_item, muse_name) if state.awaiting_approval else None
                    if details:
                        result["approval"] = details
                        self._last_approval_push_ts = time.monotonic()
                    emit(result)
            except Exception as exc:
                emit({
                    "id": req_id,
                    "ok": False,
                    "delivered": delivered,
                    "error": str(exc),
                })
            finally:
                if self.active_turn is not None:
                    # Approvals this turn already reported mustn't be announced again when idle.
                    self._seen_approval_ids |= self.active_turn.known_approval_ids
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
            elif cmd == "option_select":
                asyncio.create_task(self.handle_option_select(req))
            elif cmd == "side_chat":
                asyncio.create_task(self.set_side_chat(req.get("session_id")))
            elif cmd == "chat_history":
                asyncio.create_task(self.fetch_chat_history(int(req.get("limit") or 6)))
            elif cmd == "avatar_sync":
                asyncio.create_task(self.sync_avatar(force=bool(req.get("force", True))))
            elif cmd == "reload":
                if self.session:
                    self.stop_event.set()
                    break
            elif req.get("id"):
                asyncio.create_task(self.handle_request(req))

    async def run(self) -> None:
        self.loop = asyncio.get_running_loop()
        tls.client_context()
        await asyncio.gather(
            self.connection_loop(),
            self.stdin_loop(),
            self._token_rotation_loop(),
            self._avatar_sync_loop(),
        )


def main() -> None:
    with error_report.watch_run(__version__, STATE_DIR):
        asyncio.run(MuseChatWorker().run())


if __name__ == "__main__":
    main()
