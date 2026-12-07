package com.ubtrobot.mini.sdkdemo

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.BatteryManager
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.ubtrobot.commons.ResponseListener
import com.ubtrobot.express.ExpressApi
import com.ubtrobot.led.ColorUtil
import com.ubtrobot.led.LightApi
import com.ubtrobot.master.component.ResourcePolicy
import com.ubtrobot.motor.MotorApi
import com.ubtrobot.transport.message.CallException
import com.ubtrobot.transport.message.Request
import com.ubtrobot.transport.message.Response
import com.ubtrobot.transport.message.ResponseCallback
import ubtechinc.com.standupsdk.StandUpApi
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Showroom front-window greeter for UBTECH Alpha Mini 2:
 *  - Detects faces in front of the window (FaceApi NPU primary, Camera2 fallback)
 *  - Smoothly follows the nearest person with neck/head servos (<= 25 deg/s)
 *  - Waves happily with alternating arms when someone approaches or lingers
 *  - Gently scans the showroom window when idle and safely restores pose on stop
 */
class ShowroomWindowActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "ShowroomWindow"

        private const val SERVO_R_SHOULDER = 1
        private const val SERVO_R_ARM = 2
        private const val SERVO_L_SHOULDER = 3
        private const val SERVO_L_ARM = 4
        private const val SERVO_HEAD = 11
        private const val SERVO_NECK = 13

        private const val TRACK_SPEED_DPS = 25.0
        private const val SCAN_SPEED_DPS = 15.0
        private const val MIN_MOVE_MS = 600
        private const val MAX_MOVE_MS = 4000

        private const val TRACK_INTERVAL_MS = 350L
        private const val WAVE_COOLDOWN_MS = 12_000L
        private const val IDLE_LOST_TIMEOUT_MS = 3_500L
        private const val IDLE_SCAN_INTERVAL_MS = 3_500L
        private const val IDLE_BODY_INTERVAL_MS = 3_800L
    }

    private data class UpperBodyPose(
        val neck: Int,
        val head: Int,
        val rShoulder: Int,
        val rArm: Int,
        val lShoulder: Int,
        val lArm: Int
    )

    private val running = AtomicBoolean(false)
    private val isWaving = AtomicBoolean(false)
    private val latestFace = AtomicReference<DetectedFace?>(null)

    @Volatile
    private var lastFaceSeenAt = 0L

    @Volatile
    private var driveHead = true

    @Volatile
    private var greetVoice = false

    @Volatile
    private var waveStyle = "auto"

    @Volatile
    private var idleMotionEnabled = true

    @Volatile
    private var idleLegsEnabled = true

    private var workerThread: Thread? = null
    private var faceEngine: FaceTrackerEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        statusView = TextView(this).apply {
            textSize = 14f
            setPadding(24, 24, 24, 24)
            text = "Showroom Window Greeter ready...\n"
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
        stopShowroomLoop(waitForExit = true)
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
        val mode = launchIntent?.getStringExtra("mode")?.lowercase() ?: "start"
        when (mode) {
            "stop" -> {
                Thread {
                    stopShowroomLoop(waitForExit = true)
                    logLine("=== SHOWROOM WINDOW STOPPED ===")
                }.start()
            }
            "wave" -> {
                if (running.get()) {
                    triggerWaveAsync(useRightArm = true)
                } else {
                    Thread {
                        sleepSafe(600)
                        val startPose = readStartPose()
                        try {
                            setChestLed(0, 110, 40)
                            setExpression("emo_007")
                            performWaveGesture(useRightArm = true, startPose)
                        } finally {
                            restorePose(startPose)
                            setChestLed(25, 25, 25)
                            logLine("=== SHOWROOM WAVE TEST COMPLETE ===")
                        }
                    }.start()
                }
            }
            "upper_wave" -> {
                val useRight = (launchIntent?.getStringExtra("arm")?.lowercase() ?: "right") != "left"
                if (running.get()) {
                    triggerWaveWithPose(useRight, upperWave = true, readStartPose())
                } else {
                    Thread {
                        sleepSafe(600)
                        val startPose = readStartPose()
                        try {
                            setChestLed(0, 110, 40)
                            setExpression("emo_007")
                            performUpperWaveGesture(useRight, startPose)
                        } finally {
                            restorePose(startPose)
                            setChestLed(25, 25, 25)
                            logLine("=== SHOWROOM UPPER WAVE TEST COMPLETE ===")
                        }
                    }.start()
                }
            }
            "status" -> {
                val f = latestFace.get()
                logLine(
                    "[STATUS] running=${running.get()} waving=${isWaving.get()} " +
                        "face=${f?.let { "${it.centerX},${it.centerY}" } ?: "none"}"
                )
            }
            "idle_test" -> {
                Thread {
                    logLine("=== SHOWROOM IDLE TEST START ===")
                    if (running.get()) {
                        stopShowroomLoop(waitForExit = true)
                    }
                    sleepSafe(600)
                    val idleEngine = NaturalIdleMotionEngine(::logLine)
                    try {
                        setChestLed(0, 80, 120)
                        setExpression("001_face")
                        idleEngine.runDemoCycle(cycles = 1)
                    } finally {
                        setChestLed(25, 25, 25)
                        logLine("=== SHOWROOM IDLE TEST COMPLETE ===")
                    }
                }.start()
            }
            else -> {
                val engineMode = launchIntent?.getStringExtra("engine")?.lowercase() ?: "auto"
                driveHead = launchIntent?.getBooleanExtra("drive_head", true) ?: true
                greetVoice = launchIntent?.getBooleanExtra("greet_voice", false) ?: false
                waveStyle = launchIntent?.getStringExtra("wave_style")?.lowercase() ?: "auto"
                val standUp = launchIntent?.getBooleanExtra("stand_up", false) ?: false
                idleMotionEnabled = launchIntent?.getBooleanExtra("idle_motion", true) ?: true
                idleLegsEnabled = launchIntent?.getBooleanExtra("idle_legs", true) ?: true
                startShowroomLoop(engineMode, standUp)
            }
        }
    }

    private fun startShowroomLoop(engineMode: String, standUp: Boolean) {
        stopShowroomLoop(waitForExit = true)
        running.set(true)
        latestFace.set(null)
        lastFaceSeenAt = 0L

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlphaMini:ShowroomWindow").apply {
            acquire(4 * 60 * 60 * 1000L)
        }

        workerThread = Thread {
            runShowroomLoop(engineMode, standUp)
        }.apply {
            name = "ShowroomWindowWorker"
            start()
        }
    }

    private fun stopShowroomLoop(waitForExit: Boolean) {
        running.set(false)
        runCatching { faceEngine?.stop() }
        faceEngine = null
        if (waitForExit) {
            runCatching { workerThread?.join(8000) }
        }
        workerThread = null
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun runShowroomLoop(engineMode: String, standUp: Boolean) {
        logLine("=== SHOWROOM WINDOW START (engine=$engineMode waveStyle=$waveStyle driveHead=$driveHead greetVoice=$greetVoice) ===")
        sleepSafe(800)
        if (!running.get()) return

        if (standUp && !isBatteryPlugged()) {
            val latch = CountDownLatch(1)
            StandUpApi.getInstance().standUp(object : ResponseCallback {
                override fun onResponse(req: Request?, res: Response?) {
                    logLine("[POSE] standUp ok")
                    latch.countDown()
                }

                override fun onFailure(req: Request?, ex: CallException?) {
                    logLine("[POSE] standUp failed: ${ex?.message}")
                    latch.countDown()
                }
            })
            latch.await(8, TimeUnit.SECONDS)
        }

        val startPose = readStartPose()
        var curNeck = startPose.neck
        var curHead = startPose.head
        val idleEngine = NaturalIdleMotionEngine(::logLine).apply {
            captureBaseline(allowLegs = idleLegsEnabled)
        }

        val engine = FaceTrackerEngine(
            context = applicationContext,
            engineMode = engineMode,
            listener = object : FaceTrackerEngine.Listener {
                override fun onEngineReady(engineName: String) {
                    logLine("[ENGINE] active=$engineName")
                }

                override fun onFaces(faces: List<DetectedFace>) {
                    if (faces.isNotEmpty()) {
                        val primary = faces.maxByOrNull { it.sizeFraction }
                        latestFace.set(primary)
                        lastFaceSeenAt = System.currentTimeMillis()
                    } else {
                        latestFace.set(null)
                    }
                }

                override fun onError(msg: String) {
                    logLine("[ENGINE] error=$msg")
                }
            }
        )
        faceEngine = engine
        engine.start()

        setChestLed(0, 50, 75)
        setExpression("001_face")

        var wasTracking = false
        var lastTrackMoveAt = 0L
        var lastWaveAt = 0L
        var lastWaveFaceId = Int.MIN_VALUE
        var waveIndex = 0
        var lastScanAt = System.currentTimeMillis()
        var scanStep = 0
        var lastIdleBodyAt = System.currentTimeMillis() - IDLE_BODY_INTERVAL_MS + 1_200L
        var lastBatteryCheckAt = 0L

        try {
            while (running.get()) {
                val now = System.currentTimeMillis()

                // Periodic low-battery protection (only when unplugged).
                if (now - lastBatteryCheckAt >= 30_000L) {
                    lastBatteryCheckAt = now
                    val (plugged, level) = readBatteryState()
                    if (!plugged && level in 1..14) {
                        logLine("[BATTERY] low ($level%, unplugged) — parking safely")
                        running.set(false)
                        break
                    }
                }

                val face = latestFace.get()
                val faceRecent = face != null && (now - lastFaceSeenAt) < 1200L

                if (face != null && faceRecent) {
                    if (!wasTracking) {
                        wasTracking = true
                        if (idleEngine.isDisplaced) {
                            idleEngine.restoreNeutralSync(1400)
                        }
                        logLine(
                            "[TRACK] visitor detected cx=${"%.2f".format(face.centerX)} " +
                                "cy=${"%.2f".format(face.centerY)} size=${"%.3f".format(face.sizeFraction)}"
                        )
                        setChestLed(0, 110, 40)
                        setExpression("emo_007")
                    }

                    // Friendly wave on arrival, new face ID, or cooldown.
                    val newVisitor = face.id >= 0 && face.id != lastWaveFaceId
                    if ((newVisitor || now - lastWaveAt >= WAVE_COOLDOWN_MS) && !isWaving.get()) {
                        lastWaveAt = now
                        lastWaveFaceId = face.id
                        val (rightArm, upperWave) = selectNextWave(waveIndex++)
                        triggerWaveWithPose(rightArm, upperWave, startPose)
                    }

                    // Smooth deadband-filtered PD head/neck tracking.
                    if (driveHead && now - lastTrackMoveAt >= TRACK_INTERVAL_MS) {
                        val ex = face.centerX - 0.5f
                        val ey = face.centerY - 0.5f
                        var moved = false

                        if (abs(ex) >= 0.08f && curNeck in 1..239) {
                            val stepYaw = (-ex * 28f).toInt().coerceIn(-14, 14)
                            val targetYaw = (curNeck + stepYaw).coerceIn(80, 160)
                            if (targetYaw != curNeck) {
                                curNeck = safeMoveServo(SERVO_NECK, curNeck, targetYaw, 80, 160, TRACK_SPEED_DPS)
                                moved = true
                            }
                        }
                        if (abs(ey) >= 0.10f && curHead in 1..239) {
                            val stepPitch = (-ey * 14f).toInt().coerceIn(-6, 6)
                            val targetPitch = (curHead + stepPitch).coerceIn(112, 128)
                            if (targetPitch != curHead) {
                                curHead = safeMoveServo(SERVO_HEAD, curHead, targetPitch, 112, 128, 20.0)
                                moved = true
                            }
                        }
                        if (moved) lastTrackMoveAt = System.currentTimeMillis()
                    }
                } else {
                    if (wasTracking && (now - lastFaceSeenAt) >= IDLE_LOST_TIMEOUT_MS) {
                        wasTracking = false
                        lastWaveFaceId = Int.MIN_VALUE
                        logLine("[IDLE] visitor left — returning to gentle window scan")
                        setChestLed(0, 50, 75)
                        setExpression("001_face")
                        if (startPose.head in 1..239 && curHead != startPose.head) {
                            curHead = safeMoveServo(SERVO_HEAD, curHead, startPose.head, 110, 130, SCAN_SPEED_DPS)
                        }
                        lastScanAt = now
                    }

                    // Gentle idle showroom window scan while waiting for visitors.
                    if (!wasTracking && now - lastScanAt >= IDLE_SCAN_INTERVAL_MS && startPose.neck in 1..239) {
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
                        if (nextYaw != curNeck) {
                            curNeck = safeMoveServo(SERVO_NECK, curNeck, nextYaw, 90, 150, SCAN_SPEED_DPS)
                        }
                    }

                    if (!wasTracking && !isWaving.get() && idleMotionEnabled &&
                        now - lastIdleBodyAt >= IDLE_BODY_INTERVAL_MS
                    ) {
                        lastIdleBodyAt = now
                        idleEngine.stepNextPhase { running.get() }
                    }
                }

                sleepSafe(120)
            }
        } finally {
            // Clear any interrupt flag so teardown homing latches complete reliably.
            Thread.interrupted()
            runCatching { engine.stop() }
            // Wait briefly for any active wave before homing all upper-body servos.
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

    private fun selectNextWave(index: Int): Pair<Boolean, Boolean> = when (waveStyle) {
        "upper" -> (index % 2 == 0) to true
        "lower" -> (index % 2 == 0) to false
        else -> when (index % 4) {
            0 -> true to true    // Right head-height upper wave
            1 -> false to false  // Left mid/lower wave
            2 -> false to true   // Left head-height upper wave
            else -> true to false // Right mid/lower wave
        }
    }

    private fun triggerWaveAsync(useRightArm: Boolean) {
        Thread {
            val pose = readStartPose()
            performWaveGesture(useRightArm, pose)
        }.start()
    }

    private fun triggerWaveWithPose(useRightArm: Boolean, upperWave: Boolean, startPose: UpperBodyPose) {
        if (!isWaving.compareAndSet(false, true)) return
        Thread {
            try {
                if (upperWave) {
                    performUpperWaveGesture(useRightArm, startPose)
                } else {
                    performWaveGesture(useRightArm, startPose)
                }
            } finally {
                isWaving.set(false)
            }
        }.apply {
            name = "ShowroomWave"
            start()
        }
    }

    private fun performUpperWaveGesture(useRightArm: Boolean, startPose: UpperBodyPose) {
        logLine("[WAVE] upper head-height wave (${if (useRightArm) "right" else "left"} arm)")
        runCatching { LightApi.getInstance().mouthOn(180) }
        if (greetVoice) {
            Thread { playGreetingClip() }.start()
        }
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

    private fun performWaveGesture(useRightArm: Boolean, startPose: UpperBodyPose) {
        logLine("[WAVE] greeting wave (${if (useRightArm) "right" else "left"} arm)")
        runCatching { LightApi.getInstance().mouthOn(160) }
        if (greetVoice) {
            Thread { playGreetingClip() }.start()
        }
        try {
            if (useRightArm && startPose.rShoulder in 1..239 && startPose.rArm in 1..239) {
                val raised = if (startPose.rShoulder >= 105) {
                    (startPose.rShoulder - 28).coerceIn(80, 160)
                } else {
                    (startPose.rShoulder + 28).coerceIn(80, 160)
                }
                var s = safeMoveServo(SERVO_R_SHOULDER, startPose.rShoulder, raised, 80, 160, TRACK_SPEED_DPS)
                var a = startPose.rArm
                val up = (startPose.rArm + 15).coerceIn(95, 145)
                val down = (startPose.rArm - 15).coerceIn(95, 145)
                a = safeMoveServo(SERVO_R_ARM, a, up, 95, 145, TRACK_SPEED_DPS)
                a = safeMoveServo(SERVO_R_ARM, a, down, 95, 145, TRACK_SPEED_DPS)
                a = safeMoveServo(SERVO_R_ARM, a, up, 95, 145, TRACK_SPEED_DPS)
                safeMoveServo(SERVO_R_ARM, a, startPose.rArm, 95, 145, TRACK_SPEED_DPS)
                safeMoveServo(SERVO_R_SHOULDER, s, startPose.rShoulder, 80, 160, TRACK_SPEED_DPS)
            } else if (startPose.lShoulder in 1..239 && startPose.lArm in 1..239) {
                val raised = if (startPose.lShoulder >= 105) {
                    (startPose.lShoulder - 28).coerceIn(80, 160)
                } else {
                    (startPose.lShoulder + 28).coerceIn(80, 160)
                }
                var s = safeMoveServo(SERVO_L_SHOULDER, startPose.lShoulder, raised, 80, 160, TRACK_SPEED_DPS)
                var a = startPose.lArm
                val up = (startPose.lArm + 15).coerceIn(95, 145)
                val down = (startPose.lArm - 15).coerceIn(95, 145)
                a = safeMoveServo(SERVO_L_ARM, a, up, 95, 145, TRACK_SPEED_DPS)
                a = safeMoveServo(SERVO_L_ARM, a, down, 95, 145, TRACK_SPEED_DPS)
                a = safeMoveServo(SERVO_L_ARM, a, up, 95, 145, TRACK_SPEED_DPS)
                safeMoveServo(SERVO_L_ARM, a, startPose.lArm, 95, 145, TRACK_SPEED_DPS)
                safeMoveServo(SERVO_L_SHOULDER, s, startPose.lShoulder, 80, 160, TRACK_SPEED_DPS)
            }
        } finally {
            runCatching { LightApi.getInstance().mouthOff() }
        }
    }

    private fun playGreetingClip() {
        runCatching {
            val kb = AutodiscoveryKnowledgeBase(applicationContext)
            val entry = kb.getById("intro_greeting") ?: return
            val file: File = kb.extractAudioFile(entry)
            val latch = CountDownLatch(1)
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener { latch.countDown() }
                setOnErrorListener { _, _, _ -> latch.countDown(); true }
                prepare()
                start()
            }
            latch.await(10, TimeUnit.SECONDS)
            runCatching { player.release() }
        }
    }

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
        logLine(
            "[MOTOR] startPose: neck=${pose.neck} head=${pose.head} " +
                "r=(${pose.rShoulder},${pose.rArm}) l=(${pose.lShoulder},${pose.lArm})"
        )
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
        logLine(
            "[MOTOR] endPose: neck=${readAngleSafe(SERVO_NECK)} head=${readAngleSafe(SERVO_HEAD)} " +
                "r=(${readAngleSafe(SERVO_R_SHOULDER)},${readAngleSafe(SERVO_R_ARM)}) " +
                "l=(${readAngleSafe(SERVO_L_SHOULDER)},${readAngleSafe(SERVO_L_ARM)})"
        )
    }

    private fun readAngleSafe(motorId: Int): Int {
        // CRITICAL: Always pass adcump=false so the servo stays powered.
        return runCatching { MotorApi.get().readAbsoluteAngle(motorId, false) }.getOrDefault(-1)
    }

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

    private fun isBatteryPlugged(): Boolean = readBatteryState().first

    private fun readBatteryState(): Pair<Boolean, Int> {
        val intent = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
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
        runCatching {
            ExpressApi.get().doExpress(name, 1, ResourcePolicy.Exclusive)
        }
    }

    private fun sleepSafe(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // Preserve thread interruption state cleanly without forcing running=false for wave threads.
        }
    }
}
