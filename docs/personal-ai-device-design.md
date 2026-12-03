# Personal AI Device on Rabbit R1 — Design Document

This document specifies the complete architecture, hardware control layer, network protocol, storage model, security boundary, and deployment pipeline to turn an unlocked, AOSP-13 Rabbit R1 into a personal AI device. The system splits cleanly into four components: an ultra-lean Android **Thin client** (`com.av.r1.home`, built with raw SDK tools in Java 11 + OkHttp) paired with a tiny root **Hardware daemon** (`r1-hw-daemon`) on the R1; a 24/7 TypeScript/Node.js **Gateway** on a small Linux VPS over Tailscale backed by Google Gemini behind modular STT/LLM/TTS adapters and a plain Markdown + SQLite FTS vault; and a lightweight outbound-connecting **Mac bridge daemon** that runs local CLI/MCP agents when the user's Mac is awake while queuing tasks on the VPS when asleep.

---

## Terms

- **Gateway**: The user-owned 24/7 TypeScript/Node.js backend service running on a small Linux VPS over Tailscale that holds API keys, persistent memory, the Markdown/SQLite vault, the agent job queue, and signed APK updates while the R1 stays thin. *Avoid: Rabbit Hole, vendor cloud.*
- **Thin client**: The custom Android launcher app (`com.av.r1.home`) on the R1 responsible only for hardware I/O (mic, speaker, stepper camera, wheel, side button, haptics), offline capture queuing, and minimal UI. *Avoid: RabbitOS, full ROM.*
- **PTT**: Push-to-talk triggered by holding the R1's physical side button (`KEY_POWER` intercepted by the Hardware daemon), acting on whichever Mode is currently active instead of always-on wake-word listening. *Avoid: power button.*
- **Mode**: One of the R1's four wheel-selectable top-level functions (`Ask`, `See`, `Memo`, `Agents`) that determines what holding `PTT` does and whether the camera motor deploys. *Avoid: app, tab.*
- **Hardware daemon**: A small static native root process (`r1-hw-daemon`) started from `/system/etc/init/hw/init.rc` (`seclabel u:r:su:s0`) that mediates `KEY_POWER` `PTT` events, `/sys/devices/platform/step_motor_ms35774/orientation` camera positioning, and verified `pm install -r` self-updates over a local Unix socket so the Thin client APK remains unprivileged. *Avoid: KeyHandler APK patch, su shell spam.*

---

## Why

Turn the unlocked AOSP-13 Rabbit R1 into the user's own personal AI device, replacing RabbitOS entirely with a custom Thin client and user-owned intelligence that handles day-to-day voice and vision Q&A, frictionless second-brain capture, and remote monitoring/approval of personal AI agents.

---

## Locked decisions

### 1. Brain placement and Thin client split (Q2)

**Decision:** Run all AI inference, credentials, memory, and tool execution on a personal **Gateway** reached over Tailscale, keeping the R1 as a **Thin client** that handles only audio/camera I/O, local offline capture queuing, and UI rendering.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| **A. Personal Gateway over Tailscale (thin R1 client)** | **good** | **good** | **mixed** | **good** |
| B. Direct-to-cloud from the R1 APK | good | mixed | poor | mixed |
| C. Fully on-device local AI on MT6765 | poor | poor | good | good |

**Why chosen and trade-offs:** Keeping intelligence on a personal Gateway keeps API keys off a pocketable unlocked `userdebug` device, allows attaching private MCP servers, personal notes, and Mac coding agents, and turns model/provider swaps into server configuration changes rather than APK reflashes. Its weakest axis is **risk**: live device intelligence depends on the Gateway host and Tailscale tunnel staying reachable (addressed by hosting the Gateway on a 24/7 VPS in Decision 4 and keeping an offline capture queue in Decision 5).

**Rejected options:**
- **B (Direct-to-cloud from APK):** Lost on *risk* and *technical correctness* because storing cloud API keys on an unlocked pocket device exposes credentials if lost, and the R1 still cannot run private local tools, persistent Markdown sync, or Mac agent bridging without a server.
- **C (Fully on-device local AI):** Lost decisively on *user experience* and *technical correctness* because the MT6765 (8× Cortex-A53, 3.7 GB RAM, no modern NPU) cannot run capable LLMs at acceptable speed or quality.

