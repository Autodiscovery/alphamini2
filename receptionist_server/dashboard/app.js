(() => {
  "use strict";

  const state = {
    activeTab: "overview",
    streamActive: false,
    selectedTaskId: null,
    lastSystem: null,
    kbEntries: [],
    activeObjectUrl: null,
  };

  const $ = (id) => document.getElementById(id);

  // ---- Theme switcher respecting prefers-color-scheme ----
  const themeSelect = $("themeSelect");
  const savedTheme = localStorage.getItem("ao_theme") || "system";
  applyTheme(savedTheme);
  themeSelect.value = savedTheme;
  themeSelect.addEventListener("change", () => {
    const val = themeSelect.value;
    localStorage.setItem("ao_theme", val);
    applyTheme(val);
  });

  function applyTheme(mode) {
    if (mode === "light" || mode === "dark") {
      document.documentElement.setAttribute("data-theme", mode);
    } else {
      document.documentElement.removeAttribute("data-theme");
    }
  }

  // ---- Accessible notifications (popover="manual" + ARIA live fallback) ----
  function notify(message, kind = "info") {
    const region = $("toastRegion");
    const toast = document.createElement("div");
    toast.className = `toast-item ${kind}`;
    if (Object.hasOwn(HTMLElement.prototype, "popover")) {
      toast.setAttribute("popover", "manual");
    }

    const span = document.createElement("span");
    span.textContent = message;

    const closeBtn = document.createElement("button");
    closeBtn.type = "button";
    closeBtn.className = "btn btn-sm";
    closeBtn.textContent = "Close";
    closeBtn.addEventListener("click", () => {
      if (toast.hidePopover) {
        try { toast.hidePopover(); } catch (_) {}
      }
      toast.remove();
    });

    toast.append(span, closeBtn);
    region.appendChild(toast);
    if (toast.showPopover) {
      try { toast.showPopover(); } catch (_) {}
    }

    if (typeof document.ariaNotify === "function") {
      document.ariaNotify(message);
    } else {
      $("srLive").textContent = message;
    }

    setTimeout(() => {
      if (!toast.contains(document.activeElement)) {
        if (toast.hidePopover) {
          try { toast.hidePopover(); } catch (_) {}
        }
        toast.remove();
      }
    }, 4500);
  }

  // ---- Navigation tabs ----
  document.querySelectorAll(".tab-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      const target = btn.dataset.tab;
      state.activeTab = target;
      document.querySelectorAll(".tab-btn").forEach((b) => {
        const isSelf = b === btn;
        b.classList.toggle("active", isSelf);
        b.setAttribute("aria-selected", String(isSelf));
      });
      document.querySelectorAll(".tab-panel").forEach((panel) => {
        panel.hidden = panel.id !== `tab-${target}`;
      });
      if (target === "settings") loadSettingsAndPersona();
      if (target === "kb") loadKb();
      if (target === "incidents") loadIncidents();
      if (target === "tasks") refreshTasks();
      if (target === "motion") loadMotionsCatalog();
    });
  });

  // ---- Quick mode buttons ----
  document.querySelectorAll("[data-quick-mode]").forEach((btn) => {
    btn.addEventListener("click", async () => {
      try {
        const res = await apiJson("/mode", "POST", { guard_mode: btn.dataset.quickMode });
        notify(`Switched mode to ${res.effective_mode} (${res.guard_mode})`, "success");
        refreshSystem();
      } catch (e) {
        notify(`Mode switch failed: ${e.message}`, "error");
      }
    });
  });

  // ---- Range progress CSS var helper for WebKit fallback ----
  function syncRangeVar(inputEl, labelId) {
    if (!inputEl) return;
    const min = parseFloat(inputEl.min || "0");
    const max = parseFloat(inputEl.max || "100");
    const val = parseFloat(inputEl.value || "0");
    const pct = max > min ? ((val - min) / (max - min)) * 100 : 0;
    inputEl.style.setProperty("--progress", `${pct}%`);
    if (labelId) $(labelId).textContent = inputEl.value;
  }
  $("cfgCamFps").addEventListener("input", () => syncRangeVar($("cfgCamFps"), "valCamFps"));
  $("cfgEopBias").addEventListener("input", () => syncRangeVar($("cfgEopBias"), "valEopBias"));

  // ---- Fetch helpers ----
  async function apiJson(url, method = "GET", body = null) {
    const opts = { method, headers: {} };
    if (body !== null) {
      opts.headers["Content-Type"] = "application/json";
      opts.body = JSON.stringify(body);
    }
    const resp = await fetch(url, opts);
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) {
      throw new Error(data.detail || `HTTP ${resp.status}`);
    }
    return data;
  }

  function formatUptime(sec) {
    const h = Math.floor(sec / 3600);
    const m = Math.floor((sec % 3600) / 60);
    const s = sec % 60;
    return `${h}h ${m}m ${s}s`;
  }

  // ---- Overview & Telemetry Refresh ----
  async function refreshSystem() {
    try {
      const s = await apiJson("/api/system/status");
      state.lastSystem = s;

      // Topbar status pills
      setPill("pillAdb",
        s.robot_adb.connected ? `ADB: ${s.robot_adb.serial}` : "ADB: Disconnected",
        s.robot_adb.connected ? "ok" : "bad"
      );
      setPill("pillHaru",
        `Haru-4B: ${s.ai.haru_status}`,
        s.ai.haru_status === "online" ? "ok" : "warn"
      );
      setPill("pillLlm",
        s.ai.lm_studio_model ? `LLM: ${s.ai.lm_studio_model}` : "LLM: Offline (KB/Ollama)",
        s.ai.lm_studio_model ? "ok" : "warn"
      );
      setPill("pillMode",
        `Mode: ${s.mode.effective_mode}`,
        s.mode.effective_mode === "night_guard" ? "bad" : "ok"
      );

      // Server card
      $("valServerUrl").textContent = `http://${s.server.host_ip}:${s.server.port}`;
      $("valUptime").textContent = formatUptime(s.server.uptime_sec || 0);
      $("valVoiceEngine").textContent = s.ai.voice_engine || "--";
      $("valHaruModel").textContent = `${s.ai.haru_model} (${s.ai.haru_status})`;
      $("valLmStudio").textContent = s.ai.lm_studio_model || "offline";
      $("valOllama").textContent = s.ai.ollama_fallback_model || "--";
      $("valKbCount").textContent = `${s.server.kb_entries} entries`;
      $("valIdleFlags").textContent =
        `motion=${s.mode.idle_motion_enabled ? "ON" : "OFF"} / legs=${s.mode.idle_legs_enabled ? "ON" : "OFF"}`;

      // Robot status (prefer fresh live telemetry, fall back to ADB probe)
      const live = s.robot_live || {};
      const adb = s.robot_adb || {};
      const fresh = Boolean(live.is_fresh);
      const badge = $("telemetryFreshBadge");
      badge.textContent = fresh ? `Live (${live.age_sec}s ago)` : (adb.connected ? "ADB Only" : "Offline");
      badge.className = `badge ${fresh ? "fresh" : ""}`;

      const bat = fresh && live.battery_level >= 0 ? live.battery_level : adb.battery_level;
      const plugged = fresh && typeof live.plugged === "boolean" ? live.plugged : adb.plugged;
      $("valBattery").textContent = bat !== null && bat !== undefined ? `${bat}%` : "--%";
      $("batteryProgress").value = bat || 0;
      $("valBatteryMeta").textContent = [
        plugged === true ? "Charger Connected" : plugged === false ? "On Battery" : null,
        adb.battery_temp_c ? `${adb.battery_temp_c}°C` : null,
        adb.battery_voltage_mv ? `${(adb.battery_voltage_mv / 1000).toFixed(2)}V` : null,
      ].filter(Boolean).join(" • ") || "Battery details unavailable";

      $("valSerial").textContent = adb.serial || "None";
      $("valIp").textContent = adb.wifi_ip || "--";
      $("valGesture").textContent = live.gesture || (fresh ? "UNKNOWN" : "--");
      $("valActivity").textContent = adb.active_activity || "--";

      if (fresh) {
        $("valNeckHead").textContent = `neck=${live.neck ?? "--"} head=${live.head ?? "--"}`;
        $("valArms").textContent = live.arms || "--";
        $("valLegs").textContent = live.legs || "--";
        const flags = [];
        if (live.mode) flags.push(live.mode);
        if (live.waving) flags.push("WAVING");
        if (live.speaking) flags.push("SPEAKING");
        if (live.idle_displaced) flags.push("IDLE-SWAY");
        if (live.camera_ready) flags.push("CAM-ON");
        $("valRobotActivityState").textContent = flags.join(" • ") || "active";
      } else {
        $("valNeckHead").textContent = "--";
        $("valArms").textContent = "--";
        $("valLegs").textContent = "--";
        $("valRobotActivityState").textContent = adb.connected ? "Standby (Receptionist app idle)" : "Disconnected";
      }

      // Camera metadata + overlay
      const cam = s.camera || {};
      $("camViewersText").textContent = `Viewers: ${cam.active_viewers || 0}`;
      if (cam.has_frame) {
        $("camMeta").textContent = `Frame #${cam.seq} (${Math.round(cam.frame_bytes / 1024)} KB, ${cam.frame_age_sec}s ago)`;
      } else {
        $("camMeta").textContent = "No camera frame received yet.";
      }

      const face = live.face || null;
      const motion = typeof live.motion_score === "number" ? live.motion_score : 0;
      $("camDetectionText").textContent = face
        ? `Face detected cx=${Number(face.cx).toFixed(2)} cy=${Number(face.cy).toFixed(2)} size=${Number(face.size).toFixed(3)} • Motion=${motion.toFixed(3)}`
        : `Face: none • Motion=${motion.toFixed(3)}`;

      drawCameraOverlay(face, motion);

      // Update active task status badge even from Overview
      if (s.active_task) {
        updateActiveTaskUi(s.active_task);
      }
    } catch (e) {
      setPill("pillAdb", "Server Offline", "bad");
    }
  }

  function setPill(id, text, cls) {
    const el = $(id);
    el.textContent = text;
    el.className = `pill ${cls}`;
  }

  // ---- Camera Stream & Canvas Overlay ----
  const camImg = $("camImg");
  const btnToggleStream = $("btnToggleStream");

  btnToggleStream.addEventListener("click", () => {
    if (state.streamActive) {
      stopCameraStream();
    } else {
      startCameraStream();
    }
  });

  function startCameraStream() {
    state.streamActive = true;
    btnToggleStream.textContent = "Pause Live View";
    $("camPlaceholder").hidden = true;
    camImg.src = `/api/camera/stream?t=${Date.now()}`;
  }

  function stopCameraStream() {
    state.streamActive = false;
    btnToggleStream.textContent = "Start Live View";
    camImg.removeAttribute("src");
    $("camPlaceholder").hidden = false;
  }

  camImg.addEventListener("load", () => {
    $("camPlaceholder").hidden = true;
  });

  $("btnSnap").addEventListener("click", () => {
    state.streamActive = false;
    btnToggleStream.textContent = "Start Live View";
    $("camPlaceholder").hidden = true;
    camImg.src = `/api/camera/latest.jpg?t=${Date.now()}`;
  });

  camImg.addEventListener("error", () => {
    if (!state.streamActive) {
      $("camPlaceholder").hidden = false;
    }
  });

  function drawCameraOverlay(face, motionScore) {
    const canvas = $("camOverlay");
    const rect = $("cameraStage").getBoundingClientRect();
    const w = Math.max(320, Math.floor(rect.width || 640));
    const h = Math.max(240, Math.floor(rect.height || 480));
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
    const ctx = canvas.getContext("2d");
    ctx.clearRect(0, 0, w, h);

    // Draw face tracking reticle when fresh face coords exist
    if (face && typeof face.cx === "number" && typeof face.cy === "number") {
      const fx = face.cx * w;
      const fy = face.cy * h;
      const r = Math.max(26, Math.sqrt(Math.max(0.01, face.size || 0.04)) * Math.min(w, h) * 0.55);
      ctx.strokeStyle = "#22c55e";
      ctx.lineWidth = 3;
      ctx.strokeRect(fx - r, fy - r, r * 2, r * 2);
      ctx.fillStyle = "#22c55e";
      ctx.font = "600 13px system-ui, sans-serif";
      ctx.fillText("FACE", fx - r, Math.max(16, fy - r - 6));
    }

    // Motion score bar at bottom-left
    if (motionScore > 0) {
      const barW = Math.min(180, Math.round(motionScore * 900));
      ctx.fillStyle = motionScore >= 0.08 ? "rgba(239,68,68,0.85)" : "rgba(56,189,248,0.75)";
      ctx.fillRect(12, h - 18, barW, 8);
    }
  }

  $("btnRefreshNow").addEventListener("click", refreshSystem);

  // ---- Task Execution & Console ----
  document.querySelectorAll("[data-run-task]").forEach((btn) => {
    btn.addEventListener("click", () => triggerTask(btn.dataset.runTask));
  });

  async function triggerTask(taskName, params = {}) {
    try {
      const task = await apiJson("/api/tasks/run", "POST", { task: taskName, params });
      state.selectedTaskId = task.id;
      notify(`Started task: ${taskName}`, "success");
      updateActiveTaskUi(task);
      refreshTasks();
      if (state.activeTab !== "tasks" && taskName !== "start_receptionist") {
        // Keep user on current tab (e.g., Overview stream button stays visible)
      }
    } catch (e) {
      notify(`Task failed to start: ${e.message}`, "error");
    }
  }

  $("btnCancelTask").addEventListener("click", async () => {
    if (!state.selectedTaskId) return;
    try {
      await apiJson(`/api/tasks/${state.selectedTaskId}/cancel`, "POST");
      notify("Cancel requested", "info");
      refreshTasks();
    } catch (e) {
      notify(`Cancel failed: ${e.message}`, "error");
    }
  });

  function updateActiveTaskUi(task) {
    const isRunning = task.status === "running";
    $("activeTaskBanner").textContent = `${task.task} — ${task.status.toUpperCase()} (${task.started_at})`;
    $("btnCancelTask").disabled = !isRunning;
    if (!state.selectedTaskId || isRunning) {
      state.selectedTaskId = task.id;
    }
    if (state.selectedTaskId === task.id && Array.isArray(task.logs)) {
      const textLogs = task.logs.join("\n") || "Waiting for output...";
      const con = $("taskConsole");
      con.textContent = textLogs;
      con.scrollTop = con.scrollHeight;
      if (String(task.task || "").startsWith("motion:")) {
        $("motionStatusText").textContent = `${task.task} — ${task.status.toUpperCase()}`;
        const mCon = $("motionLogConsole");
        mCon.textContent = textLogs;
        mCon.scrollTop = mCon.scrollHeight;
      }
    }
  }

  async function refreshTasks() {
    try {
      const list = await apiJson("/api/tasks");
      const tbody = $("taskHistoryBody");
      tbody.textContent = "";
      list.forEach((t) => {
        const tr = document.createElement("tr");
        const c1 = document.createElement("td");
        c1.textContent = t.task;
        const c2 = document.createElement("td");
        c2.textContent = t.status;
        const c3 = document.createElement("td");
        c3.textContent = t.started_at || "";
        const c4 = document.createElement("td");
        c4.textContent = t.exit_code === null || t.exit_code === undefined ? "-" : String(t.exit_code);
        tr.append(c1, c2, c3, c4);
        tr.addEventListener("click", () => {
          state.selectedTaskId = t.id;
          updateActiveTaskUi(t);
        });
        tbody.appendChild(tr);

        if (t.id === state.selectedTaskId) {
          updateActiveTaskUi(t);
        }
      });
      if (!state.selectedTaskId && list.length > 0) {
        state.selectedTaskId = list[0].id;
        updateActiveTaskUi(list[0]);
      }
    } catch (_) {}
  }

  // ---- Q&A Form (Browser Audio & Speak on Ao) ----
  $("qaForm").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const q = $("qaInput").value.trim();
    if (!q) return;
    const box = $("qaResponseBox");
    box.hidden = false;
    $("qaMeta").textContent = "Querying server LLM + KB...";
    $("qaAnswerText").textContent = "";
    try {
      const r = await apiJson("/api/ask", "POST", { question: q });
      $("qaMeta").textContent = `Source: ${r.source} • Model: ${r.model}`;
      $("qaAnswerText").textContent = r.answer;
      if (r.audio_url) {
        $("qaAudio").src = r.audio_url;
        $("qaAudio").play().catch(() => {});
      }
    } catch (e) {
      $("qaMeta").textContent = `Error: ${e.message}`;
    }
  });

  $("btnAskRobot").addEventListener("click", () => {
    const q = $("qaInput").value.trim();
    if (!q) {
      notify("Enter a question first", "error");
      return;
    }
    triggerTask("ask_robot", { question: q });
  });

  // ---- Settings & Persona ----
  async function loadSettingsAndPersona() {
    try {
      const cfg = await apiJson("/api/settings");
      $("cfgGuardMode").value = cfg.guard_mode || "auto";
      $("cfgStartTime").value = cfg.guard_start_time || "20:00";
      $("cfgEndTime").value = cfg.guard_end_time || "07:00";
      $("cfgCooldown").value = cfg.alert_cooldown_sec || 60;
      $("cfgVideoSec").value = cfg.record_video_sec || 15;

      const robot = cfg.robot || {};
      $("cfgAdbTarget").value = robot.adb_target || "auto";
      $("cfgAdvertisedUrl").value = robot.server_advertised_url || "";
      $("cfgCamFps").value = robot.camera_preview_fps || 4;
      $("cfgIdleMotion").checked = robot.idle_motion_enabled !== false;
      $("cfgIdleLegs").checked = robot.idle_legs_enabled !== false;
      syncRangeVar($("cfgCamFps"), "valCamFps");

      $("cfgVoiceEngine").value = cfg.voice_engine || "haru-4b";
      $("cfgTtsVoice").value = cfg.tts_voice || "en-US-AvaNeural";
      $("cfgEopBias").value = cfg.haru_eop_bias ?? 0.5;
      syncRangeVar($("cfgEopBias"), "valEopBias");
      $("cfgLlmModel").value = cfg.llm_model || "auto";
      $("cfgOllamaModel").value = cfg.ollama_fallback_model || "gemma4:e4b";

      const smtp = cfg.smtp || {};
      $("cfgSmtpEnabled").checked = Boolean(smtp.enabled);
      $("cfgSmtpHost").value = smtp.host || "";
      $("cfgSmtpPort").value = smtp.port || 587;
      $("cfgSmtpUser").value = smtp.username || "";
      $("cfgSmtpPass").value = "";
      $("cfgSmtpPass").placeholder = smtp.has_password ? "Saved (leave blank to keep)" : "Enter password";
      $("cfgSmtpFrom").value = smtp.from_addr || "";
      $("cfgSmtpTo").value = Array.isArray(smtp.to_addrs) ? smtp.to_addrs.join(", ") : "";
      $("cfgSmtpTls").checked = smtp.use_tls !== false;

      const pRes = await apiJson("/api/persona");
      $("personaText").value = pRes.persona || "";
    } catch (e) {
      notify(`Failed loading settings: ${e.message}`, "error");
    }
  }

  $("settingsForm").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const payload = {
      guard_mode: $("cfgGuardMode").value,
      guard_start_time: $("cfgStartTime").value.trim(),
      guard_end_time: $("cfgEndTime").value.trim(),
      alert_cooldown_sec: parseInt($("cfgCooldown").value, 10),
      record_video_sec: parseInt($("cfgVideoSec").value, 10),
      voice_engine: $("cfgVoiceEngine").value,
      tts_voice: $("cfgTtsVoice").value.trim(),
      haru_eop_bias: parseFloat($("cfgEopBias").value),
      llm_model: $("cfgLlmModel").value.trim(),
      ollama_fallback_model: $("cfgOllamaModel").value.trim(),
      robot: {
        adb_target: $("cfgAdbTarget").value.trim() || "auto",
        server_advertised_url: $("cfgAdvertisedUrl").value.trim(),
        camera_preview_fps: parseInt($("cfgCamFps").value, 10),
        idle_motion_enabled: $("cfgIdleMotion").checked,
        idle_legs_enabled: $("cfgIdleLegs").checked,
      },
      smtp: {
        enabled: $("cfgSmtpEnabled").checked,
        host: $("cfgSmtpHost").value.trim(),
        port: parseInt($("cfgSmtpPort").value || "587", 10),
        use_tls: $("cfgSmtpTls").checked,
        username: $("cfgSmtpUser").value.trim(),
        password: $("cfgSmtpPass").value,
        from_addr: $("cfgSmtpFrom").value.trim(),
        to_addrs: $("cfgSmtpTo").value,
      },
    };
    try {
      await apiJson("/api/settings", "POST", payload);
      notify("Settings saved", "success");
      refreshSystem();
    } catch (e) {
      notify(`Save failed: ${e.message}`, "error");
    }
  });

  $("btnSavePersona").addEventListener("click", async () => {
    try {
      await apiJson("/api/persona", "POST", { persona: $("personaText").value });
      notify("Haru-4B persona saved", "success");
    } catch (e) {
      notify(`Persona save failed: ${e.message}`, "error");
    }
  });

  $("btnSaveRestartPersona").addEventListener("click", async () => {
    try {
      await apiJson("/api/persona", "POST", { persona: $("personaText").value });
      await triggerTask("restart_haru");
    } catch (e) {
      notify(`Save & restart failed: ${e.message}`, "error");
    }
  });

  // ---- Knowledgebase ----
  async function loadKb() {
    try {
      const kb = await apiJson("/api/kb");
      state.kbEntries = kb.entries || [];
      $("kbTotal").textContent = String(state.kbEntries.length);
      renderKbList();
    } catch (e) {
      notify(`KB load failed: ${e.message}`, "error");
    }
  }

  function renderKbList() {
    const q = $("kbSearch").value.trim().toLowerCase();
    const listEl = $("kbList");
    listEl.textContent = "";
    state.kbEntries
      .filter((e) => {
        if (!q) return true;
        return (
          (e.id || "").toLowerCase().includes(q) ||
          (e.title || "").toLowerCase().includes(q) ||
          (e.answer || "").toLowerCase().includes(q) ||
          (e.keywords || []).some((k) => k.toLowerCase().includes(q))
        );
      })
      .forEach((entry) => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "kb-item";

        const title = document.createElement("strong");
        title.textContent = `${entry.title} (${entry.id})`;
        const ans = document.createElement("p");
        ans.textContent = entry.answer;
        const kws = document.createElement("div");
        kws.className = "muted small";
        kws.textContent = `Keywords: ${(entry.keywords || []).join(", ")}`;

        btn.append(title, ans, kws);
        btn.addEventListener("click", () => {
          $("kbId").value = entry.id || "";
          $("kbTitle").value = entry.title || "";
          $("kbKeywords").value = (entry.keywords || []).join(", ");
          $("kbAnswer").value = entry.answer || "";
          $("kbGesture").value = entry.gesture || "nod";
          $("kbExpr").value = entry.expression || "emo_007";
        });
        listEl.appendChild(btn);
      });
  }

  $("kbSearch").addEventListener("input", renderKbList);
  $("btnKbClear").addEventListener("click", () => {
    $("kbForm").reset();
    $("kbExpr").value = "emo_007";
  });

  $("kbForm").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const kws = $("kbKeywords").value.split(",").map((s) => s.trim()).filter(Boolean);
    try {
      await apiJson("/api/kb", "POST", {
        id: $("kbId").value.trim(),
        title: $("kbTitle").value.trim(),
        keywords: kws,
        answer: $("kbAnswer").value.trim(),
        gesture: $("kbGesture").value,
        expression: $("kbExpr").value.trim(),
      });
      notify("Knowledgebase entry saved", "success");
      loadKb();
      refreshSystem();
    } catch (e) {
      notify(`KB save failed: ${e.message}`, "error");
    }
  });

  // ---- Night Guard Incidents ----
  async function loadIncidents() {
    try {
      const items = await apiJson("/api/night-guard/incidents");
      const grid = $("incidentsGrid");
      grid.textContent = "";
      if (!items.length) {
        const p = document.createElement("p");
        p.className = "muted";
        p.textContent = "No Night Guard alerts recorded yet.";
        grid.appendChild(p);
        return;
      }
      items.forEach((inc) => {
        const card = document.createElement("div");
        card.className = "incident-card";

        const head = document.createElement("div");
        const strong = document.createElement("strong");
        strong.textContent = inc.incident_id;
        const meta = document.createElement("div");
        meta.className = "muted small";
        const reason = inc.metadata?.reason || "person_detected";
        meta.textContent = `${inc.created_at} • ${reason} • email: ${inc.email_status}`;
        head.append(strong, meta);

        const img = document.createElement("img");
        img.src = `/alerts/${encodeURIComponent(inc.incident_id)}/snapshot.jpg`;
        img.alt = `Incident ${inc.incident_id} camera snapshot`;

        card.append(head, img);

        if (inc.video_file) {
          const video = document.createElement("video");
          video.controls = true;
          video.preload = "metadata";
          video.src = `/alerts/${encodeURIComponent(inc.incident_id)}/${encodeURIComponent(inc.video_file)}`;
          card.appendChild(video);
        } else {
          const note = document.createElement("span");
          note.className = "muted small";
          note.textContent = "No video clip attached yet.";
          card.appendChild(note);
        }

        grid.appendChild(card);
      });
    } catch (e) {
      notify(`Failed loading incidents: ${e.message}`, "error");
    }
  }

  $("btnReloadIncidents").addEventListener("click", loadIncidents);

  // ---- Motion Control ----
  let motionsLoaded = false;

  const poseBindings = [
    ["poseNeck", "valPoseNeck", "°"],
    ["poseHead", "valPoseHead", "°"],
    ["poseWaist", "valPoseWaist", "°"],
    ["poseRShoulder", "valPoseRShoulder", "°"],
    ["poseRArm", "valPoseRArm", "°"],
    ["poseLShoulder", "valPoseLShoulder", "°"],
    ["poseLArm", "valPoseLArm", "°"],
    ["poseDuration", "valPoseDuration", " ms"],
  ];

  function updatePoseSliderUi(id, labelId, unit) {
    const el = $(id);
    if (!el) return;
    syncRangeVar(el, null);
    $(labelId).textContent = `${el.value}${unit}`;
  }

  poseBindings.forEach(([id, labelId, unit]) => {
    const el = $(id);
    if (el) {
      updatePoseSliderUi(id, labelId, unit);
      el.addEventListener("input", () => updatePoseSliderUi(id, labelId, unit));
    }
  });

  async function loadMotionsCatalog() {
    try {
      const data = await apiJson("/api/motions");
      const grid = $("motionGrid");
      grid.textContent = "";
      (data.motions || []).forEach((m) => {
        const card = document.createElement("div");
        card.className = "motion-card";

        const top = document.createElement("div");
        const head = document.createElement("div");
        head.className = "motion-card-head";
        const h3 = document.createElement("h3");
        h3.textContent = m.title;
        const badge = document.createElement("span");
        badge.className = `badge ${m.uses_legs ? "fresh" : ""}`;
        badge.textContent = m.uses_legs ? "Full Body" : "Upper";
        head.append(h3, badge);

        const meta = document.createElement("div");
        meta.className = "motion-meta";
        meta.textContent = `${m.category} • ~${m.duration_sec}s`;

        const desc = document.createElement("p");
        desc.className = "muted small mt-sm";
        desc.textContent = m.description;
        top.append(head, meta, desc);

        const playBtn = document.createElement("button");
        playBtn.type = "button";
        playBtn.className = "btn btn-primary btn-sm";
        playBtn.textContent = "Play Motion";
        playBtn.addEventListener("click", () => runDynamicMotion(m.id, m.title));

        card.append(top, playBtn);
        grid.appendChild(card);
      });

      if (!motionsLoaded) {
        const sel = $("poseExpression");
        (data.expressions || []).forEach((ex) => {
          const opt = document.createElement("option");
          opt.value = ex.id;
          opt.textContent = ex.label;
          sel.appendChild(opt);
        });
        motionsLoaded = true;
      }
    } catch (e) {
      notify(`Failed loading motions: ${e.message}`, "error");
    }
  }

  async function runDynamicMotion(motionId, title) {
    try {
      const task = await apiJson("/api/motions/play", "POST", { motion: motionId });
      state.selectedTaskId = task.id;
      $("motionStatusText").textContent = `Running ${title}...`;
      updateActiveTaskUi(task);
      notify(`Playing motion: ${title}`, "success");
      refreshTasks();
    } catch (e) {
      notify(`Motion failed: ${e.message}`, "error");
    }
  }

  $("btnStopMotion").addEventListener("click", async () => {
    try {
      await apiJson("/api/motions/pose", "POST", { reset: true, duration_ms: 1400, expression: "001_face", led_rgb: [25, 25, 25] });
      notify("Ao returned to neutral pose", "success");
      resetPoseSlidersUi();
    } catch (e) {
      notify(`Park failed: ${e.message}`, "error");
    }
  });

  function hexToRgb(hex) {
    const clean = (hex || "#0284c7").replace("#", "");
    const n = parseInt(clean, 16);
    if (Number.isNaN(n)) return [2, 132, 199];
    return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
  }

  function resetPoseSlidersUi() {
    $("poseNeck").value = "120";
    $("poseHead").value = "120";
    $("poseWaist").value = "120";
    $("poseRShoulder").value = "150";
    $("poseRArm").value = "120";
    $("poseLShoulder").value = "90";
    $("poseLArm").value = "120";
    poseBindings.forEach(([id, labelId, unit]) => updatePoseSliderUi(id, labelId, unit));
  }

  $("poseForm").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const payload = {
      reset: false,
      neck: parseInt($("poseNeck").value, 10),
      head: parseInt($("poseHead").value, 10),
      waist: parseInt($("poseWaist").value, 10),
      r_shoulder: parseInt($("poseRShoulder").value, 10),
      r_arm: parseInt($("poseRArm").value, 10),
      l_shoulder: parseInt($("poseLShoulder").value, 10),
      l_arm: parseInt($("poseLArm").value, 10),
      duration_ms: parseInt($("poseDuration").value, 10),
      expression: $("poseExpression").value || null,
      led_rgb: $("poseApplyLed").checked ? hexToRgb($("poseLedColor").value) : null,
    };
    try {
      await apiJson("/api/motions/pose", "POST", payload);
      notify("Upper-body pose applied", "success");
    } catch (e) {
      notify(`Pose apply failed: ${e.message}`, "error");
    }
  });

  $("btnResetPose").addEventListener("click", async () => {
    resetPoseSlidersUi();
    try {
      await apiJson("/api/motions/pose", "POST", { reset: true, duration_ms: 1400, expression: "001_face", led_rgb: [25, 25, 25] });
      notify("Pose reset to neutral", "success");
    } catch (e) {
      notify(`Reset failed: ${e.message}`, "error");
    }
  });

  $("btnSyncPose").addEventListener("click", () => {
    const live = state.lastSystem?.robot_live;
    if (!live || !live.is_fresh) {
      notify("No fresh live telemetry available (launch Receptionist first)", "info");
      return;
    }
    if (typeof live.neck === "number" && live.neck > 0) $("poseNeck").value = String(live.neck);
    if (typeof live.head === "number" && live.head > 0) $("poseHead").value = String(live.head);
    const armNums = String(live.arms || "").match(/\d+/g);
    if (armNums && armNums.length >= 4) {
      $("poseRShoulder").value = armNums[0];
      $("poseRArm").value = armNums[1];
      $("poseLShoulder").value = armNums[2];
      $("poseLArm").value = armNums[3];
    }
    poseBindings.forEach(([id, labelId, unit]) => updatePoseSliderUi(id, labelId, unit));
    notify("Synced sliders from live telemetry", "success");
  });

  // ---- Initial Load & Polling ----
  refreshSystem();
  loadMotionsCatalog();
  setInterval(refreshSystem, 2500);
  setInterval(() => {
    if (state.activeTab === "tasks" || state.activeTab === "motion" || state.lastSystem?.active_task) {
      refreshTasks();
    }
  }, 1500);
})();
