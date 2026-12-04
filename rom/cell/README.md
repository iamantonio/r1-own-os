# Cellular on T-Mobile-network SIMs (Mint)

## Symptom
With a Mint SIM (PLMN 310240, on T-Mobile's 310260 network), LTE data connects and
then drops about two minutes later. It stays down until airplane mode is toggled.
Rabbit's own SIM page says the R1 "might have connectivity issues" on T-Mobile-network
carriers and lists Mint.

## Cause
The radio log (`adb logcat -b radio`) shows the network ending the session, not
Android:

- About 118 s after attach: `+CGEV: NW PDN DEACT`, then `NW DETACH` with EMM cause
  #9, followed by #13, #15 and #11.
- The modem then leaves LTE (`+EOPS: 0,2,"310260",1`) and keeps searching. Only a
  radio power-off clears that state, which is why toggling airplane mode helps.
- The modem attached as a **voice-centric** device: `AT+CEMODE: 1` (CS/PS mode 1),
  `AT+CEUS: 0`, `AT+CEVDP: 3` (VoLTE preferred). A voice-centric device that can't get
  voice service on LTE gives up on LTE (3GPP TS 24.301). T-Mobile has no 3G to fall
  back to, and this R1 cannot do VoLTE (below).

## Fix
Attach as a **data-centric** device, like a tablet or hotspot: `AT+CEMODE=2`
(CS/PS mode 2, which keeps SMS). Tested 2026-12-04: over 8 minutes on cellular there
was one network detach, the modem stayed on LTE and data was back in about 3 s. Before
the change, the same detach left it stuck until airplane mode was toggled.

`r1-cell.sh` runs on every boot (init service `r1cell`, started on boot_completed).
It asks the modem for its mode through rild's AT channel `/dev/radio/atci1` (rild
puts the reply in the radio log, not on the pty). If the mode isn't 2, it sets it and
re-attaches by toggling airplane mode, unless airplane mode is already on.
Check it with `adb shell 'su 0 logcat -d -s r1cell'`.

To undo: send `AT+CEMODE=1` the same way and toggle airplane mode.

## Why not VoLTE
VoLTE can't work with Rabbit's vendor image. At startup `volte_imsm_93` sets "IMS not
supported" for good unless `/vendor/bin/volte_imcb` exists, and the vendor partition
ships without MediaTek's IMS SIP stack (`volte_imcb`, `volte_ua`, `volte_stack`). An
earlier v6 turned on everything else, so the modem received a VoLTE-enabled config,
but registration still never happened. Those pieces were then removed. For reference,
these were the other blockers:

1. `/vendor/etc/init/hw/init.project.rc` resets every IMS prop when
   `persist.vendor.ims_support` becomes `1`. (`01` gets past it: rild and ImsService
   read the prop with `atoi` / `getInt`.)
2. The system doesn't declare `android.hardware.telephony.ims`, so Android 13 never
   creates the ImsResolver.
3. TeleService's `config_ims_mmtel_package` is empty.
4. MediaTek's ImsService crashes on start: it probes unlabeled AIDL radio names with
   `ServiceManager.isDeclared()`, the lookup is denied, and the call throws.
5. `config_device_volte_available` is false (`persist.dbg.volte_avail_ovr=1`
   overrides it).

Getting VoLTE back would mean adding a MediaTek IMS stack that matches this modem
firmware (`MOLY.LR12A.R3.MP.V230`).
