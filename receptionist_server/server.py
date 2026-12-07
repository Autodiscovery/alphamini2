import asyncio
import hashlib
import io
import json
import os
import re
import shutil
import smtplib
import socket
import struct
import subprocess
import tempfile
import threading
import time
import uuid
import wave
import zipfile
from datetime import datetime
from email.message import EmailMessage
from pathlib import Path
from typing import Any, Optional

import edge_tts
import httpx
import numpy as np
import uvicorn
import websockets
from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, Response, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

BASE_DIR = Path(__file__).resolve().parent
WORKSPACE_DIR = BASE_DIR.parent
DASHBOARD_DIR = BASE_DIR / "dashboard"
CONFIG_PATH = BASE_DIR / "config.json"
PERSONA_PATH = BASE_DIR / "haru_persona.txt"
ASSET_KB_PATH = WORKSPACE_DIR / "mini_libs_robot_third_sdk" / "sdkdemo" / "src" / "main" / "assets" / "kb" / "autodiscovery_esa_kb.json"
ADB_BIN = "/home/robot/Android/Sdk/platform-tools/adb"
AUDIO_CACHE_DIR = BASE_DIR / "audio_cache"
ALERTS_DIR = BASE_DIR / "alerts"
DASHBOARD_DIR.mkdir(parents=True, exist_ok=True)
AUDIO_CACHE_DIR.mkdir(parents=True, exist_ok=True)
ALERTS_DIR.mkdir(parents=True, exist_ok=True)

_config_lock = threading.Lock()
_whisper_lock = threading.Lock()
_whisper_model = None
_SERVER_STARTED_AT = time.time()

_telemetry_lock = threading.Lock()
_robot_telemetry: dict[str, Any] = {}

_camera_lock = threading.Lock()
_camera_latest_jpeg: bytes = b""
_camera_latest_meta: dict[str, Any] = {"timestamp": 0.0, "bytes": 0, "seq": 0}
_camera_last_pull_at: float = 0.0
_camera_stream_viewers: int = 0
_camera_event: Optional[asyncio.Event] = None

_adb_cache_lock = threading.Lock()
_adb_cache: dict[str, Any] = {"checked_at": 0.0, "data": None}

_tasks_lock = threading.Lock()
_tasks_history: list[dict[str, Any]] = []
_running_proc: Optional[asyncio.subprocess.Process] = None
_running_task_id: Optional[str] = None


def load_config() -> dict[str, Any]:
    with _config_lock:
        with open(CONFIG_PATH, "r", encoding="utf-8") as f:
            cfg = json.load(f)
    # Optional env overrides for portable deployments
    if os.getenv("LLM_BASE_URL"):
        cfg["llm_base_url"] = os.environ["LLM_BASE_URL"]
    if os.getenv("LLM_MODEL"):
        cfg["llm_model"] = os.environ["LLM_MODEL"]
    smtp = cfg.setdefault("smtp", {})
    if os.getenv("SMTP_HOST"):
        smtp["host"] = os.environ["SMTP_HOST"]
        smtp["enabled"] = True
    if os.getenv("SMTP_PORT"):
        smtp["port"] = int(os.environ["SMTP_PORT"])
    if os.getenv("SMTP_USER"):
        smtp["username"] = os.environ["SMTP_USER"]
    if os.getenv("SMTP_PASS"):
        smtp["password"] = os.environ["SMTP_PASS"]
    if os.getenv("SMTP_FROM"):
        smtp["from_addr"] = os.environ["SMTP_FROM"]
    if os.getenv("SMTP_TO"):
        smtp["to_addrs"] = [a.strip() for a in os.environ["SMTP_TO"].split(",") if a.strip()]
        if smtp["to_addrs"]:
            smtp["enabled"] = True
    return cfg


def save_config(cfg: dict[str, Any]) -> None:
    with _config_lock:
        with open(CONFIG_PATH, "w", encoding="utf-8") as f:
            json.dump(cfg, f, indent=2)


def load_kb(cfg: dict[str, Any]) -> list[dict[str, Any]]:
    kb_path = Path(cfg.get("knowledgebase_path", str(BASE_DIR.parent / "autodiscovery_esa_kb.json")))
    if not kb_path.exists():
        kb_path = BASE_DIR.parent / "autodiscovery_esa_kb.json"
    if not kb_path.exists():
        return []
    with open(kb_path, "r", encoding="utf-8") as f:
        return json.load(f).get("entries", [])


def parse_hhmm(hhmm: str) -> int:
    m = re.fullmatch(r"\s*(\d{1,2}):(\d{2})\s*", hhmm)
    if not m:
        raise ValueError(f"Invalid HH:MM time '{hhmm}'")
    h, mn = int(m.group(1)), int(m.group(2))
    if not (0 <= h <= 23 and 0 <= mn <= 59):
        raise ValueError(f"Out of range HH:MM '{hhmm}'")
    return h * 60 + mn


def active_camera_viewers() -> int:
    with _camera_lock:
        pull_active = 1 if (time.time() - _camera_last_pull_at) < 5.0 else 0
        return _camera_stream_viewers + pull_active


def compute_effective_mode(cfg: dict[str, Any], now: Optional[datetime] = None) -> dict[str, Any]:
    now = now or datetime.now()
    guard_mode = str(cfg.get("guard_mode", "auto")).lower()
    start_str = str(cfg.get("guard_start_time", "20:00"))
    end_str = str(cfg.get("guard_end_time", "07:00"))

    if guard_mode == "on":
        effective = "night_guard"
        reason = "manual_on"
    elif guard_mode == "off":
        effective = "receptionist"
        reason = "manual_off"
    else:
        cur_min = now.hour * 60 + now.minute
        start_min = parse_hhmm(start_str)
        end_min = parse_hhmm(end_str)
        if start_min <= end_min:
            in_window = start_min <= cur_min < end_min
        else:
            in_window = cur_min >= start_min or cur_min < end_min
        effective = "night_guard" if in_window else "receptionist"
        reason = f"schedule_{start_str}_to_{end_str}"

    robot_cfg = cfg.get("robot", {})
    return {
        "guard_mode": guard_mode,
        "effective_mode": effective,
        "reason": reason,
        "guard_start_time": start_str,
        "guard_end_time": end_str,
        "alert_cooldown_sec": int(cfg.get("alert_cooldown_sec", 60)),
        "record_video_sec": int(cfg.get("record_video_sec", 15)),
        "idle_motion_enabled": bool(robot_cfg.get("idle_motion_enabled", True)),
        "idle_legs_enabled": bool(robot_cfg.get("idle_legs_enabled", True)),
        "camera_preview_fps": max(1, min(6, int(robot_cfg.get("camera_preview_fps", 4)))),
        "camera_viewers": active_camera_viewers(),
        "server_time": now.strftime("%Y-%m-%d %H:%M:%S"),
    }


def resolve_adb_bin() -> Optional[str]:
    if Path(ADB_BIN).exists():
        return ADB_BIN
    return shutil.which("adb")


def _run_adb_cmd(adb: str, args: list[str], timeout_sec: float = 2.5) -> str:
    proc = subprocess.run(
        [adb, *args],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        timeout=timeout_sec,
    )
    return proc.stdout.strip()


def _select_adb_serial(devices: list[dict[str, str]], configured: str) -> Optional[str]:
    online = [d["serial"] for d in devices if d.get("state") == "device"]
    if not online:
        return None
    if configured and configured != "auto" and configured in online:
        return configured
    for s in online:
        if ":" in s:
            return s
    return online[0]


