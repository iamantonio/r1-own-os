# R1 own-OS — engineering notes

Target: replace RabbitOS with our own AOSP-derived OS. Not a de-Rabbit theme; the
Rabbit software stack goes away entirely. Intelligence lives on our own backend
(tailnet gateway); the device image stays thin: UI, audio, network, updater.

## Device

- MediaTek MT6765 (Helio P35), 4 GB RAM, 128 GB eMMC, board `k65v1_64_bsp`
- A/B slots, dynamic `super`, AVB2 with `vbmeta` / `vbmeta_system` / `vbmeta_vendor`
- Lock state in `seccfg` (MTK `MMMM` blob, flag at 0xC, 1 = locked)
- Stock USB is disabled by design: `persist.sys.usb.config=none` on all partitions.
  ADB is force-killed by `tech.rabbit.judy`. Only the preloader window is usable.
- Entry is the BROM/preloader download agent (mtkclient), **not** fastboot/adb.

## State as found

- Build loop: `MT65xx Preloader` / `0e8d:20ff r1` enumerating every 2–8 s, dying each
  time. Caused by a flat cell plus a **failed OTA** — `super` carries live COW
  snapshots (`system_a-cow`, `vendor_a-cow`, `product_a-cow`) and `system_a` is
  fragmented into 4 extents.
- Device system is Android 13, `eng.ubuntu.20250912.131743`, 2025-09-12 — NEWER than
  the newest public firmware (v0.8.293, Android 12, May 2025). The public zip is not
  a faithful copy; only `backup/` is.

## Done

- Firmware v0.8.293 downloaded, verified, `super` expanded, RabbitLauncher.apk (106 MB)
  + RabbitIme pulled. Kernel source cloned (4.19.191, defconfig `k65v1_64_bsp`).
- `boot.img` unpacked; `fstab.mt6765` and `default.prop` analysed.
- Live GPT read from the device via DA (`recon/live_gpt.txt`, 47 partitions).
- **Full dump of 46 partitions** (all but `userdata`), digests verified 46/46 OK.
- **Bootloader UNLOCKED, verified.** `seccfg` written via DA, lock flag 0x01 -> 0x03
  (SecCfgV4: 1 = locked, 3 = unlocked), trailing checksum re-hashed to match.
  Original blob kept as `backup/seccfg.img` for relock. Post-state at
  `recon/seccfg_after_unlock.img`. Relock with `mtk da seccfg lock`.

## ROM staged (bootstrap base)

Community AOSP-13 **userdebug with GMS**, built by agentf 2024-06-04 — the R1 Escape
release. Purpose: prove the boot chain, display, touch and radio on our own image
before layering our surface. Not the end product.

- `rom/system.img` — ext4, 3.4 GB, sha256 of the `.xz` recorded alongside
- `escape_vbmeta.img` — AVB flags `0x2` (verification disabled) vs factory `0x0`
- `mtkfastboot.py` — retries past stale preloader ports; the upstream
  `mtkbootcmd.py` opens the port with no read timeout and hangs on a dead node

## Flash sequence (adapted from upstream; DA over fastboot, no Windows/Linux needed)

1. `python mtkfastboot.py FASTBOOT` (device off, then plug in)
2. `fastboot getvar all` — read-only probe
3. `fastboot flashing unlock` — expect already-unlocked (seccfg done via DA)
4. If `flashing unlock` refuses, patch `backup/frp.img` last byte to `0x01` and
   write it back via DA, then retry
5. `fastboot -w` — **wipes userdata**
6. `fastboot flash --disable-verity --disable-verification vbmeta escape_vbmeta.img`
7. `fastboot reboot-fastboot`
8. `fastboot flash system system.img`
9. `fastboot reboot`

## FLASHED — custom OS base boots

- `vbmeta_a` flashed with escape image (AVB verification disabled). Note: vbmeta is a
  PHYSICAL partition, so it only writes in bootloader fastboot, not fastbootd.
- `system_a` flashed (13 sparse chunks, 152 s). `userdata` + `metadata` formatted ext4.
- Bootloader had rolled back to slot **a** after exhausting retries on the failed
  b-side OTA; we stay on a and keep vbmeta/system consistent with it.
- `fastboot -w` does nothing here — stock fastbootd has no wipe task for physical
  partitions. Use `fastboot format:ext4 userdata` / `metadata` instead.
- Result: boots AOSP 13 userdebug (`rabbit/gsi_r1/r1:13/TQ3A.230805.001.S1/
  eng.agentf.20240604.204217`), `sys.boot_completed=1`, adb root available.
- Historical note: `fastboot flashing unlock` errors "not allowed" once seccfg is
  already unlocked — that is expected, not a failure.