---

### 2. Modular voice pipeline (Q3)

**Decision:** Use a modular **STT → LLM + tools/MCP → streaming TTS** pipeline on the Gateway rather than coupling the device to a monolithic speech-to-speech API.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| A. Native speech-to-speech (Gemini Live / OpenAI Realtime) | good | mixed | mixed | poor |
| **B. Modular pipeline (STT → any LLM with tools/MCP → streaming TTS)** | **mixed** | **good** | **good** | **good** |
| C. Hybrid (S2S for live talk/vision + modular LLM for agents) | good | mixed | mixed | mixed |

**Why chosen and trade-offs:** A modular stage pipeline guarantees full freedom to swap between Gemini, Claude, OpenAI, or local models per task, delivers reliable structured tool/MCP calling and vault retrieval, avoids vendor lock-in, and keeps recurring per-turn costs very low. Its weakest axis is **user experience**: expect ~1–2 seconds before first spoken audio and slightly less conversational inflection than native speech-to-speech, mitigated by streaming TTS chunks immediately over WebSocket and playing crisp haptic cues (`CLICK` on record start, subtle tick on processing).

**Rejected options:**
- **A (Native speech-to-speech):** Lost on *cost*, *risk*, and *technical correctness* due to significantly higher per-minute realtime audio billing, lock-in to providers offering realtime audio sockets, and rougher integration with complex multi-step tool/agent workflows.
- **C (Hybrid):** Lost on *technical correctness*, *risk*, and *cost* because maintaining two distinct voice pipelines and keeping conversation state synchronized across both adds unnecessary v1 complexity.

---

### 3. Physical ergonomics: wheel-selected Modes, single-purpose PTT, and privacy-parked camera (Q4)

**Decision:** Use the scroll wheel (`och1970_holl_key`) to switch between the four top-level **Modes** (`Ask`, `See`, `Memo`, `Agents`) and navigate cards within them. Holding the physical side button (`PTT`) always acts on the currently selected Mode; a short press wakes the screen or interrupts/barges in on active TTS playback; a 5-second hold passes through to power/sleep. The rotating camera (`step_motor_ms35774`) deploys to `180°` (rear-facing, with an on-screen tap toggle to `0°` front-facing if needed) **only** while in `See` Mode and automatically parks at `90°` (physically obscured privacy position) whenever leaving `See` Mode or sleeping.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| A. Eyes-free button gestures (hold = voice, double-press = vision) | good | mixed | mixed | good |
| **B. Wheel-selected Modes + single-purpose PTT** | **mixed** | **good** | **good** | **good** |
| C. Hands-free wake word (`Sherpa-ONNX`) + button for vision/sleep | mixed | mixed | mixed | poor |

**Why chosen and trade-offs:** With four distinct Modes (`Ask`, `See`, `Memo`, `Agents`), overloading one side button with multi-tap gestures does not scale, whereas the tactile scroll wheel already excels at mode/card selection. Mode-first keeps `KEY_POWER` interception deterministic (short press vs hold), prevents accidental camera motor activations in a pocket, and guarantees physical camera privacy outside `See` Mode. Its weakest axis is **user experience**: snapping a photo while in `Ask` Mode requires rolling the wheel to `See` first rather than executing an eyes-free double-press.

**Rejected options:**
- **A (Eyes-free button gestures):** Lost on *technical correctness* and *risk* because double-press timing on `KEY_POWER` competes with screen wake/sleep behavior and is prone to pocket misfires or unintended camera motor deployment.
- **C (Hands-free wake word):** Lost on *cost* (continuous Cortex-A53 CPU and battery drain), *user experience* (awkward in public, false wakes), and *risk* (always-listening microphone privacy surface).

---

### 4. Gateway hosting: 24/7 cloud VPS on Tailscale bridging to Mac (Q5)

