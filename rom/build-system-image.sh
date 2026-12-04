#!/usr/bin/env bash
# Builds rom/system_v6.img: the v4 changes, the r1hw SELinux domain (v5) and
# data-centric cellular (rom/cell), in ONE debugfs pass over the pristine system.img (a second
# pass over an edited image has broken directories before; see docs/NOTES.md
# "Image editing rules"). rom/system_v5.img is left alone as the rollback image.
#
# Inputs: rom/system.img (pristine), rom/system_v4.img (for R1Home.apk and the
# r1-strip.sh it carries), rom/init.rc.v4, rom/cell/, hw-daemon/build/r1-hw-daemon,
# rom/sepolicy/r1hw.cil, super_parts/vendor_a.img (for the policy check).
# Runs in Docker (privileged, for read-only loop mounts). Verifies: e2fsck -fy,
# a read-only mount check of contents and labels, e2fsck -fn unmounted, and
# that the image's policy compiles together with the vendor's.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD
VENDOR=${VENDOR_IMG:-$ROOT/super_parts/vendor_a.img}
for f in rom/system.img rom/system_v4.img rom/system_v5.img rom/init.rc.v4 rom/cell/init.cell.rc rom/cell/r1-cell.sh \
         hw-daemon/build/r1-hw-daemon rom/sepolicy/r1hw.cil \
         rom/build-system-image.inner.sh "$VENDOR"; do
  [ -e "$f" ] || { echo "missing $f" >&2; exit 1; }
done
cp -c rom/system.img rom/system_v6.img 2>/dev/null || cp rom/system.img rom/system_v6.img
docker rm -f r1imgbuild >/dev/null 2>&1 || true
docker run -d --privileged --name r1imgbuild \
  -v "$ROOT/rom:/rom:ro" -v "$ROOT/rom/system_v6.img:/out/system_v6.img" \
  -v "$ROOT/hw-daemon/build:/daemon:ro" -v "$VENDOR:/vendor.img:ro" ubuntu:26.10 sleep infinity >/dev/null
trap 'docker rm -f r1imgbuild >/dev/null 2>&1 || true' EXIT
docker exec -i r1imgbuild bash -s < rom/build-system-image.inner.sh
shasum -a 256 rom/system_v6.img