def probe_adb_status(cfg: dict[str, Any], force: bool = False) -> dict[str, Any]:
    now = time.time()
    with _adb_cache_lock:
        if not force and _adb_cache["data"] is not None and (now - _adb_cache["checked_at"]) < 3.0:
            return _adb_cache["data"]

    adb = resolve_adb_bin()
    result: dict[str, Any] = {
        "connected": False,
        "serial": None,
        "devices": [],
        "battery_level": None,
        "plugged": None,
        "battery_temp_c": None,
        "battery_voltage_mv": None,
        "wifi_ip": None,
        "active_activity": None,
        "error": None,
    }
    if not adb:
        result["error"] = "adb binary not found"
    else:
        try:
            dev_out = _run_adb_cmd(adb, ["devices"], timeout_sec=2.0)
            devices = []
            for line in dev_out.splitlines()[1:]:
                parts = line.split()
                if len(parts) >= 2:
                    devices.append({"serial": parts[0], "state": parts[1]})
            result["devices"] = devices
            configured_target = str(cfg.get("robot", {}).get("adb_target", "auto")).strip()
            serial = _select_adb_serial(devices, configured_target)
            result["serial"] = serial
            if serial:
                result["connected"] = True
                bat = _run_adb_cmd(adb, ["-s", serial, "shell", "dumpsys", "battery"], timeout_sec=2.5)
                usb = ac = wireless = False
                for line in bat.splitlines():
                    low = line.strip()
                    if low.startswith("level:"):
                        result["battery_level"] = int(low.split(":", 1)[1].strip())
                    elif low.startswith("temperature:"):
                        result["battery_temp_c"] = round(int(low.split(":", 1)[1].strip()) / 10.0, 1)
                    elif low.startswith("voltage:"):
                        result["battery_voltage_mv"] = int(low.split(":", 1)[1].strip())
                    elif low.startswith("USB powered:") and "true" in low.lower():
                        usb = True
                    elif low.startswith("AC powered:") and "true" in low.lower():
                        ac = True
                    elif low.startswith("Wireless powered:") and "true" in low.lower():
                        wireless = True
                result["plugged"] = usb or ac or wireless

                ip_out = _run_adb_cmd(adb, ["-s", serial, "shell", "ip route | head -n 4"], timeout_sec=2.0)
                m_ip = re.search(r"\bsrc\s+(\d+\.\d+\.\d+\.\d+)", ip_out)
                if m_ip:
                    result["wifi_ip"] = m_ip.group(1)
                elif ":" in serial:
                    result["wifi_ip"] = serial.split(":", 1)[0]

                act_out = _run_adb_cmd(
                    adb,
                    ["-s", serial, "shell", "dumpsys activity activities | grep -E 'ResumedActivity|topResumedActivity' | head -n 2"],
                    timeout_sec=2.5,
                )
                m_act = re.search(r"com\.ubtrobot\.[^\s/}]+/[^\s}]+", act_out)
                if m_act:
                    result["active_activity"] = m_act.group(0)
                elif act_out:
                    result["active_activity"] = act_out.splitlines()[0].strip()[:120]
        except Exception as exc:
            result["error"] = str(exc)

    with _adb_cache_lock:
        _adb_cache["checked_at"] = time.time()
        _adb_cache["data"] = result
    return result


def get_host_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.168.8.1", 80))
            return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"


def get_kb_path(cfg: dict[str, Any]) -> Path:
    p = Path(cfg.get("knowledgebase_path", str(WORKSPACE_DIR / "autodiscovery_esa_kb.json")))
    if not p.exists():
        p = WORKSPACE_DIR / "autodiscovery_esa_kb.json"
    return p


def kb_fallback_answer(question: str, entries: list[dict[str, Any]]) -> dict[str, str]:
    q_norm = re.sub(r"[^a-z0-9\s]", " ", question.lower())
    tokens = {t for t in q_norm.split() if len(t) >= 2}
    best = None
    best_score = 0
    for entry in entries:
        if entry.get("id") == "fallback":
            continue
        score = 0
        for kw in entry.get("keywords", []):
            kw_norm = re.sub(r"[^a-z0-9\s]", " ", kw.lower()).strip()
            if not kw_norm:
                continue
            if kw_norm in q_norm:
                score += 8 if " " in kw_norm else 5
            else:
                for kt in kw_norm.split():
                    if len(kt) >= 3 and kt in tokens:
                        score += 2
        if score > best_score:
            best_score = score
            best = entry
    if best and best_score >= 4:
        return best
    for entry in entries:
        if entry.get("id") == "fallback":
            return entry
    return {
        "id": "fallback",
        "answer": "Hello! I am Ao for Autodiscovery. Please ask me about our robots or the ESA Harwell project.",
        "expression": "emo_007",
        "gesture": "nod",
    }


def build_system_prompt(entries: list[dict[str, Any]]) -> str:
    facts = "\n".join(
        f"- {e['title']}: {e['answer']}"
        for e in entries
        if e.get("id") != "fallback"
    )
    return (
        "You are Ao, the friendly showroom receptionist robot for Autodiscovery "
        "in Wantage, Oxfordshire, UK.\n"
        "Answer the visitor's question concisely in 1 to 3 clear spoken English sentences suitable for text-to-speech. "
        "Do NOT output markdown, bullet lists, URLs with slashes, or emojis. "
        "Base your answer strictly on the verified knowledgebase below; if the answer is not in the facts, "
        "politely say you do not have that specific detail and invite them to speak with the Autodiscovery team.\n\n"
        f"Verified Knowledgebase:\n{facts}"
    )


def strip_thinking(text: str) -> str:
    cleaned = re.sub(r"<think>.*?</think>", "", text, flags=re.DOTALL).strip()
    cleaned = re.sub(r"\s+", " ", cleaned).strip()
    return cleaned


async def pick_lm_studio_model(client: httpx.AsyncClient, base_url: str, api_key: str) -> Optional[str]:
    resp = await client.get(
        f"{base_url.rstrip('/')}/models",
        headers={"Authorization": f"Bearer {api_key}"},
        timeout=3.0,
    )
    resp.raise_for_status()
    ids = [m["id"] for m in resp.json().get("data", []) if "id" in m]
    non_embed = [mid for mid in ids if "embed" not in mid.lower()]
    if not non_embed:
        return None
    priorities = [
        "qwen/qwen3-vl-4b", "qwen3-vl-4b", "unsloth/inkling-2-mini",
        "qwen4", "qwen-4", "qwen3-4b", "unsloth", "qwen", "gemma-4", "gemma",
    ]
    normal = [mid for mid in non_embed if "thinking" not in mid.lower()]
    pool = normal if normal else non_embed
    for pat in priorities:
        for mid in pool:
            if pat in mid.lower():
                return mid
    return pool[0]


async def call_openai_chat(
    client: httpx.AsyncClient,
    base_url: str,
    api_key: str,
    model: str,
    system_prompt: str,
    question: str,
) -> str:
    payload = {
        "model": model,
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": question},
        ],
        "temperature": 0.3,
        "max_tokens": 500,
    }
    resp = await client.post(
        f"{base_url.rstrip('/')}/chat/completions",
        headers={"Authorization": f"Bearer {api_key}"},
        json=payload,
        timeout=25.0,
    )
    resp.raise_for_status()
    content = resp.json()["choices"][0]["message"]["content"]
    cleaned = strip_thinking(content)
    if not cleaned:
        raise ValueError("Empty LLM response after stripping reasoning tags")
    return cleaned


async def query_llm(question: str, cfg: dict[str, Any], entries: list[dict[str, Any]]) -> tuple[str, str, str]:
    sys_prompt = build_system_prompt(entries)
    async with httpx.AsyncClient() as client:
        # 1. Try primary OpenAI-compatible server (LM Studio / Qwen)
        base_url = cfg.get("llm_base_url", "http://127.0.0.1:1234/v1")
        api_key = cfg.get("llm_api_key", "lm-studio")
        configured_model = cfg.get("llm_model", "auto")
        try:
            model = (
                await pick_lm_studio_model(client, base_url, api_key)
                if configured_model == "auto"
                else configured_model
            )
            if model:
                ans = await call_openai_chat(client, base_url, api_key, model, sys_prompt, question)
                return ans, "lm_studio", model
        except Exception as exc:
            print(f"[LLM] Primary LM Studio failed: {exc}")

        # 2. Try Ollama fallback
        ollama_url = cfg.get("ollama_fallback_url", "http://127.0.0.1:11434/v1")
        ollama_model = cfg.get("ollama_fallback_model", "gemma4:e4b")
        try:
            ans = await call_openai_chat(client, ollama_url, "ollama", ollama_model, sys_prompt, question)
            return ans, "ollama", ollama_model
        except Exception as exc:
            print(f"[LLM] Ollama fallback failed: {exc}")

    # 3. Deterministic KB fallback
    match = kb_fallback_answer(question, entries)
    return match["answer"], "kb_fallback", match.get("id", "fallback")


def wav_bytes_to_pcm24k(wav_bytes: bytes) -> bytes:
    """Decode standard PCM WAV in memory and linear-resample to 24 kHz mono s16le."""
    try:
        with wave.open(io.BytesIO(wav_bytes), "rb") as wf:
            sr = wf.getframerate()
            ch = wf.getnchannels()
            sw = wf.getsampwidth()
            raw = wf.readframes(wf.getnframes())
        if sw == 2 and raw:
            arr = np.frombuffer(raw, dtype=np.int16).astype(np.float32)
            if ch > 1:
                arr = arr.reshape(-1, ch).mean(axis=1)
            if sr != 24000 and arr.size > 0:
                new_len = int(round(arr.size * 24000.0 / float(sr)))
                if new_len <= 0:
                    return b""
                arr = np.interp(
                    np.linspace(0.0, arr.size - 1, num=new_len, dtype=np.float32),
                    np.arange(arr.size, dtype=np.float32),
                    arr,
                )
            return np.clip(np.round(arr), -32768, 32767).astype(np.int16).tobytes()
    except Exception:
        pass

    with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as tmp_in:
        tmp_in.write(wav_bytes)
        in_wav = Path(tmp_in.name)
    try:
        proc = subprocess.run(
            ["ffmpeg", "-y", "-i", str(in_wav), "-f", "s16le", "-ac", "1", "-ar", "24000", "pipe:1"],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
        )
        return proc.stdout
    finally:
        in_wav.unlink(missing_ok=True)


def pcm24k_to_wav_bytes(pcm: bytes, sample_rate: int = 24000) -> bytes:
    """Wrap raw mono 16-bit PCM in a 44-byte RIFF/WAV header without ffmpeg."""
    data_len = len(pcm)
    header = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        36 + data_len,
        b"WAVE",
        b"fmt ",
        16,
        1,
        1,
        sample_rate,
        sample_rate * 2,
        2,
        16,
        b"data",
        data_len,
    )
    return header + pcm


