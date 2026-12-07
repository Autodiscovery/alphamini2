package com.ubtrobot.mini.sdkdemo

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.ubtrobot.action.ActionApi
import com.ubtrobot.commons.ResponseListener
import com.ubtrobot.express.ExpressApi
import com.ubtrobot.led.ColorUtil
import com.ubtrobot.led.LightApi
import com.ubtrobot.master.component.ResourcePolicy
import com.ubtrobot.motor.MotorApi
import org.json.JSONObject
import ubtechinc.com.standupsdk.StandUpApi
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Full Receptionist & Night Guard controller for Ao.
 *
 * Daytime ("receptionist"):
 *  - Tracks visitor faces smoothly (<= 25 deg/s), greets with alternating upper/lower waves,
 *    listens via 16 kHz VAD, queries local AI server (/api/voice-stream -> Haru-4B or /api/voice fallback),
 *    and plays English responses with synchronized expressions and mouth LED.
 *
 * Night Guard ("night_guard", toggled manually or by schedule):
 *  - Quietly patrols with dark-red LEDs, detects faces or stationary motion, captures a JPEG
 *    snapshot, triggers an email alert (/api/night-guard/alert), and records & uploads a video clip
 *    (/api/night-guard/video).
 */
class ReceptionistActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "ReceptionistApp"
        private const val DEFAULT_SERVER_URL = "http://192.168.8.197:8765"

        private const val SERVO_R_SHOULDER = 1
        private const val SERVO_R_ARM = 2
        private const val SERVO_L_SHOULDER = 3
        private const val SERVO_L_ARM = 4
        private const val SERVO_HEAD = 11
        private const val SERVO_NECK = 13

        private const val TRACK_SPEED_DPS = 25.0
        private const val SCAN_SPEED_DPS = 15.0
        private const val GUARD_SCAN_SPEED_DPS = 12.0
        private const val MIN_MOVE_MS = 600
        private const val MAX_MOVE_MS = 4000

        private const val TRACK_INTERVAL_MS = 350L
        private const val WAVE_COOLDOWN_MS = 14_000L
        private const val IDLE_LOST_TIMEOUT_MS = 3_500L
        private const val IDLE_SCAN_INTERVAL_MS = 3_500L
        private const val IDLE_BODY_INTERVAL_MS = 3_800L
        private const val MODE_POLL_INTERVAL_MS = 15_000L
        private const val GUARD_PATROL_DWELL_MS = 4_000L
        private const val GUARD_MOTION_ARM_DELAY_MS = 650L
    }

    private data class UpperBodyPose(
        val neck: Int,
        val head: Int,
        val rShoulder: Int,
        val rArm: Int,
        val lShoulder: Int,
        val lArm: Int
    )

    private data class ServerModeState(
        val guardMode: String = "auto",
        val effectiveMode: String = "receptionist",
        val alertCooldownSec: Int = 60,
        val recordVideoSec: Int = 15
    )

    private val running = AtomicBoolean(false)
    private val isWaving = AtomicBoolean(false)
    private val isSpeaking = AtomicBoolean(false)
    private val isBusyIncident = AtomicBoolean(false)
    private val isMotionOverride = AtomicBoolean(false)

    private val latestAnalysis = AtomicReference<FrameAnalysis?>(null)
    private val latestFace = AtomicReference<DetectedFace?>(null)
    private val modeState = AtomicReference(ServerModeState())

    @Volatile
    private var serverUrl = DEFAULT_SERVER_URL

    @Volatile
    private var lastFaceSeenAt = 0L

    @Volatile
    private var headSettledAt = 0L

    @Volatile
    private var curNeckPos = 120

    @Volatile
    private var curHeadPos = 120

    @Volatile
    private var idleMotionEnabled = true

    @Volatile
    private var idleLegsEnabled = true

    private val cameraViewersActive = AtomicBoolean(false)
    private val cameraPreviewFps = AtomicInteger(4)
    private val cameraReady = AtomicBoolean(false)
    private val telemetryInFlight = AtomicBoolean(false)

    private var workerThread: Thread? = null
    private var voiceThread: Thread? = null
    private var cameraStreamThread: Thread? = null
    private var cameraEngine: ReceptionistCameraEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        statusView = TextView(this).apply {
            textSize = 14f
            setPadding(24, 24, 24, 24)
            text = "Autodiscovery Receptionist & Night Guard ready...\n"
        }
        setContentView(ScrollView(this).apply { addView(statusView) })
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        stopAllLoops(waitForExit = true)
        super.onDestroy()
    }

    private fun logLine(msg: String) {
        Log.i(TAG, msg)
        runOnUiThread {
            if (::statusView.isInitialized) {
                val cur = statusView.text
                if (cur.length > 6000) {
                    statusView.text = cur.subSequence(cur.length - 3000, cur.length)
                }
                statusView.append(msg + "\n")
            }
        }
    }

    private fun handleIntent(launchIntent: Intent?) {
        serverUrl = (launchIntent?.getStringExtra("server_url") ?: DEFAULT_SERVER_URL).trimEnd('/')
        val mode = launchIntent?.getStringExtra("mode")?.lowercase() ?: "start"

        when (mode) {
            "stop" -> {
                Thread {
                    stopAllLoops(waitForExit = true)
                    logLine("=== RECEPTIONIST STOPPED ===")
                }.start()
            }
            "ask" -> {
                val question = launchIntent?.getStringExtra("question") ?: "What does Autodiscovery do?"
                Thread { runAskOnce(question) }.start()
            }
            "guard_on", "guard_off", "guard_auto" -> {
                val gm = mode.removePrefix("guard_")
                Thread {
                    val updated = updateServerMode(gm)
                    modeState.set(updated)
                    logLine("[MODE] updated guard_mode=${updated.guardMode} effective=${updated.effectiveMode}")
                }.start()
            }
            "test_alert" -> {
                val recSec = launchIntent?.getIntExtra("record_sec", 5) ?: 5
                Thread { runTestAlertOnce(recSec) }.start()
            }
            "idle_test" -> {
                Thread { runIdleTestOnce() }.start()
            }
            "motion" -> {
                val motionName = launchIntent?.getStringExtra("motion_name") ?: "friendly_bow"
                Thread { runMotionOnce(motionName) }.start()
            }
            "pose" -> {
                Thread { runPoseOnce(launchIntent) }.start()
            }
            "status" -> {
                val ms = modeState.get()
                logLine("[STATUS] running=${running.get()} server=$serverUrl effective=${ms.effectiveMode} guard=${ms.guardMode}")
            }
            else -> {
                idleMotionEnabled = launchIntent?.getBooleanExtra("idle_motion", true) ?: true
                idleLegsEnabled = launchIntent?.getBooleanExtra("idle_legs", true) ?: true
                startReceptionistAndGuard()
            }
        }
    }

    private fun runAskOnce(question: String) {
        logLine("=== RECEPTIONIST ASK START ===")
        logLine("question='$question' server=$serverUrl")
        sleepSafe(600)
        val pose = readStartPose()
        try {
            setChestLed(90, 40, 140)
            val resp = queryServerAsk(question)
            if (resp != null) {
                val answer = resp.optString("answer", "")
                val audioUrl = resp.optString("audio_url", "")
                val source = resp.optString("source", "")
                val model = resp.optString("model", "")
                logLine("[LLM] source=$source model=$model answer='$answer'")
                setChestLed(0, 120, 60)
                setExpression("emo_007")
                val nodThread = Thread { triggerNodAction() }.apply { start() }
                val audioOk = if (audioUrl.isNotEmpty()) downloadAndPlayAudio(audioUrl) else false
                nodThread.join(6000)
                logLine("[ASK] audioOk=$audioOk")
            } else {
                logLine("[ASK] server unreachable; using offline KB")
                val kb = AutodiscoveryKnowledgeBase(applicationContext)
                val match = kb.answer(question)
                val file = kb.extractAudioFile(match.entry)
                playLocalMp3(file)
            }
        } finally {
            restorePose(pose)
            setChestLed(25, 25, 25)
            logLine("=== RECEPTIONIST ASK COMPLETE ===")
        }
    }

    private fun runMotionOnce(motionName: String) {
        logLine("=== MOTION START ($motionName) ===")
        isMotionOverride.set(true)
        try {
            sleepSafe(350)
            if (motionName == "natural_idle") {
                NaturalIdleMotionEngine(::logLine).runDemoCycle(cycles = 1)
            } else {
                DynamicMotionLibrary(::logLine).playMotion(motionName)
            }
        } finally {
            isMotionOverride.set(false)
            logLine("=== MOTION COMPLETE ===")
        }
    }

    private fun runPoseOnce(launchIntent: Intent?) {
        logLine("=== POSE START ===")
        isMotionOverride.set(true)
        try {
            fun optInt(key: String): Int? =
                if (launchIntent != null && launchIntent.hasExtra(key)) launchIntent.getIntExtra(key, -1).takeIf { it in 1..239 } else null

            val reset = launchIntent?.getBooleanExtra("reset", false) ?: false
            val neck = optInt("neck")
            val head = optInt("head")
            val waist = optInt("waist")
            val rShoulder = optInt("r_shoulder")
            val rArm = optInt("r_arm")
            val lShoulder = optInt("l_shoulder")
            val lArm = optInt("l_arm")
            val durationMs = launchIntent?.getIntExtra("duration_ms", 1400) ?: 1400
            val expression = launchIntent?.getStringExtra("expression")
            val ledRgb = if (launchIntent != null && launchIntent.hasExtra("led_r")) {
                Triple(
                    launchIntent.getIntExtra("led_r", 0),
                    launchIntent.getIntExtra("led_g", 110),
                    launchIntent.getIntExtra("led_b", 180)
                )
            } else {
                null
            }

            DynamicMotionLibrary(::logLine).applyUpperPose(
                reset = reset,
                neck = neck,
                head = head,
                waist = waist,
                rShoulder = rShoulder,
                rArm = rArm,
                lShoulder = lShoulder,
                lArm = lArm,
                durationMs = durationMs,
                expression = expression,
                ledRgb = ledRgb
            )
            if (reset) {
                curNeckPos = 120
                curHeadPos = 120
            } else {
                neck?.let { curNeckPos = it.coerceIn(75, 165) }
                head?.let { curHeadPos = it.coerceIn(112, 128) }
            }
        } finally {
            isMotionOverride.set(false)
            logLine("=== POSE APPLIED ===")
        }
    }

    private fun runIdleTestOnce() {
        logLine("=== RECEPTIONIST IDLE TEST START ===")
        val wasRunning = running.get()
        if (wasRunning) {
            stopAllLoops(waitForExit = true)
        }
        sleepSafe(600)
        val idleEngine = NaturalIdleMotionEngine(::logLine)
        try {
            setChestLed(0, 80, 120)
            setExpression("001_face")
            idleEngine.runDemoCycle(cycles = 1)
        } finally {
            setChestLed(25, 25, 25)
            logLine("=== RECEPTIONIST IDLE TEST COMPLETE ===")
        }
    }

    private fun runTestAlertOnce(recordSec: Int) {
        logLine("=== NIGHT GUARD TEST ALERT START (recordSec=$recordSec) ===")
        val wasRunning = running.get()
        if (wasRunning) {
            stopAllLoops(waitForExit = true)
        }
        sleepSafe(400)
        val readyLatch = CountDownLatch(1)
        val engine = ReceptionistCameraEngine(
            applicationContext,
            object : ReceptionistCameraEngine.Listener {
                override fun onCameraReady() {
                    readyLatch.countDown()
                }

                override fun onFrameAnalyzed(analysis: FrameAnalysis) {}

                override fun onCameraError(msg: String) {
                    logLine("[CAM] error=$msg")
                    readyLatch.countDown()
                }
            }
        )
        engine.start()
        try {
            readyLatch.await(5, TimeUnit.SECONDS)
            // Allow AE/AWB to settle briefly before taking snapshot.
            sleepSafe(1200)
            val pose = readStartPose()
            curNeckPos = pose.neck
            curHeadPos = pose.head
            executeNightGuardIncident(engine, reason = "manual_test_alert", motionScore = 0f, recordSec = recordSec)
        } finally {
            engine.stop()
            setChestLed(25, 25, 25)
            logLine("=== NIGHT GUARD TEST ALERT COMPLETE ===")
        }
    }

    private fun startReceptionistAndGuard() {
        stopAllLoops(waitForExit = true)
        running.set(true)
        latestFace.set(null)
        latestAnalysis.set(null)
        lastFaceSeenAt = 0L

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlphaMini:ReceptionistApp").apply {
            acquire(8 * 60 * 60 * 1000L)
        }

        workerThread = Thread { runMainLoop() }.apply {
            name = "ReceptionistWorker"
            start()
        }
    }

    private fun stopAllLoops(waitForExit: Boolean) {
        running.set(false)
        cameraReady.set(false)
        runCatching { cameraEngine?.stop() }
        cameraEngine = null
        if (waitForExit) {
            runCatching { workerThread?.join(9000) }
            runCatching { voiceThread?.join(3000) }
            runCatching { cameraStreamThread?.join(2000) }
        }
        workerThread = null
        voiceThread = null
        cameraStreamThread = null
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun runMainLoop() {
        logLine("=== RECEPTIONIST START (server=$serverUrl) ===")
        sleepSafe(800)
        if (!running.get()) return

        val startPose = readStartPose()
        curNeckPos = startPose.neck
        curHeadPos = startPose.head
        headSettledAt = System.currentTimeMillis()
        val idleEngine = NaturalIdleMotionEngine(::logLine).apply {
            captureBaseline(allowLegs = idleLegsEnabled)
        }

        modeState.set(fetchServerMode())
        logLine("[MODE] initial=${modeState.get().effectiveMode} (guard=${modeState.get().guardMode})")

        val engine = ReceptionistCameraEngine(
            applicationContext,
            object : ReceptionistCameraEngine.Listener {
                override fun onCameraReady() {
                    cameraReady.set(true)
                    logLine("[CAM] Camera ready")
                }

                override fun onFrameAnalyzed(analysis: FrameAnalysis) {
                    latestAnalysis.set(analysis)
                    if (analysis.faces.isNotEmpty()) {
                        latestFace.set(analysis.faces.maxByOrNull { it.sizeFraction })
                        lastFaceSeenAt = analysis.timestampMs
                    } else {
                        latestFace.set(null)
                    }
                }

                override fun onCameraError(msg: String) {
                    logLine("[CAM] error=$msg")
                }
            }
        )
        cameraEngine = engine
        engine.start()

        voiceThread = Thread { runVoiceListenerLoop() }.apply {
            name = "ReceptionistVoice"
            start()
        }
        cameraStreamThread = Thread { runCameraPreviewLoop(engine) }.apply {
            name = "ReceptionistCamStream"
            start()
        }

        var lastModePoll = System.currentTimeMillis()
        var lastTelemetryAt = 0L
        var activeMode = ""
        var wasTracking = false
        var lastTrackMoveAt = 0L
        var lastWaveAt = 0L
        var lastWaveFaceId = Int.MIN_VALUE
        var waveIndex = 0
        var lastScanAt = System.currentTimeMillis()
        var scanStep = 0
        var lastIdleBodyAt = System.currentTimeMillis() - IDLE_BODY_INTERVAL_MS + 1_200L
        var lastGuardPatrolAt = System.currentTimeMillis()
        var guardPatrolStep = 0
        var consecutiveMotionFrames = 0
        var lastAlertAt = 0L
        var lastBatteryCheck = 0L

        try {
            while (running.get()) {
                val now = System.currentTimeMillis()

                if (now - lastBatteryCheck >= 30_000L) {
                    lastBatteryCheck = now
                    val (plugged, level) = readBatteryState()
                    if (!plugged && level in 1..14) {
                        logLine("[BATTERY] low ($level%, unplugged) — parking safely")
                        running.set(false)
                        break
                    }
                }

                if (now - lastModePoll >= MODE_POLL_INTERVAL_MS) {
                    lastModePoll = now
                    modeState.set(fetchServerMode())
                }

                if (now - lastTelemetryAt >= 2_500L) {
                    lastTelemetryAt = now
                    pushTelemetryAsync(activeMode, idleEngine.isDisplaced)
                }

                val currentState = modeState.get()
                if (currentState.effectiveMode != activeMode) {
                    activeMode = currentState.effectiveMode
                    wasTracking = false
                    consecutiveMotionFrames = 0
                    engine.resetMotionBaseline()
                    headSettledAt = now
                    logLine("[MODE] active=$activeMode (guard=${currentState.guardMode})")
                    if (activeMode == "night_guard") {
                        if (idleEngine.isDisplaced) {
                            idleEngine.restoreNeutralSync(1400)
                        }
                        setChestLed(70, 0, 0)
                        setExpression("001_face")
                    } else {
                        setChestLed(0, 50, 75)
                        setExpression("001_face")
                    }
                }

                if (activeMode == "night_guard") {
                    if (!isBusyIncident.get()) {
                        val analysis = latestAnalysis.get()
                        val stationaryReady = (now - headSettledAt) >= GUARD_MOTION_ARM_DELAY_MS
                        val hasFace = analysis != null && analysis.faces.isNotEmpty() && (now - lastFaceSeenAt) < 1200L
                        val highMotion = stationaryReady && analysis != null && analysis.motionScore >= 0.08f
                        if (highMotion) consecutiveMotionFrames++ else consecutiveMotionFrames = 0

                        val cooldownOk = (now - lastAlertAt) >= currentState.alertCooldownSec * 1000L
                        if ((hasFace || consecutiveMotionFrames >= 2) && cooldownOk) {
                            lastAlertAt = now
                            consecutiveMotionFrames = 0
                            val reason = if (hasFace) "face_detected" else "motion_detected"
                            val score = analysis?.motionScore ?: 0f
                            isBusyIncident.set(true)
                            try {
                                executeNightGuardIncident(engine, reason, score, currentState.recordVideoSec)
                            } finally {
                                engine.resetMotionBaseline()
                                headSettledAt = System.currentTimeMillis()
                                setChestLed(70, 0, 0)
                                isBusyIncident.set(false)
                            }
                        } else if (!isMotionOverride.get() && now - lastGuardPatrolAt >= GUARD_PATROL_DWELL_MS && startPose.neck in 1..239) {
                            lastGuardPatrolAt = now
                            val center = startPose.neck.coerceIn(95, 145)
                            val waypoints = intArrayOf(
                                center,
                                (center + 22).coerceIn(85, 155),
                                center,
                                (center - 22).coerceIn(85, 155)
                            )
                            val targetYaw = waypoints[guardPatrolStep % waypoints.size]
                            guardPatrolStep++
                            if (targetYaw != curNeckPos) {
                                curNeckPos = safeMoveServo(SERVO_NECK, curNeckPos, targetYaw, 80, 160, GUARD_SCAN_SPEED_DPS)
                                engine.resetMotionBaseline()
                                headSettledAt = System.currentTimeMillis()
                            }
                        }
                    }
                } else {
                    // Daytime Receptionist Mode
                    val face = latestFace.get()
                    val faceRecent = face != null && (now - lastFaceSeenAt) < 1200L

                    if (face != null && faceRecent) {
                        if (!wasTracking) {
                            wasTracking = true
                            if (idleEngine.isDisplaced) {
                                idleEngine.restoreNeutralSync(1400)
                            }
                            logLine("[TRACK] visitor detected cx=${"%.2f".format(face.centerX)} cy=${"%.2f".format(face.centerY)}")
                            setChestLed(0, 110, 40)
                            setExpression("emo_007")
                        }

                        val newVisitor = face.id >= 0 && face.id != lastWaveFaceId
                        if ((newVisitor || now - lastWaveAt >= WAVE_COOLDOWN_MS) && !isWaving.get() && !isSpeaking.get() && !isMotionOverride.get()) {
                            lastWaveAt = now
                            lastWaveFaceId = face.id
                            val (rightArm, upperWave) = selectNextWave(waveIndex++)
                            triggerWaveWithPose(rightArm, upperWave, startPose)
                        }

                        if (!isMotionOverride.get() && now - lastTrackMoveAt >= TRACK_INTERVAL_MS) {
                            val ex = face.centerX - 0.5f
                            val ey = face.centerY - 0.5f
                            var moved = false
                            if (abs(ex) >= 0.08f && curNeckPos in 1..239) {
                                val stepYaw = (-ex * 28f).toInt().coerceIn(-14, 14)
                                val targetYaw = (curNeckPos + stepYaw).coerceIn(80, 160)
                                if (targetYaw != curNeckPos) {
                                    curNeckPos = safeMoveServo(SERVO_NECK, curNeckPos, targetYaw, 80, 160, TRACK_SPEED_DPS)
                                    moved = true
                                }
                            }
                            if (abs(ey) >= 0.10f && curHeadPos in 1..239) {
                                val stepPitch = (-ey * 14f).toInt().coerceIn(-6, 6)
                                val targetPitch = (curHeadPos + stepPitch).coerceIn(112, 128)
                                if (targetPitch != curHeadPos) {
                                    curHeadPos = safeMoveServo(SERVO_HEAD, curHeadPos, targetPitch, 112, 128, 20.0)
                                    moved = true
                                }
                            }
                            if (moved) lastTrackMoveAt = System.currentTimeMillis()
                        }
                    } else {
                        if (wasTracking && (now - lastFaceSeenAt) >= IDLE_LOST_TIMEOUT_MS) {
                            wasTracking = false
                            lastWaveFaceId = Int.MIN_VALUE
                            logLine("[IDLE] visitor left — returning to window scan")
                            setChestLed(0, 50, 75)
                            setExpression("001_face")
                            if (startPose.head in 1..239 && curHeadPos != startPose.head) {
                                curHeadPos = safeMoveServo(SERVO_HEAD, curHeadPos, startPose.head, 110, 130, SCAN_SPEED_DPS)
                            }
                            lastScanAt = now
                        }
                        if (!wasTracking && !isMotionOverride.get() && now - lastScanAt >= IDLE_SCAN_INTERVAL_MS && startPose.neck in 1..239) {
                            lastScanAt = now
                            val center = startPose.neck.coerceIn(95, 145)
                            val targets = intArrayOf(
                                center,
                                (center + 18).coerceIn(90, 150),
                                center,
                                (center - 18).coerceIn(90, 150)
                            )
                            val nextYaw = targets[scanStep % targets.size]
                            scanStep++
                            if (nextYaw != curNeckPos) {
                                curNeckPos = safeMoveServo(SERVO_NECK, curNeckPos, nextYaw, 90, 150, SCAN_SPEED_DPS)
                            }
                        }
                        if (!wasTracking && !isWaving.get() && !isSpeaking.get() && !isMotionOverride.get() && idleMotionEnabled &&
                            now - lastIdleBodyAt >= IDLE_BODY_INTERVAL_MS
                        ) {
                            lastIdleBodyAt = now
                            idleEngine.stepNextPhase { running.get() }
                        }
                    }
                }

                sleepSafe(120)
            }
        } finally {
            Thread.interrupted()
            cameraReady.set(false)
            runCatching { engine.stop() }
            runCatching { cameraStreamThread?.join(1500) }
            val waitEnd = System.currentTimeMillis() + 15_000L
            while (isWaving.get() && System.currentTimeMillis() < waitEnd) {
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    break
                }
            }
            idleEngine.restoreNeutralSync(1600)
            restorePose(startPose)
            runCatching { LightApi.getInstance().mouthOff() }
            setChestLed(25, 25, 25)
            logLine("[MOTOR] parked at neutral startPose")
        }
    }

    private fun executeNightGuardIncident(
        engine: ReceptionistCameraEngine,
        reason: String,
        motionScore: Float,
        recordSec: Int
    ) {
        logLine("[NIGHT-GUARD] Triggered ($reason, motion=${"%.3f".format(motionScore)})")
        setChestLed(160, 0, 0)
        val snapBytes = engine.captureSnapshotJpeg(88)
        if (snapBytes == null) {
            logLine("[NIGHT-GUARD] WARN: no camera frame available yet for snapshot")
            return
        }

        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val metaJson = JSONObject().apply {
            put("timestamp", ts)
            put("reason", reason)
            put("motion_score", String.format(Locale.US, "%.3f", motionScore))
            put("device", android.os.Build.MODEL)
            put("neck", curNeckPos)
            put("head", curHeadPos)
        }.toString()

        val alertResp = uploadNightGuardAlert(snapBytes, metaJson)
        val incidentId = alertResp?.optString("incident_id", "") ?: ""
        val emailStatus = alertResp?.optString("email_status", "upload_failed") ?: "upload_failed"
        logLine("[NIGHT-GUARD] snapshot uploaded (${snapBytes.size}B) incident=$incidentId email=$emailStatus")

        val outDir = File(cacheDir, "night_guard").apply { mkdirs() }
        val mp4File = File(outDir, "${incidentId.ifEmpty { "clip" }}.mp4")
        val zipFile = File(outDir, "${incidentId.ifEmpty { "clip" }}_frames.zip")
        val recorded = engine.recordVideoClip(recordSec.coerceIn(3, 30), mp4File, zipFile)
        if (recorded != null && incidentId.isNotEmpty()) {
            val uploadedBytes = uploadNightGuardVideo(incidentId, recorded)
            logLine("[NIGHT-GUARD] video uploaded (${recorded.file.name}, zip=${recorded.isZipFrames}) serverBytes=$uploadedBytes")
        } else {
            logLine("[NIGHT-GUARD] WARN: video capture/upload skipped (recorded=${recorded != null}, id='$incidentId')")
        }
        runCatching { mp4File.delete() }
        runCatching { zipFile.delete() }
    }

    /**
     * Daytime voice listener: captures 16 kHz mono PCM when a visitor is present and the robot is not speaking,
     * segments utterances via adaptive energy VAD, sends WAV to `/api/voice`, and plays the LLM answer.
     */
    private fun runVoiceListenerLoop() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            logLine("[VOICE] RECORD_AUDIO permission missing; voice Q&A disabled")
            return
        }

        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)
        val frameSamples = 320 // 20 ms @ 16 kHz
        val frameBuf = ShortArray(frameSamples)

        var recorder: AudioRecord? = null
        try {
            recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                logLine("[VOICE] AudioRecord init failed")
                return
            }
            recorder.startRecording()

            var noiseRms = 120.0
            var inSpeech = false
            var speechStartMs = 0L
            var lastLoudMs = 0L
            val pcmOut = ByteArrayOutputStream()

            while (running.get()) {
                val read = recorder.read(frameBuf, 0, frameSamples)
                if (read <= 0) continue
                val now = System.currentTimeMillis()
                val activeMode = modeState.get().effectiveMode
                val visitorNear = (now - lastFaceSeenAt) < 10_000L

                if (activeMode != "receptionist" || isSpeaking.get() || !visitorNear) {
                    inSpeech = false
                    pcmOut.reset()
                    continue
                }

                var sumSq = 0.0
                for (i in 0 until read) {
                    val s = frameBuf[i].toDouble()
                    sumSq += s * s
                }
                val rms = sqrt(sumSq / read)
                if (!inSpeech) {
                    noiseRms = 0.92 * noiseRms + 0.08 * rms.coerceAtMost(900.0)
                    val threshold = maxOf(420.0, noiseRms * 2.6)
                    if (rms > threshold) {
                        inSpeech = true
                        speechStartMs = now
                        lastLoudMs = now
                        pcmOut.reset()
                        writeShortsLe(pcmOut, frameBuf, read)
                    }
                } else {
                    writeShortsLe(pcmOut, frameBuf, read)
                    if (rms > maxOf(340.0, noiseRms * 2.0)) {
                        lastLoudMs = now
                    }
                    val silenceMs = now - lastLoudMs
                    val totalMs = now - speechStartMs
                    if (silenceMs >= 450L || totalMs >= 6000L) {
                        inSpeech = false
                        val pcmBytes = pcmOut.toByteArray()
                        pcmOut.reset()
                        if (totalMs >= 350L && pcmBytes.size >= 11_200) {
                            handleCapturedUtterance(wrapWav(pcmBytes, sampleRate))
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            logLine("[VOICE] listener error: ${t.message}")
        } finally {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
        }
    }

    private fun handleCapturedUtterance(wavBytes: ByteArray) {
        isSpeaking.set(true)
        try {
            setChestLed(90, 40, 140) // thinking purple
            if (streamHaruVoiceResponse(wavBytes)) {
                setChestLed(0, 110, 40)
                return
            }

            val resp = uploadVoiceQuery(wavBytes) ?: return
            val transcript = resp.optString("transcript", "").trim()
            val answer = resp.optString("answer", "").trim()
            val audioUrl = resp.optString("audio_url", "").trim()
            if (transcript.isEmpty() || answer.isEmpty()) return

            logLine("[VOICE] heard='$transcript' -> '${answer.take(80)}...' (${resp.optString("model")})")
            setChestLed(0, 120, 60)
            setExpression("emo_007")
            Thread { triggerNodAction() }.apply {
                name = "ReceptionistNod"
                start()
            }
            if (audioUrl.isNotEmpty()) {
                downloadAndPlayAudio(audioUrl)
            }
            setChestLed(0, 110, 40)
        } finally {
            isSpeaking.set(false)
        }
    }

    /**
     * Streams raw 24 kHz s16le mono PCM frames from `/api/voice-stream` straight into an AudioTrack
     * for minimal time-to-first-audio. Returns false cleanly so callers can fall back to `/api/voice`.
     */
    private fun streamHaruVoiceResponse(wavBytes: ByteArray): Boolean {
        val boundary = "----AoStreamBoundary${System.currentTimeMillis()}"
        var conn: HttpURLConnection? = null
        var track: AudioTrack? = null
        val t0 = System.currentTimeMillis()
        var startedPlayback = false
        return runCatching {
            conn = (URL("$serverUrl/api/voice-stream").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 20_000
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            DataOutputStream(conn!!.outputStream).use { out ->
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"audio\"; filename=\"speech.wav\"\r\n")
                out.writeBytes("Content-Type: audio/wav\r\n\r\n")
                out.write(wavBytes)
                out.writeBytes("\r\n--$boundary--\r\n")
                out.flush()
            }
            if (conn!!.responseCode !in 200..299) {
                return@runCatching false
            }

            val sampleRate = conn!!.getHeaderFieldInt("X-Audio-Sample-Rate", 24000)
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(6400)

            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            val buf = ByteArray(6400)
            var totalBytes = 0
            var ttfaMs = -1L

            conn!!.inputStream.use { input ->
                while (running.get()) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    if (!startedPlayback) {
                        startedPlayback = true
                        ttfaMs = System.currentTimeMillis() - t0
                        setChestLed(0, 120, 60)
                        setExpression("emo_007")
                        runCatching { LightApi.getInstance().mouthOn(180) }
                        Thread { triggerNodAction() }.apply {
                            name = "ReceptionistNod"
                            start()
                        }
                        track!!.play()
                    }
                    var off = 0
                    while (off < n) {
                        val written = track!!.write(buf, off, n - off)
                        if (written <= 0) break
                        off += written
                    }
                    totalBytes += n
                }
            }

            if (totalBytes <= 0) {
                return@runCatching false
            }
            val totalMs = System.currentTimeMillis() - t0
            logLine("[VOICE] streamed Haru-4B PCM (${totalBytes}B, ttfa=${ttfaMs}ms, total=${totalMs}ms)")
            true
        }.onFailure {
            logLine("[VOICE] stream fallback (${it.message})")
        }.also {
            if (startedPlayback) {
                sleepSafe(250)
            }
            runCatching {
                if (track?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track?.stop()
                }
            }
            runCatching { track?.release() }
            runCatching { LightApi.getInstance().mouthOff() }
            runCatching { conn?.disconnect() }
        }.getOrDefault(false)
    }

    private fun selectNextWave(index: Int): Pair<Boolean, Boolean> = when (index % 4) {
        0 -> true to true
        1 -> false to false
        2 -> false to true
        else -> true to false
    }

    private fun triggerWaveWithPose(useRightArm: Boolean, upperWave: Boolean, startPose: UpperBodyPose) {
        if (!isWaving.compareAndSet(false, true)) return
        Thread {
            try {
                if (upperWave) performUpperWaveGesture(useRightArm, startPose)
                else performLowerWaveGesture(useRightArm, startPose)
            } finally {
                isWaving.set(false)
            }
        }.apply {
            name = "ReceptionistWave"
            start()
        }
    }

    private fun performLowerWaveGesture(useRightArm: Boolean, startPose: UpperBodyPose) {
        logLine("[WAVE] lower wave (${if (useRightArm) "right" else "left"} arm)")
        runCatching { LightApi.getInstance().mouthOn(160) }
        try {
            if (useRightArm && startPose.rShoulder in 1..239 && startPose.rArm in 1..239) {
                val raised = if (startPose.rShoulder >= 105) {
                    (startPose.rShoulder - 28).coerceIn(80, 160)
                } else {
                    (startPose.rShoulder + 28).coerceIn(80, 160)
                }
                val s = safeMoveServo(SERVO_R_SHOULDER, startPose.rShoulder, raised, 80, 160, TRACK_SPEED_DPS)
                var a = startPose.rArm
                val up = (startPose.rArm + 15).coerceIn(95, 145)
                val down = (startPose.rArm - 15).coerceIn(95, 145)
                a = safeMoveServo(SERVO_R_ARM, a, up, 95, 145, TRACK_SPEED_DPS)
                a = safeMoveServo(SERVO_R_ARM, a, down, 95, 145, TRACK_SPEED_DPS)
                safeMoveServo(SERVO_R_ARM, a, startPose.rArm, 95, 145, TRACK_SPEED_DPS)
                safeMoveServo(SERVO_R_SHOULDER, s, startPose.rShoulder, 80, 160, TRACK_SPEED_DPS)
            } else if (startPose.lShoulder in 1..239 && startPose.lArm in 1..239) {
                val raised = if (startPose.lShoulder >= 105) {
                    (startPose.lShoulder - 28).coerceIn(80, 160)
                } else {
                    (startPose.lShoulder + 28).coerceIn(80, 160)
                }
                val s = safeMoveServo(SERVO_L_SHOULDER, startPose.lShoulder, raised, 80, 160, TRACK_SPEED_DPS)
                var a = startPose.lArm
                val up = (startPose.lArm + 15).coerceIn(95, 145)
                val down = (startPose.lArm - 15).coerceIn(95, 145)
                a = safeMoveServo(SERVO_L_ARM, a, up, 95, 145, TRACK_SPEED_DPS)
                a = safeMoveServo(SERVO_L_ARM, a, down, 95, 145, TRACK_SPEED_DPS)
                safeMoveServo(SERVO_L_ARM, a, startPose.lArm, 95, 145, TRACK_SPEED_DPS)
                safeMoveServo(SERVO_L_SHOULDER, s, startPose.lShoulder, 80, 160, TRACK_SPEED_DPS)
            }
        } finally {
            runCatching { LightApi.getInstance().mouthOff() }
        }
    }

    private fun performUpperWaveGesture(useRightArm: Boolean, startPose: UpperBodyPose) {
        logLine("[WAVE] upper head-height wave (${if (useRightArm) "right" else "left"} arm)")
        runCatching { LightApi.getInstance().mouthOn(180) }
        try {
            if (useRightArm && startPose.rShoulder in 1..239 && startPose.rArm in 1..239) {
                var a = safeMoveServoSmooth(SERVO_R_ARM, startPose.rArm, 145, 75, 165, TRACK_SPEED_DPS)
                var s = safeMoveServoSmooth(SERVO_R_SHOULDER, startPose.rShoulder, 90, 20, 220, TRACK_SPEED_DPS)
                s = safeMoveServoSmooth(SERVO_R_SHOULDER, s, 30, 20, 220, TRACK_SPEED_DPS)
                repeat(2) {
                    a = safeMoveServoSmooth(SERVO_R_ARM, a, 162, 75, 165, TRACK_SPEED_DPS)
                    a = safeMoveServoSmooth(SERVO_R_ARM, a, 132, 75, 165, TRACK_SPEED_DPS)
                }
                a = safeMoveServoSmooth(SERVO_R_ARM, a, 145, 75, 165, TRACK_SPEED_DPS)
                s = safeMoveServoSmooth(SERVO_R_SHOULDER, s, 90, 20, 220, TRACK_SPEED_DPS)
                safeMoveServoSmooth(SERVO_R_SHOULDER, s, startPose.rShoulder, 20, 220, TRACK_SPEED_DPS)
                safeMoveServoSmooth(SERVO_R_ARM, a, startPose.rArm, 75, 165, TRACK_SPEED_DPS)
            } else if (startPose.lShoulder in 1..239 && startPose.lArm in 1..239) {
                var a = safeMoveServoSmooth(SERVO_L_ARM, startPose.lArm, 95, 75, 165, TRACK_SPEED_DPS)
                var s = safeMoveServoSmooth(SERVO_L_SHOULDER, startPose.lShoulder, 150, 20, 220, TRACK_SPEED_DPS)
                s = safeMoveServoSmooth(SERVO_L_SHOULDER, s, 210, 20, 220, TRACK_SPEED_DPS)
                repeat(2) {
                    a = safeMoveServoSmooth(SERVO_L_ARM, a, 78, 75, 165, TRACK_SPEED_DPS)
                    a = safeMoveServoSmooth(SERVO_L_ARM, a, 108, 75, 165, TRACK_SPEED_DPS)
                }
                a = safeMoveServoSmooth(SERVO_L_ARM, a, 95, 75, 165, TRACK_SPEED_DPS)
                s = safeMoveServoSmooth(SERVO_L_SHOULDER, s, 150, 20, 220, TRACK_SPEED_DPS)
                safeMoveServoSmooth(SERVO_L_SHOULDER, s, startPose.lShoulder, 20, 220, TRACK_SPEED_DPS)
                safeMoveServoSmooth(SERVO_L_ARM, a, startPose.lArm, 75, 165, TRACK_SPEED_DPS)
            }
        } finally {
            runCatching { LightApi.getInstance().mouthOff() }
        }
    }

    private fun triggerNodAction() {
        val unsafe = runCatching { ActionApi.get().unsafeAction("011") }.getOrDefault(true)
        if (unsafe) return
        val latch = CountDownLatch(1)
        ActionApi.get().playAction("011", ResourcePolicy.Exclusive, object : ResponseListener<Void> {
            override fun onResponseSuccess(result: Void?) { latch.countDown() }
            override fun onFailure(code: Int, msg: String) { latch.countDown() }
        })
        latch.await(6, TimeUnit.SECONDS)
    }

    // ---- HTTP helpers (HttpURLConnection, zero external dependencies) ----

    private fun fetchServerMode(): ServerModeState {
        return runCatching {
            val conn = (URL("$serverUrl/mode").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            parseModeJson(JSONObject(body))
        }.getOrElse { modeState.get() }
    }

    private fun updateServerMode(guardMode: String): ServerModeState {
        return runCatching {
            val conn = (URL("$serverUrl/mode").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("Content-Type", "application/json")
            }
            val payload = JSONObject().put("guard_mode", guardMode).toString().toByteArray()
            conn.outputStream.use { it.write(payload) }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            parseModeJson(JSONObject(body))
        }.getOrElse { modeState.get() }
    }

    private fun parseModeJson(obj: JSONObject): ServerModeState {
        if (obj.has("idle_motion_enabled")) {
            idleMotionEnabled = obj.optBoolean("idle_motion_enabled", idleMotionEnabled)
        }
        if (obj.has("idle_legs_enabled")) {
            idleLegsEnabled = obj.optBoolean("idle_legs_enabled", idleLegsEnabled)
        }
        if (obj.has("camera_preview_fps")) {
            cameraPreviewFps.set(obj.optInt("camera_preview_fps", 4).coerceIn(1, 6))
        }
        if (obj.has("camera_viewers")) {
            cameraViewersActive.set(obj.optInt("camera_viewers", 0) > 0)
        }
        return ServerModeState(
            guardMode = obj.optString("guard_mode", "auto"),
            effectiveMode = obj.optString("effective_mode", "receptionist"),
            alertCooldownSec = obj.optInt("alert_cooldown_sec", 60),
            recordVideoSec = obj.optInt("record_video_sec", 15)
        )
    }

    private fun pushTelemetryAsync(activeMode: String, idleDisplaced: Boolean) {
        if (!telemetryInFlight.compareAndSet(false, true)) return
        Thread {
            try {
                val (plugged, level) = readBatteryState()
                val gesture = runCatching { StandUpApi.getInstance().robotGesture?.name }.getOrNull() ?: "UNKNOWN"
                val face = latestFace.get()
                val faceRecent = face != null && (System.currentTimeMillis() - lastFaceSeenAt) < 1500L
                val analysis = latestAnalysis.get()

                val armsStr = if (isWaving.get()) {
                    "waving"
                } else {
                    "${readAngleSafe(SERVO_R_SHOULDER)},${readAngleSafe(SERVO_R_ARM)} / ${readAngleSafe(SERVO_L_SHOULDER)},${readAngleSafe(SERVO_L_ARM)}"
                }
                val legsStr = if (isWaving.get()) {
                    "paused"
                } else {
                    intArrayOf(5, 6, 7, 8, 9, 10).joinToString(",") { readAngleSafe(it).toString() }
                }

                val body = JSONObject().apply {
                    put("device", android.os.Build.MODEL)
                    put("mode", activeMode.ifEmpty { modeState.get().effectiveMode })
                    put("battery_level", level)
                    put("plugged", plugged)
                    put("gesture", gesture)
                    put("neck", curNeckPos)
                    put("head", curHeadPos)
                    put("arms", armsStr)
                    put("legs", legsStr)
                    put("waving", isWaving.get())
                    put("speaking", isSpeaking.get())
                    put("idle_displaced", idleDisplaced)
                    put("camera_ready", cameraReady.get())
                    put("motion_score", (analysis?.motionScore ?: 0f).toDouble())
                    if (face != null && faceRecent) {
                        put(
                            "face",
                            JSONObject().apply {
                                put("id", face.id)
                                put("cx", face.centerX.toDouble())
                                put("cy", face.centerY.toDouble())
                                put("size", face.sizeFraction.toDouble())
                            }
                        )
                    } else {
                        put("face", JSONObject.NULL)
                    }
                }.toString().toByteArray(Charsets.UTF_8)

                val conn = (URL("$serverUrl/api/robot/telemetry").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 2500
                    readTimeout = 2500
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(body) }
                val respText = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()

                val resp = JSONObject(respText)
                cameraViewersActive.set(resp.optInt("camera_viewers", 0) > 0)
                if (resp.has("camera_preview_fps")) {
                    cameraPreviewFps.set(resp.optInt("camera_preview_fps", 4).coerceIn(1, 6))
                }
                if (resp.has("idle_motion_enabled")) {
                    idleMotionEnabled = resp.optBoolean("idle_motion_enabled", idleMotionEnabled)
                }
                if (resp.has("idle_legs_enabled")) {
                    idleLegsEnabled = resp.optBoolean("idle_legs_enabled", idleLegsEnabled)
                }
            } catch (_: Throwable) {
            } finally {
                telemetryInFlight.set(false)
            }
        }.apply {
            name = "ReceptionistTelemetry"
            isDaemon = true
            start()
        }
    }

    private fun runCameraPreviewLoop(engine: ReceptionistCameraEngine) {
        while (running.get()) {
            if (!cameraViewersActive.get() || !cameraReady.get()) {
                sleepSafe(450)
                continue
            }
            val startAt = System.currentTimeMillis()
            val jpeg = engine.captureSnapshotJpeg(68)
            if (jpeg != null && jpeg.isNotEmpty()) {
                runCatching {
                    val conn = (URL("$serverUrl/api/camera/frame").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 2000
                        readTimeout = 2500
                        setRequestProperty("Content-Type", "image/jpeg")
                    }
                    conn.outputStream.use { it.write(jpeg) }
                    conn.responseCode
                    conn.disconnect()
                }
            }
            val intervalMs = (1000L / cameraPreviewFps.get().coerceIn(1, 6))
            val elapsed = System.currentTimeMillis() - startAt
            val sleepMs = (intervalMs - elapsed).coerceAtLeast(80L)
            sleepSafe(sleepMs)
        }
    }

    private fun queryServerAsk(question: String): JSONObject? {
        return runCatching {
            val conn = (URL("$serverUrl/api/ask").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 30_000
                setRequestProperty("Content-Type", "application/json")
            }
            val payload = JSONObject().put("question", question).toString().toByteArray()
            conn.outputStream.use { it.write(payload) }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            JSONObject(body)
        }.onFailure {
            logLine("[HTTP] /api/ask failed: ${it.message}")
        }.getOrNull()
    }

    private fun uploadVoiceQuery(wavBytes: ByteArray): JSONObject? {
        return postMultipart(
            endpoint = "$serverUrl/api/voice",
            fields = emptyMap(),
            fileField = "audio",
            fileName = "speech.wav",
            fileMime = "audio/wav",
            fileBytes = wavBytes,
            readTimeoutMs = 30_000
        )
    }

    private fun uploadNightGuardAlert(jpegBytes: ByteArray, metaJson: String): JSONObject? {
        return postMultipart(
            endpoint = "$serverUrl/api/night-guard/alert",
            fields = mapOf("metadata" to metaJson),
            fileField = "snapshot",
            fileName = "snapshot.jpg",
            fileMime = "image/jpeg",
            fileBytes = jpegBytes,
            readTimeoutMs = 20_000
        )
    }

    private fun uploadNightGuardVideo(incidentId: String, clip: RecordedClip): Int {
        val field = if (clip.isZipFrames) "frames_zip" else "video"
        val mime = if (clip.isZipFrames) "application/zip" else "video/mp4"
        val resp = postMultipart(
            endpoint = "$serverUrl/api/night-guard/video",
            fields = mapOf("incident_id" to incidentId),
            fileField = field,
            fileName = clip.file.name,
            fileMime = mime,
            fileBytes = clip.file.readBytes(),
            readTimeoutMs = 45_000
        )
        return resp?.optInt("bytes", 0) ?: 0
    }

    private fun postMultipart(
        endpoint: String,
        fields: Map<String, String>,
        fileField: String,
        fileName: String,
        fileMime: String,
        fileBytes: ByteArray,
        readTimeoutMs: Int
    ): JSONObject? {
        val boundary = "----AoBoundary${System.currentTimeMillis()}"
        return runCatching {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = readTimeoutMs
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            DataOutputStream(conn.outputStream).use { out ->
                for ((k, v) in fields) {
                    out.writeBytes("--$boundary\r\n")
                    out.writeBytes("Content-Disposition: form-data; name=\"$k\"\r\n\r\n")
                    out.write(v.toByteArray(Charsets.UTF_8))
                    out.writeBytes("\r\n")
                }
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"$fileField\"; filename=\"$fileName\"\r\n")
                out.writeBytes("Content-Type: $fileMime\r\n\r\n")
                out.write(fileBytes)
                out.writeBytes("\r\n--$boundary--\r\n")
                out.flush()
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            JSONObject(body)
        }.onFailure {
            logLine("[HTTP] POST $endpoint failed: ${it.message}")
        }.getOrNull()
    }

    private fun downloadAndPlayAudio(audioPath: String): Boolean {
        return runCatching {
            val fullUrl = if (audioPath.startsWith("http")) audioPath else "$serverUrl$audioPath"
            val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 15_000
            }
            val ext = if (audioPath.substringBefore('?').lowercase().endsWith(".wav")) "wav" else "mp3"
            val tmpFile = File(cacheDir, "reply_tts.$ext")
            conn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output -> input.copyTo(output) }
            }
            conn.disconnect()
            playLocalMp3(tmpFile)
        }.onFailure {
            logLine("[AUDIO] download failed: ${it.message}")
        }.getOrDefault(false)
    }

    private fun playLocalMp3(file: File): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        var player: MediaPlayer? = null
        runCatching { LightApi.getInstance().mouthOn(180) }
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    ok = true
                    latch.countDown()
                }
                setOnErrorListener { _, _, _ ->
                    latch.countDown()
                    true
                }
                prepare()
                start()
            }
            latch.await(25, TimeUnit.SECONDS)
        } finally {
            runCatching { player?.release() }
            runCatching { LightApi.getInstance().mouthOff() }
        }
        return ok
    }

    // ---- Servo & hardware helpers ----

    private fun readStartPose(): UpperBodyPose {
        val motorApi = MotorApi.get()
        if (!runCatching { motorApi.isPowerOn }.getOrDefault(false)) {
            runCatching { motorApi.powerOn() }
            sleepSafe(300)
        }
        val pose = UpperBodyPose(
            neck = readAngleSafe(SERVO_NECK),
            head = readAngleSafe(SERVO_HEAD),
            rShoulder = readAngleSafe(SERVO_R_SHOULDER),
            rArm = readAngleSafe(SERVO_R_ARM),
            lShoulder = readAngleSafe(SERVO_L_SHOULDER),
            lArm = readAngleSafe(SERVO_L_ARM)
        )
        logLine("[MOTOR] startPose: neck=${pose.neck} head=${pose.head} r=(${pose.rShoulder},${pose.rArm}) l=(${pose.lShoulder},${pose.lArm})")
        return pose
    }

    private fun restorePose(start: UpperBodyPose) {
        val curRShoulder = readAngleSafe(SERVO_R_SHOULDER)
        val curRArm = readAngleSafe(SERVO_R_ARM)
        val curLShoulder = readAngleSafe(SERVO_L_SHOULDER)
        val curLArm = readAngleSafe(SERVO_L_ARM)
        val curHead = readAngleSafe(SERVO_HEAD)
        val curNeck = readAngleSafe(SERVO_NECK)

        if (start.rArm in 1..239 && curRArm != start.rArm) {
            safeMoveServoSmooth(SERVO_R_ARM, curRArm, start.rArm, 70, 170, TRACK_SPEED_DPS)
        }
        if (start.rShoulder in 1..239 && curRShoulder != start.rShoulder) {
            safeMoveServoSmooth(SERVO_R_SHOULDER, curRShoulder, start.rShoulder, 0, 240, TRACK_SPEED_DPS)
        }
        if (start.lArm in 1..239 && curLArm != start.lArm) {
            safeMoveServoSmooth(SERVO_L_ARM, curLArm, start.lArm, 70, 170, TRACK_SPEED_DPS)
        }
        if (start.lShoulder in 1..239 && curLShoulder != start.lShoulder) {
            safeMoveServoSmooth(SERVO_L_SHOULDER, curLShoulder, start.lShoulder, 0, 240, TRACK_SPEED_DPS)
        }
        if (start.head in 1..239 && curHead != start.head) {
            safeMoveServoSmooth(SERVO_HEAD, curHead, start.head, 110, 130, SCAN_SPEED_DPS)
        }
        if (start.neck in 1..239 && curNeck != start.neck) {
            safeMoveServoSmooth(SERVO_NECK, curNeck, start.neck, 70, 170, SCAN_SPEED_DPS)
        }
        logLine("[MOTOR] endPose: neck=${readAngleSafe(SERVO_NECK)} head=${readAngleSafe(SERVO_HEAD)}")
    }

    private fun readAngleSafe(motorId: Int): Int =
        runCatching { MotorApi.get().readAbsoluteAngle(motorId, false) }.getOrDefault(-1)

    private fun safeMoveServoSmooth(
        motorId: Int,
        fromDeg: Int,
        toDeg: Int,
        minAllowed: Int,
        maxAllowed: Int,
        speedDps: Double,
        maxChunkDeg: Int = 60
    ): Int {
        val finalTarget = toDeg.coerceIn(minAllowed, maxAllowed)
        var cur = fromDeg
        while (abs(finalTarget - cur) > maxChunkDeg) {
            val step = if (finalTarget > cur) cur + maxChunkDeg else cur - maxChunkDeg
            cur = safeMoveServo(motorId, cur, step, minAllowed, maxAllowed, speedDps)
        }
        return if (cur != finalTarget) {
            safeMoveServo(motorId, cur, finalTarget, minAllowed, maxAllowed, speedDps)
        } else {
            cur
        }
    }

    private fun safeMoveServo(
        motorId: Int,
        fromDeg: Int,
        toDeg: Int,
        minAllowed: Int,
        maxAllowed: Int,
        speedDps: Double
    ): Int {
        val target = toDeg.coerceIn(minAllowed, maxAllowed)
        val delta = abs(target - fromDeg)
        if (delta == 0) return target
        val durationMs = maxOf(
            MIN_MOVE_MS,
            ceil(delta / speedDps * 1000.0).toInt()
        ).coerceAtMost(MAX_MOVE_MS)

        val latch = CountDownLatch(1)
        var moveStatus = "timeout"
        MotorApi.get().moveToAbsoluteAngle(
            motorId,
            target,
            durationMs,
            ResourcePolicy.Exclusive,
            object : ResponseListener<Void> {
                override fun onResponseSuccess(result: Void?) {
                    moveStatus = "ok"
                    latch.countDown()
                }

                override fun onFailure(code: Int, msg: String) {
                    moveStatus = "err:$code:$msg"
                    latch.countDown()
                }
            }
        )
        try {
            latch.await((durationMs + 2000).toLong(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            moveStatus = "interrupted"
        }
        sleepSafe(120)
        val actual = readAngleSafe(motorId)
        logLine("[MOTOR] id=$motorId $fromDeg->$target (${durationMs}ms) status=$moveStatus readback=$actual")
        return if (actual in 1..239) actual else target
    }

    private fun readBatteryState(): Pair<Boolean, Int> {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        return plugged to level
    }

    private fun setChestLed(r: Int, g: Int, b: Int) {
        runCatching {
            LightApi.getInstance().normalEffect(listOf(0, 1, 2, 3, 4, 5, 6, 7), ColorUtil.rgbColor(r, g, b), 0, false)
        }
    }

    private fun setExpression(name: String) {
        runCatching { ExpressApi.get().doExpress(name, 1, ResourcePolicy.Exclusive) }
    }

    private fun writeShortsLe(out: ByteArrayOutputStream, buf: ShortArray, count: Int) {
        val bb = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) bb.putShort(buf[i])
        out.write(bb.array())
    }

    private fun wrapWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)
        return header.array() + pcm
    }

    private fun sleepSafe(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
