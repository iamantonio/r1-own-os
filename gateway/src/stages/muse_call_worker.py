#!/usr/bin/env python3
"""
Persistent-free, on-demand Muse Realtime VoiceCall & VideoCall worker for Rabbit R1.

Runs a dedicated voice-only Noise LinkSession (`register_device=False`, `app_id="hatch-web"`)
so active voice/video calls NEVER displace the main `muse_chat_worker.py` `link.register` session.

Protocol (JSONL on stdin -> stdout):
  stdin commands:
    {"cmd":"start","mode":"voice"|"video","full_duplex":false,"thread_id":"..."}
    {"cmd":"audio","pcm_b64":"..."}     (24 kHz mono PCM16LE, up to 1920 bytes / 40 ms)
    {"cmd":"barge_in"}
    {"cmd":"hold","held":true|false}
    {"cmd":"request_keyframe"}
    {"cmd":"hangup"}

  stdout events:
    {"event":"call_state","state":"connecting"|"active"|"working"|"ended"|"error","mode":"...","reason":"...","error":"..."}
    {"event":"audio_down","pcm_b64":"..."}
    {"event":"video_unit","h264_b64":"...","width":0,"height":0}
    {"event":"caption","response_id":"...","delta":"...","text":"...","final":false}
    {"event":"playback_flushed"}
"""

from __future__ import annotations

import asyncio
import base64
import json
import os
import sys
import time
from pathlib import Path
from typing import Any

from musegadget import __version__, config, identity, muse_api, server_hosts
from musegadget.link_client import DeviceDescription, LinkSession
from musegadget.voice_call import (
    FRAME_BYTES,
    TRANSPORT_READY_TIMEOUT_S,
    AudioChunk,
    PlaybackFlushed,
    ResponseDone,
    ResponseStarted,
    TranscriptDelta,
    TranscriptDone,
    VoiceCall,
    Working,
)

STATE_DIR = Path(os.environ.get("MUSEGADGET_STATE_DIR", "/opt/r1-gateway/muse-state"))
SDK_TOKEN_FILE = "sdk_token.json"
TOKEN_REFRESH_AGE_S = 3 * 3600


def emit(obj: dict[str, Any]) -> None:
    sys.stdout.write(json.dumps(obj, separators=(",", ":")) + "\n")
    sys.stdout.flush()


def log(msg: str) -> None:
    sys.stderr.write(f"[muse-call] {msg}\n")
    sys.stderr.flush()


class _QueueAudioSource:
    """Async iterator yielding 24 kHz mono PCM16LE frames (<= 1920 bytes) pushed from Node."""

    def __init__(self) -> None:
        self._queue: asyncio.Queue[bytes | None] = asyncio.Queue(maxsize=120)
        self._closed = False
        self._buf = bytearray()

    def push(self, pcm: bytes) -> None:
        if self._closed or not pcm:
            return
        self._buf.extend(pcm)
        while len(self._buf) >= FRAME_BYTES:
            chunk = bytes(self._buf[:FRAME_BYTES])
            del self._buf[:FRAME_BYTES]
            if self._queue.full():
                try:
                    self._queue.get_nowait()
                except asyncio.QueueEmpty:
                    pass
            try:
                self._queue.put_nowait(chunk)
            except asyncio.QueueFull:
                pass

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        if self._buf:
            rem = bytes(self._buf)
            self._buf.clear()
            if len(rem) % 2 == 1:
                rem = rem[:-1]
            if rem:
                try:
                    self._queue.put_nowait(rem[:FRAME_BYTES])
                except asyncio.QueueFull:
                    pass
        try:
            self._queue.put_nowait(None)
        except asyncio.QueueFull:
            pass

    def __aiter__(self):
        return self

    async def __anext__(self) -> bytes:
        item = await self._queue.get()
        if item is None:
            raise StopAsyncIteration
        return item


class _StdoutAudioOutput:
    """Nonblocking VoiceCall/VideoCall speaker adapter emitting 24 kHz PCM16LE to Node."""

    def write(self, pcm: bytes) -> None:
        if pcm:
            emit({"event": "audio_down", "pcm_b64": base64.b64encode(pcm).decode("ascii")})

    def flush(self) -> None:
        emit({"event": "playback_flushed"})


class _StdoutVideoOutput:
    """Nonblocking VideoCall H.264 Annex-B adapter emitting access units to Node."""

    def __init__(self) -> None:
        self.needs_keyframe = False
        self._width = 0
        self._height = 0

    def write_unit(self, unit: bytes) -> None:
        if not unit:
            return
        emit({
            "event": "video_unit",
            "h264_b64": base64.b64encode(unit).decode("ascii"),
            "width": self._width,
            "height": self._height,
        })
        self.needs_keyframe = False