async def query_haru_voice(wav_bytes: bytes, cfg: dict[str, Any]) -> tuple[str, str, int]:
    t0 = time.perf_counter()
    haru_http = cfg.get("haru_url", "http://127.0.0.1:8766").rstrip("/")
    haru_ws = haru_http.replace("https://", "wss://").replace("http://", "ws://") + "/v1/dialogue"

    user_pcm = wav_bytes_to_pcm24k(wav_bytes)
    if len(user_pcm) < 3200:
        raise ValueError("Input audio too short for Haru-4B")

    out_frames: list[bytes] = []
    texts: list[str] = []

    async with websockets.connect(haru_ws, max_size=None, open_timeout=5.0) as ws:
        await ws.send(json.dumps({"type": "start", "eop_bias": float(cfg.get("haru_eop_bias", 0.5))}))
        started = json.loads(await ws.recv())
        if started.get("type") != "started":
            raise RuntimeError(f"Unexpected Haru handshake: {started}")

        frame_bytes = int(started["frame_samples"]) * 2
        silence = b"\x00" * frame_bytes
        chunks = [user_pcm[i : i + frame_bytes] for i in range(0, len(user_pcm), frame_bytes)]
        if len(chunks[-1]) < frame_bytes:
            chunks[-1] = chunks[-1] + b"\x00" * (frame_bytes - len(chunks[-1]))

        async def recv_one() -> tuple[bytes, float, str]:
            frame_txt = ""
            while True:
                msg = await asyncio.wait_for(ws.recv(), timeout=15.0)
                if isinstance(msg, bytes):
                    arr = np.frombuffer(msg, dtype=np.int16).astype(np.float32)
                    rms = float(np.sqrt(np.mean(arr * arr))) if arr.size else 0.0
                    return msg, rms, frame_txt
                ev = json.loads(msg)
                if ev.get("type") == "text":
                    frame_txt += ev.get("text", "")
                elif ev.get("type") in ("end", "error"):
                    raise RuntimeError(f"Haru dialogue closed: {ev}")

        await recv_one()  # initial prompt frame
        spoke = False
        quiet_streak = 0

        for ch in chunks:
            await ws.send(ch)
            pcm, rms, txt = await recv_one()
            if txt:
                texts.append(txt)
            if rms > 200 or txt.strip():
                spoke = True
                quiet_streak = 0
                out_frames.append(pcm)

        for _ in range(60):
            await ws.send(silence)
            pcm, rms, txt = await recv_one()
            if txt:
                texts.append(txt)
            if rms > 200 or txt.strip():
                spoke = True
                quiet_streak = 0
                out_frames.append(pcm)
            elif spoke:
                out_frames.append(pcm)
                quiet_streak += 1
                if quiet_streak >= 5:
                    break

        await ws.send(json.dumps({"type": "hang_up"}))

    if not out_frames:
        raise RuntimeError("Haru-4B produced no speech frames")

    raw_pcm = b"".join(out_frames)
    key = hashlib.sha256(raw_pcm).hexdigest()[:20]
    wav_name = f"haru_{key}.wav"
    wav_out_path = AUDIO_CACHE_DIR / wav_name
    if not wav_out_path.exists():
        wav_out_path.write_bytes(pcm24k_to_wav_bytes(raw_pcm, sample_rate=24000))

    reply_text = "".join(texts).strip() or "(spoken response)"
    latency_ms = int((time.perf_counter() - t0) * 1000)
    return reply_text, wav_name, latency_ms


def get_whisper_model(model_name: str):
    global _whisper_model
    with _whisper_lock:
        if _whisper_model is None:
            from faster_whisper import WhisperModel
            _whisper_model = WhisperModel(model_name, device="cpu", compute_type="int8")
        return _whisper_model


def transcribe_wav(wav_path: Path, model_name: str) -> str:
    import numpy as np

    proc = subprocess.run(
        ["ffmpeg", "-y", "-i", str(wav_path), "-f", "f32le", "-ac", "1", "-ar", "16000", "pipe:1"],
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
    )
    audio_np = np.frombuffer(proc.stdout, dtype=np.float32)
    if audio_np.size == 0:
        return ""
    model = get_whisper_model(model_name)
    segments, _ = model.transcribe(audio_np, language="en", beam_size=3, vad_filter=True)
    text = " ".join(seg.text.strip() for seg in segments).strip()
    return text


