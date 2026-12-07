# Ao Robot Onboarding & Developer Guide

Complete technical documentation for **Ao** (Autodiscovery's interactive showroom receptionist, front-window greeter, and night guard platform built on the **UBTECH Alpha Mini 2** Android 11 robot hardware).

> **Important Path Note:** The workspace directory on this host is `/home/robot/AIphamini2 ` (note the **trailing space** at the end of the folder name). Always quote paths in shell commands.

---

## 1. System Overview & Architecture

The **Ao** platform splits real-time embodiment (robot sensors, cameras, speakers, LEDs, servos) from GPU-accelerated AI inference and web orchestration:

```
┌───────────────────────────────┐        Wi-Fi HTTP / MJPEG        ┌────────────────────────────────────┐
│  Ao Robot (Android 11 ARM64)  │ ───────────────────────────────▶ │   Ubuntu Showroom Host (:8765)     │
│  com.ubtrobot.mini.sdkdemo    │ ◀─────────────────────────────── │   receptionist_server/server.py    │
│                               │     Voice PCM Stream / Intents   │   (FastAPI + Web Dashboard)        │
│ • ReceptionistActivity.kt     │                                  │                                    │
│ • ShowroomWindowActivity.kt   │        Wireless ADB (:5555)      │  ┌──────────────────────────────┐  │
│ • DynamicMotionLibrary.kt     │ ◀─────────────────────────────── │  │ Haru-4B Vulkan (:8766)       │  │
│ • NaturalIdleMotionEngine.kt  │                                  │  │ speech_bin/speech haru-4b    │  │
│ • ReceptionistCameraEngine.kt │                                  │  └──────────────────────────────┘  │
└───────────────────────────────┘                                  │  ┌──────────────────────────────┐  │
                                                                   │  │ LM Studio (:1234) / Ollama   │  │
                                                                   │  │ qwen3-vl-4b / gemma4:e4b + KB│  │
                                                                   │  └──────────────────────────────┘  │
                                                                   └────────────────────────────────────┘
                                                                                     ▲
                                                                                     │ HTTP / MJPEG
                                                                                     ▼
                                                                      Web Browser (http://<HOST>:8765/)
```

### Core Capabilities
1. **Low-Latency Voice Q&A**: On-robot 16 kHz adaptive VAD (`320` samples / `20 ms`, `450 ms` trailing silence) streams audio to `POST /api/voice-stream` (Haru-4B `q8_0` speech-to-speech on Vulkan `:8766`) and plays raw `24 kHz` PCM directly through Android `AudioTrack` (`MODE_STREAM`), with automatic fallback to `POST /api/voice` and Whisper (`base.en`) + LM Studio (`qwen/qwen3-vl-4b`) / Ollama (`gemma4:e4b`) / offline KB + Edge TTS (`en-US-AvaNeural`).
2. **Face Tracking & Showroom Greeting**: Continuous Camera2 + `FaceTrackerEngine` detection with smooth `<= 25 deg/s` neck/head tracking, alternating left/right lower waves, and two-stage head-height upper waves.
3. **Natural Full-Body Idle & Dynamic Choreographies**: 4-phase gentle balanced sway (`NaturalIdleMotionEngine`) across legs (`5..10`), waist (`14`), and arms (`1..4`), plus 8 choreographed motions (`DynamicMotionLibrary`) and live upper-body pose sliders.
4. **Night Guard Security Mode**: Manual, scheduled (`guard_start_time` → `guard_end_time`), or UI-toggled patrol that detects faces/motion, uploads snapshots + MP4/frame-zip recordings, stores `.eml` alerts, and optionally sends SMTP emails.
5. **Unified Web Dashboard**: Live telemetry, on-demand MJPEG camera stream with face-box overlay, allowlisted ADB task execution, Q&A console, settings/persona/KB editors, and incident gallery at `http://<SERVER_IP>:8765/`.

---

## 2. Workspace & Codebase Map

| Path | Purpose |
|---|---|
| `mini_libs_robot_third_sdk/sdkdemo/src/main/java/com/ubtrobot/mini/sdkdemo/` | Main Android app (`com.ubtrobot.mini.sdkdemo`) |
| `↳ ReceptionistActivity.kt` | Main receptionist, voice VAD + `AudioTrack` stream, Night Guard, telemetry (`2.5 s`), on-demand MJPEG frame uploader, `motion`/`pose`/`ask`/`test_alert`/`idle_test` intents |
| `↳ ShowroomWindowActivity.kt` | Standalone showroom window greeter with face tracking, alternating waves, and idle motion |
| `↳ NaturalIdleMotionEngine.kt` | Synchronized 4-phase full-body idle sway (`11` servos, `RunMode.CURVE`, standing posture leg gate) |
| `↳ DynamicMotionLibrary.kt` | `8` choreographed motions (`friendly_bow`, `tai_chi_flow`, `celebration_cheer`, etc.) + `applyUpperPose` |
| `↳ ReceptionistCameraEngine.kt` | Camera2 `320×240` YUV face & frame-difference motion detector, instant JPEG snapshots, `MediaRecorder` MP4 + JPEG-zip fallback |
| `↳ FaceTrackerEngine.kt` | Dual-engine face tracker for showroom mode |
| `↳ AutodiscoveryDemoActivity.kt` | Autodiscovery & ESA TMNT interactive introduction demo |
| `↳ AutodiscoveryKnowledgeBase.kt` | On-device offline KB JSON loader & keyword matcher (`assets/kb/`) |
| `receptionist_server/server.py` | FastAPI backend (`:8765`), Haru-4B WebSocket bridge, `/api/voice-stream`, `/api/system/status`, `/api/camera/stream`, `/api/tasks/*`, `/api/motions/*`, `/api/settings`, `/api/persona`, `/api/kb` |
| `receptionist_server/dashboard/` | Dashboard frontend (`index.html`, `styles.css`, `app.js`) |
| `receptionist_server/config.json` | Runtime config (voice engine, Haru, LLM/Ollama, Night Guard schedule, robot flags, SMTP) |
| `receptionist_server/haru_persona.txt` | System persona passed to `speech serve haru-4b:q8_0` |
| `receptionist_server/haru_voice_ref.wav` | 8 s `24 kHz` mono `en-US-AvaNeural` reference voice sample |
| `receptionist_server/setup_server.sh` & `start_server.sh` | One-command environment setup and daemon launcher |
| `autodiscovery_esa_kb.json` | Canonical 17-entry Knowledgebase (Autodiscovery, ESA TMNT, Wantage + 11 pubs), synced with `sdkdemo/src/main/assets/kb/autodiscovery_esa_kb.json` |
| `run_receptionist.sh`, `run_showroom_window.sh`, `run_autodiscovery_demo.sh` | CLI launchers wrapping `adb am start` and `logcat` monitoring |

---

## 3. Connecting the Robot

### 3.1 Physical USB Connection (First-Time Setup)
1. Power on Ao (wait ~45 s for Android 11 and UBTECH `Master` / Wukong services to finish booting).
2. Connect Ao via USB to the host (Rockchip USB device ID `2207:0006`).
3. Verify ADB sees the robot:
   ```bash
   /home/robot/Android/Sdk/platform-tools/adb devices
   ```
   Expected output: `<USB_SERIAL> device` (e.g. `EAB013UBTF0000232 device`).

### 3.2 Configuring Wi-Fi Networks (`cmd wifi`)
To inspect or add Wi-Fi credentials on Ao without a touchscreen:
```bash
ADB=/home/robot/Android/Sdk/platform-tools/adb
# Connect immediately to your showroom network
$ADB shell cmd wifi connect-network "<SSID>" wpa2 "<PASSWORD>"

# Add additional saved networks for automatic roaming
$ADB shell cmd wifi add-network "<BACKUP_SSID>" wpa2 "<PASSWORD>"

# Confirm Wi-Fi IP address
$ADB shell "ip route | grep wlan0"
```

### 3.3 Enabling Wireless ADB Programming
While connected over USB (or persisted until reboot):
```bash
ADB=/home/robot/Android/Sdk/platform-tools/adb
$ADB -s <USB_SERIAL> tcpip 5555
$ADB connect <ROBOT_IP>:5555
$ADB devices
```
Once connected wirelessly (`<ROBOT_IP>:5555 device`), unplug the USB cable or pass `--es` / `ADB_SERIAL=<ROBOT_IP>:5555` to target the robot over Wi-Fi.
> **Note:** On reboot, Android resets adbd to USB unless rooted/persisted; reconnect USB briefly and re-run `adb tcpip 5555 && adb connect <ROBOT_IP>:5555`.

---

## 4. Deploying the Toolchain on a New Machine

### 4.1 Host Prerequisites (Ubuntu 22.04 / 24.04)
- **JDK 17**: `/usr/lib/jvm/java-17-openjdk-amd64` (`sudo apt install openjdk-17-jdk`)
- **Android SDK** (`/home/robot/Android/Sdk`): `platform-tools`, `platforms;android-30`, `platforms;android-34`, `build-tools;34.0.0`, `cmdline-tools;latest`
- **Media & Audio tools**: `sudo apt install -y ffmpeg espeak-ng psmisc` (`fuser`)
- **Python & `uv`**: Python 3.11+ and `uv` (`/home/robot/.local/bin/uv`)
- **Firewall**: Ensure TCP port `8765` is reachable on the local showroom subnet from Ao's Wi-Fi IP.

### 4.2 Setup AI Server & Haru-4B
1. Run the setup script (creates `.venv`, installs FastAPI/uvicorn/faster-whisper/edge-tts, fetches `speech.cpp v0.12.0` Vulkan binary, pulls `haru-4b:q8_0` — `6.62 GB`):
   ```bash
   "/home/robot/AIphamini2 /receptionist_server/setup_server.sh"
   ```
2. Update `/home/robot/AIphamini2 /receptionist_server/config.json`:
   - Set `"robot.server_advertised_url"` to `"http://<THIS_HOST_LAN_IP>:8765"`.
   - Set `"robot.adb_target"` to `"auto"` or `"<ROBOT_IP>:5555"`.
   - To enable email alerts in Night Guard mode, configure `"smtp"` (`enabled: true`, `host`, `port`, `username`, `password`, `from_addr`, `to_addrs`).
3. *(Optional)* Start LM Studio on port `1234` with `qwen/qwen3-vl-4b` loaded (or Ollama on `11434` with `gemma4:e4b`) for structured KB Q&A on `/api/ask`.
4. Launch both Haru-4B (`:8766`) and the Dashboard/Server (`:8765`):
   ```bash
   "/home/robot/AIphamini2 /receptionist_server/start_server.sh"
   ```
   Verify health: `curl -fsS http://127.0.0.1:8765/health`.

### 4.3 Build & Install Android APK
1. Ensure `/home/robot/AIphamini2 /mini_libs_robot_third_sdk/local.properties` points to `sdk.dir=/home/robot/Android/Sdk`.
2. Build and install:
   ```bash
   cd "/home/robot/AIphamini2 /mini_libs_robot_third_sdk"
   JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
   ANDROID_HOME=/home/robot/Android/Sdk \
   ANDROID_SDK_ROOT=/home/robot/Android/Sdk \
   ./gradlew :sdkdemo:assembleDebug --offline --no-daemon

   /home/robot/Android/Sdk/platform-tools/adb -s <ROBOT_IP>:5555 install -r \
     "/home/robot/AIphamini2 /mini_libs_robot_third_sdk/sdkdemo/build/outputs/apk/debug/sdkdemo-debug.apk"
   ```

---

## 5. Operating Ao

### 5.1 Web Dashboard (`http://<SERVER_IP>:8765/`)
- **Overview & Camera**: Start/pause live MJPEG stream (`/api/camera/stream`), inspect face-box & motion overlays, view battery/temp/voltage, posture (`STAND`), and servo angles.
- **Motion Control**: Trigger any of the 8 choreographies or `natural_idle`, control upper-body sliders (`Neck`, `Head`, `Waist`, `Shoulders`, `Elbows`), eye expression, and chest LED, or click **Reset to Neutral**.
- **Tasks & Q&A**: Launch/stop Receptionist or Showroom Greeter, run waves or diagnostics, test Q&A (in browser audio or spoken physically on Ao), and watch live task logs.
- **Settings & Persona**: Switch Day / Night Guard / Auto schedule, tune Haru `eop_bias`, toggle `idle_motion_enabled` / `idle_legs_enabled`, adjust `camera_preview_fps` (`1–6`), configure SMTP, edit `haru_persona.txt`, and restart Haru-4B.
- **Knowledgebase**: Search, add, or edit KB entries (automatically synced to both root and Android asset JSONs).
- **Night Guard Incidents**: Review captured JPEG snapshots, `.eml` status, and MP4 security recordings.

### 5.2 CLI Scripts
```bash
# Receptionist & Night Guard
"/home/robot/AIphamini2 /run_receptionist.sh" start <ROBOT_IP>:5555
"/home/robot/AIphamini2 /run_receptionist.sh" ask "How many pubs are in Wantage?" <ROBOT_IP>:5555
"/home/robot/AIphamini2 /run_receptionist.sh" idle_test <ROBOT_IP>:5555
"/home/robot/AIphamini2 /run_receptionist.sh" test_alert <ROBOT_IP>:5555 5
"/home/robot/AIphamini2 /run_receptionist.sh" guard_on    # or guard_off / guard_auto
"/home/robot/AIphamini2 /run_receptionist.sh" stop <ROBOT_IP>:5555

# Showroom Greeter
"/home/robot/AIphamini2 /run_showroom_window.sh" start <ROBOT_IP>:5555
"/home/robot/AIphamini2 /run_showroom_window.sh" upper_wave <ROBOT_IP>:5555 right
"/home/robot/AIphamini2 /run_showroom_window.sh" stop <ROBOT_IP>:5555
```

---

## 6. Hardware Kinematics & Mandatory Safety Rules

### 6.1 14-Servo Map (UBTECH Alpha Mini 2)

| ID | Joint | Hardware Range | Neutral | Project Clamped Bounds |
|---|---|---|---|---|
| `1` | Right Shoulder | `0–240°` | `120°` (`150°` rest) | `25–215°` (chunk if `> 60°` delta) |
| `2` | Right Arm / Elbow | `70–170°` | `120°` | `72–168°` |
| `3` | Left Shoulder | `0–240°` | `120°` (`90°` rest) | `25–215°` (chunk if `> 60°` delta) |
| `4` | Left Arm / Elbow | `70–170°` | `120°` | `72–168°` |
| `5` | Right Thigh | `20–220°` | `120°` | `105–135°` (standing gate only) |
| `6` | Right Knee / Ankle | `20–220°` | `120°` | `105–135°` (standing gate only) |
| `7` | Right Foot | `70–132°` | `120°` | `105–130°` (standing gate only) |
| `8` | Left Thigh | `20–220°` | `120°` | `105–135°` (standing gate only) |
| `9` | Left Knee / Ankle | `20–220°` | `120°` | `105–135°` (standing gate only) |
| `10` | Left Foot | `70–132°` | `120°` | `105–130°` (standing gate only) |
| `11` | Head Pitch | `110–130°` | `120°` | `112–128°` |
| `12` | Chin / Jaw | `110–130°` | `120°` | Reserved by built-in actions |
| `13` | Neck Yaw | `70–170°` | `120°` | `75–165°` |
| `14` | Waist Yaw | `70–170°` | `120°` | `85–155°` |

### 6.2 Non-Negotiable Physical Rules
1. **ALWAYS read angles with `adcump = false`**: Calling `MotorApi.get().readAbsoluteAngle(id, true)` cuts servo torque (`adcump = true`) and can drop Ao to the floor. Always pass `false`.
2. **Smooth Curved & Bounded Speed**: Keep tracking speeds `<= 25 deg/s`, scanning `12–15 deg/s`, and multi-joint choreographies synchronized via `RunMode.CURVE` (`durationMs >= 700`). Break any shoulder travel `> 60°` into two stages through an intermediate waypoint.
3. **Leg Balance Gate**: Before commanding any leg servo (`5..10`), verify `StandUpApi.getInstance().robotGesture` is NOT in `{SQUATDOWN, SITDOWN, KNEELING, LYING, LYINGDOWN, SPLITS_*, BEND}` AND verify all 6 leg servos currently read `105..135°`. Use symmetric ankle/foot offsets derived from factory `w_stand_005.ubx` (`5/8` matched `±2°`, `6/9` opposing `±5°`, `7/10` opposing `∓5°`). Never expose arbitrary individual leg sliders to manual control.
4. **Reliable Shutdown Park**: In every worker `finally` block, call `Thread.interrupted()` first to clear any interrupt flag, wait for active gestures, restore baseline poses, turn off the mouth LED, and park the chest LED cleanly.

---

## 7. How to Create New Functionality

### 7.1 Adding Knowledgebase Topics (+ Offline Audio)
1. **Via Web UI**: Open the **Knowledgebase** tab, fill `Entry ID`, `Title`, `Keywords`, and `Spoken Answer`, and click **Save KB Entry** (updates both `/home/robot/AIphamini2 /autodiscovery_esa_kb.json` and the Android asset copy).
2. **Updating Offline MP3s (Optional for Zero-Network Fallback)**:
   ```bash
   "/home/robot/AIphamini2 /receptionist_server/.venv/bin/python" - <<'PY'
   import asyncio, json, subprocess, edge_tts
   from pathlib import Path
   kb = json.loads(Path("/home/robot/AIphamini2 /autodiscovery_esa_kb.json").read_text())
   out_dir = Path("/home/robot/AIphamini2 /mini_libs_robot_third_sdk/sdkdemo/src/main/assets/kb/audio")
   async def synth():
       for e in kb["entries"]:
           dst = out_dir / e["audioFile"]
           if not dst.exists():
               tmp = f"/tmp/{e['id']}.mp3"
               await edge_tts.Communicate(e["answer"], "en-US-AvaNeural").save(tmp)
               subprocess.run(["ffmpeg", "-y", "-i", tmp, "-ar", "24000", "-ac", "1", "-b:a", "64k", str(dst)], check=True)
   asyncio.run(synth())
   PY
   ```
3. Also summarize high-priority facts concisely inside `receptionist_server/haru_persona.txt` and click **Save & Restart Haru-4B** so Haru-4B speech-to-speech knows them directly.

### 7.2 Adding a New Choreographed Dynamic Motion
1. **Android (`DynamicMotionLibrary.kt`)**:
   - Add a `when (motionId)` branch and method (e.g. `runRobotSpinGreeting(snap, shouldContinue)`).
   - Use `moveSync(snap, targets, durationMs, "step_label", shouldContinue)` with symmetric leg offsets gated by `if (snap.legsEligible)` and `RunMode.CURVE`. The `finally` block automatically restores `snap.angles`, LEDs, and `001_face`.
2. **Server Catalog (`receptionist_server/server.py`)**:
   - Append a metadata dictionary (`id`, `title`, `category`, `uses_legs`, `duration_sec`, `description`) to `DYNAMIC_MOTIONS`. `POST /api/motions/play` and the dashboard **Motion Control** cards populate dynamically from `GET /api/motions`.
3. **Rebuild & Install** with `./gradlew :sdkdemo:assembleDebug --offline --no-daemon` and `adb install -r ...`.

### 7.3 Adding a New Allowlisted Task to the Dashboard
1. Add the task branch cleanly inside `POST /api/tasks/run` in `receptionist_server/server.py` (never execute arbitrary user strings in a shell — map a named task key to explicit binary/script argument lists).
2. Add a `<button type="button" class="btn" data-run-task="your_task_key">Label</button>` in `receptionist_server/dashboard/index.html` (`app.js` wires all `[data-run-task]` attributes automatically).

### 7.4 Creating a New Android Feature / Mode
- Add an `extra` branch in `ReceptionistActivity.handleIntent(...)` (for modes sharing the camera/voice runtime) OR declare a new `AppCompatActivity` in `AndroidManifest.xml` (`WkSdk.init(this)` is already initialized in `DemoApplication.kt`).
- Always inject `MotorApi`, `ExpressApi`, `LightApi`, `StandUpApi`, and `ActionApi` using the safety wrappers in `DynamicMotionLibrary.kt` / `NaturalIdleMotionEngine.kt`.

---

## 8. Troubleshooting & Key Engineering Lessons

| Issue Encountered | Root Cause | Solution Implemented |
|---|---|---|
| `haru-4b:q4_k` produced token repetition (`"HiHiHi..."`, `"Welcome to..."`) | 4-bit quantization collapsed English dialogue coherence | Keep **`haru-4b:q8_0`** (`6.62 GB`); gain speed via `POST /api/voice-stream`, `AudioTrack MODE_STREAM`, NumPy resampling, and tighter `450 ms` VAD (`1431 ms` TTFA vs `6327 ms` legacy) |
| `haru-4b` emitted zero speech frames initially | Negative `--eop-bias` suppressed turn-taking | Keep `--eop-bias 0.5` in `start_haru.sh` and `config.json` |
| `VoicePool.playLocalTTs` failed (`code=100/101`) | Android 11 scoped storage blocks Wukong daemon from reading app private MP3s | Play TTS/answers inside our app process with `MediaPlayer` or `AudioTrack` + `LightApi.mouthOn()` |
| `faster-whisper` crashed inside `.venv` (`av.open metadata_errors`) | PyAV `19.0.2` incompatible keyword arg | Decode WAV to `f32le` `16 kHz` via `ffmpeg` and pass `np.float32` array directly to `model.transcribe()` |
| Robot servos lost holding torque when polling position | Calling `readAbsoluteAngle(id, true)` enabled `adcump` | Strictly call `readAbsoluteAngle(id, false)` everywhere |
| Unresponsive shutdown homing after `Thread.interrupt()` | Interrupted worker thread threw `InterruptedException` in `finally` latches | Call `Thread.interrupted()` at the top of `finally` before `restorePose` / `restoreNeutralSync` |
| Wireless ADB offline after robot reboot | Android `adbd` resets to USB mode on cold boot | Connect USB once, run `adb tcpip 5555 && adb connect <ROBOT_IP>:5555` |