def _load_vm_for_call() -> tuple[str, str, str, identity.Identity]:
    pairing = config.load_json(config.PAIRING_FILE, STATE_DIR)
    if not pairing:
        raise RuntimeError("Muse is not paired")
    problem = config.pairing_problem(pairing)
    if problem:
        raise RuntimeError(f"Invalid Muse pairing: {problem}")

    ident = identity.load_or_create(STATE_DIR).for_pairing(pairing)
    api_root = muse_api.api_root(pairing.get("api_url_v2", ""))
    access_tok = pairing.get("access_token", "")
    refresh_tok = pairing.get("refresh_token", "")
    saved_at = pairing.get("access_token_saved_at")
    sdk_cfg = config.load_json(SDK_TOKEN_FILE, STATE_DIR) or {}
    sdk_tok = sdk_cfg.get("sdk_token") or os.environ.get("MUSE_SDK_TOKEN") or None

    age_s = (time.time() - float(saved_at)) if isinstance(saved_at, (int, float)) else TOKEN_REFRESH_AGE_S + 1
    if refresh_tok and (not access_tok or age_s >= TOKEN_REFRESH_AGE_S):
        tokens, r_status = muse_api.refresh_device_token(refresh_tok, ident.node_id, api_root, sdk_token=sdk_tok)
        if r_status == 200 and tokens and tokens.get("access_token"):
            access_tok = tokens["access_token"]
            pairing["access_token"] = access_tok
            if tokens.get("refresh_token"):
                pairing["refresh_token"] = tokens["refresh_token"]
            pairing["access_token_saved_at"] = int(time.time())
            config.save_json(config.PAIRING_FILE, pairing, STATE_DIR)

    vms, status = muse_api.fetch_vms_with_status(access_tok, api_root)
    if status != 200 or not vms:
        raise RuntimeError(f"VM lookup failed (HTTP {status})")

    vm = next((v for v in vms if v.get("is_default")), None) or vms[0]
    noise_host = server_hosts.noise_host(pairing.get("noise_host"))
    return noise_host, str(vm["vm_id"]), str(vm["vm_auth_token"]), ident


