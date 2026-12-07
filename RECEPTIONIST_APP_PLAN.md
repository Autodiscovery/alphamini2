# Alpha Mini 2 Receptionist Robot App — Engineering & Architecture Plan

**Target Hardware & OS (Verified on Device `EAB013UBTF0000232`):**
- **Robot**: UBTECH Alpha Mini 2 (`ro.product.model=AlphaMini2`, Android 11 / API 30, `arm64-v8a`)
- **SoC & Compute**: Rockchip `rk356x`, 4 CPU cores, ~2.0 GB RAM (`MemTotal: 2007424 kB`), Mali GPU, Rockchip NPU (`/odm/wk_res/models/*.rknn` preloaded)
- **Camera**: 5 MP front-facing camera (`Facing: Back` in Android Camera2 HAL, 1 camera device, `Orientation: 0`)
- **Microphones & Speaker**: 4-mic circular array (16 kHz PCM; `channelConfig = 60` for 4-channel raw or `PreProcessedRecorder` for wake-up/beamforming/DOA) + onboard speaker (`VoicePool.playLocalTTs` / `MediaPlayer`)
- **Actuators**: 14 servos (`MotorApi`), including Neck Yaw (`13`, range `70..170`), Head Pitch (`11`, range `110..130`), Waist Yaw (`14`, range `70..170`), and arms (`1..4`)
- **SDK**: `opensdk-v1.0.6.aar` (`Master`, `WkSdk`, `FaceApi`, `MotorApi`, `ActionApi`, `ExpressApi`, `LightApi`, `SysEventApi`, `VoicePool`, `PreProcessedRecorder`)
- **Connectivity**: Dual-band Wi-Fi (`wlan0`, e.g., `Blueberry_castle` / `Autodiscovery_showroom`), wireless ADB (`192.168.8.142:5555`)

---

## 1. Architecture Overview (Why Hybrid Edge + LAN/Cloud)

With **2 GB total RAM** (~1.2 GB free), running a multi-billion-parameter LLM on-device alongside Android system services and UBTECH's `Master` + `controlservice` + `voiceservice` is not feasible. Instead, use a **3-tier hybrid architecture**:

```text
+-----------------------------------------------------------------------+
| Alpha Mini 2 (Android 11 / Kotlin App, MasterSkill + Foreground Svc)  |
|                                                                       |
|  [Camera / FaceApi] ---> [PD Head Tracker (<=0.5 rad/s)] ---> MotorApi|
|                                                                       |
|  [4-Mic AudioRecord] --> [VAD / Wakeword] --> [ASR + LLM + RAG]       |
|                                                   |  ^                |
|         +-----------------------------------------+  |                |
|         v                                            |                |
|  [Local KB Cache (JSON)] <--- (Fallback / Instant)   |                |
|         |                                            |                |
|         v                                            v                |
|  [TTS Audio / MediaPlayer] + [ExpressApi + LightApi + Gesture]        |
+--------------------------------------|--------------------------------+
                                       | Wi-Fi (Blueberry_castle / Showroom)
                                       v
+-----------------------------------------------------------------------+
| Optional LAN AI Server (Showroom PC) or Cloud API (Gemini / OpenAI)   |
|  - Faster-Whisper (ASR) + Ollama / Gemini (LLM + KB RAG) + Piper TTS  |
+-----------------------------------------------------------------------+
```