- Display: 480x640 @ density 320, ORIENTATION_0. Side button + scroll wheel handled by
  `com.rabbitescape.keyhandler` and `com.rabbitescape.stepmotor` from the device tree.

## Our own surface (work in progress)

`launcher/` — `com.av.r1.home`, wheel-driven home screen. Built with raw SDK tools
(`aapt2` + `javac` + `d8` + `zipalign` + `apksigner`, no Gradle), signed with a local
debug keystore, installed, set as HOME and verified focused.

- Wheel arrives as `och1970_holl_key` -> scanCode 103/108, which this build maps to
  **`KEYCODE_VOLUME_UP` / `KEYCODE_VOLUME_DOWN` (not dpad)**. `MediaSessionService` takes
  volume keys by default, so the app must consume them in `onKeyDown` or the rocker
  steals navigation. Verified: selection moves and stream volume stays put.
- `KeyEvent.KEYCODE_UP`/`KEYCODE_DOWN` do not exist — use `DPAD_*` or the volume codes.
- Layout gotcha: a `WRAP_CONTENT`-height column with a `height=0, weight=1` scroller
  collapses to zero height and nothing draws. Fixed by making one ScrollView the whole
  content with the header inside it — no weight maths.
- Selection is mirrored into `contentDescription="selected"` so uiautomator can assert it
  instead of eyeballing screenshots.
- Touch works on this panel (`mtk-tpd`), so tap-to-select is real; the side button is
  only `KEY_POWER` (single button, no separate select).
- Density is `wm density 280` (runtime override, lost on userdata wipe — bake into the
  ROM later). GMS is stripped via `pm disable-user`, also lost on wipe.

## Image editing rules (learned the hard way)

`system.img` carries the `shared_blocks` feature. Consequences:

- **It cannot be mounted read-write.** `tune2fs -O ^shared_blocks` reports "not supported"
  even on e2fsprogs 1.47.2, so read-only mount only.
- **`e2tools` corrupts it** (directory tree, fsck can't recover the writes).
- Use `debugfs -w -f cmdfile` and put **every** change and every `ea_set` in the SAME
  pass. A second debugfs pass over the same image broke `/system/app/R1Home`
  ("Ext2 inode is not a directory") but ro-mount still *appeared* to work — so an image
  that looks fine can be broken.
- Always `e2fsck -fy`, then **verify by ro mount** (list the dir, md5 the APK, clear the
  flag), then `e2fsck -fn` must pass all 5 passes before flashing. Flashing an
  unverified image is what bricked the boot and cost a recovery cycle.
- Inodes are nearly exhausted: ~6973/7200 used. Do not add many files.
- `ro.sf.lcd_density` in system build.prop is **shadowed** by vendor's 320 (vendor props
  load later). Set density at runtime from the boot script instead of by prop.

## Durability: VERIFIED across a full userdata wipe

Baked into `system_edit.img` and proven by formatting `userdata`+`metadata`, rebooting,
and re-checking with no adb assistance:

- app loads from `/system/app/R1Home/R1Home.apk` (system app, survives wipe)
- `wm density 280` re-applied by the boot script
- 25 packages re-disabled (24 Google + `com.android.launcher3`)
- keyguard disabled, `home_component` pinned, `device_provisioned=1`
- lands on our home with no chooser and no lock screen

### What actually works for autostart (several things do NOT)

- `/system/etc/init/*.rc` is **not parsed** on this GSI — a service defined there never
  registers (`init.svc.*` stays empty). Do not use it.
- `exec` inside `on property:sys.boot_completed=1` in `init.rc` parses but never runs.
- A top-level **`service`** appended to `/system/etc/init/hw/init.rc` with
  `class late_start` + `seclabel u:r:su:s0` + `oneshot` DOES work.
- `cmd package set-home-activity` reports "Success" but leaves `home_component` null.
  Use `settings put secure home_component <pkg>/<activity>` instead.
- `am start ... --user 0` and `settings put ...` need the explicit `--user 0` / secure
  namespace from an init context.
- Disabling `com.android.launcher3` is what actually removes the HOME chooser.

## SELinux domain for r1-hw-daemon (system_v5.img)

`rom/build-system-image.sh` builds `rom/system_v5.img` in one debugfs pass over the
pristine `system.img`: v4's changes (R1Home, r1-strip.sh, the r1cfg/r1hw services)
plus the `r1hw` domain (`rom/sepolicy/r1hw.cil`), the daemon labelled `r1hw_exec`,
`seclabel u:r:r1hw:s0`, and the hardened daemon from `hw-daemon/build/`. It checks the
result (fsck, ro mount, labels, policy compiled with the vendor half).

