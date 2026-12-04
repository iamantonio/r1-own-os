#!/system/bin/sh
# Re-applies the GMS strip and R1 personal AI defaults after a wipe, and fast-paths normal boots.
# Idempotent: safe to run on every boot.

for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30; do
    [ "$(getprop sys.boot_completed)" = "1" ] && break
    sleep 1
done

SENTINEL="/data/system/.r1_strip_v3_done"

if [ ! -f "$SENTINEL" ]; then
    # Disable Play Store BEFORE GMS so Vending cannot revive GMS, plus DeskClock (10-min IndexingJobService hang)
    for p in \
        com.android.vending \
        com.google.android.gms \
        com.google.android.gsf \
        com.google.android.deskclock \
        com.google.android.tts \
        com.google.android.calendar \
        com.google.android.contacts \
        com.google.android.setupwizard \
        com.google.android.partnersetup \
        com.google.android.onetimeinitializer \
        com.google.android.feedback \
        com.google.android.gms.location.history \
        com.google.android.gms.supervision \
        com.google.android.configupdater \
        com.google.android.apps.maps \
        com.google.android.apps.photos \
        com.google.android.apps.docs \
        com.google.android.gm \
        com.google.android.apps.messaging \
        com.google.android.youtube \
        com.google.android.apps.wellbeing \
        com.google.android.marvin.talkback \
        com.google.android.apps.safetyhub \
        com.google.android.apps.restore \
        com.google.android.projection.gearhead \
        com.google.android.googlequicksearchbox \
        com.google.android.apps.turbo \
        com.google.android.tag \
        com.android.printspooler \
        com.google.android.printservice.recommendation \
        com.android.dreams.basic \
        com.android.wallpaper.livepicker \
        com.android.wallpaperbackup \
        com.android.calllogbackup \
        com.android.sharedstoragebackup \
        com.android.backupconfirm \
        com.android.traceur \
        com.android.cellbroadcastreceiver \
        com.android.cellbroadcastreceiver.module \
        com.android.cellbroadcastservice \
        com.android.launcher3
    do
        pm disable-user --user 0 "$p" >/dev/null 2>&1
    done

    # Pre-grant R1 Thin client hardware permissions
    for perm in \
        android.permission.RECORD_AUDIO \
        android.permission.CAMERA \
        android.permission.BLUETOOTH_ADVERTISE \
        android.permission.BLUETOOTH_CONNECT
    do
        pm grant com.av.r1.home "$perm" >/dev/null 2>&1
    done

    setprop persist.sys.timezone America/Chicago
    settings put secure lockscreen.disabled 1
    settings put global device_provisioned 1
    settings put secure user_setup_complete 1
    settings put secure immersive_mode_confirmations confirmed
    settings put secure home_component com.av.r1.home/.HomeActivity

    # Keep cellular radio enabled for SIM data; enable Wi-Fi, keep Bluetooth off until paired
    settings put global airplane_mode_radios cell,bluetooth,nfc,wimax
    settings put global airplane_mode_toggleable_radios bluetooth,wifi,nfc
    settings put global airplane_mode_on 0
    settings put global mobile_data 1
    dumpsys deviceidle whitelist +com.tailscale.ipn >/dev/null 2>&1
    dumpsys deviceidle whitelist +com.av.r1.home >/dev/null 2>&1
    svc wifi enable >/dev/null 2>&1
    svc bluetooth disable >/dev/null 2>&1

    touch "$SENTINEL"
fi

# Location for the r1.location skill (GPS via the MediaTek GNSS HAL; Wi-Fi/cell
# results also need it). Outside the sentinel so already-provisioned devices get it.
# The gateway's LOCATION_SHARING=off is the kill switch; the app only reads location
# when the gateway asks.
pm grant com.av.r1.home android.permission.ACCESS_FINE_LOCATION >/dev/null 2>&1
pm grant com.av.r1.home android.permission.ACCESS_COARSE_LOCATION >/dev/null 2>&1
cmd location set-location-enabled true >/dev/null 2>&1

# No navigation bar: bottom-edge swipes belong to the launcher's ASK menu, and a side
# press (sleep) in another app returns home. init reads /data/local.prop (userdebug) before
# system_server, so after a wipe this takes effect from the next boot. Undo: delete it, reboot.
if ! grep -q '^qemu.hw.mainkeys=1' /data/local.prop 2>/dev/null; then
    echo 'qemu.hw.mainkeys=1' >> /data/local.prop
    chown root:root /data/local.prop
    chmod 644 /data/local.prop
fi
# The side button double press belongs to the launcher (Edison <-> Android Settings),
# not Android's camera shortcut.
settings put secure camera_double_tap_power_gesture_disabled 1
# Mic/camera privacy indicators pull the status bar over the full-screen launcher every
# time Edison listens; the owner chose to turn them off (device-wide).
device_config put privacy camera_mic_icons_enabled false

# vendor build.prop sets ro.sf.lcd_density=320 and loads after system, so ensure 280
wm density 280
am start -a android.intent.action.MAIN -c android.intent.category.HOME --user 0
