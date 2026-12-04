# R1 — your own AI device, on a Rabbit R1

A Rabbit R1 is a $199 AI gadget with a MediaTek MT6765 inside and RabbitOS on top. This
project takes the device over completely: **its own OS build, its own home screen, and its
own backend** — no Rabbit account, no Google account, no vendor cloud.

The R1 becomes a thin, palm-sized client for AI that runs on *your* server, against *your*
notes, with *your* API keys.

![status](https://img.shields.io/badge/status-working%2C%20in%20progress-yellow)

---

## The idea, in plain language

Rabbit's device only works while Rabbit's servers do. This project moves the brain
somewhere you control and leaves the device as a screen, a microphone, a speaker, and a
camera on a wheel.

Concretely, the R1 gets four things on its wheel:

| Mode | What it does |
|---|---|
| **Ask** | Hold the button, talk, get a spoken answer |
| **See** | Deploy the camera and ask about what it is pointed at, read a document, or scan a QR code |
| **Memo** | Capture a spoken thought into a Markdown note, sorted, on your own disk |
| **Agents** | Hand a job to a local coding agent on your Mac and read back the result |

It is not a phone — no SIM, no cellular. It is a Wi-Fi device that sits on a desk or a
wall. It is exactly as useful as the thing you point it at, and nothing about it depends
on a company staying in business.

## Shape of the system

```
   R1 (thin client)                your VPS, over Tailscale              your Mac
 ┌──────────────────┐            ┌────────────────────────┐        ┌────────────────┐
 │ home app (Java)  │  WebSocket │ gateway (Node/TS)      │  WS    │ bridge daemon  │
 │ mic · speaker    │───────────▶│ STT → LLM → TTS stages │◀──────▶│ local CLI /MCP │
 │ camera · wheel   │◀───────────│ Markdown + SQLite vault│        │ agents         │
 │ root hw daemon   │            │ OTA, job queue, keys   │        └────────────────┘
 └──────────────────┘            └────────────────────────┘
```

- **The R1 stays thin.** It holds no API keys — sensible on a pocketable unlocked device.
  It does audio/camera I/O, draws the UI, and queues captures offline.
- **The gateway holds the intelligence.** Keys, memory, the vault, the OTA endpoint. Model
  or provider swaps are a server change, not a reflash.
- **The Mac bridge is optional.** When the Mac is awake it can run local agents; when it
  is asleep the job waits on the VPS queue.
- **The hardware daemon is a tiny root process** mediating the side button (push-to-talk)
  and the camera stepper over a local socket, so the app itself needs no root.

Full reasoning, including the options that were rejected, is in
[docs/personal-ai-device-design.md](docs/personal-ai-device-design.md).

## What works, honestly

**Verified on real hardware:**

- Bootloader unlock, full 46-partition backup with digests, restore path
- Custom system image flashing, and durability: density, home app, de-Google and HOME pin
  all survive a full `userdata` wipe
- Wheel input (`VOLUME_UP`/`VOLUME_DOWN` from a hall-effect device), tap-to-select
- The home screen as the only launcher, keyguard off, 25 packages stripped, ~3 GB RAM free

**In the tree, less battle-tested:** gateway stages, Mac bridge, hardware daemon, OTA
publisher, vault. Treat these as working code you may have to debug, not as shipped
software.

**Not done yet:** Wi-Fi is not provisioned by the build, so a fresh flash needs a network
set up by hand.

## Trust and privacy, by design

- **Nothing runs on your Mac without your PIN.** Every agent job, whether you
  asked for it, a model decided to queue it, or Muse requested it, waits on the
  R1's AGENT screen with its full prompt until you enter the approval PIN.
- **Approve from the hardware.** The wheel scrolls what you're approving and picks
  PIN digits; the side button enters them. A Muse request can be approved by
  button only after it has been on screen for a moment, and always via the PIN.
- **History and Privacy pages** (SYS screen): every decision, newest first, and
  what left the device today, per outside service (counts and hostnames only).
- **Engine badge.** Each answer card says which AI answered: your own keys
  (Gemini) or Meta's Muse.
- The gateway refuses to listen on a network address with default secrets.

## Is this for you?

Honest answer: **not if you want a one-click install.** It is an afternoon of careful
command-line work, it erases the device, and it voids the warranty the moment you unlock
the bootloader. A mistake can leave the device needing recovery — recovery is documented
and tested, but you are the one doing it.

You will be fine if you can follow a list without skipping the boring steps, and you accept
that you are the support line.

### What you need

An R1 charged past 80% · a USB-C **data** cable (charge-only cables are a common trap) ·
a Mac or Linux PC · ~15 GB free disk for the backup · Docker, Node 20+, JDK 21 and the
Android SDK build-tools for the build.

You do **not** need Rabbit's permission, a developer account, or a Windows driver pack.

## Quick start

Read [docs/NOTES.md](docs/NOTES.md) before you start — it is the engineering journal and it
records every trap, with the evidence, so you do not rediscover them.

```bash
git clone https://github.com/iamantonio/r1-own-os && cd r1-own-os

# 1. Toolchain (macOS)
brew install android-platform-tools libusb python@3.12
python3.12 -m venv ~/tools/mtkvenv && ~/tools/mtkvenv/bin/pip install \
  "git+https://github.com/bkerler/mtkclient"
export DYLD_FALLBACK_LIBRARY_PATH=/opt/homebrew/lib

# 2. Back up EVERYTHING first. Device off, then plugged in.
./tools/backup.sh ./backup
(cd backup && shasum -c SHA256SUMS.txt)     # every line must say OK

# 3. Unlock
~/tools/mtkvenv/bin/mtk da seccfg unlock

# 4. Base images: system.img + vbmeta.img from the r1_escape 20240605 release
#    https://github.com/RabbitHoleEscapeR1/r1_escape/releases

# 5. Fastboot, AVB off, base flash  (vbmeta = bootloader fastboot, system = fastbootd)
~/tools/mtkvenv/bin/python tools/mtkfastboot.py FASTBOOT
fastboot flash vbmeta vbmeta.img
fastboot reboot-fastboot
fastboot format:ext4 userdata && fastboot format:ext4 metadata
fastboot flash system system.img

# 6. Then flash the build from this repo — see docs/NOTES.md for the image recipe.

# 7. Gateway (on the VPS or wherever you host it). Set DEVICE_TOKEN, BRIDGE_TOKEN,
#    ADMIN_TOKEN and a 4-digit APPROVAL_PIN (not 1234, 4321 or one digit repeated) in .env first.
cd gateway && cp .env.example .env && npm install && npm start
npm test        # stream parser, TTS pipeline and an end-to-end smoke test

# 8. Point the R1 at it (adb; any other app is refused)
adb shell am broadcast -n com.av.r1.home/.ConfigReceiver -a com.av.r1.home.ACTION_CONFIG \
  --es gateway_url http://<gateway>:8787 --es token <DEVICE_TOKEN>

# 9. Mac bridge as a login agent (restarts if it dies)
cd mac-bridge && npm install && launchd/install.sh
```

Docker: `docker build -f gateway/Dockerfile .` builds a runnable gateway image.
Pass the secrets as environment variables and keep the state on volumes:

```bash
docker run -d -p 8787:8787 \
  -e DEVICE_TOKEN=... -e BRIDGE_TOKEN=... -e ADMIN_TOKEN=... -e APPROVAL_PIN=... \
  -v r1-config:/app/config -v r1-vault:/app/vault -v r1-muse:/app/muse-state \
  r1-gateway
```

`/app/config` holds settings the gateway writes back, including a revoked device
token. After a revoke, the old `-e DEVICE_TOKEN` stops working even though it is
still passed in; set a new one with `-e` to replace it.

On-device wake word: `launcher/fetch-wakeword.sh` downloads ONNX Runtime (MIT) and
openWakeWord's "Hey Jarvis" model into `launcher/third_party/` (checksums pinned,
not committed), and `launcher/build.sh` packages them (the APK grows from about
0.2 MB to 9.9 MB). The wake word listens only when you turn it on in SYS and the R1
is docked on USB power. openWakeWord's code is Apache-2.0, but its pretrained models
are CC BY-NC-SA 4.0: fine for your own device, not for a product you sell.
`launcher/tests/wakeword-test.sh` checks detection and false triggers on a Mac
(`./fetch-wakeword.sh --test-runtime` first). Without the fetch, the build falls back
to the old energy detector, which also fires on other speech.

