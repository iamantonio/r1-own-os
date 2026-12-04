# Runs inside the build container started by build-system-image.sh.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq >/dev/null && apt-get install -y -qq attr e2fsprogs secilc >/dev/null
mkdir -p /in /m/v4 /m/v5 /c/map
cd /in
mount -o ro,loop,noload /rom/system_v4.img /m/v4
cp /m/v4/system/app/R1Home/R1Home.apk /m/v4/system/etc/r1-strip.sh /in/
cp /daemon/r1-hw-daemon /in/
sed '/^service r1hw /,/seclabel/ s#seclabel u:r:su:s0#seclabel u:r:r1hw:s0#' /rom/init.rc.v4 > init.rc
grep -A4 '^service r1hw ' init.rc | grep -q 'seclabel u:r:r1hw:s0'
debugfs -R "dump /system/etc/selinux/plat_sepolicy.cil /in/plat_base.cil" /rom/system.img 2>/dev/null
cat plat_base.cil /rom/sepolicy/r1hw.cil > plat_sepolicy.cil
debugfs -R "dump /system/etc/selinux/plat_file_contexts /in/plat_file_contexts" /rom/system.img 2>/dev/null
printf '\n# R1 hardware daemon: its own domain (rom/sepolicy/r1hw.cil)\n/system/bin/r1-hw-daemon\tu:object_r:r1hw_exec:s0\n' >> plat_file_contexts
printf 'u:object_r:sepolicy_file:s0\0' > l_sepolicy
printf 'u:object_r:file_contexts_file:s0\0' > l_fc
printf 'u:object_r:system_file:s0\0' > l_sys
printf 'u:object_r:r1hw_exec:s0\0' > l_r1hw

# Every write, label and mode in the same pass.
{
  echo "cd /system/etc/selinux"
  echo "rm plat_sepolicy.cil"
  echo "write /in/plat_sepolicy.cil plat_sepolicy.cil"
  echo "rm plat_file_contexts"
  echo "write /in/plat_file_contexts plat_file_contexts"
  echo "cd /system/etc/init/hw"
  echo "rm init.rc"
  echo "write /in/init.rc init.rc"
  echo "cd /system/etc"
  echo "write /in/r1-strip.sh r1-strip.sh"
  echo "cd /system/bin"
  echo "write /in/r1-hw-daemon r1-hw-daemon"
  echo "cd /system/app"
  echo "mkdir R1Home"
  echo "cd /system/app/R1Home"
  echo "write /in/R1Home.apk R1Home.apk"
  echo "ea_set -f /in/l_sepolicy /system/etc/selinux/plat_sepolicy.cil security.selinux"
  echo "ea_set -f /in/l_fc /system/etc/selinux/plat_file_contexts security.selinux"
  echo "ea_set -f /in/l_sys /system/etc/init/hw/init.rc security.selinux"
  echo "ea_set -f /in/l_sys /system/etc/r1-strip.sh security.selinux"
  echo "ea_set -f /in/l_r1hw /system/bin/r1-hw-daemon security.selinux"
  echo "ea_set -f /in/l_sys /system/app/R1Home security.selinux"
  echo "ea_set -f /in/l_sys /system/app/R1Home/R1Home.apk security.selinux"
  echo "sif /system/etc/selinux/plat_sepolicy.cil mode 0100644"
  echo "sif /system/etc/selinux/plat_file_contexts mode 0100644"
  echo "sif /system/etc/init/hw/init.rc mode 0100644"
  echo "sif /system/etc/r1-strip.sh mode 0100755"
  echo "sif /system/bin/r1-hw-daemon mode 0100755"
  echo "sif /system/app/R1Home mode 040755"
  echo "sif /system/app/R1Home/R1Home.apk mode 0100644"
  for p in /system/etc/selinux/plat_sepolicy.cil /system/etc/selinux/plat_file_contexts /system/etc/init/hw/init.rc \
           /system/etc/r1-strip.sh /system/bin/r1-hw-daemon /system/app/R1Home /system/app/R1Home/R1Home.apk; do
    echo "sif $p uid 0"
    echo "sif $p gid 0"
  done
} > cmds

echo "== single debugfs pass"
if debugfs -w -f cmds /out/system_v5.img 2>&1 | grep -iE "error|not found|fail"; then
  echo "debugfs reported errors" >&2
  exit 1
fi
echo "== e2fsck -fy"
e2fsck -fy /out/system_v5.img >/dev/null || [ $? -le 1 ]

echo "== read-only mount check"
mount -o ro,loop,noload /out/system_v5.img /m/v5
check() {
  cmp -s "/m/v5$1" "$2" || { echo "MISMATCH $1" >&2; exit 1; }
  l=$(getfattr --only-values -n security.selinux "/m/v5$1" | tr -d '\0')
  [ "$l" = "$3" ] || { echo "LABEL $1: $l" >&2; exit 1; }
}
check /system/etc/selinux/plat_sepolicy.cil /in/plat_sepolicy.cil u:object_r:sepolicy_file:s0
check /system/etc/selinux/plat_file_contexts /in/plat_file_contexts u:object_r:file_contexts_file:s0
check /system/etc/init/hw/init.rc /in/init.rc u:object_r:system_file:s0
check /system/etc/r1-strip.sh /in/r1-strip.sh u:object_r:system_file:s0
check /system/bin/r1-hw-daemon /in/r1-hw-daemon u:object_r:r1hw_exec:s0
check /system/app/R1Home/R1Home.apk /in/R1Home.apk u:object_r:system_file:s0
echo "differences from v4 (expect exactly: daemon, init.rc, plat_file_contexts, plat_sepolicy.cil):"
diff -rq --no-dereference /m/v4 /m/v5 | sed 's#/m/v4#v4#; s#/m/v5#v5#' || true
cd /
umount /m/v5 /m/v4

echo "== e2fsck -fn (unmounted)"
e2fsck -fn /out/system_v5.img | tail -1

echo "== policy compiles with the vendor half (as init does at boot)"
cd /c
debugfs -R "dump /system/etc/selinux/plat_sepolicy.cil /c/plat.cil" /out/system_v5.img 2>/dev/null
debugfs -R "dump /system/etc/selinux/mapping/31.0.cil /c/map/31.0.cil" /out/system_v5.img 2>/dev/null
debugfs -R "dump /system/etc/selinux/mapping/31.0.compat.cil /c/map/31.0.compat.cil" /out/system_v5.img 2>/dev/null
debugfs -R "dump /system/system_ext/etc/selinux/system_ext_sepolicy.cil /c/se.cil" /out/system_v5.img 2>/dev/null
debugfs -R "dump /etc/selinux/plat_pub_versioned.cil /c/pub.cil" /vendor.img 2>/dev/null
debugfs -R "dump /etc/selinux/vendor_sepolicy.cil /c/vendor.cil" /vendor.img 2>/dev/null
# Upstream secilc rejects four system_ext/vendor genfscon overlaps that
# Android's own secilc accepts; drop them for this offline check only.
grep -n '^(genfscon sysfs "/devices/platform/.*musb-hdrc" (u object_r sysfs_usb_plat' se.cil | cut -d: -f1 | sed 's/$/d/' > drop.sed
sed -f drop.sed se.cil > se_check.cil
secilc -m -M true -G -N -c 30 plat.cil map/31.0.cil map/31.0.compat.cil se_check.cil pub.cil vendor.cil -o /tmp/p -f /dev/null
echo "policy OK ($(stat -c %s /tmp/p) bytes)"