async def synthesize_mp3(text: str, voice: str) -> str:
    key = hashlib.sha256(f"{voice}:{text}".encode("utf-8")).hexdigest()[:20]
    filename = f"tts_{key}.mp3"
    out_path = AUDIO_CACHE_DIR / filename
    if out_path.exists() and out_path.stat().st_size > 1000:
        return filename

    tmp_raw = AUDIO_CACHE_DIR / f".tmp_{key}.mp3"
    try:
        comm = edge_tts.Communicate(text, voice)
        await comm.save(str(tmp_raw))
        subprocess.run(
            ["ffmpeg", "-y", "-i", str(tmp_raw), "-ac", "1", "-ar", "24000", "-b:a", "64k", str(out_path)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        return filename
    except Exception as exc:
        print(f"[TTS] edge-tts failed ({exc}), trying espeak-ng fallback")
        espeak = shutil.which("espeak-ng") or shutil.which("espeak")
        if not espeak:
            raise RuntimeError(f"TTS failed and no espeak-ng fallback installed: {exc}")
        tmp_wav = AUDIO_CACHE_DIR / f".tmp_{key}.wav"
        try:
            subprocess.run([espeak, "-v", "en", "-w", str(tmp_wav), text], check=True)
            subprocess.run(
                ["ffmpeg", "-y", "-i", str(tmp_wav), "-ac", "1", "-ar", "24000", "-b:a", "64k", str(out_path)],
                check=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            return filename
        finally:
            tmp_wav.unlink(missing_ok=True)
    finally:
        tmp_raw.unlink(missing_ok=True)


def send_night_guard_email(
    cfg: dict[str, Any],
    incident_dir: Path,
    incident_id: str,
    meta: dict[str, Any],
    snapshot_bytes: bytes,
) -> tuple[bool, str]:
    smtp_cfg = cfg.get("smtp", {})
    to_addrs = smtp_cfg.get("to_addrs") or []
    from_addr = smtp_cfg.get("from_addr") or smtp_cfg.get("username") or "ao@autodiscovery.local"

    msg = EmailMessage()
    msg["Subject"] = f"[Ao Night Guard] Person Detected ({meta.get('timestamp', incident_id)})"
    msg["From"] = from_addr
    msg["To"] = ", ".join(to_addrs) if to_addrs else "security@autodiscovery.local"
    msg.set_content(
        "Autodiscovery Ao Night Guard Alert\n"
        "===================================\n"
        f"Incident ID : {incident_id}\n"
        f"Timestamp   : {meta.get('timestamp', '')}\n"
        f"Reason      : {meta.get('reason', 'person_detected')}\n"
        f"Device      : {meta.get('device', 'Ao')}\n"
        f"Pose        : neck={meta.get('neck', '?')} head={meta.get('head', '?')}\n"
        f"Motion Score: {meta.get('motion_score', '?')}\n\n"
        "A snapshot from the robot's camera is attached. "
        "Video recording is uploaded separately to the showroom server.\n"
    )
    msg.add_attachment(snapshot_bytes, maintype="image", subtype="jpeg", filename="snapshot.jpg")

    eml_path = incident_dir / "alert.eml"
    eml_path.write_bytes(msg.as_bytes())

    if not smtp_cfg.get("enabled"):
        return False, "smtp_disabled_saved_eml_locally"
    if not smtp_cfg.get("host") or not to_addrs:
        return False, "smtp_missing_host_or_recipients_saved_eml_locally"

    host = str(smtp_cfg["host"])
    port = int(smtp_cfg.get("port", 587))
    username = str(smtp_cfg.get("username", ""))
    password = str(smtp_cfg.get("password", ""))
    use_tls = bool(smtp_cfg.get("use_tls", True))

    try:
        if port == 465:
            with smtplib.SMTP_SSL(host, port, timeout=15) as server:
                if username:
                    server.login(username, password)
                server.send_message(msg)
        else:
            with smtplib.SMTP(host, port, timeout=15) as server:
                server.ehlo()
                if use_tls:
                    server.starttls()
                    server.ehlo()
                if username:
                    server.login(username, password)
                server.send_message(msg)
        return True, f"sent_to_{len(to_addrs)}_recipients"
    except Exception as exc:
        return False, f"smtp_error:{exc}"


app = FastAPI(title="Autodiscovery Ao Receptionist & Night Guard Server")
app.mount("/static", StaticFiles(directory=str(DASHBOARD_DIR)), name="static")


class AskRequest(BaseModel):
    question: str


class ModeUpdateRequest(BaseModel):
    guard_mode: Optional[str] = None
    guard_start_time: Optional[str] = None
    guard_end_time: Optional[str] = None
    alert_cooldown_sec: Optional[int] = None
    record_video_sec: Optional[int] = None


class TaskRunRequest(BaseModel):
    task: str
    params: dict[str, Any] = {}


class PersonaUpdateRequest(BaseModel):
    persona: str


class KbEntryRequest(BaseModel):
    id: str
    title: str
    keywords: list[str]
    answer: str
    expression: str = "emo_007"
    gesture: str = "nod"


class MotionPlayRequest(BaseModel):
    motion: str


class PoseRequest(BaseModel):
    reset: bool = False
    neck: Optional[int] = None
    head: Optional[int] = None
    waist: Optional[int] = None
    r_shoulder: Optional[int] = None
    r_arm: Optional[int] = None
    l_shoulder: Optional[int] = None
    l_arm: Optional[int] = None
    duration_ms: int = 1400
    expression: Optional[str] = None
    led_rgb: Optional[list[int]] = None


DYNAMIC_MOTIONS: list[dict[str, Any]] = [
    {
        "id": "friendly_bow",
        "title": "Friendly Bow",
        "category": "Greeting",
        "uses_legs": True,
        "duration_sec": 6,
        "description": "Welcoming open-arm sweep with a soft-knee respectful bow and warm smile.",
    },
    {
        "id": "tai_chi_flow",
        "title": "Tai Chi Flow",
        "category": "Dynamic Balance",
        "uses_legs": True,
        "duration_sec": 8,
        "description": "Slow curved left-to-right weight shift, opposing waist twist, and martial arm arcs.",
    },
    {
        "id": "celebration_cheer",
        "title": "Celebration Cheer",
        "category": "Expressive",
        "uses_legs": True,
        "duration_sec": 9,
        "description": "Two-stage overhead arm lift, joyful elbow pumps, soft knee bounce, and festive LEDs.",
    },
    {
        "id": "happy_groove",
        "title": "Happy Groove",
        "category": "Rhythmic",
        "uses_legs": True,
        "duration_sec": 7,
        "description": "Two-beat balanced groove with alternating leg sway, swinging arms, and head bob.",
    },
    {
        "id": "curious_explorer",
        "title": "Curious Explorer",
        "category": "Showroom",
        "uses_legs": True,
        "duration_sec": 6,
        "description": "Wide left-to-right neck/waist look-around with attentive forearm lift and weight shift.",
    },
    {
        "id": "double_wave",
        "title": "Double Head-Height Wave",
        "category": "Greeting",
        "uses_legs": False,
        "duration_sec": 9,
        "description": "Smooth two-stage double-arm lift up to head height with synchronized waves.",
    },
    {
        "id": "stretch_refresh",
        "title": "Stretch & Refresh",
        "category": "Wellness",
        "uses_legs": True,
        "duration_sec": 8,
        "description": "Upward reaching stretch, slight knee soften, and calm exhale return.",
    },
    {
        "id": "martial_salute",
        "title": "Martial Fist-Palm Salute",
        "category": "Greeting",
        "uses_legs": True,
        "duration_sec": 5,
        "description": "Chest-level fist-palm salute with subtle knee settle and respectful head dip.",
    },
    {
        "id": "natural_idle",
        "title": "Natural Full-Body Idle",
        "category": "Idle Loop",
        "uses_legs": True,
        "duration_sec": 13,
        "description": "Four-phase slow standing sway moving legs, waist, and arms organically.",
    },
]

VERIFIED_EXPRESSIONS: list[dict[str, str]] = [
    {"id": "001_face", "label": "Neutral Eyes (001_face)"},
    {"id": "001blink", "label": "Soft Blink (001blink)"},
    {"id": "emo_007", "label": "Happy / Smile (emo_007)"},
    {"id": "emo_009", "label": "Playful / Groove (emo_009)"},
    {"id": "emo_011", "label": "Calm / Respectful (emo_011)"},
    {"id": "emo_013", "label": "Curious / Wonder (emo_013)"},
    {"id": "emo_016", "label": "Sparkle / Excited (emo_016)"},
    {"id": "emo_022", "label": "Gentle Wink (emo_022)"},
]


async def _run_motion_task(task_record: dict[str, Any], adb: str, serial: str, motion_id: str) -> None:
    global _running_proc, _running_task_id
    pkg = "com.ubtrobot.mini.sdkdemo"
    activity = f"{pkg}/.ReceptionistActivity"
    markers = ("=== MOTION COMPLETE ===", "=== RECEPTIONIST IDLE TEST COMPLETE ===")
    completed_cleanly = False
    try:
        await asyncio.to_thread(_run_adb_cmd, adb, ["-s", serial, "logcat", "-c"], 2.5)
        await asyncio.to_thread(
            _run_adb_cmd,
            adb,
            ["-s", serial, "shell", "am", "start", "-W", "-n", activity, "--es", "mode", "motion", "--es", "motion_name", motion_id],
            5.0,
        )
        proc = await asyncio.create_subprocess_exec(
            adb, "-s", serial, "logcat", "-v", "time", "-s", "ReceptionistApp:I",
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.STDOUT,
            cwd=str(WORKSPACE_DIR),
        )
        _running_proc = proc
        assert proc.stdout is not None
        deadline = time.monotonic() + 45.0
        while time.monotonic() < deadline:
            remaining = max(0.5, deadline - time.monotonic())
            try:
                line = await asyncio.wait_for(proc.stdout.readline(), timeout=remaining)
            except asyncio.TimeoutError:
                with _tasks_lock:
                    task_record["logs"].append("[TIMEOUT] waiting for motion completion")
                break
            if not line:
                break
            text = line.decode("utf-8", errors="replace").rstrip("\r\n")
            with _tasks_lock:
                task_record["logs"].append(text)
                if len(task_record["logs"]) > 200:
                    task_record["logs"] = task_record["logs"][-200:]
            if any(m in text for m in markers):
                completed_cleanly = True
                break

        if proc.returncode is None:
            proc.terminate()
            try:
                await asyncio.wait_for(proc.wait(), timeout=2.0)
            except asyncio.TimeoutError:
                proc.kill()
                await proc.wait()

        with _tasks_lock:
            if task_record["status"] == "running":
                task_record["exit_code"] = 0 if completed_cleanly else 1
                task_record["status"] = "completed" if completed_cleanly else "failed"
            task_record["finished_at"] = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    except Exception as exc:
        with _tasks_lock:
            task_record["logs"].append(f"[ERROR] {exc}")
            if task_record["status"] == "running":
                task_record["exit_code"] = 1
                task_record["status"] = "failed"
            task_record["finished_at"] = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    finally:
        if _running_task_id == task_record["id"]:
            _running_proc = None
            _running_task_id = None


async def _run_task_subprocess(task_record: dict[str, Any], cmd: list[str]) -> None:
    global _running_proc, _running_task_id
    try:
        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.STDOUT,
            cwd=str(WORKSPACE_DIR),
        )
        _running_proc = proc
        assert proc.stdout is not None
        while True:
            line = await proc.stdout.readline()
            if not line:
                break
            text = line.decode("utf-8", errors="replace").rstrip("\r\n")
            with _tasks_lock:
                task_record["logs"].append(text)
                if len(task_record["logs"]) > 200:
                    task_record["logs"] = task_record["logs"][-200:]
        rc = await proc.wait()
        with _tasks_lock:
            task_record["exit_code"] = rc
            if task_record["status"] == "running":
                task_record["status"] = "completed" if rc == 0 else "failed"
            task_record["finished_at"] = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    except Exception as exc:
        with _tasks_lock:
            task_record["logs"].append(f"[ERROR] {exc}")
            if task_record["status"] == "running":
                task_record["status"] = "failed"
            task_record["finished_at"] = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    finally:
        if _running_task_id == task_record["id"]:
            _running_proc = None
            _running_task_id = None


async def _run_restart_haru_task(task_record: dict[str, Any]) -> None:
    global _running_task_id
    try:
        def _restart_sync() -> tuple[int, list[str]]:
            logs: list[str] = []
            subprocess.run(["fuser", "-k", "8766/tcp"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            time.sleep(1.0)
            with open(BASE_DIR / "haru.log", "w", encoding="utf-8") as haru_log:
                subprocess.Popen(
                    ["bash", str(BASE_DIR / "start_haru.sh")],
                    cwd=str(BASE_DIR),
                    stdout=haru_log,
                    stderr=subprocess.STDOUT,
                    start_new_session=True,
                )
            logs.append("Launched start_haru.sh, waiting for /health...")
            import urllib.request
            for i in range(30):
                try:
                    with urllib.request.urlopen("http://127.0.0.1:8766/health", timeout=1.5) as resp:
                        if resp.status == 200:
                            logs.append(f"Haru-4B ready on port 8766 after {i + 1}s")
                            return 0, logs
                except Exception:
                    pass
                time.sleep(1.0)
            logs.append("Timed out waiting for Haru-4B /health")
            return 1, logs

        rc, lines = await asyncio.to_thread(_restart_sync)
        with _tasks_lock:
            task_record["logs"].extend(lines)
            task_record["exit_code"] = rc
            task_record["status"] = "completed" if rc == 0 else "failed"
            task_record["finished_at"] = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    finally:
        if _running_task_id == task_record["id"]:
            _running_task_id = None


@app.get("/health")
async def health() -> dict[str, Any]:
    cfg = load_config()
    mode_info = compute_effective_mode(cfg)
    selected_model = None
    haru_status = "offline"
    async with httpx.AsyncClient() as client:
        try:
            hr = await client.get(f"{cfg.get('haru_url', 'http://127.0.0.1:8766').rstrip('/')}/health", timeout=1.5)
            if hr.status_code == 200:
                haru_status = "online"
        except Exception:
            pass
        try:
            selected_model = await pick_lm_studio_model(
                client,
                cfg.get("llm_base_url", "http://127.0.0.1:1234/v1"),
                cfg.get("llm_api_key", "lm-studio"),
            )
        except Exception:
            pass
    return {
        "status": "ok",
        "voice_engine": cfg.get("voice_engine", "haru-4b"),
        "haru_status": haru_status,
        "haru_model": cfg.get("haru_model", "haru-4b:q8_0"),
        "lm_studio_model": selected_model,
        "ollama_fallback_model": cfg.get("ollama_fallback_model"),
        **mode_info,
    }


@app.get("/mode")
def get_mode() -> dict[str, Any]:
    return compute_effective_mode(load_config())


@app.post("/mode")
def set_mode(req: ModeUpdateRequest) -> dict[str, Any]:
    cfg = load_config()
    if req.guard_mode is not None:
        gm = req.guard_mode.lower().strip()
        if gm not in {"auto", "on", "off"}:
            raise HTTPException(status_code=400, detail="guard_mode must be auto, on, or off")
        cfg["guard_mode"] = gm
    if req.guard_start_time is not None:
        parse_hhmm(req.guard_start_time)
        cfg["guard_start_time"] = req.guard_start_time.strip()
    if req.guard_end_time is not None:
        parse_hhmm(req.guard_end_time)
        cfg["guard_end_time"] = req.guard_end_time.strip()
    if req.alert_cooldown_sec is not None:
        cfg["alert_cooldown_sec"] = max(5, int(req.alert_cooldown_sec))
    if req.record_video_sec is not None:
        cfg["record_video_sec"] = max(3, min(60, int(req.record_video_sec)))
    save_config(cfg)
    return compute_effective_mode(cfg)


@app.post("/api/ask")
async def api_ask(req: AskRequest) -> dict[str, Any]:
    question = req.question.strip()
    if not question:
        raise HTTPException(status_code=400, detail="Empty question")
    cfg = load_config()
    entries = load_kb(cfg)
    answer, source, model = await query_llm(question, cfg, entries)
    audio_file = await synthesize_mp3(answer, cfg.get("tts_voice", "en-US-AvaNeural"))
    return {
        "question": question,
        "answer": answer,
        "audio_url": f"/audio/{audio_file}",
        "source": source,
        "model": model,
        "expression": "emo_007",
        "gesture": "nod",
    }


@app.post("/api/voice")
async def api_voice(audio: UploadFile = File(...)) -> dict[str, Any]:
    cfg = load_config()
    raw = await audio.read()
    if len(raw) < 1000:
        raise HTTPException(status_code=400, detail="Audio too short")

    if cfg.get("voice_engine", "haru-4b") == "haru-4b":
        try:
            reply_text, audio_file, latency_ms = await query_haru_voice(raw, cfg)
            return {
                "transcript": "(speech-to-speech)",
                "answer": reply_text,
                "audio_url": f"/audio/{audio_file}",
                "source": "haru-4b",
                "model": cfg.get("haru_model", "haru-4b:q8_0"),
                "latency_ms": latency_ms,
                "expression": "emo_007",
                "gesture": "nod",
            }
        except Exception as exc:
            print(f"[HARU] Haru-4B voice failed ({exc}), falling back to Whisper+LLM+TTS")

    with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as tmp:
        tmp.write(raw)
        wav_path = Path(tmp.name)

    try:
        transcript = await asyncio.to_thread(transcribe_wav, wav_path, cfg.get("asr_model", "base.en"))
    finally:
        wav_path.unlink(missing_ok=True)

    if not transcript:
        return {
            "transcript": "",
            "answer": "",
            "audio_url": "",
            "source": "empty_asr",
            "model": cfg.get("asr_model", "base.en"),
            "expression": "001_face",
            "gesture": "none",
        }

    entries = load_kb(cfg)
    answer, source, model = await query_llm(transcript, cfg, entries)
    audio_file = await synthesize_mp3(answer, cfg.get("tts_voice", "en-US-AvaNeural"))
    return {
        "transcript": transcript,
        "answer": answer,
        "audio_url": f"/audio/{audio_file}",
        "source": source,
        "model": model,
        "expression": "emo_007",
        "gesture": "nod",
    }


@app.post("/api/voice-stream")
async def api_voice_stream(audio: UploadFile = File(...)):
    """Stream raw 24 kHz s16le mono PCM frames directly from Haru-4B for minimal TTFA."""
    cfg = load_config()
    raw = await audio.read()
    if len(raw) < 1000:
        raise HTTPException(status_code=400, detail="Audio too short")

    user_pcm = wav_bytes_to_pcm24k(raw)
    if len(user_pcm) < 3200:
        raise HTTPException(status_code=400, detail="Audio too short for Haru-4B")

    haru_http = cfg.get("haru_url", "http://127.0.0.1:8766").rstrip("/")
    haru_ws = haru_http.replace("https://", "wss://").replace("http://", "ws://") + "/v1/dialogue"
    eop_bias = float(cfg.get("haru_eop_bias", 0.5))

    ws = await websockets.connect(haru_ws, max_size=None, open_timeout=3.0)
    try:
        await ws.send(json.dumps({"type": "start", "eop_bias": eop_bias}))
        started = json.loads(await ws.recv())
        if started.get("type") != "started":
            raise RuntimeError(f"Unexpected Haru handshake: {started}")
    except Exception as exc:
        await ws.close()
        raise HTTPException(status_code=503, detail=f"Haru-4B unavailable: {exc}")

    frame_bytes = int(started["frame_samples"]) * 2
    sample_rate = int(started.get("sample_rate", 24000))

    async def stream_pcm():
        silence = b"\x00" * frame_bytes
        chunks = [user_pcm[i : i + frame_bytes] for i in range(0, len(user_pcm), frame_bytes)]
        if len(chunks[-1]) < frame_bytes:
            chunks[-1] = chunks[-1] + b"\x00" * (frame_bytes - len(chunks[-1]))

        async def recv_one() -> tuple[bytes, float, str]:
            frame_txt = ""
            while True:
                msg = await asyncio.wait_for(ws.recv(), timeout=15.0)
                if isinstance(msg, bytes):
                    arr = np.frombuffer(msg, dtype=np.int16).astype(np.float32)
                    rms = float(np.sqrt(np.mean(arr * arr))) if arr.size else 0.0
                    return msg, rms, frame_txt
                ev = json.loads(msg)
                if ev.get("type") == "text":
                    frame_txt += ev.get("text", "")
                elif ev.get("type") in ("end", "error"):
                    raise RuntimeError(f"Haru dialogue closed: {ev}")

        try:
            await recv_one()  # initial prompt frame
            spoke = False
            quiet_streak = 0

            for ch in chunks:
                await ws.send(ch)
                pcm, rms, txt = await recv_one()
                if rms > 250 or txt.strip():
                    spoke = True
                    quiet_streak = 0
                    yield pcm

            for _ in range(60):
                await ws.send(silence)
                pcm, rms, txt = await recv_one()
                if rms > 250 or txt.strip():
                    spoke = True
                    quiet_streak = 0
                    yield pcm
                elif spoke:
                    yield pcm
                    quiet_streak += 1
                    if quiet_streak >= 5:
                        break

            await ws.send(json.dumps({"type": "hang_up"}))
        finally:
            await ws.close()

    return StreamingResponse(
        stream_pcm(),
        media_type="audio/L16",
        headers={
            "X-Audio-Sample-Rate": str(sample_rate),
            "X-Audio-Channels": "1",
            "X-Voice-Engine": "haru-4b",
        },
    )


@app.get("/audio/{filename}")
def get_audio(filename: str):
    safe = Path(filename).name
    path = AUDIO_CACHE_DIR / safe
    if not path.exists():
        raise HTTPException(status_code=404, detail="Audio not found")
    media = "audio/wav" if safe.lower().endswith(".wav") else "audio/mpeg"
    return FileResponse(path, media_type=media)


@app.post("/api/night-guard/alert")
async def night_guard_alert(
    snapshot: UploadFile = File(...),
    metadata: str = Form("{}"),
) -> dict[str, Any]:
    cfg = load_config()
    snap_bytes = await snapshot.read()
    if not snap_bytes:
        raise HTTPException(status_code=400, detail="Empty snapshot")

    try:
        meta = json.loads(metadata)
    except Exception:
        meta = {"raw_metadata": metadata}

    now = datetime.now()
    incident_id = now.strftime("%Y%m%d_%H%M%S_%f")[:-3]
    meta.setdefault("timestamp", now.strftime("%Y-%m-%d %H:%M:%S"))
    incident_dir = ALERTS_DIR / incident_id
    incident_dir.mkdir(parents=True, exist_ok=True)

    snap_path = incident_dir / "snapshot.jpg"
    snap_path.write_bytes(snap_bytes)

    email_sent, email_status = await asyncio.to_thread(
        send_night_guard_email, cfg, incident_dir, incident_id, meta, snap_bytes
    )

    incident_record = {
        "incident_id": incident_id,
        "created_at": meta["timestamp"],
        "metadata": meta,
        "snapshot_file": "snapshot.jpg",
        "snapshot_bytes": len(snap_bytes),
        "eml_file": "alert.eml",
        "email_sent": email_sent,
        "email_status": email_status,
        "video_file": None,
        "video_bytes": 0,
    }
    (incident_dir / "incident.json").write_text(json.dumps(incident_record, indent=2), encoding="utf-8")

    return {
        "incident_id": incident_id,
        "email_sent": email_sent,
        "email_status": email_status,
        "snapshot_url": f"/alerts/{incident_id}/snapshot.jpg",
    }


@app.post("/api/night-guard/video")
async def night_guard_video(
    incident_id: str = Form(...),
    video: Optional[UploadFile] = File(None),
    frames_zip: Optional[UploadFile] = File(None),
) -> dict[str, Any]:
    safe_id = Path(incident_id).name
    incident_dir = ALERTS_DIR / safe_id
    if not incident_dir.exists():
        raise HTTPException(status_code=404, detail="Unknown incident_id")

    out_mp4 = incident_dir / "recording.mp4"
    if video is not None:
        raw = await video.read()
        out_mp4.write_bytes(raw)
    elif frames_zip is not None:
        raw = await frames_zip.read()
        tmp_zip = incident_dir / "frames.zip"
        frames_dir = incident_dir / "frames"
        tmp_zip.write_bytes(raw)
        frames_dir.mkdir(exist_ok=True)
        with zipfile.ZipFile(tmp_zip, "r") as zf:
            zf.extractall(frames_dir)
        subprocess.run(
            [
                "ffmpeg", "-y", "-framerate", "8",
                "-pattern_type", "glob", "-i", str(frames_dir / "*.jpg"),
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                str(out_mp4),
            ],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        shutil.rmtree(frames_dir, ignore_errors=True)
        tmp_zip.unlink(missing_ok=True)
    else:
        raise HTTPException(status_code=400, detail="Missing video or frames_zip")

    rec_path = incident_dir / "incident.json"
    if rec_path.exists():
        rec = json.loads(rec_path.read_text(encoding="utf-8"))
    else:
        rec = {"incident_id": safe_id}
    rec["video_file"] = "recording.mp4"
    rec["video_bytes"] = out_mp4.stat().st_size
    rec_path.write_text(json.dumps(rec, indent=2), encoding="utf-8")

    return {
        "incident_id": safe_id,
        "video_url": f"/alerts/{safe_id}/recording.mp4",
        "bytes": out_mp4.stat().st_size,
    }


@app.get("/api/night-guard/incidents")
def list_incidents() -> list[dict[str, Any]]:
    items = []
    for p in sorted(ALERTS_DIR.iterdir(), reverse=True):
        rec = p / "incident.json"
        if p.is_dir() and rec.exists():
            items.append(json.loads(rec.read_text(encoding="utf-8")))
    return items[:50]


@app.get("/alerts/{incident_id}/{filename}")
def get_alert_file(incident_id: str, filename: str):
    path = ALERTS_DIR / Path(incident_id).name / Path(filename).name
    if not path.exists():
        raise HTTPException(status_code=404, detail="Alert file not found")
    media = "image/jpeg" if filename.endswith(".jpg") else ("video/mp4" if filename.endswith(".mp4") else "text/plain")
    return FileResponse(path, media_type=media)


@app.get("/api/system/status")
async def api_system_status() -> dict[str, Any]:
    cfg = load_config()
    mode_info = compute_effective_mode(cfg)
    entries = load_kb(cfg)
    selected_model = None
    haru_status = "offline"

    async with httpx.AsyncClient() as client:
        try:
            hr = await client.get(f"{cfg.get('haru_url', 'http://127.0.0.1:8766').rstrip('/')}/health", timeout=1.2)
            if hr.status_code == 200:
                haru_status = "online"
        except Exception:
            pass
        try:
            selected_model = await pick_lm_studio_model(
                client,
                cfg.get("llm_base_url", "http://127.0.0.1:1234/v1"),
                cfg.get("llm_api_key", "lm-studio"),
            )
        except Exception:
            pass

    adb_info = await asyncio.to_thread(probe_adb_status, cfg, False)
    with _telemetry_lock:
        live = dict(_robot_telemetry)
    updated_at = float(live.get("updated_at", 0.0) or 0.0)
    age_sec = round(max(0.0, time.time() - updated_at), 1) if updated_at > 0 else None
    live["age_sec"] = age_sec
    live["is_fresh"] = age_sec is not None and age_sec < 8.0

    with _camera_lock:
        cam_ts = float(_camera_latest_meta.get("timestamp", 0.0) or 0.0)
        cam_bytes = int(_camera_latest_meta.get("bytes", 0) or 0)
        cam_seq = int(_camera_latest_meta.get("seq", 0) or 0)
    cam_age = round(max(0.0, time.time() - cam_ts), 1) if cam_ts > 0 else None

    with _tasks_lock:
        active_task = next((t for t in _tasks_history if t["id"] == _running_task_id), None)

    return {
        "server": {
            "uptime_sec": int(time.time() - _SERVER_STARTED_AT),
            "server_time": mode_info["server_time"],
            "host_ip": get_host_ip(),
            "port": int(cfg.get("port", 8765)),
            "kb_entries": len(entries),
        },
        "ai": {
            "voice_engine": cfg.get("voice_engine", "haru-4b"),
            "haru_status": haru_status,
            "haru_model": cfg.get("haru_model", "haru-4b:q8_0"),
            "lm_studio_model": selected_model,
            "ollama_fallback_model": cfg.get("ollama_fallback_model"),
        },
        "mode": mode_info,
        "robot_adb": adb_info,
        "robot_live": live,
        "camera": {
            "has_frame": cam_bytes > 0,
            "frame_age_sec": cam_age,
            "frame_bytes": cam_bytes,
            "seq": cam_seq,
            "active_viewers": active_camera_viewers(),
        },
        "active_task": active_task,
    }


@app.post("/api/robot/telemetry")
async def post_robot_telemetry(request: Request) -> dict[str, Any]:
    payload = await request.json()
    if not isinstance(payload, dict):
        raise HTTPException(status_code=400, detail="Invalid JSON telemetry")
    payload["updated_at"] = time.time()
    payload["server_time"] = datetime.now().strftime("%H:%M:%S")
    with _telemetry_lock:
        _robot_telemetry.clear()
        _robot_telemetry.update(payload)
    mode_info = compute_effective_mode(load_config())
    return {
        "ok": True,
        "camera_viewers": mode_info["camera_viewers"],
        "idle_motion_enabled": mode_info["idle_motion_enabled"],
        "idle_legs_enabled": mode_info["idle_legs_enabled"],
        "camera_preview_fps": mode_info["camera_preview_fps"],
    }


@app.post("/api/camera/frame")
async def post_camera_frame(request: Request) -> dict[str, Any]:
    global _camera_latest_jpeg, _camera_event
    content_type = request.headers.get("content-type", "")
    if "multipart/form-data" in content_type:
        form = await request.form()
        up = form.get("frame")
        if up is None:
            raise HTTPException(status_code=400, detail="Missing frame field")
        data = await up.read()
    else:
        data = await request.body()

    if len(data) < 200 or not data.startswith(b"\xff\xd8"):
        raise HTTPException(status_code=400, detail="Invalid JPEG frame")

    with _camera_lock:
        _camera_latest_jpeg = data
        seq = int(_camera_latest_meta.get("seq", 0)) + 1
        _camera_latest_meta.update({"timestamp": time.time(), "bytes": len(data), "seq": seq})
        ev = _camera_event
    if ev is not None:
        ev.set()
    return {"ok": True, "seq": seq, "bytes": len(data)}


@app.get("/api/camera/latest.jpg")
def get_camera_latest() -> Response:
    global _camera_last_pull_at
    with _camera_lock:
        _camera_last_pull_at = time.time()
        jpg = _camera_latest_jpeg
    if not jpg:
        raise HTTPException(status_code=404, detail="No camera frame available yet")
    return Response(
        content=jpg,
        media_type="image/jpeg",
        headers={"Cache-Control": "no-store, no-cache, must-revalidate"},
    )


@app.get("/api/camera/stream")
async def get_camera_stream(request: Request):
    global _camera_stream_viewers, _camera_event
    if _camera_event is None:
        _camera_event = asyncio.Event()

    with _camera_lock:
        _camera_stream_viewers += 1

    async def mjpeg_gen():
        global _camera_stream_viewers
        last_seq = -1
        try:
            while True:
                if await request.is_disconnected():
                    break
                with _camera_lock:
                    jpg = _camera_latest_jpeg
                    seq = int(_camera_latest_meta.get("seq", 0))
                    ev = _camera_event
                if jpg and seq != last_seq:
                    last_seq = seq
                    yield (
                        b"--frame\r\nContent-Type: image/jpeg\r\n"
                        + f"Content-Length: {len(jpg)}\r\n\r\n".encode("ascii")
                        + jpg
                        + b"\r\n"
                    )
                if ev is not None:
                    ev.clear()
                    try:
                        await asyncio.wait_for(ev.wait(), timeout=2.0)
                    except asyncio.TimeoutError:
                        with _camera_lock:
                            hb_jpg = _camera_latest_jpeg
                        if hb_jpg:
                            yield (
                                b"--frame\r\nContent-Type: image/jpeg\r\n"
                                + f"Content-Length: {len(hb_jpg)}\r\n\r\n".encode("ascii")
                                + hb_jpg
                                + b"\r\n"
                            )
                else:
                    await asyncio.sleep(0.25)
        finally:
            with _camera_lock:
                _camera_stream_viewers = max(0, _camera_stream_viewers - 1)

    return StreamingResponse(
        mjpeg_gen(),
        media_type="multipart/x-mixed-replace; boundary=frame",
        headers={"Cache-Control": "no-store, no-cache, must-revalidate"},
    )


@app.get("/api/tasks")
def list_tasks() -> list[dict[str, Any]]:
    with _tasks_lock:
        return [dict(t) for t in _tasks_history[:25]]


@app.get("/api/tasks/{task_id}")
def get_task(task_id: str) -> dict[str, Any]:
    with _tasks_lock:
        for t in _tasks_history:
            if t["id"] == task_id:
                return dict(t)
    raise HTTPException(status_code=404, detail="Task not found")


@app.post("/api/tasks/{task_id}/cancel")
async def cancel_task(task_id: str) -> dict[str, Any]:
    with _tasks_lock:
        target = next((t for t in _tasks_history if t["id"] == task_id), None)
    if target is None:
        raise HTTPException(status_code=404, detail="Task not found")
    if _running_task_id == task_id and _running_proc is not None and _running_proc.returncode is None:
        _running_proc.terminate()
        with _tasks_lock:
            target["status"] = "cancelled"
            target["logs"].append("[CANCELLED by dashboard]")
            target["finished_at"] = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    return dict(target)


@app.post("/api/tasks/run")
async def run_task(req: TaskRunRequest) -> dict[str, Any]:
    global _running_task_id
    if _running_task_id is not None:
        raise HTTPException(status_code=409, detail="Another task is already running; wait or cancel first")

    cfg = load_config()
    task_name = req.task.strip()
    params = req.params or {}

    if task_name == "restart_haru":
        tid = uuid.uuid4().hex[:10]
        rec = {
            "id": tid,
            "task": task_name,
            "status": "running",
            "started_at": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
            "finished_at": None,
            "exit_code": None,
            "logs": [f"[{datetime.now().strftime('%H:%M:%S')}] Starting {task_name}"],
        }
        with _tasks_lock:
            _tasks_history.insert(0, rec)
            del _tasks_history[30:]
            _running_task_id = tid
        asyncio.create_task(_run_restart_haru_task(rec))
        return dict(rec)

    adb_info = await asyncio.to_thread(probe_adb_status, cfg, True)
    serial = adb_info.get("serial")
    adb = resolve_adb_bin()
    if not adb or not serial:
        raise HTTPException(status_code=503, detail="No connected ADB robot found")

    robot_cfg = cfg.get("robot", {})
    server_adv = str(robot_cfg.get("server_advertised_url") or f"http://{get_host_ip()}:{cfg.get('port', 8765)}")
    idle_motion = "true" if robot_cfg.get("idle_motion_enabled", True) else "false"
    idle_legs = "true" if robot_cfg.get("idle_legs_enabled", True) else "false"
    pkg = "com.ubtrobot.mini.sdkdemo"

    if task_name == "start_receptionist":
        cmd = [
            adb, "-s", serial, "shell",
            f"pm grant {pkg} android.permission.CAMERA >/dev/null 2>&1 || true; "
            f"pm grant {pkg} android.permission.RECORD_AUDIO >/dev/null 2>&1 || true; "
            f"am start -W -n {pkg}/.ReceptionistActivity --es mode start "
            f"--es server_url '{server_adv}' --ez idle_motion {idle_motion} --ez idle_legs {idle_legs}",
        ]
    elif task_name == "stop_receptionist":
        cmd = ["bash", str(WORKSPACE_DIR / "run_receptionist.sh"), "stop", serial]
    elif task_name == "start_showroom":
        cmd = [
            adb, "-s", serial, "shell",
            f"pm grant {pkg} android.permission.CAMERA >/dev/null 2>&1 || true; "
            f"pm grant {pkg} android.permission.RECORD_AUDIO >/dev/null 2>&1 || true; "
            f"am start -W -n {pkg}/.ShowroomWindowActivity --es mode start "
            f"--es engine auto --es wave_style auto --ez idle_motion {idle_motion} --ez idle_legs {idle_legs}",
        ]
    elif task_name == "stop_showroom":
        cmd = ["bash", str(WORKSPACE_DIR / "run_showroom_window.sh"), "stop", serial]
    elif task_name == "autodiscovery_intro":
        cmd = ["bash", str(WORKSPACE_DIR / "run_autodiscovery_demo.sh"), "intro", serial]
    elif task_name == "wave_lower":
        cmd = ["bash", str(WORKSPACE_DIR / "run_showroom_window.sh"), "wave", serial]
    elif task_name == "wave_upper_right":
        cmd = ["bash", str(WORKSPACE_DIR / "run_showroom_window.sh"), "upper_wave", serial, "right"]
    elif task_name == "wave_upper_left":
        cmd = ["bash", str(WORKSPACE_DIR / "run_showroom_window.sh"), "upper_wave", serial, "left"]
    elif task_name == "idle_test":
        cmd = ["bash", str(WORKSPACE_DIR / "run_receptionist.sh"), "idle_test", serial]
    elif task_name == "test_alert":
        rec_sec = str(max(3, min(30, int(params.get("record_sec", 5)))))
        cmd = ["bash", str(WORKSPACE_DIR / "run_receptionist.sh"), "test_alert", serial, rec_sec]
    elif task_name == "ask_robot":
        question = str(params.get("question", "")).strip()
        if not question:
            raise HTTPException(status_code=400, detail="Missing question parameter")
        cmd = ["bash", str(WORKSPACE_DIR / "run_receptionist.sh"), "ask", question, serial]
    else:
        raise HTTPException(status_code=400, detail=f"Unsupported task '{task_name}'")

    tid = uuid.uuid4().hex[:10]
    rec = {
        "id": tid,
        "task": task_name,
        "serial": serial,
        "status": "running",
        "started_at": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "finished_at": None,
        "exit_code": None,
        "logs": [f"[{datetime.now().strftime('%H:%M:%S')}] Starting {task_name} on {serial}"],
    }
    with _tasks_lock:
        _tasks_history.insert(0, rec)
        del _tasks_history[30:]
        _running_task_id = tid
    asyncio.create_task(_run_task_subprocess(rec, cmd))
    return dict(rec)


@app.get("/api/settings")
def get_settings() -> dict[str, Any]:
    cfg = load_config()
    smtp = dict(cfg.get("smtp", {}))
    has_pw = bool(smtp.get("password"))
    smtp["password"] = ""
    smtp["has_password"] = has_pw
    out = dict(cfg)
    out["smtp"] = smtp
    out.setdefault("robot", {
        "adb_target": "auto",
        "idle_motion_enabled": True,
        "idle_legs_enabled": True,
        "camera_preview_fps": 4,
        "server_advertised_url": f"http://{get_host_ip()}:{cfg.get('port', 8765)}",
    })
    return out


@app.post("/api/settings")
async def post_settings(request: Request) -> dict[str, Any]:
    body = await request.json()
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="Invalid JSON settings")
    cfg = load_config()

    for k in ("voice_engine", "haru_model", "haru_language", "llm_model", "ollama_fallback_model", "asr_model", "tts_voice"):
        if k in body and isinstance(body[k], str) and body[k].strip():
            cfg[k] = body[k].strip()

    if "haru_eop_bias" in body:
        cfg["haru_eop_bias"] = max(-2.0, min(2.0, float(body["haru_eop_bias"])))
    if "guard_mode" in body:
        gm = str(body["guard_mode"]).lower().strip()
        if gm not in {"auto", "on", "off"}:
            raise HTTPException(status_code=400, detail="guard_mode must be auto, on, or off")
        cfg["guard_mode"] = gm
    if "guard_start_time" in body:
        parse_hhmm(str(body["guard_start_time"]))
        cfg["guard_start_time"] = str(body["guard_start_time"]).strip()
    if "guard_end_time" in body:
        parse_hhmm(str(body["guard_end_time"]))
        cfg["guard_end_time"] = str(body["guard_end_time"]).strip()
    if "alert_cooldown_sec" in body:
        cfg["alert_cooldown_sec"] = max(5, min(600, int(body["alert_cooldown_sec"])))
    if "record_video_sec" in body:
        cfg["record_video_sec"] = max(3, min(60, int(body["record_video_sec"])))

    if isinstance(body.get("robot"), dict):
        r_in = body["robot"]
        r_cfg = cfg.setdefault("robot", {})
        if "adb_target" in r_in:
            r_cfg["adb_target"] = str(r_in["adb_target"]).strip() or "auto"
        if "idle_motion_enabled" in r_in:
            r_cfg["idle_motion_enabled"] = bool(r_in["idle_motion_enabled"])
        if "idle_legs_enabled" in r_in:
            r_cfg["idle_legs_enabled"] = bool(r_in["idle_legs_enabled"])
        if "camera_preview_fps" in r_in:
            r_cfg["camera_preview_fps"] = max(1, min(6, int(r_in["camera_preview_fps"])))
        if "server_advertised_url" in r_in and str(r_in["server_advertised_url"]).strip():
            r_cfg["server_advertised_url"] = str(r_in["server_advertised_url"]).strip().rstrip("/")

    if isinstance(body.get("smtp"), dict):
        s_in = body["smtp"]
        s_cfg = cfg.setdefault("smtp", {})
        if "enabled" in s_in:
            s_cfg["enabled"] = bool(s_in["enabled"])
        if "host" in s_in:
            s_cfg["host"] = str(s_in["host"]).strip()
        if "port" in s_in:
            s_cfg["port"] = int(s_in["port"])
        if "use_tls" in s_in:
            s_cfg["use_tls"] = bool(s_in["use_tls"])
        if "username" in s_in:
            s_cfg["username"] = str(s_in["username"]).strip()
        if "password" in s_in and str(s_in["password"]) != "":
            s_cfg["password"] = str(s_in["password"])
        if "from_addr" in s_in:
            s_cfg["from_addr"] = str(s_in["from_addr"]).strip()
        if "to_addrs" in s_in:
            raw_to = s_in["to_addrs"]
            if isinstance(raw_to, str):
                s_cfg["to_addrs"] = [a.strip() for a in raw_to.split(",") if a.strip()]
            elif isinstance(raw_to, list):
                s_cfg["to_addrs"] = [str(a).strip() for a in raw_to if str(a).strip()]

    save_config(cfg)
    return get_settings()


@app.get("/api/persona")
def get_persona() -> dict[str, str]:
    text = PERSONA_PATH.read_text(encoding="utf-8") if PERSONA_PATH.exists() else ""
    return {"persona": text}


@app.post("/api/persona")
def post_persona(req: PersonaUpdateRequest) -> dict[str, Any]:
    text = req.persona.strip()
    if not text:
        raise HTTPException(status_code=400, detail="Persona cannot be empty")
    PERSONA_PATH.write_text(text, encoding="utf-8")
    return {"ok": True, "length": len(text)}


@app.get("/api/kb")
def get_kb() -> dict[str, Any]:
    cfg = load_config()
    kb_path = get_kb_path(cfg)
    data = json.loads(kb_path.read_text(encoding="utf-8"))
    return data


@app.post("/api/kb")
def upsert_kb_entry(req: KbEntryRequest) -> dict[str, Any]:
    entry_id = re.sub(r"[^a-zA-Z0-9_-]", "_", req.id.strip())
    if not entry_id or not req.title.strip() or not req.answer.strip():
        raise HTTPException(status_code=400, detail="id, title, and answer are required")
    cfg = load_config()
    kb_path = get_kb_path(cfg)
    data = json.loads(kb_path.read_text(encoding="utf-8"))
    entries: list[dict[str, Any]] = data.get("entries", [])

    new_item = {
        "id": entry_id,
        "title": req.title.strip(),
        "keywords": [k.strip().lower() for k in req.keywords if k.strip()],
        "answer": req.answer.strip(),
        "audioFile": f"{entry_id}.mp3",
        "expression": req.expression.strip() or "emo_007",
        "gesture": req.gesture.strip() or "nod",
    }

    replaced = False
    for idx, existing in enumerate(entries):
        if existing.get("id") == entry_id:
            if existing.get("audioFile"):
                new_item["audioFile"] = existing["audioFile"]
            entries[idx] = new_item
            replaced = True
            break
    if not replaced:
        fb_idx = next((i for i, e in enumerate(entries) if e.get("id") == "fallback"), len(entries))
        entries.insert(fb_idx, new_item)

    data["entries"] = entries
    serialized = json.dumps(data, indent=2, ensure_ascii=False)
    kb_path.write_text(serialized, encoding="utf-8")
    if ASSET_KB_PATH.parent.exists():
        ASSET_KB_PATH.write_text(serialized, encoding="utf-8")
    return {"ok": True, "replaced": replaced, "total_entries": len(entries), "entry": new_item}


@app.get("/api/motions")
def get_motions() -> dict[str, Any]:
    return {"motions": DYNAMIC_MOTIONS, "expressions": VERIFIED_EXPRESSIONS}


@app.post("/api/motions/play")
async def play_motion(req: MotionPlayRequest) -> dict[str, Any]:
    global _running_task_id
    if _running_task_id is not None:
        raise HTTPException(status_code=409, detail="Another task or motion is already running; wait or cancel first")

    motion_id = req.motion.strip()
    valid_ids = {m["id"] for m in DYNAMIC_MOTIONS}
    if motion_id not in valid_ids:
        raise HTTPException(status_code=400, detail=f"Unknown motion '{motion_id}'")

    cfg = load_config()
    adb_info = await asyncio.to_thread(probe_adb_status, cfg, True)
    serial = adb_info.get("serial")
    adb = resolve_adb_bin()
    if not adb or not serial:
        raise HTTPException(status_code=503, detail="No connected ADB robot found")

    tid = uuid.uuid4().hex[:10]
    rec = {
        "id": tid,
        "task": f"motion:{motion_id}",
        "serial": serial,
        "status": "running",
        "started_at": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "finished_at": None,
        "exit_code": None,
        "logs": [f"[{datetime.now().strftime('%H:%M:%S')}] Starting motion {motion_id} on {serial}"],
    }
    with _tasks_lock:
        _tasks_history.insert(0, rec)
        del _tasks_history[30:]
        _running_task_id = tid
    asyncio.create_task(_run_motion_task(rec, adb, serial, motion_id))
    return dict(rec)


@app.post("/api/motions/pose")
async def apply_pose(req: PoseRequest) -> dict[str, Any]:
    cfg = load_config()
    adb_info = await asyncio.to_thread(probe_adb_status, cfg, True)
    serial = adb_info.get("serial")
    adb = resolve_adb_bin()
    if not adb or not serial:
        raise HTTPException(status_code=503, detail="No connected ADB robot found")

    pkg = "com.ubtrobot.mini.sdkdemo"
    args = ["-s", serial, "shell", "am", "start", "-W", "-n", f"{pkg}/.ReceptionistActivity", "--es", "mode", "pose"]

    dur = max(700, min(4000, int(req.duration_ms)))
    args.extend(["--ei", "duration_ms", str(dur)])

    if req.reset:
        args.extend(["--ez", "reset", "true"])
    else:
        clamps = [
            ("neck", req.neck, 75, 165),
            ("head", req.head, 112, 128),
            ("waist", req.waist, 85, 155),
            ("r_shoulder", req.r_shoulder, 30, 210),
            ("r_arm", req.r_arm, 75, 165),
            ("l_shoulder", req.l_shoulder, 30, 210),
            ("l_arm", req.l_arm, 75, 165),
        ]
        for key, val, lo, hi in clamps:
            if val is not None:
                args.extend(["--ei", key, str(max(lo, min(hi, int(val))))])

    if req.expression and re.fullmatch(r"[a-zA-Z0-9_]+", req.expression.strip()):
        args.extend(["--es", "expression", req.expression.strip()])

    if req.led_rgb and len(req.led_rgb) == 3:
        r = max(0, min(255, int(req.led_rgb[0])))
        g = max(0, min(255, int(req.led_rgb[1])))
        b = max(0, min(255, int(req.led_rgb[2])))
        args.extend(["--ei", "led_r", str(r), "--ei", "led_g", str(g), "--ei", "led_b", str(b)])

    out = await asyncio.to_thread(_run_adb_cmd, adb, args, 6.0)
    return {"ok": True, "serial": serial, "output": out}


@app.get("/", response_class=HTMLResponse)
def dashboard():
    index_path = DASHBOARD_DIR / "index.html"
    if not index_path.exists():
        return HTMLResponse("<h1>Ao Dashboard assets missing</h1>", status_code=500)
    return FileResponse(index_path, media_type="text/html", headers={"Cache-Control": "no-store"})


if __name__ == "__main__":
    cfg = load_config()
    uvicorn.run(app, host=cfg.get("host", "0.0.0.0"), port=int(cfg.get("port", 8765)))