## Repo map

```
launcher/     thin client: Java, no Gradle, raw aapt2/d8 build (runs the Muse
              gadget conformance test when muse-sdk/ is present)
hw-daemon/    root helper: side-button PTT + camera stepper over a unix socket
gateway/      Node/TS backend: session, STT/LLM/TTS stages, vault, OTA, tools
mac-bridge/   outbound daemon that runs local CLI/MCP agents when the Mac is awake
shared/       the WebSocket protocol both ends speak
rom/          what gets baked into the image (boot script, init hook, logo)
tools/        backup, recover, fastboot bootstrap, lpunpack, OTA publish
docs/         design document + engineering notes
ota/          published APK + latest.json manifest
```

Not committed: `backup/`, `images/`, `*.img`, `node_modules/`, `.env`, `muse-sdk/`.

## Things that will bite you

Short version — details and evidence in [docs/NOTES.md](docs/NOTES.md):

- **ADB is off on stock** (`persist.sys.usb.config=none`, killed by `tech.rabbit.judy`).
  There is no USB-debugging toggle; the BROM/preloader download agent is the only door.
- **`system.img` cannot be mounted read-write** (the `shared_blocks` feature) and
  `e2tools` corrupts it. Edit with a single `debugfs` pass, then verify by read-only mount
  and a clean `e2fsck -fn` **before flashing**. Flashing an unverified image bricks the
  boot.
- **Services in `/system/etc/init/*.rc` are never parsed** on this GSI. Use a service in
  `init.rc` with `seclabel u:r:su:s0`.
- **`wm density` beats `build.prop`** — the vendor prop loads later and wins.
- **The wheel is `VOLUME_UP`/`VOLUME_DOWN`**, and `MediaSessionService` steals it unless
  you consume it.

## Recovery

```bash
./tools/recover.sh ./backup      # device off, then plugged in
```

`system` is a logical partition, so the daemon cannot write it — recovery restores the
whole `super` partition and the boot chain. Rabbit also publish factory images at
[rabbit-hmi-oss/firmware](https://github.com/rabbit-hmi-oss/firmware).

## Credits

[mtkclient](https://github.com/bkerler/mtkclient) · the
[RabbitHoleEscapeR1](https://github.com/RabbitHoleEscapeR1) org (`r1_escape`,
`device_rabbit_r1`, `vendor_rabbit_r1`) · David Buchanan's
[R1 boot writeup](https://www.da.vidbuchanan.co.uk/blog/r1-jailbreak.html).

## License

MIT — see [LICENSE](LICENSE). Rabbit's kernel is GPLv2, AOSP is Apache-2.0.
No warranty, no support from Rabbit.