**Decision:** Host the **Gateway** on a small 24/7 cloud Linux VPS inside the user's Tailnet so `Ask`, `See`, and `Memo` work nonstop regardless of laptop state, and bridge over Tailscale to the user's Mac when awake for local `Agents` execution.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| A. Always-on Mac or home server on Tailscale | good | good | mixed | good |
| **B. Small 24/7 cloud VPS on Tailscale bridging to Mac when awake** | **good** | **mixed** | **good** | **mixed** |
| C. Daily laptop only | mixed | good | poor | good |

**Why chosen and trade-offs:** Choosing a 24/7 VPS guarantees pocket availability at all hours even when the user's Mac laptop lid is closed or home internet blips, while still unlocking local Mac coding/research agents whenever the Mac connects to the VPS over Tailscale. Its weakest axes are **cost** (~$5–10/month for a small 1–2 vCPU Linux VPS) and **technical correctness** (managing a two-hop bridge and state sync between VPS and Mac for local agent jobs).

**Rejected options:**
- **A (Always-on Mac/home server):** Rejected due to *risk* of downtime whenever the home host sleeps, reboots, or loses residential internet/power.
- **C (Daily laptop only):** Lost decisively on *risk* and *user experience* because the R1 becomes unusable away from the desk whenever the laptop sleeps.

---

### 5. Off-Wi-Fi connectivity and offline capture queue (Q6)

**Decision:** Use Wi-Fi plus phone hotspot for live connectivity in v1, paired with a local **offline capture queue** on the R1's 105 GB `/data` storage so `Memo` voice notes and `See` photo snaps always succeed offline and auto-upload to the Gateway over REST as soon as connectivity returns. Keep the physical SIM slot ready as an optional future upgrade without blocking v1.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| **A. Wi-Fi + phone hotspot + local offline capture queue** | **mixed** | **good** | **good** | **good** |
| B. Dedicated LTE data SIM + Tailscale + offline queue | good | mixed | mixed | mixed |
| C. Wi-Fi only, no offline queue | poor | good | good | good |

**Why chosen and trade-offs:** An offline-first capture queue makes `Memo` and photo capture dependable on walks and errands immediately without blocking v1 on MediaTek GSI cellular APN/IMS bring-up or LTE + Tailscale keepalive battery drain, and dropping a data SIM in later requires zero architectural change. Its weakest axis is **user experience**: live spoken answers away from known Wi-Fi require tethering to a phone hotspot until/unless a data SIM is added.

**Rejected options:**
- **B (Dedicated LTE data SIM in v1):** Deferred due to *technical correctness*, *risk*, and *cost* (untested cellular APN/data stability on `gsi_r1`, extra battery drain, and recurring SIM bill before core device UX is proven).
- **C (Wi-Fi only, no offline queue):** Lost decisively on *user experience* because failing to record a quick thought or receipt away from Wi-Fi defeats Second-Brain Capture.

---

### 6. R1 ↔ VPS Gateway transport protocol (Q7)

**Decision:** Connect the Thin client to the VPS Gateway over a **single persistent WebSocket** (TLS over Tailscale) for live `PTT` PCM16/Opus audio uplink, camera JPEG frames, streaming transcript/answer cards, streaming TTS audio downlink, and real-time `Agents` push notifications, supplemented by idempotent **REST upload endpoints** for draining the offline capture queue and fetching OTA manifests/APKs.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| **A. Single persistent WebSocket (TLS over Tailscale) + REST offline sync** | **good** | **good** | **mixed** | **good** |
| B. WebRTC via LiveKit or Pipecat | good | mixed | mixed | mixed |
| C. Plain HTTP request/response + polling | poor | good | good | good |

**Why chosen and trade-offs:** Because `PTT` interactions are half-duplex rather than continuous open-mic phone calls, a single persistent WebSocket over Tailscale delivers fast streaming TTS playback, live cards, and instant `Agents` approval notifications while keeping the R1 APK tiny and running effortlessly on a $5 VPS with no WebRTC SFU. Its weakest axis is **risk**: on high-loss hotspots, TCP head-of-line blocking could momentarily stall a mid-turn stream (mitigated by small audio frames, explicit sequence/turn IDs, client-side keepalive pings, and automatic reconnect).

