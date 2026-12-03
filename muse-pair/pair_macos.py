#!/usr/bin/env python3
"""One-time macOS CoreBluetooth pairing helper for Meta Muse Gadget SDK.

Uses Meta's unmodified SetupController, PairingSession, and _verify_and_save,
replacing only the Linux BlueZ transport with our native macOS Swift CoreBluetooth
peripheral (`ble_peripheral`).

Outputs verified `identity.json`, `pairing.json`, and `sdk_token` into `muse-pair/state/`,
ready to copy straight onto the 24/7 VPS at `/opt/r1-gateway/muse-state/`.
"""

from __future__ import annotations

import getpass
import logging
import os
import subprocess
import sys
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent
STATE_DIR = ROOT / "state"
STATE_DIR.mkdir(parents=True, exist_ok=True)
os.chmod(STATE_DIR, 0o700)
os.environ["MUSEGADGET_STATE_DIR"] = str(STATE_DIR)

from musegadget import __version__, config, identity, tls
from musegadget.ble_framing import CHUNK_STAGGER_S, MAX_PACKET_BYTES
from musegadget.ble_setup import SetupController
from musegadget.pair import BLE_SHUTDOWN_DELAY_S, _verify_and_save
from musegadget.pairing import PairingSession

logging.basicConfig(level=logging.INFO, format="[muse-pair] %(message)s")
log = logging.getLogger("muse-pair")


class _MacNetwork:
    @staticmethod
    def is_online() -> bool:
        return True

    @staticmethod
    def current_connection_entry() -> dict:
        return {"ssid": "r1-vps-tailnet", "connected": True, "rssi": -40}


class SwiftBleTransport:
    def __init__(self, ble_bin: Path, ble_name: str, on_write, on_disconnect):
        self._ble_bin = ble_bin
        self._ble_name = ble_name
        self._on_write = on_write
        self._on_disconnect = on_disconnect
        self._mtu = MAX_PACKET_BYTES + 3
        self._proc: subprocess.Popen[str] | None = None
        self._tx_lock = threading.Lock()
        self._stopped = threading.Event()

    def mtu(self) -> int:
        return self._mtu

    def send_packets(self, packets: list[bytes]) -> None:
        with self._tx_lock:
            if not self._proc or not self._proc.stdin:
                return
            for i, pkt in enumerate(packets):
                self._proc.stdin.write(f"TX {pkt.hex()}\n")
                self._proc.stdin.flush()
                if i + 1 < len(packets):
                    time.sleep(CHUNK_STAGGER_S)

    def disconnect(self, delay: float) -> None:
        threading.Timer(delay, self.stop).start()

    def stop(self) -> None:
        if self._stopped.is_set():
            return
        self._stopped.set()
        if self._proc and self._proc.stdin:
            try:
                self._proc.stdin.write("STOP\n")
                self._proc.stdin.flush()
            except Exception:
                pass
        if self._proc:
            try:
                self._proc.terminate()
            except Exception:
                pass

    def run(self) -> None:
        self._proc = subprocess.Popen(
            [str(self._ble_bin), self._ble_name],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=sys.stderr,
            text=True,
            bufsize=1,
        )
        assert self._proc.stdout is not None
        for raw in self._proc.stdout:
            line = raw.strip()
            if not line:
                continue
            if line.startswith("READY "):
                print("", flush=True)
                print(f"==> Bluetooth LE advertising as: {self._ble_name}", flush=True)
                print("==> On your phone, open the Muse app:", flush=True)
                print("    1. Settings -> Devices -> turn ON Developer mode", flush=True)
                print(f"    2. Tap '+' (Add Device) -> select {self._ble_name}", flush=True)
                print("    3. Confirm community device & select the network shown", flush=True)
                print("", flush=True)
            elif line.startswith("MTU "):
                try:
                    self._mtu = max(23, int(line.split()[1]))
                    log.info("Phone connected (MTU=%d)", self._mtu)
                except ValueError:
                    pass
            elif line.startswith("RX "):
                pkt = bytes.fromhex(line[3:])
                self._on_write(pkt)
            elif line == "DISCONNECT":
                self._on_disconnect()
            elif line.startswith("ERR "):
                log.error("BLE error: %s", line[4:])
                break
        self._proc.wait()


def main() -> int:
    tls.client_context()

    tok = os.environ.get("MUSEGADGET_SDK_TOKEN", "").strip()
    if not tok:
        tok_path = STATE_DIR / config.SDK_TOKEN_FILE
        if tok_path.exists():
            tok = tok_path.read_text(encoding="utf-8").strip()
    if not tok:
        tok = getpass.getpass("Paste your Meta Muse SDK token (mgst_...): ").strip()

    # Validate token using Meta's official regex
    os.environ["MUSEGADGET_SDK_TOKEN"] = tok
    try:
        validated = config.sdk_token(STATE_DIR)
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    tok_file = STATE_DIR / config.SDK_TOKEN_FILE
    tok_file.write_text(validated + "\n", encoding="utf-8")
    os.chmod(tok_file, 0o600)

    ident = identity.load_or_create(STATE_DIR)
    pairing = PairingSession(
        node_id=ident.setup_node_id,
        device_id=ident.device_id,
        mac=ident.mac,
        firmware_version=__version__,
        sdk_token=validated,
    )

    completed = threading.Event()
    controller: SetupController | None = None

    ble_bin = ROOT / "ble_peripheral"
    transport = SwiftBleTransport(
        ble_bin,
        ident.ble_name,
        on_write=lambda pkt: controller.on_write(pkt) if controller else None,
        on_disconnect=lambda: controller.on_disconnect() if controller else None,
    )

    def finish() -> None:
        completed.set()
        print("\n==> PAIRED & VERIFIED WITH YOUR EXISTING META MUSE!", flush=True)
        print(f"==> Saved credentials in: {STATE_DIR}", flush=True)
        threading.Timer(BLE_SHUTDOWN_DELAY_S, transport.stop).start()

    controller = SetupController(
        pairing=pairing,
        identity=ident,
        version=__version__,
        transport=transport,
        network=_MacNetwork(),
        provision=lambda creds, commit: _verify_and_save(
            creds, commit, validated, ident.setup_node_id
        ),
        on_complete=finish,
    )

    controller.start()
    try:
        transport.run()
    except KeyboardInterrupt:
        transport.stop()
    finally:
        controller.stop()

    return 0 if completed.is_set() else 1


if __name__ == "__main__":
    raise SystemExit(main())
