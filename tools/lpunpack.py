#!/usr/bin/env python3
"""Minimal AOSP liblp (dynamic partition) extractor.

Parses LpMetadataGeometry/LpMetadataHeader/LpMetadataPartition/LpMetadataExtent
from a raw super image and writes each LINEAR extent's bytes to <out>/<name>.img.

Layout constants come from system/core/fs_mgr/liblp/metadata_format.h.
"""
import os
import struct
import sys

RESERVED = 4096
GEOM_SIZE = 4096
GEOM_MAGIC = 0x616C4467
META_MAGIC = 0x414C5030
LP_SECTOR = 512
TARGET_LINEAR = 0


def parse(path):
    f = open(path, "rb")   # kept open: extents are read after parsing
    if True:
        f.seek(RESERVED)
        geom = f.read(GEOM_SIZE)
        magic, struct_size = struct.unpack_from("<II", geom, 0)
        if magic != GEOM_MAGIC:
            sys.exit(f"bad geometry magic {magic:#x}")
        meta_max, slot_count, blk = struct.unpack_from("<III", geom, 40)
        print(f"geom ok: struct={struct_size} meta_max={meta_max} slots={slot_count} blk={blk}")

        # liblp writes the geometry twice (primary + backup) before metadata
        meta_off = RESERVED + GEOM_SIZE * 2
        f.seek(meta_off)
        hdr = f.read(256)
        hmagic, major, minor, hsize = struct.unpack_from("<IHHI", hdr, 0)
        if hmagic != META_MAGIC:
            sys.exit(f"bad metadata magic {hmagic:#x} at {meta_off}")
        print(f"metadata ok: v{major}.{minor} header={hsize}")

        # tables descriptors follow header_checksum(32) + tables_size(4) + tables_checksum(32)
        tdesc_at = 4 + 2 + 2 + 4 + 32 + 4 + 32  # magic,major,minor,hsize,cksum,tbl_size,tbl_cksum
        names = ["partitions", "extents", "groups", "block_devices"]
        desc = {}
        for i, n in enumerate(names):
            off, num, esz = struct.unpack_from("<III", hdr, tdesc_at + i * 12)
            desc[n] = (off, num, esz)
            print(f"  table {n}: off={off} n={num} size={esz}")

        def table(which):
            off, num, esz = desc[which]
            f.seek(meta_off + hsize + off)
            return f.read(num * esz), esz

        ptab, psz = table("partitions")
        etab, esz = table("extents")

        parts = []
        for i in range(desc["partitions"][1]):
            raw = ptab[i * psz:(i + 1) * psz]
            name = raw[:36].split(b"\0")[0].decode()
            _attr, first, next, grp = struct.unpack_from("<IIII", raw, 36)
            parts.append((name, first, next, grp))

        exts = []
        for i in range(desc["extents"][1]):
            raw = etab[i * esz:(i + 1) * esz]
            nsec, ttype, tdata, tsrc = struct.unpack_from("<QIQI", raw, 0)
            exts.append((nsec, ttype, tdata, tsrc))
        return f, parts, exts


def main():
    src, outdir = sys.argv[1], sys.argv[2]
    os.makedirs(outdir, exist_ok=True)
    f, parts, exts = parse(src)
    print(f"\n{len(parts)} partitions:")
    for name, first, next, grp in parts:
        size = sum(e[0] for e in exts[first:first + next]) * LP_SECTOR
        print(f"  {name:24} group={grp} extents={next} size={size/1048576:.1f} MB")
        with open(os.path.join(outdir, name + ".img"), "wb") as o:
            for nsec, ttype, tdata, tsrc in exts[first:first + next]:
                if ttype != TARGET_LINEAR:
                    print(f"    skip non-linear extent type={ttype}")
                    o.write(b"\0" * (nsec * LP_SECTOR))
                    continue
                f.seek(tdata * LP_SECTOR)
                left = nsec * LP_SECTOR
                while left:
                    chunk = f.read(min(left, 8 << 20))
                    if not chunk:
                        break
                    o.write(chunk)
                    left -= len(chunk)
    print("\ndone")


if __name__ == "__main__":
    main()