**Rejected options:**
- **B (WebRTC via LiveKit/Pipecat):** Lost on *technical correctness*, *risk*, and *cost* because it requires bundling heavy native WebRTC `.so` binaries (forcing Gradle and bloating APK/RAM footprint) and running a heavier media stack on the VPS.
- **C (Plain HTTP + polling):** Lost decisively on *user experience* due to 3–5 seconds of dead silence waiting for full LLM + TTS completion before playback starts and delayed `Agents` push alerts.

---

### 7. Second-Brain capture storage and long-term memory (Q8)

**Decision:** Store all `Memo` voice transcripts, `See` OCR'd photos/receipts, and distilled long-term memory as a **plain Markdown vault + SQLite FTS5 index** on the VPS, continuously synced to the user's Mac via Syncthing or git (directly readable in Obsidian or any text editor).

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| **A. Plain Markdown vault + SQLite FTS index on VPS, synced to Mac** | **good** | **good** | **good** | **good** |
| B. Push directly into external SaaS (Notion / Todoist / Apple Notes) | good | mixed | poor | mixed |
| C. Database-only memory inside Gateway (no Markdown sync) | mixed | good | mixed | good |

**Why chosen and trade-offs:** Plain Markdown files indexed by SQLite FTS on the VPS and synced to the Mac are best or tied on every axis: zero ongoing cost, 24/7 availability while the Mac sleeps, effortless full-text retrieval for LLM context injection, zero vendor lock-in, and complete compatibility with Obsidian or plain grep (with optional one-way export webhooks still possible later).

**Rejected options:**
- **B (External SaaS as primary store):** Lost on *risk*, *technical correctness*, and *cost* due to OAuth/API fragility, vendor lock-in, and inability to sync directly to Apple Notes from a Linux VPS when the Mac is asleep.
- **C (Database-only memory):** Lost on *user experience* and *risk* because personal notes are trapped in a custom schema and require building a separate web UI just to read or edit them on a laptop.

---

### 8. `Agents` Mode architecture and approval gate (Q9)

**Decision:** Run a persistent **job queue on the VPS Gateway** paired with a **lightweight Mac bridge daemon** that connects outbound to the VPS over Tailscale whenever the Mac is awake. The bridge runs pluggable local CLI/MCP agent workers (e.g., Claude Code, Codex, custom scripts), streams structured progress cards back to the R1, and enforces an explicit R1 wheel+tap (+ PIN, per Decision 10) approval gate before destructive or external side effects. Tasks voiced while the Mac is asleep stay cleanly queued on the VPS and dispatch automatically on reconnect.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| **A. VPS job queue + lightweight Mac bridge daemon with R1 approval gate** | **good** | **mixed** | **good** | **good** |
| B. VPS-only sandboxed agents (no Mac bridge) | good | mixed | mixed | mixed |
| C. Notify & approve only in v1 (no remote kick-off) | mixed | good | good | good |

**Why chosen and trade-offs:** Queuing jobs on the VPS and executing via an outbound Tailscale daemon on the Mac lets the user voice tasks from their pocket even when their laptop is closed, runs against real local repos and tools once awake, requires zero inbound ports on the Mac, and enforces explicit human approval for risky actions. Its weakest axis is **technical correctness**: synchronizing job states, streaming logs, and approval round-trips cleanly across VPS and Mac introduces extra state-machine complexity compared to a single-host or notify-only design.

**Rejected options:**
- **B (VPS-only agents):** Lost on *risk* and *cost* because it requires duplicating GitHub/SSH credentials onto the VPS, upgrading VPS RAM/CPU for builds/tests, and still cannot touch local uncommitted work or macOS tools.
- **C (Notify & approve only):** Lost on *user experience* by giving up the ability to kick off research or coding tasks by voice while away from the desk.

---

### 9. Hardware control layer: root `r1-hw-daemon` over Unix socket (Q11)

