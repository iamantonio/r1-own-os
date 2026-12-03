#!/usr/bin/env bash
# Full read-only dump of every GPT partition except userdata, in ONE DA session.
# Nothing is written to the device. Re-runnable: existing dumps are skipped.
set -uo pipefail

D=${1:-${BACKUP_DIR:-./backup}}
mkdir -p "$D"
export DYLD_FALLBACK_LIBRARY_PATH=/opt/homebrew/lib
MTK=${MTK:-mtk}

# userdata (~114 GB) excluded: it is rebuilt by a factory reset / the new OS.
ALL=(boot_para para expdb frp nvcfg nvdata md_udc metadata protect1 protect2 seccfg sec1
     proinfo nvram logo md1img_a spmfw_a scp_a sspm_a gz_a lk_a boot_a vendor_boot_a
     init_boot_a dtbo_a tee_a vbmeta_a vbmeta_system_a vbmeta_vendor_a
     md1img_b spmfw_b scp_b sspm_b gz_b lk_b boot_b vendor_boot_b init_boot_b dtbo_b
     tee_b super vbmeta_b vbmeta_system_b vbmeta_vendor_b otp flashinfo)

PARTS=(); FILES=()
for p in "${ALL[@]}"; do
  [ -s "$D/$p.img" ] && continue
  PARTS+=("$p"); FILES+=("$D/$p.img")
done

if [ ${#PARTS[@]} -eq 0 ]; then echo "nothing to do"; exit 0; fi
echo "dumping ${#PARTS[@]} partitions in one session"

IFS=','
echo "=== ${PARTS[*]} ==="
"$MTK" r "${PARTS[*]}" "${FILES[*]}" || echo "!! session exited non-zero"

echo "=== digests ==="
( cd "$D" && shasum -a 256 *.img > SHA256SUMS.txt 2>/dev/null; wc -l < SHA256SUMS.txt )
