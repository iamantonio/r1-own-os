#!/usr/bin/env python3
"""Repack MediaTek logo.img replacing slots 0 (LK splash) and 38 (kernel logo) with custom 480x640 BGRA."""
import struct, sys, zlib

ORIG = "/Users/tony/dev/rabbit-r1/backup/logo.img"
RAW_BGRA = "/Users/tony/.gemini/antigravity/brain/7b452693-3a97-4376-8280-2e1a07000a3a/scratch/boot_logo_bgra.bin"
OUT = "/Users/tony/dev/rabbit-r1/rom/logo_custom.img"

orig = open(ORIG, "rb").read()
new_bgra = open(RAW_BGRA, "rb").read()
assert len(new_bgra) == 480 * 640 * 4, f"Unexpected BGRA size: {len(new_bgra)}"

# Parse original 60 zlib blobs
base = 512
count, orig_total = struct.unpack("<II", orig[base:base+8])
orig_offsets = struct.unpack(f"<{count}I", orig[base+8:base+8+4*count])

blobs = []
for i in range(count):
    start = base + orig_offsets[i]
    end = base + (orig_offsets[i+1] if i + 1 < count else orig_total)
    blobs.append(orig[start:end])

new_z = zlib.compress(new_bgra, 9)
blobs[0] = new_z
blobs[38] = new_z

# Rebuild table + payload
header_tbl_len = 8 + 4 * count
offsets = []
cur = header_tbl_len
for b in blobs:
    offsets.append(cur)
    cur += len(b)

total_size = cur
payload = struct.pack("<II", count, total_size) + struct.pack(f"<{count}I", *offsets) + b"".join(blobs)
assert len(payload) == total_size

# Preserve original 512-byte MKIMG header, update dsize and set list_end=1 (no stale cert chain)
hdr = bytearray(orig[:512])
struct.pack_into("<I", hdr, 4, total_size)  # dsize
struct.pack_into("<I", hdr, 64, 1)          # list_end = 1

# Pad payload to 16-byte alignment (align_size=16) and pad image to 4096-byte block boundary
pad_len = (-len(payload)) % 4096
out_data = bytes(hdr) + payload + (b"\x00" * pad_len)
assert len(out_data) <= len(orig), f"Custom logo ({len(out_data)}) exceeds partition size ({len(orig)})"

with open(OUT, "wb") as f:
    f.write(out_data)

# Round-trip verification
chk = open(OUT, "rb").read()
c_magic, c_dsize, c_name = struct.unpack("<II32s", chk[:40])
assert c_magic == 0x58881688 and c_dsize == total_size
c_count, c_total = struct.unpack("<II", chk[512:520])
assert c_count == count and c_total == total_size
c_offs = struct.unpack(f"<{c_count}I", chk[520:520+4*c_count])
for i in range(c_count):
    s = 512 + c_offs[i]
    e = 512 + (c_offs[i+1] if i + 1 < c_count else c_total)
    raw = zlib.decompress(chk[s:e])
    if i in (0, 38):
        assert raw == new_bgra, f"Mismatch at slot {i}"
    else:
        os_ = 512 + orig_offsets[i]
        oe_ = 512 + (orig_offsets[i+1] if i + 1 < count else orig_total)
        assert raw == zlib.decompress(orig[os_:oe_]), f"Original slot {i} corrupted!"

print(f"OK: {OUT} ({len(out_data)} bytes, payload={total_size}, slots=60, custom=[0,38], verified 60/60)")