**Decision:** Build a tiny static native root **Hardware daemon** (`r1-hw-daemon`, cross-compiled for `arm64-v8a` in C or Go) launched once at boot via a top-level `service` in `/system/etc/init/hw/init.rc` (`class late_start`, `seclabel u:r:su:s0`). The daemon opens `/dev/input/event0` and `/dev/input/event1` (`KEY_POWER`) via `evdev` (`EVIOCGRAB` with short-press sleep/wake and 5-second hard-power pass-through), controls `/sys/devices/platform/step_motor_ms35774/orientation` (`0`, `90`, `180`), and executes signature-verified `pm install -r` OTA updates, exposing a restricted local Unix domain socket to `com.av.r1.home`.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| **A. Dedicated root Hardware daemon (`r1-hw-daemon`) over local Unix socket** | **good** | **good** | **mixed** | **good** |
| B. Patch prebuilt `KeyHandler.apk` and `StepMotorControls.apk` inside `system.img` | good | poor | poor | good |
| C. Leave `KEY_POWER` for sleep only; use on-screen PTT + `su` shell calls | poor | good | good | good |

**Why chosen and trade-offs:** Isolating root privileges inside a single tiny static binary keeps `com.av.r1.home` an ordinary unprivileged APK that can self-update cleanly onto `/data`, provides instant physical `PTT` without fighting Android's power dialog, enforces automatic `90°` camera privacy parking, and avoids repeatedly modifying fragile prebuilt APKs on the nearly full `system.img`. Its weakest axis is **risk**: a defect in `EVIOCGRAB` event forwarding could swallow normal sleep/wake presses until reboot or ADB recovery, so the daemon must pass through short clicks when the screen is off, emit synthetic key release on client disconnect, and never swallow a 5-second hard-power hold.

**Rejected options:**
- **B (Patch prebuilt system APKs):** Lost decisively on *technical correctness* and *risk* because there is no source code for `KeyHandler.apk`/`StepMotorControls.apk`, `system.img` has only ~227 free inodes, and repeated `debugfs` edits carry high boot-brick risk.
- **C (On-screen PTT button):** Lost decisively on *user experience* by sacrificing the R1's signature tactile physical push-to-talk button.

---

### 10. Lost-device security and approval gating (Q12)