Phase A keeps the domain **permissive**: it is named and audited, nothing is denied.
This device already compiles its policy at boot (the system and vendor
`plat_sepolicy_and_mapping.sha256` differ), so the edited CIL is what loads.

Flash together, with the R1 on USB:
1. `adb shell getenforce`. If it says **Permissive**, the whole device is permissive and
   phase A proves nothing about enforcing; if **Enforcing**, phase A matters as written.
2. Confirm the device runs v4, since v5 is built from v4's files: compare
   `md5sum /system/etc/r1-strip.sh /system/etc/init/hw/init.rc /system/app/R1Home/R1Home.apk`
   with the copies in `system_v4.img`. **If any differ, stop** and rebuild from the
   device's actual files (the repo's `rom/r1-strip.sh` is newer than v4's copy).
3. `(cd backup && shasum -c SHA256SUMS.txt)` passes; `tools/recover.sh` is the way back.
4. `adb reboot fastboot`, `fastboot flash system rom/system_v5.img`, `fastboot reboot`.
5. After boot: `adb shell ps -AZ | grep r1-hw-daemon` shows `u:r:r1hw:s0`; side button
   PTT, camera motor and an OTA install still work.
6. Collect accesses for phase B, both from the daemon and toward it:
   `adb shell "dmesg | grep -E 'avc:.*(scontext|tcontext)=u:r:r1hw'"` (and
   `logcat -b all | grep avc`) while exercising PTT, motor, sleep and an OTA. Denials
   with `tcontext=u:r:r1hw` come from other domains (e.g. system_server) and need rules
   even in phase A. Phase B replaces `typepermissive` with the allow rules and is
   flashed the same way.

### Flashed 2026-12-03 (phase A), and what phase B needs

- Device was Enforcing and ran v4's files exactly; v5 flashed to `system_a`, booted.
- First flash: the launcher could not reach the daemon ("EOF during auth"). netd tags
  every accepted socket through fwmarkd and was denied on r1hw's sockets (enforced, on
  netd's side), so accept() failed. Fix: `r1hw` in `netdomain` plus netd's accept rule
  (as for su). Reflashed; then all verified on the device: daemon in `u:r:r1hw:s0`,
  launcher connected, camera motor 90/180, side-button sleep/wake via uinput, OTA 24 -> 25
  through the daemon (signature pin passed), a direct daemon `pm install`, zero enforced
  denials toward or from r1hw.
- Everything the permissive domain logged across two full boots (the complete list of
  what existing policy doesn't already allow):
  input_device dir search, chr_file ioctl/open/read; uhid_device chr_file ioctl/open/write;
  sysfs_motor file open/read/write; package_service find; self capability
  dac_override/dac_read_search; shell_data_file dir+file (token copy in /data/local/tmp);
  system_data_file dir create/add_name/remove_name/write, file unlink (/data/local/r1-ota);
  init noatsecure.
- Phase B (enforcing) as a straight allow-list of that was NOT clean: noatsecure,
  dac_override/dac_read_search, shell_data_file and system_data_file writes, and (hidden
  by dontaudit while permissive) any access to app_data_file all trip platform
  neverallows.

### Phase B: enforcing, flashed and verified 2026-12-03

The daemon was redesigned so its domain needs nothing the platform forbids:
- **No token file.** It identifies the launcher by the uid owning the connecting socket
  (`/proc/net/tcp{,6}`, labelled `proc_net_tcp_udp`) against com.av.r1.home's uid from
  `/data/system/packages.list`. It never touches the app's files.
- **OTA streamed.** The launcher sends `ota_install_stream` (sha256, size, then the raw
  APK) over the socket; the daemon hashes those bytes and pipes them to
  `pm install -S` (bounded at 2 min). No staging folder. Launchers from 0.19.0 stream
  when the daemon announces `caps:["ota_stream"]`, and fall back to the old path-based
  command for older daemons; this daemon answers that command with
  `use_ota_install_stream`.
- **Groups instead of DAC override:** the service runs with `package_info` (to read
  packages.list) and `net_bt_admin` (to open /dev/uinput).
- **Rules** (`rom/sepolicy/r1hw.cil`, no `typepermissive`): input devices, uinput, the
  motor, `/proc/net/tcp{,6}` (`proc_net_tcp_udp`) and packages.list reads, running `pm`
  (sh, cmd) with binder to servicemanager and system_server, plus the peer rules (netd,
  system_server) and `dontaudit init noatsecure`. The identity check takes only
  established loopback rows with a live inode and re-checks the peer after the lookup.
  `rom/build-system-image.sh` now also compiles with neverallow checks and fails unless
  the failures equal the stock policy's (66 on this vendor) with none for r1hw.

Found on the device while enforcing, one flash each: app_data_file getattr (dontaudit'd
in phase A), the packages.list DAC check, `/proc/net/tcp`'s own label, exec of `pm`,
binder to servicemanager, and /dev/uinput's group. Final checks with zero denials:
launcher connected, shell refused (`not_launcher`), camera motor, side-button
sleep/wake through uinput, a streamed OTA install, and a wrong hash rejected.

**Order for a fresh device:** install launcher 0.19.0 or later before flashing this
image; an older launcher can't connect without its token file or install OTAs.
Fallback images (gitignored): `rom/system_v5a_permissive.img` (phase A), then
`rom/system_v4.img`.

### Voice latency (measured 2026-12-03)

Release to first audio on the R1: about 9 s when Muse answers (engine auto: Meta's
round trip), 2.1-3.1 s through Gemini directly. On the VPS with the gateway's own code:
Gemini's first output takes 1.2-2.5 s on the audio input (the transcript and first
sentence arrive together), ElevenLabs adds about 240 ms, and prompt size (about 6000
chars of vault context) makes no measurable difference. The gateway adds no waiting of
its own before the model. Under 0.8 s needs a different architecture (a realtime
model that answers while you speak, or on-device STT plus a faster text model).

