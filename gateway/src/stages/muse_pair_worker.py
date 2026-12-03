#!/usr/bin/env python3
"""Headless Muse BLE pairing worker bridged over stdin/stdout NDJSON.

Runs Meta's unmodified SetupController, PairingSession, and _verify_and_save on the VPS
while the Rabbit R1's Android BLE radio handles GATT advertising & packet I/O.
"""

from __future__ import annotations

import json
import logging
import os
import sys
import threading
import time
from pathlib import Path

STATE_DIR = Path(os.environ.get("MUSEGADGET_STATE_DIR", "/opt/r1-gateway/muse-state"))
STATE_DIR.mkdir(parents=True, exist_ok=True)
os.environ["MUSEGADGET_STATE_DIR"] = str(STATE_DIR)

from musegadget import __version__, config, identity, tls
from musegadget.ble_framing import CHUNK_STAGGER_S, MAX_PACKET_BYTES
from musegadget.ble_setup import SetupController
from musegadget.pair import _verify_and_save
from musegadget.pairing import PairingSession

logging.basicConfig(level=logging.INFO, stream=sys.stderr, format="[muse-pair-worker] %(message)s")
log = logging.getLogger("muse-pair-worker")

_out_lock = threading.Lock()


def emit(obj: dict) -> None:
    with _out_lock:
        sys.stdout.write(json.dumps(obj, separators=(",", ":")) + "\n")
        sys.stdout.flush()


class _VpsNetwork:
    @staticmethod
    def is_online() -> bool:
        return True

    @staticmethod
    def current_connection_entry() -> dict:
        return {"ssid": "r1-vps-tailnet", "connected": True, "rssi": -40}


class StdioBleTransport:
    def __init__(self) -> None:
        self._mtu = MAX_PACKET_BYTES + 3

    def set_mtu(self, mtu: int) -> None:
        self._mtu = max(23, min(517, mtu))

    def mtu(self) -> int:
        return self._mtu

    def send_packets(self, packets: list[bytes]) -> None:
        for i, pkt in enumerate(packets):
            emit({"event": "tx", "hex": pkt.hex()})
            if i + 1 < len(packets):
                time.sleep(CHUNK_STAGGER_S)

    def disconnect(self, delay: float) -> None:
        emit({"event": "disconnect", "delay": delay})


def main() -> int:
    tls.client_context()
    try:
        sdk_token = config.sdk_token(STATE_DIR)
    except ValueError as exc:
        emit({"event": "error", "error": str(exc)})
        return 1

    if not sdk_token:
        emit({"event": "error", "error": "missing_sdk_token"})
        return 1

    ident = identity.load_or_create(STATE_DIR)
    pairing = PairingSession(
        node_id=ident.setup_node_id,
        device_id=ident.device_id,
        mac=ident.mac,
        firmware_version=__version__,
        sdk_token=sdk_token,
    )
    transport = StdioBleTransport()

    def on_complete() -> None:
        saved = config.load_json(config.PAIRING_FILE, STATE_DIR) or {}
        emit({"event": "paired", "username": saved.get("username", ""), "ble_name": ident.ble_name})

    controller = SetupController(
        pairing=pairing,
        identity=ident,
        version=__version__,
        transport=transport,
        network=_VpsNetwork(),
        provision=lambda creds, commit: _verify_and_save(
            creds, commit, sdk_token, ident.setup_node_id
        ),
        on_complete=on_complete,
    )
    controller.start()
    emit({"event": "ready", "ble_name": ident.ble_name})

    try:
        for raw in sys.stdin:
            line = raw.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except Exception:
                continue
            cmd = msg.get("cmd")
            if cmd == "rx":
                hex_data = msg.get("hex", "")
                if hex_data:
                    controller.on_write(bytes.fromhex(hex_data))
            elif cmd == "mtu":
                transport.set_mtu(int(msg.get("mtu", 185)))
            elif cmd == "disconnect":
                controller.on_disconnect()
            elif cmd == "stop":
                break
    finally:
        controller.stop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