**Decision:** Keep `Ask`, `See`, and `Memo` completely lock-screen-free for instant pull-out-and-talk ergonomics, gate destructive/external **`Agents` approvals** behind a quick 4-digit touch/wheel PIN verified on the Gateway, auto-purge local offline capture files immediately after confirmed VPS upload, and support an instant **remote-revoke kill switch** (revoking the R1's Tailscale node and Gateway device token from a phone or Mac).

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| **A. No lock screen for Ask/See/Memo + 4-digit PIN for Agents approvals + remote revoke** | **good** | **good** | **mixed** | **good** |
| B. Full device PIN lock screen after idle timeout | poor | good | good | good |
| C. Fully open device with no PIN anywhere + remote revoke only | good | good | poor | good |

**Why chosen and trade-offs:** This preserves zero-friction voice/vision/memo capture while preventing a stranger who picks up an unattended R1 from approving dangerous Mac agent actions. Its weakest axis is **risk**: un-synced offline memos and the last few rendered cards on screen remain visible locally if the R1 is physically lost before remote revocation (mitigated by purging local offline clips right after upload and keeping a short on-device display buffer).

**Rejected options:**
- **B (Full device PIN lock screen):** Lost decisively on *user experience* because typing a PIN on a 2.88-inch screen before every 3-second voice query destroys the dedicated-gadget advantage over a smartphone.
- **C (No PIN anywhere):** Lost on *risk* because anyone handling the unlocked device could immediately tap Approve on queued Mac agent actions before the owner notices it missing.

---

### 11. Signed OTA self-updates onto `/data` (Q14)

**Decision:** Deploy Thin client updates via **signed OTA self-updates over Tailscale**. The Gateway serves `latest.json` (versionCode, SHA-256, changelog) and `home.apk` signed with the exact same release keystore baked into `/system/app/R1Home/R1Home.apk`. On user trigger (or idle while charging), `com.av.r1.home` downloads the APK, passes it to `r1-hw-daemon` to verify SHA-256 and signing certificate fingerprint, and installs it onto `/data` via `pm install -r`. A factory wipe cleanly falls back to the known-good `/system` baseline.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| **A. Signed OTA self-update over Tailscale via `r1-hw-daemon` (`pm install -r` onto `/data`)** | **good** | **good** | **good** | **good** |
| B. USB ADB sideload only | mixed | good | good | good |
| C. Full `system.img` partition OTA flashing | poor | poor | poor | mixed |

**Why chosen and trade-offs:** Signed APK updates onto `/data` are best or tied on every axis: cable-free updates from anywhere on the Tailnet, zero further risk to the fragile `system.img` once `r1-hw-daemon` and the release-key baseline APK are baked in, cryptographic protection against tampered updates, and automatic fallback to `/system` on factory reset.

**Rejected options:**
- **B (USB ADB sideload only):** Lost on *user experience* by requiring a physical USB connection to the Mac for every UI or protocol iteration.
- **C (Full `system.img` OTA flashing):** Lost decisively on *user experience*, *technical correctness*, *risk*, and *cost* (3.4 GB downloads, complex A/B AVB plumbing, and high bricking risk).

---

### 12. Backend language and runtime (Q16)

**Decision:** Implement the **VPS Gateway** and **Mac bridge daemon** in **TypeScript (Node.js)**, sharing typed WebSocket/REST protocol schemas between both processes, while compiling **`r1-hw-daemon`** as a small static native binary (C or Go) for Android `arm64-v8a`.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| **A. TypeScript (Node.js)** | — | — | — | — |
| B. Python (FastAPI + `uvicorn`) | — | — | — | — |
| C. Go | — | — | — | — |

**Why chosen:** First-class official Google GenAI and MCP SDK support, shared end-to-end TypeScript protocol types across Gateway and Mac bridge, fast native WebSocket streaming, and low memory usage on a small VPS.

**Rejected options:**
- **B (Python / FastAPI):** Not chosen; viable alternative if heavy local Python ML libraries are ever moved onto the VPS directly, which is out of scope for v1.
- **C (Go):** Not chosen for the Gateway/bridge because official Gemini and MCP SDK ergonomics currently favor TypeScript and Python, though Go remains an option for the standalone `r1-hw-daemon` binary on Android.

---

### 13. Android Thin client build toolchain (Q17)

**Decision:** Keep `launcher/build.sh` (**raw Android SDK tools**: `aapt2` + `javac --release 11` + `d8 --min-api 33` + `zipalign` + `apksigner`) with minimal vendored JARs (OkHttp for TLS WebSocket/REST) and standard Android `Camera2` + `AudioRecord`/`AudioTrack` APIs, rather than migrating to Gradle + Kotlin.

| Option | User experience | Technical correctness | Risk | Cost |
|---|---|---|---|---|
| **A. Stay on `launcher/build.sh` (Java 11 + minimal vendored JARs like OkHttp)** | **good** | **mixed** | **good** | **good** |
| B. Migrate `launcher/` to Gradle + Kotlin + Jetpack CameraX + OkHttp | good | good | mixed | good |

**Why chosen and trade-offs:** Keeping the 39-line raw SDK build preserves ~1-second compiles, sub-1 MB APK size (critical for fitting comfortably inside `system.img`'s 48 MB / ~227-inode budget and keeping Tailscale OTAs instant), instant cold start on the MT6765, and zero Gradle/AGP toolchain rot. Its weakest axis is **technical correctness**: raw Java `Camera2` capture and manual executor/handler threading are more verbose than Kotlin coroutines and CameraX, though single-frame JPEG capture and linear `PTT` audio streaming remain compact and manageable.

**Rejected options:**
- **B (Gradle + Kotlin + CameraX):** Lost on *risk* due to ~5–10 MB APK bloat, slower build cycles, and ongoing Gradle/AGP dependency maintenance for a single-purpose thin client.

---

## Routine choices

- **Primary v1 jobs (Q1):** Scope v1 to **Conversational voice & vision companion** (`Ask` / `See`), **Second-brain capture** (`Memo`), and **Pocket remote for personal AI agents** (`Agents`); leave smart-home/ambient control out of v1.
- **Modular single-provider v1 strategy (Q10):** Start with one cloud AI provider behind clean modular STT, LLM/vision, and TTS stage interfaces so v1 requires only one API key and bill while keeping every stage independently swappable.
- **Default v1 cloud AI provider (Q13):** Wire up **Google Gemini** first (Gemini Flash/Pro for native audio + vision + tool calling, paired with streaming TTS) behind the modular stage adapters.
- **Visual aesthetic (Q15):** Evolve the warm-minimalist dark instrument palette already started in `launcher/src/com/av/r1/home/HomeActivity.java` (`#0B0B0D` matte black background, `#E9E6DF` cream typography, `#D9A441` warm amber focus bar) with a subtle top Mode indicator, thin live audio waveform strip during `PTT`, and crisp scrollable answer/memo/agent cards on the 480×640 @ 280 dpi display.

---

## Verified facts

Established directly from live ADB inspection of device `919109A5P1600491704D` and local repository files (`STATE.md`, `launcher/src/com/av/r1/home/HomeActivity.java`, `launcher/build.sh`):

- **Device & OS:** Rabbit R1 (`gsi_r1-userdebug 13 TQ3A.230805.001.S1 eng.agentf.20240604.204217`), Linux kernel `4.19.191-g6d50255ed13e` (`aarch64`), MediaTek MT6765 (8× Cortex-A53 `arm64-v8a`), 3.7 GB RAM, 2.0 GB swap, **105 GB free** on `/data`, bootloader unlocked (`seccfg` flag `0x03`), `vbmeta_a` verification disabled.
- **Display & UI baseline:** 480×640 screen with runtime `wm density 280` applied by the boot script; `com.av.r1.home` baked into `/system/app/R1Home/R1Home.apk` with keyguard disabled, `home_component` pinned, and `com.android.launcher3` + 24 Google packages disabled so it survives full `userdata`+`metadata` wipes.
- **Verified hardware interfaces:**
  - Motorized camera sysfs node exists at `/sys/devices/platform/step_motor_ms35774/orientation` (root-owned; `0` = front, `90` = privacy parked, `180` = rear), with `Camera2` FULL support (`android.hardware.camera.level.full`).
  - Input devices: `/dev/input/event0` (`mtk-kpd`: `KEY_VOLUMEDOWN`, `KEY_POWER`), `/dev/input/event1` (`mtk-pmic-keys`: `KEY_POWER`), `/dev/input/event2` (`och1970_holl_key`: `KEY_UP`/`KEY_DOWN`, mapped to `KEYCODE_VOLUME_UP`/`KEYCODE_VOLUME_DOWN` in Android — must be consumed in `onKeyDown` to prevent `MediaSessionService` from changing volume), `/dev/input/event3` (`mtk-tpd`: capacitive touch).
  - Audio & haptics: Low-latency audio, mic, speaker, Bluetooth/BLE, and `VibratorController` supporting prebaked `CLICK`, `DOUBLE_CLICK`, `TICK`, `HEAVY_CLICK`, and `TEXTURE_TICK`.
  - Radios & sensors: Wi-Fi 5 (`wlan0`, 390 Mbps), LTE modem present with `gsm.sim.state=ABSENT`, GPS, accelerometer (50–200 Hz), gyroscope (1–200 Hz), orientation/gravity/linear-accel sensors.
- **System image constraints (critical for baking `r1-hw-daemon` + release-key baseline APK):**
  - `system.img` uses `shared_blocks` (read-only mount only; never use `e2tools`; apply all `debugfs -w` writes and `ea_set` in a single pass, then verify via `e2fsck -fy`, ro-mount checksums, and `e2fsck -fn`).
  - Only ~48 MB free space and ~227 free inodes (~6973/7200 used) remain on `system.img`.
  - `/system/etc/init/*.rc` is not parsed on this GSI, and `exec` under `sys.boot_completed=1` does not run; autostart **must** be a top-level `service` appended to `/system/etc/init/hw/init.rc` with `class late_start` and `seclabel u:r:su:s0`.
- **Current launcher toolchain:** `launcher/build.sh` compiles with `/opt/homebrew/share/android-commandlinetools/build-tools/35.0.0` (`aapt2`, `d8`, `zipalign`, `apksigner`) and JDK 21 (`javac --release 11`, `--min-sdk-version 33 --target-sdk-version 33`), producing a ~17 KB APK signed currently with a local `debug.keystore` (must migrate to a backed-up personal release keystore before baking the OTA-capable baseline into `system.img`).

---

## Risks

- **`EVIOCGRAB` power-button lockout (`r1-hw-daemon`):** A bug in `KEY_POWER` interception could swallow normal screen sleep/wake or hard power-off. *Mitigation:* Always pass through short clicks when the screen is off or `com.av.r1.home` is disconnected, never intercept holds >5s (let hardware PMIC reset work), and test via ADB before baking into `init.rc`.
- **Single-pass `system.img` edit hazard:** Re-baking `system.img` to add `r1-hw-daemon` and switch `R1Home.apk` to the permanent release keystore risks a boot loop if `debugfs` is run twice or SELinux contexts are missed. *Mitigation:* Follow the exact single-pass `debugfs` + `e2fsck -fy` + ro-mount + `e2fsck -fn` checklist in `STATE.md`, and do it once—every subsequent launcher change goes over Tailscale OTA onto `/data`.
- **Keystore loss breaking OTA chain:** Losing the release keystore baked into `/system/app/R1Home/R1Home.apk` prevents future `/data` `pm install -r` updates without re-flashing `system.img`. *Mitigation:* Generate a dedicated release keystore and back it up encrypted off-device (e.g., password manager + encrypted backup) before the single `system.img` bake.
- **Un-synced offline memos on lost device:** Without a device lock screen, local offline audio/photo captures awaiting upload remain accessible if the R1 is stolen before remote revoke. *Mitigation:* Auto-delete local capture files immediately upon confirmed HTTP 200 + SHA-256 receipt from the VPS, cap on-device rendered history to recent cards, and keep `Agents` approvals PIN-gated server-side.
- **Hotspot WebSocket stalls:** High-packet-loss tethering can cause TCP head-of-line delays mid-turn. *Mitigation:* Use compact Opus or 16 kHz PCM16 frames, heartbeat pings every 15s, explicit turn IDs so reconnects don't duplicate actions, and automatic fallback to REST upload for `Memo` clips if the socket drops mid-recording.
- **VPS ↔ Mac bridge desync:** If the Mac sleeps mid-job, an agent task could appear stuck on the R1. *Mitigation:* Maintain explicit job leases/heartbeats on the VPS queue (`queued` → `running` → `awaiting_approval` → `done`/`interrupted`) and surface stale-heartbeat status clearly on the R1's `Agents` card.
- **Single-provider AI outage (v1):** Relying exclusively on Google Gemini in v1 means a Gemini API outage affects STT, vision/LLM, and TTS together. *Mitigation:* Keep the Gateway's stage interfaces strictly decoupled so adding an OpenAI/Deepgram/Claude fallback adapter later requires zero R1 changes.

---

## Deferred

- **Dedicated LTE data SIM + cellular Tailscale tuning:** Deferred from v1 until the core Wi-Fi/hotspot + offline queue UX is proven; reopened if hotspot tethering away from home feels too high-friction (requires verifying MediaTek GSI APN/IMS data stability and battery draw).
- **Multi-provider / local-model stage routing (e.g., Deepgram/Cartesia/Claude/Ollama):** Deferred behind the modular Q3 stage interfaces; reopened whenever voice latency, voice quality, or specialized coding/reasoning models motivate swapping individual stages.
- **Smart-home & ambient controller Mode (Q1-C):** Excluded from v1; reopened once `Ask`, `See`, `Memo`, and `Agents` are daily-driver stable (can slot cleanly as a fifth wheel Mode or MCP tool on the Gateway).
- **External SaaS capture webhooks (Notion, Todoist, etc.):** Deferred in favor of the plain Markdown + SQLite FTS vault; reopened if specific external task trackers become part of the user's workflow.

---

## Open threads

None — all 17 design questions were answered and reconciled with no unresolved discussion threads.