**Engine "live" (Gemini Live API), measured on the R1:** release -> first audio 73-171 ms
(gateway: 46-148 ms after turn_end), three spoken turns via the side button. The Live
session opens at turn start and gets the audio while the user speaks, so the model has
most of the work done by the time they let go. VPS probe with no trailing silence:
0.6-0.7 s. Trade-offs: Gemini's own voice, no tools; photos, typed text and a Live
failure before audio use the normal pipeline. It's an engine choice, not the default.

If it does not boot (a policy that fails to compile sends init back to the bootloader):
`fastboot reboot fastboot`, then `fastboot flash system rom/system_v4.img`, `fastboot reboot`.
`tools/recover.sh` is the last resort: it restores the day-one `backup/` (stock super
and vbmeta), so it undoes the GSI and needs the base flash redone.

## Cellular on T-Mobile-network SIMs (system_v6.img)

Cellular dropped about 2 minutes after attach on a Mint SIM and stayed down until
airplane mode was toggled. The modem attached as a voice-centric phone. This R1
can't do VoLTE (the vendor lacks MediaTek's IMS stack), so after T-Mobile's detach it
gave up on LTE. `rom/cell/README.md` has the diagnosis and why VoLTE is off the table.
The fix is data-centric attach (`AT+CEMODE=2`), applied on every boot by
`/system/etc/r1-cell.sh`. `rom/build-system-image.sh` builds `rom/system_v6.img`
(v5 plus `rom/cell`) and checks that v6 differs from v5 only in `init.rc` and
`r1-cell.sh`.

Flash: `adb reboot fastboot`, `fastboot flash system rom/system_v6.img`,
`fastboot reboot`. Roll back the same way with `rom/system_v5.img`.

## Off-mode charging (KPOC) bypass

When powered off and plugged into a charger (or recovering from a drained battery),
LK checks `off-mode-charge` in the `para` partition. With the factory default (`1`),
it boots into MediaTek KPOC (`kpoc_charger`, USB `0e8d:20ff` HID-only, rabbit
hamster-wheel animation), where the side button can fail to hand off to Android.

`fastboot oem off-mode-charge 0` is rejected by LK (`not support on security`), so
`tools/set-off-mode-charge.py 0` patches `off-mode-charge=0` directly in the
`ENV_v1` block at `0x20000..0x24000` of `/dev/block/by-name/para` over `adb root`,
recomputes the 32-bit byte-sum checksum at `0x23ffc`, and verifies by SHA-256
read-back. Verified with `adb shell reboot -p` while on USB: LK bypasses KPOC and
boots straight into normal Android (`ro.bootmode=normal`). Persists across reboots,
OTAs, and `system` flashes.

## Restore
`tools/backup.sh` is idempotent and re-runnable. To restore, write parts back with
`~/tools/mtkvenv/bin/mtk w <part> <file>`; `super` is the big one. `userdata` was not
dumped (~114 GB) — it is rebuilt by factory reset.

## Toolchain notes

- mtkclient 2.1.4 in `~/tools/mtkvenv` on Python 3.12 (3.9 lacks `X | None`).
- macOS has no libfuse and macFUSE needs a kext; `mtkdafs.py` is patched with a
  `sys.modules` shim so the CLI imports without FUSE. Dumps do not need the mount.
- No `lpunpack`/ext4 mount on macOS: `tools/lpunpack.py` parses LP metadata directly.
  Geometry sits at 0x1000 mirrored at 0x2000, metadata at 0x3000, geometry field
  offsets 40/44/48.