class MuseCallRunner:
    def __init__(self) -> None:
        self._source: _QueueAudioSource | None = None
        self._call: Any = None
        self._video_out: _StdoutVideoOutput | None = None
        self._call_task: asyncio.Task | None = None
        self._mode = "voice"

    async def start_call(
        self,
        mode: str,
        *,
        full_duplex: bool = False,
        thread_id: str | None = None,
        idle_timeout: float = 60.0,
        overall_timeout: float = 600.0,
    ) -> None:
        await self.hangup()
        self._mode = "video" if mode == "video" else "voice"
        emit({"event": "call_state", "state": "connecting", "mode": self._mode})
        self._call_task = asyncio.create_task(
            self._run_call_session(
                self._mode,
                full_duplex=full_duplex,
                thread_id=thread_id,
                idle_timeout=idle_timeout,
                overall_timeout=overall_timeout,
            )
        )

    async def _run_call_session(
        self,
        mode: str,
        *,
        full_duplex: bool,
        thread_id: str | None,
        idle_timeout: float,
        overall_timeout: float,
    ) -> None:
        stop_link = asyncio.Event()
        link_task: asyncio.Task | None = None
        try:
            noise_host, vm_id, vm_token, ident = await asyncio.to_thread(_load_vm_for_call)
            session = LinkSession(
                noise_host=noise_host,
                vm_id=vm_id,
                vm_auth_token=vm_token,
                app_id="hatch-web",
                register_device=False,
                device=DeviceDescription(ident.node_id, "Rabbit R1 Voice", __version__, {}),
                run_command=lambda *unused: {"ok": False, "error": "voice session"},
            )
            link_task = asyncio.create_task(session.run(stop_link))
            await session.wait_transport_ready(TRANSPORT_READY_TIMEOUT_S)

            source = _QueueAudioSource()
            output = _StdoutAudioOutput()
            self._source = source

            if mode == "video":
                from musegadget.video_call import VideoCall

                vout = _StdoutVideoOutput()
                self._video_out = vout
                call = VideoCall(
                    session,
                    device_id=ident.node_id,
                    video_output=vout,
                    thread_id=thread_id or None,
                    half_duplex=not full_duplex,
                    idle_timeout=idle_timeout,
                    overall_timeout=overall_timeout,
                )
                self._call = call
                if hasattr(call, "ready"):
                    async def _notify_vid_active() -> None:
                        await call.ready.wait()
                        emit({"event": "call_state", "state": "active", "mode": "video"})

                    vid_notifier = asyncio.create_task(_notify_vid_active())
                    try:
                        reason = await call.run(source, output, realtime_input=True)
                    finally:
                        vid_notifier.cancel()
                else:
                    reason = await call.run(source, output, realtime_input=True)
            else:
                self._video_out = None

                def on_voice_event(ev: Any) -> None:
                    if isinstance(ev, ResponseStarted):
                        emit({"event": "caption", "response_id": ev.response_id or "", "delta": "", "final": False})
                    elif isinstance(ev, TranscriptDelta):
                        emit({"event": "caption", "response_id": ev.response_id or "", "delta": ev.text, "final": False})
                    elif isinstance(ev, TranscriptDone):
                        emit({"event": "caption", "response_id": ev.response_id or "", "text": ev.text, "final": True})
                    elif isinstance(ev, ResponseDone):
                        emit({"event": "caption", "response_id": ev.response_id or "", "final": True})
                    elif isinstance(ev, Working):
                        emit({
                            "event": "call_state",
                            "state": "working" if ev.working else "active",
                            "mode": "voice",
                        })
                    elif isinstance(ev, PlaybackFlushed):
                        emit({"event": "playback_flushed"})
                    elif isinstance(ev, AudioChunk):
                        pass  # Audio already emitted via _StdoutAudioOutput.write

                call = VoiceCall(
                    session,
                    device_id=ident.node_id,
                    thread_id=thread_id or None,
                    half_duplex=not full_duplex,
                    idle_timeout=idle_timeout,
                    overall_timeout=overall_timeout,
                    on_event=on_voice_event,
                )
                self._call = call

                async def _notify_active() -> None:
                    await call.ready.wait()
                    emit({"event": "call_state", "state": "active", "mode": "voice"})

                active_notifier = asyncio.create_task(_notify_active())
                try:
                    reason = await call.run(source, output, realtime_input=True)
                finally:
                    active_notifier.cancel()

            emit({"event": "call_state", "state": "ended", "mode": mode, "reason": str(reason)})
        except asyncio.CancelledError:
            emit({"event": "call_state", "state": "ended", "mode": mode, "reason": "hangup"})
            raise
        except Exception as exc:
            log(f"call error: {exc}")
            emit({"event": "call_state", "state": "error", "mode": mode, "error": str(exc)})
        finally:
            self._call = None
            self._source = None
            self._video_out = None
            stop_link.set()
            if link_task is not None:
                try:
                    await asyncio.wait_for(link_task, timeout=3.0)
                except Exception:
                    link_task.cancel()

    def push_audio_b64(self, pcm_b64: str) -> None:
        if self._source is None or not pcm_b64:
            return
        try:
            pcm = base64.b64decode(pcm_b64)
            self._source.push(pcm)
        except Exception:
            pass

    async def barge_in(self) -> None:
        if self._call is not None and hasattr(self._call, "barge_in"):
            try:
                await self._call.barge_in()
            except Exception as exc:
                log(f"barge_in error: {exc}")

    def set_hold(self, held: bool) -> None:
        if self._call is not None and hasattr(self._call, "held"):
            self._call.held = bool(held)

    def request_keyframe(self) -> None:
        if self._video_out is not None:
            self._video_out.needs_keyframe = True

    async def hangup(self) -> None:
        if self._source is not None:
            self._source.close()
        task = self._call_task
        self._call_task = None
        if task is not None and not task.done():
            task.cancel()
            try:
                await asyncio.wait_for(task, timeout=5.0)
            except (asyncio.CancelledError, asyncio.TimeoutError, Exception):
                pass


async def _stdin_loop(runner: MuseCallRunner) -> None:
    loop = asyncio.get_running_loop()
    reader = asyncio.StreamReader()
    protocol = asyncio.StreamReaderProtocol(reader)
    await loop.connect_read_pipe(lambda: protocol, sys.stdin)

    while True:
        raw = await reader.readline()
        if not raw:
            break
        line = raw.decode("utf-8", errors="ignore").strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except Exception:
            continue
        cmd = msg.get("cmd")
        if cmd == "start":
            await runner.start_call(
                str(msg.get("mode") or "voice"),
                full_duplex=bool(msg.get("full_duplex", False)),
                thread_id=msg.get("thread_id") or None,
                idle_timeout=float(msg.get("idle_timeout") or 60.0),
                overall_timeout=float(msg.get("overall_timeout") or 600.0),
            )
        elif cmd == "audio":
            runner.push_audio_b64(str(msg.get("pcm_b64") or ""))
        elif cmd == "barge_in":
            await runner.barge_in()
        elif cmd == "hold":
            runner.set_hold(bool(msg.get("held", False)))
        elif cmd == "request_keyframe":
            runner.request_keyframe()
        elif cmd == "hangup":
            await runner.hangup()
            break

    await runner.hangup()


def main() -> None:
    runner = MuseCallRunner()
    try:
        asyncio.run(_stdin_loop(runner))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
