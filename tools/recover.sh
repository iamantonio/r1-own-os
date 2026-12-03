#!/usr/bin/env bash
# Recovery: put the device back to a bootable state via the DA (no fastboot needed).
#
# `system` is a LOGICAL partition inside `super`, so the DA cannot write it directly.
# Recovery therefore restores the whole `super` partition from the verified backup,
# plus the boot chain, which is the only way back if fastboot is unreachable.
#
# Device must be powered OFF, then plugged in; mtkclient waits for the preloader.
set -uo pipefail

B=${1:-${BACKUP_DIR:-./backup}}
export DYLD_FALLBACK_LIBRARY_PATH=/opt/homebrew/lib
MTK=${MTK:-mtk}

echo "=== verifying backup before touching the device ==="
( cd "$B" && shasum -c SHA256SUMS.txt >/dev/null 2>&1 ) || { echo "BACKUP FAILED CHECK"; exit 1; }
echo "backup OK"

echo "=== restoring boot chain + super (this takes a while) ==="
for p in boot_a boot_b lk_a lk_b vbmeta_a vbmeta_system_a vbmeta_vendor_a dtbo_a; do
    echo "--- $p"
    "$MTK" w "$p" "$B/$p.img" || echo "!! FAILED $p"
done

echo "--- super (8.8 GB, slow)"
"$MTK" w super "$B/super.img" || echo "!! FAILED super"

echo "=== done; power on and check ==="
