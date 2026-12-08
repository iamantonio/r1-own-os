#!/usr/bin/env python3
"""Toggle MediaTek LK off-mode-charge (KPOC) in the live `para` partition.

LK on the Rabbit R1 blocks `fastboot oem off-mode-charge 0` with
"not support on security", so this updates the `ENV_v1` block in
`/dev/block/by-name/para` directly over `adb root`, recomputes the 32-bit
sum checksum, and verifies the write by SHA-256 read-back.

Usage:
    tools/set-off-mode-charge.py 0   # bypass KPOC; boot straight to Android on plug-in
    tools/set-off-mode-charge.py 1   # restore default off-mode charging screen
"""
import hashlib
import os
import struct
import subprocess
import sys
import tempfile

ENV_OFFSET = 0x20000
ENV_MAGIC = b"ENV_v1\x00\x00"
ENV_DATA_START = 0x20008
ENV_DATA_END = 0x23FF4
ENV_FOOTER_START = 0x23FF4
ENV_CHECKSUM_OFFSET = 0x23FFC
ENV_END = 0x24000
PARA_DEV = "/dev/block/by-name/para"
TMP_REMOTE = "/data/local/tmp/para_omc.img"


def run(cmd, **kwargs):
    return subprocess.run(cmd, check=True, text=True, capture_output=True, **kwargs)


def patch_para(orig: bytes, target_val: str) -> bytes:
    if len(orig) < ENV_END:
        raise RuntimeError(f"Unexpected para size: {len(orig)}")
    if orig[ENV_OFFSET:ENV_DATA_START] != ENV_MAGIC:
        raise RuntimeError(f"Bad ENV_v1 header: {orig[ENV_OFFSET:ENV_DATA_START]!r}")
    if orig[ENV_FOOTER_START:ENV_CHECKSUM_OFFSET] != ENV_MAGIC:
        raise RuntimeError(f"Bad ENV_v1 footer: {orig[ENV_FOOTER_START:ENV_CHECKSUM_OFFSET]!r}")

    stored_sum = struct.unpack("<I", orig[ENV_CHECKSUM_OFFSET:ENV_END])[0]
    calc_sum = sum(orig[ENV_DATA_START:ENV_DATA_END])
    if stored_sum != calc_sum:
        raise RuntimeError(f"Existing ENV_v1 checksum mismatch: stored={stored_sum:#x}, calc={calc_sum:#x}")

    other_val = "1" if target_val == "0" else "0"
    want = f"off-mode-charge={target_val}\x00".encode()
    curr = f"off-mode-charge={other_val}\x00".encode()

    if orig.find(want, ENV_DATA_START, ENV_DATA_END) != -1:
        print(f"Already set to off-mode-charge={target_val}; nothing to do.")
        return orig

    pos = orig.find(curr, ENV_DATA_START, ENV_DATA_END)
    if pos == -1:
        raise RuntimeError("off-mode-charge entry not found in ENV_v1")

    buf = bytearray(orig)
    buf[pos : pos + len(curr)] = want
    new_sum = sum(buf[ENV_DATA_START:ENV_DATA_END])
    buf[ENV_CHECKSUM_OFFSET:ENV_END] = struct.pack("<I", new_sum)

    diffs = [i for i in range(len(orig)) if orig[i] != buf[i]]
    if len(diffs) != 2:
        raise RuntimeError(f"Expected 2-byte diff, got {len(diffs)}")
    print(f"Patched off-mode-charge={target_val} (checksum {stored_sum:#x} -> {new_sum:#x})")
    return bytes(buf)


def main() -> int:
    if len(sys.argv) != 2 or sys.argv[1] not in ("0", "1"):
        print("Usage: set-off-mode-charge.py <0|1>", file=sys.stderr)
        return 2
    target = sys.argv[1]

    run(["adb", "wait-for-device"])
    run(["adb", "root"])
    run(["adb", "wait-for-device"])

    with tempfile.TemporaryDirectory() as td:
        local_orig = os.path.join(td, "para_orig.img")
        local_new = os.path.join(td, "para_new.img")

        run(["adb", "shell", f"dd if={PARA_DEV} of={TMP_REMOTE} bs=4096"])
        run(["adb", "pull", TMP_REMOTE, local_orig])

        orig = open(local_orig, "rb").read()
        patched = patch_para(orig, target)
        if patched == orig:
            run(["adb", "shell", f"rm -f {TMP_REMOTE}"])
            return 0

        open(local_new, "wb").write(patched)
        want_sha = hashlib.sha256(patched).hexdigest()

        run(["adb", "push", local_new, TMP_REMOTE])
        out = run(
            [
                "adb",
                "shell",
                f"dd if={TMP_REMOTE} of={PARA_DEV} bs=4096 conv=fsync && sync && "
                f"sha256sum {PARA_DEV} && rm -f {TMP_REMOTE}",
            ]
        ).stdout
        got_sha = out.strip().splitlines()[-1].split()[0]
        if got_sha != want_sha:
            raise RuntimeError(f"SHA-256 mismatch after write: got={got_sha}, want={want_sha}")
        print(f"Verified {PARA_DEV} SHA-256: {got_sha}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
