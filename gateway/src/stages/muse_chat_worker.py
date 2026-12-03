#!/usr/bin/env python3
"""Persistent Meta Muse Noise/WebSocket chat + bidirectional R1 skills worker.

Reads NDJSON on stdin:
  {"id":"req1","text":"...","jpeg_b64":"...","mode":"ask"}
  {"cmd":"cmd_result","rpc_id":"rpc1","result":{"ok":true,"payload":{...}}}
  {"cmd":"reload"}

Emits NDJSON on stdout:
  {"event":"status","connected":true,"muse_name":"Edison"}
  {"event":"cmd_invoke","rpc_id":"rpc1","name":"r1.buzz","params":{"pattern":"double"}}
  {"event":"proactive","muse_name":"Edison","reply":"..."}
  {"id":"req1","ok":true,"reply":"...","muse_name":"Edison"}
"""

from __future__ import annotations

import asyncio
import base64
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
from musegadget.muse_turn import MuseTurn, Reply, TaskFinished

logging.basicConfig(level=logging.INFO, stream=sys.stderr, format="[muse-chat] %(message)s")
log = logging.getLogger("muse-chat")

_emit_lock = threading.Lock()


def emit(obj: dict) -> None:
    line = json.dumps(obj, separators=(",", ":")) + "\n"
    with _emit_lock:
        sys.stdout.write(line)
        sys.stdout.flush()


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
        self.active_turn: MuseTurn | None = None
        self.turn_done = asyncio.Event()
        self.latest_reply = ""
        self.turn_lock = asyncio.Lock()
        self.stop_event = asyncio.Event()

        # Thread-safe bidirectional RPC table for Muse -> Gateway command invocations
        self._rpc_lock = threading.Lock()
        self._rpc_waiters: dict[str, tuple[threading.Event, list]] = {}

        # Deduplication for proactive incoming Muse messages
        self._seen_proactive_ids: set[str] = set()
        self._last_turn_end_ts = 0.0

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
                    turn = self.active_turn
                    if turn is not None:
                        for item in turn.feed(ev):
                            self._handle_turn_item(item)
                    else:
                        self._maybe_emit_proactive(session, ev)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                log.warning("subscribe_chat error: %s", exc)
                await asyncio.sleep(1.5)

    def _maybe_emit_proactive(self, session: LinkSession, ev: object) -> None:
        """Forward unsolicited completed assistant replies (e.g. scheduled reminders) to R1."""
        if time.monotonic() - self._last_turn_end_ts < 2.5:
            return
        if not isinstance(ev, dict):
            return
        # Handle common chat subscription event shapes defensively
        msg = ev.get("message") if isinstance(ev.get("message"), dict) else ev
        role = str(msg.get("role") or msg.get("sender") or "").lower()
        status = str(ev.get("status") or msg.get("status") or "").lower()
        is_final = bool(ev.get("done") or msg.get("done") or status in ("completed", "complete", "final", "done"))
        if role not in ("assistant", "muse", "agent") or not is_final:
            return
        text = str(msg.get("text") or msg.get("content") or "").strip()
        if not text:
            return
        msg_id = str(msg.get("id") or msg.get("message_id") or hash(text[:120]))
        if msg_id in self._seen_proactive_ids:
            return
        self._seen_proactive_ids.add(msg_id)
        if len(self._seen_proactive_ids) > 200:
            self._seen_proactive_ids.clear()
        emit({
            "event": "proactive",
            "id": msg_id,
            "muse_name": session.muse_name or "Muse",
            "reply": text[:1200],
        })

    def _handle_turn_item(self, item) -> None:
        if isinstance(item, Reply):
            if item.text:
                self.latest_reply = item.text
            if item.done and self.latest_reply:
                self.turn_done.set()
        elif isinstance(item, TaskFinished):
            self.turn_done.set()

    async def handle_request(self, req: dict) -> None:
        req_id = req.get("id", "")
        text = (req.get("text") or "").strip()
        jpeg_b64 = req.get("jpeg_b64") or ""

        async with self.turn_lock:
            try:
                await asyncio.wait_for(self.connected.wait(), timeout=12.0)
                session = self.session
                if session is None:
                    raise RuntimeError("Muse not connected")

                turn = MuseTurn()
                self.active_turn = turn
                self.latest_reply = ""
                self.turn_done.clear()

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

                for item in turn.acknowledge(acknowledgement(resp)):
                    self._handle_turn_item(item)

                if not self.turn_done.is_set():
                    try:
                        await asyncio.wait_for(self.turn_done.wait(), timeout=45.0)
                    except asyncio.TimeoutError:
                        pass

                reply = self.latest_reply.strip()
                if not reply:
                    raise RuntimeError("Muse did not return a reply before timeout")

                emit({
                    "id": req_id,
                    "ok": True,
                    "reply": reply,
                    "muse_name": session.muse_name or "Muse",
                })
            except Exception as exc:
                emit({"id": req_id, "ok": False, "error": str(exc)})
            finally:
                self.active_turn = None
                self._last_turn_end_ts = time.monotonic()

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
            if req.get("cmd") == "cmd_result":
                rpc_id = str(req.get("rpc_id") or "")
                res = req.get("result") or {"ok": False, "error": {"code": "failed", "message": "empty"}}
                with self._rpc_lock:
                    waiter = self._rpc_waiters.get(rpc_id)
                    if waiter:
                        ev, box = waiter
                        box.append(res)
                        ev.set()
            elif req.get("cmd") == "reload":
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