**Graceful Degradation**: If Wi-Fi or the upstream LLM server is unreachable, the app automatically falls back to the **on-device keyword/embedding Knowledgebase** ([autodiscovery_esa_kb.json](file:///home/robot/AIphamini2%20/autodiscovery_esa_kb.json)) + pre-synthesized or on-device Piper/Sherpa-ONNX English TTS so the receptionist never goes silent.

---

## 2. Face-Following Camera Pipeline

### Option A (Recommended First): UBTECH `FaceApi` (`sauronsdk`)
`opensdk-v1.0.6.aar` includes `com.ubtechinc.sauron.api.FaceApi`:
- `FaceApi.INSTANCE.faceTrack(timeoutSec, isContinuous, FaceTrackCallback)`
- Callback delivers `List<FaceTrackWithRecInfo>` plus `FaceDetail` fields:
  - `name` / `characterId` (recognized visitor vs unknown guest)
  - `lipMove` (useful to detect who is actively speaking!)
  - `width` / `height` (proxy for visitor distance)
- Also supports `detect(...)` and `takePicture(...)` for snapshot verification.
- **Pros**: Runs on the Rockchip NPU using the system vision daemon (`com.ubtechinc.wk2vision`), minimal CPU/RAM overhead in your app.

### Option B (Full Control): `CameraX` + ML Kit / Custom RKNN Face Detector
If you want raw bounding boxes `(cx, cy, w, h)` at 15–20 FPS for custom PD tracking:
1. Bind `CameraX` `ImageAnalysis` at `320x240` (`STRATEGY_KEEP_ONLY_LATEST`).
2. Run **Google ML Kit Face Detection** (fast on-device, ~15–25 ms/frame on ARM64) or `yolov6s_320.rknn` / BlazeFace on NPU.
3. Select the **primary target face**: largest bounding box area (closest visitor), with hysteresis (`+20%` area margin before switching targets) so the head doesn't jitter between two bystanders.

### Safe Head/Neck Servo Control Loop (10–15 Hz)
Map normalized image error `ex = (faceCenterX - 0.5)` and `ey = (faceCenterY - 0.5)` to safe target increments:
- **Deadband**: Ignore `|ex| < 0.06` and `|ey| < 0.08` to eliminate micro-oscillation.
- **PD / Proportional Step**:
  - Neck Yaw (`Servo 13`, safe clamp `[80, 160]`, center `120`): `targetYaw = clamp(curYaw - Kp_yaw * ex, 80, 160)`
  - Head Pitch (`Servo 11`, safe clamp `[112, 128]`, center `120`): `targetPitch = clamp(curPitch - Kp_pitch * ey, 112, 128)`
  - Optional Waist Yaw (`Servo 14`, safe clamp `[90, 150]`): slowly bleed large neck offsets (`|curYaw - 120| > 25°`) into waist rotation when untethered.
- **Speed & Smoothness**: Enforce `<= 25 deg/s` (`~0.44 rad/s <= 0.50 rad/s`) via `moveToAbsoluteAngle(id, target, durationMs, ResourcePolicy.Exclusive, ...)` where `durationMs >= ceil(|delta| / 25.0 * 1000)`.
- **Target Loss Behavior**: Hold last pose for `2.0 s`, then smoothly return to center (`120°`) or enter a slow `±20°` idle scan.
- **Teardown Safety**: Always read angles with `adcump = false` and smoothly return to neutral center inside `onDestroy` / `finally`.

---

## 3. Receptionist Conversation & Question-Answering Pipeline

### State Machine
```text
IDLE (slow scan / PIR or face check, soft white LED)
  |--[Face detected >= 0.6s OR Chest button / Wake word]--> GREETING
GREETING (eye emo_007, wave, play English greeting)
  |--> LISTENING (blue/cyan chest LED, 4-mic AudioRecord + VAD)
LISTENING
  |--[Speech end (700ms silence)]--> THINKING (amber/purple pulse LED)
  |--[No speech for 8s]------------> IDLE
THINKING (ASR -> RAG/KB -> LLM -> TTS audio)
  |--> SPEAKING (mouth LED on, subtle nod/hand gestures, barge-in active)
SPEAKING
  |--[Audio done]--> LISTENING (follow-up window, 6s)
  |--[Barge-in (chest press or loud voice)]--> stop audio --> LISTENING
```

### Audio Input (4-Mic Array)
- Use `AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buf)` for clean single-channel ASR streams, OR `channelConfig = 60` for raw 4-channel capture.
- Optionally pair with UBTECH's `PreProcessedRecorder` (`registerWakeupAngleListener` for Sound-Source DOA angle so the neck turns toward a speaker standing outside the camera FOV!).
- Gate audio with lightweight energy + zero-crossing VAD (or WebRTC VAD / Silero VAD via ONNX Runtime) to segment utterances cleanly.

### Speech Recognition (ASR) + LLM + Text-to-Speech (TTS)
*(Note: On this firmware, `VoicePool.playTTs` returns `404 /playTTs`, whereas `VoicePool.playLocalTTs(File)` and `MediaPlayer` work reliably. Therefore, TTS should be generated either by an on-device engine, a LAN server, or a cloud API and played via `AudioTrack`/`MediaPlayer`/`VoicePool.playLocalTTs`.)*

Choose one of two deployment modes depending on connectivity:
1. **LAN Showroom Mode (Zero Cloud Cost, Low Latency on `Blueberry_castle` / `Autodiscovery_showroom`)**:
   - Run a lightweight FastAPI/WebSocket service on the showroom PC (this Linux machine already has `ollama` installed):
     - **ASR**: `faster-whisper` (`small.en` / `base.en`) — ~200–400 ms latency.
     - **RAG + LLM**: Retrieve top-3 chunks from `autodiscovery_esa_kb.json` + Markdown docs, prompt a local 7B/8B model in `ollama` with strict grounding ("Answer in 1–2 concise spoken British English sentences using only the provided Autodiscovery & ESA context").
     - **TTS**: `piper-tts` (`en_GB-alba-medium` or `en_GB-cori-high`) or `kokoro` returning 24 kHz PCM/MP3 streamed directly to the robot's `AudioTrack`.
2. **Cloud / Standalone Wi-Fi Mode**:
   - Stream 16 kHz PCM over WebSocket directly from the robot to **Gemini Live API** (or OpenAI Realtime / REST Whisper + LLM + TTS), injecting the Autodiscovery & ESA knowledgebase in the system instruction.
3. **Offline Fallback Mode (No Wi-Fi Required)**:
   - On-device **Sherpa-ONNX** streaming English ASR (`zipformer-en`, ~70 MB RAM) + `AutodiscoveryKnowledgeBase` matcher + bundled `.mp3` clips (or on-device Sherpa-ONNX Piper `en_GB` TTS).

---

## 4. Knowledgebase Structure & Hot-Reload
- Store knowledge entries in structured JSON (`autodiscovery_esa_kb.json`) plus optional Markdown fact sheets under `/sdcard/autodiscovery_kb/` so showroom staff can update company facts, event schedules, or ESA Harwell demos via Wi-Fi ADB (`adb push`) or a small HTTP endpoint without rebuilding the APK.
- Include metadata per entry: `id`, `title`, `keywords`, `answer`, `audioFile`, `expression`, `gesture`, and `followupPrompt`.

---

## 5. Phased Implementation Roadmap
1. **Phase 1 — Face Tracking & Safety Harness (Week 1)**:
   - Implement `FaceTrackerService` wrapping `FaceApi` (and verify `CameraX` + ML Kit fallback).
   - Add PD neck/head controller (`Servo 13` & `11`) with deadband, `<= 25 deg/s` rate limit, battery/thermal monitor (`SysEventApi`), and `finally` homing.
   - Verify continuous 30-minute tracking without servo overheating or jitter.
2. **Phase 2 — Voice Loop & Local KB Integration (Week 2)**:
   - Wire 4-mic VAD + `PreProcessedRecorder` DOA angle + `AutodiscoveryKnowledgeBase` + `MediaPlayer`/`AudioTrack` playback.
   - Add chest-button barge-in (`SysEventApi` + `ChestEvent`) and synchronized `ExpressApi` / `LightApi` states.
3. **Phase 3 — Live ASR + LLM/RAG Backend (Week 3)**:
   - Connect to LAN `ollama` + `faster-whisper` + `piper` server (or Gemini Live API) over `Blueberry_castle` / `Autodiscovery_showroom` Wi-Fi with automatic offline KB fallback.
4. **Phase 4 — Showroom Receptionist Hardening (Week 4)**:
   - Register as a UBTECH `MasterSkill` + `BOOT_COMPLETED` foreground service (`DemoApplication` / `ReceptionistService`).
   - Add standing vs. tethered safety flag (disable waist/leg actions when `BatteryManager.EXTRA_PLUGGED != 0`).
   - Field-test with multiple visitors, background showroom noise, and multi-turn Q&A.
