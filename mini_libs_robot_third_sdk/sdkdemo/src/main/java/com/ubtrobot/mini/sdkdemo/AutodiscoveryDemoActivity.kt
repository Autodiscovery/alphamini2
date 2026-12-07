package com.ubtrobot.mini.sdkdemo

import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.ubtrobot.action.ActionApi
import com.ubtrobot.commons.ResponseListener
import com.ubtrobot.express.ExpressApi
import com.ubtrobot.led.ColorUtil
import com.ubtrobot.led.LightApi
import com.ubtrobot.master.component.ResourcePolicy
import com.ubtrobot.mini.voice.VoiceListener
import com.ubtrobot.mini.voice.VoicePool
import com.ubtrobot.motor.MotorApi
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Autodiscovery & ESA TMNT Project introduction and Q&A demo for Alpha Mini 2.
 *
 * Launch via ADB:
 *   am start -W -n com.ubtrobot.mini.sdkdemo/.AutodiscoveryDemoActivity --es mode intro
 *   am start -W -n com.ubtrobot.mini.sdkdemo/.AutodiscoveryDemoActivity --es mode ask --es question "What is the ESA project?"
 */
class AutodiscoveryDemoActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "AutodiscoveryDemo"

        private const val SERVO_R_SHOULDER = 1
        private const val SERVO_R_ARM = 2
        private const val SERVO_NECK = 13

        // Strict speed cap: <= 25 deg/s (~0.44 rad/s <= 0.50 rad/s).
        private const val MAX_DEG_PER_SEC = 25.0
        private const val MIN_MOVE_MS = 800
        private const val MAX_MOVE_MS = 4000
    }

    @Volatile
    private var cancelled = false
    private var workerThread: Thread? = null
    private lateinit var statusView: TextView
    private lateinit var kb: AutodiscoveryKnowledgeBase

    private data class ServoPose(val neck: Int, val rShoulder: Int, val rArm: Int)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kb = AutodiscoveryKnowledgeBase(this)
        statusView = TextView(this).apply {
            textSize = 14f
            setPadding(24, 24, 24, 24)
            text = "Autodiscovery & ESA Demo ready...\n"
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
        cancelled = true
        workerThread?.interrupt()
        super.onDestroy()
    }

    private fun logLine(msg: String) {
        Log.i(TAG, msg)
        runOnUiThread {
            if (::statusView.isInitialized) {
                statusView.append(msg + "\n")
            }
        }
    }

    private fun handleIntent(launchIntent: Intent?) {
        val mode = launchIntent?.getStringExtra("mode")?.lowercase() ?: "intro"
        if (mode == "stop") {
            cancelled = true
            workerThread?.interrupt()
            Thread {
                runCatching { ActionApi.get().stopAction() }
                runCatching { VoicePool.get().stopTTs(ResourcePolicy.Exclusive, null) }
                runCatching { LightApi.getInstance().mouthOff() }
                setChestLed(25, 25, 25)
                logLine("=== AUTODISCOVERY DEMO STOPPED ===")
            }.start()
            return
        }

        cancelled = true
        workerThread?.join(1500)
        cancelled = false

        val question = launchIntent?.getStringExtra("question") ?: ""
        workerThread = Thread {
            when (mode) {
                "list" -> runListMode()
                "ask" -> runAskMode(question)
                else -> runIntroMode()
            }
        }.apply {
            name = "AutodiscoveryDemoWorker"
            start()
        }
    }

    private fun runListMode() {
        logLine("=== KB ENTRIES ===")
        for (entry in kb.listEntries()) {
            logLine("${entry.id} | ${entry.title}")
        }
        logLine("=== AUTODISCOVERY DEMO COMPLETE ===")
    }

    private fun runIntroMode() {
        logLine("=== AUTODISCOVERY INTRO START ===")
        sleepSafe(800)
        if (cancelled) return

        val startPose = readStartPose()
        var curPose = startPose
        var allPass = true

        try {
            // Act 1: Welcome & Wave
            val greeting = kb.getById("intro_greeting")
            if (greeting != null && !cancelled) {
                setChestLed(0, 100, 80)
                setExpression(greeting.expression)
                val (spoken, updated) = speakWithGesture(greeting, curPose)
                curPose = updated
                if (!spoken) allPass = false
            }

            // Act 2: About Autodiscovery
            val about = kb.getById("intro_autodiscovery")
            if (about != null && !cancelled) {
                setChestLed(0, 110, 20)
                setExpression(about.expression)
                val (spoken, updated) = speakWithGesture(about, curPose)
                curPose = updated
                if (!spoken) allPass = false
            }

            // Act 3: ESA Harwell AI Hub & TMNT Project
            val esa = kb.getById("intro_esa")
            if (esa != null && !cancelled) {
                setChestLed(0, 40, 140)
                setExpression(esa.expression)
                val (spoken, updated) = speakWithGesture(esa, curPose)
                curPose = updated
                if (!spoken) allPass = false
            }

            // Act 4: Closing invitation
            val closing = kb.getById("intro_closing")
            if (closing != null && !cancelled) {
                setChestLed(40, 90, 90)
                setExpression(closing.expression)
                val (spoken, updated) = speakWithGesture(closing, curPose)
                curPose = updated
                if (!spoken) allPass = false
            }
        } finally {
            restorePose(curPose, startPose)
            setChestLed(25, 25, 25)
        }

        logLine("introStatus=${if (allPass) "PASS" else "WARN"}")
        logLine("=== AUTODISCOVERY DEMO COMPLETE ===")
    }

    private fun runAskMode(question: String) {
        logLine("=== AUTODISCOVERY ASK START ===")
        logLine("question='$question'")
        sleepSafe(800)
        if (cancelled) return

        val match = kb.answer(question)
        logLine("matched=${match.entry.id} score=${match.score} title='${match.entry.title}'")
        logLine("answer='${match.entry.answer}'")

        val startPose = readStartPose()
        var curPose = startPose
        var spoken = false
        try {
            setChestLed(0, 80, 120)
            setExpression(match.entry.expression)
            val result = speakWithGesture(match.entry, curPose)
            spoken = result.first
            curPose = result.second
        } finally {
            restorePose(curPose, startPose)
            setChestLed(25, 25, 25)
        }

        logLine("askStatus=${if (spoken) "PASS" else "FAIL"}")
        logLine("=== AUTODISCOVERY DEMO COMPLETE ===")
    }

    private fun speakWithGesture(entry: KbEntry, pose: ServoPose): Pair<Boolean, ServoPose> {
        logLine("[SPEAK] id=${entry.id} gesture=${entry.gesture}")
        var updatedPose = pose
        var gestureThread: Thread? = null

        gestureThread = Thread {
            updatedPose = performGesture(entry.gesture, pose)
        }.apply { start() }

        val spokenOk = playKbAudio(entry)
        gestureThread.join(12000)
        return spokenOk to updatedPose
    }

    private fun performGesture(gesture: String, pose: ServoPose): ServoPose {
        var neck = pose.neck
        var rShoulder = pose.rShoulder
        var rArm = pose.rArm

        when (gesture) {
            "wave" -> {
                if (rShoulder in 1..239 && rArm in 1..239 && !cancelled) {
                    val raised = if (rShoulder >= 105) {
                        (rShoulder - 25).coerceIn(80, 160)
                    } else {
                        (rShoulder + 25).coerceIn(80, 160)
                    }
                    rShoulder = safeMoveServo(SERVO_R_SHOULDER, rShoulder, raised, 80, 160)
                    val up = (rArm + 15).coerceIn(95, 145)
                    val down = (rArm - 15).coerceIn(95, 145)
                    if (!cancelled) rArm = safeMoveServo(SERVO_R_ARM, rArm, up, 95, 145)
                    if (!cancelled) rArm = safeMoveServo(SERVO_R_ARM, rArm, down, 95, 145)
                    if (!cancelled) rArm = safeMoveServo(SERVO_R_ARM, rArm, pose.rArm, 95, 145)
                    if (!cancelled) rShoulder = safeMoveServo(SERVO_R_SHOULDER, rShoulder, pose.rShoulder, 80, 160)
                }
            }
            "scan" -> {
                if (neck in 1..239 && !cancelled) {
                    val right = (neck + 20).coerceIn(95, 145)
                    val left = (neck - 20).coerceIn(95, 145)
                    neck = safeMoveServo(SERVO_NECK, neck, right, 95, 145)
                    if (!cancelled) neck = safeMoveServo(SERVO_NECK, neck, left, 95, 145)
                    if (!cancelled) neck = safeMoveServo(SERVO_NECK, neck, pose.neck, 95, 145)
                }
            }
            "nod" -> {
                if (!cancelled) {
                    val isUnsafe = runCatching { ActionApi.get().unsafeAction("011") }.getOrDefault(true)
                    if (!isUnsafe) {
                        val latch = CountDownLatch(1)
                        var status = "timeout"
                        ActionApi.get().playAction("011", ResourcePolicy.Exclusive, object : ResponseListener<Void> {
                            override fun onResponseSuccess(result: Void?) {
                                status = "ok"
                                latch.countDown()
                            }

                            override fun onFailure(code: Int, msg: String) {
                                status = "err:$code:$msg"
                                latch.countDown()
                            }
                        })
                        latch.await(8, TimeUnit.SECONDS)
                        logLine("[ACTION] nod(011) status=$status")
                    }
                }
            }
        }
        return ServoPose(neck, rShoulder, rArm)
    }

    private fun playKbAudio(entry: KbEntry): Boolean {
        val file = kb.extractAudioFile(entry)
        runCatching { LightApi.getInstance().mouthOn(180) }
        try {
            if (playViaVoicePool(file)) {
                logLine("[AUDIO] VoicePool PASS (${entry.audioFile})")
                return true
            }
            if (cancelled) return false
            if (playViaMediaPlayer(file)) {
                logLine("[AUDIO] MediaPlayer PASS (${entry.audioFile})")
                return true
            }
            logLine("[AUDIO] FAIL (${entry.audioFile})")
            return false
        } finally {
            runCatching { LightApi.getInstance().mouthOff() }
        }
    }

    private fun playViaVoicePool(file: File): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        try {
            VoicePool.get().playLocalTTs(file, ResourcePolicy.Exclusive, object : VoiceListener {
                override fun onCompleted() {
                    ok = true
                    latch.countDown()
                }

                override fun onError(code: Int, message: String?) {
                    logLine("[AUDIO] VoicePool err code=$code msg=$message")
                    latch.countDown()
                }
            })
            latch.await(25, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            logLine("[AUDIO] VoicePool exception: ${t.message}")
        }
        return ok
    }

    private fun playViaMediaPlayer(file: File): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        var player: MediaPlayer? = null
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
                setOnErrorListener { _, what, extra ->
                    logLine("[AUDIO] MediaPlayer err what=$what extra=$extra")
                    latch.countDown()
                    true
                }
                prepare()
                start()
            }
            latch.await(25, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            logLine("[AUDIO] MediaPlayer exception: ${t.message}")
        } finally {
            runCatching { player?.release() }
        }
        return ok
    }

    private fun readStartPose(): ServoPose {
        val motorApi = MotorApi.get()
        if (!runCatching { motorApi.isPowerOn }.getOrDefault(false)) {
            runCatching { motorApi.powerOn() }
            sleepSafe(300)
        }
        val neck = readAngleSafe(SERVO_NECK)
        val rShoulder = readAngleSafe(SERVO_R_SHOULDER)
        val rArm = readAngleSafe(SERVO_R_ARM)
        logLine("[MOTOR] startPose: neck(13)=$neck rShoulder(1)=$rShoulder rArm(2)=$rArm")
        return ServoPose(neck, rShoulder, rArm)
    }

    private fun restorePose(cur: ServoPose, start: ServoPose) {
        if (start.rArm in 1..239 && cur.rArm != start.rArm) {
            safeMoveServo(SERVO_R_ARM, cur.rArm, start.rArm, 70, 170)
        }
        if (start.rShoulder in 1..239 && cur.rShoulder != start.rShoulder) {
            safeMoveServo(SERVO_R_SHOULDER, cur.rShoulder, start.rShoulder, 0, 240)
        }
        if (start.neck in 1..239 && cur.neck != start.neck) {
            safeMoveServo(SERVO_NECK, cur.neck, start.neck, 70, 170)
        }
        logLine(
            "[MOTOR] endPose: neck(13)=${readAngleSafe(SERVO_NECK)} " +
                "rShoulder(1)=${readAngleSafe(SERVO_R_SHOULDER)} " +
                "rArm(2)=${readAngleSafe(SERVO_R_ARM)}"
        )
    }

    private fun readAngleSafe(motorId: Int): Int {
        // CRITICAL: Always pass adcump=false so the servo stays powered.
        return runCatching { MotorApi.get().readAbsoluteAngle(motorId, false) }.getOrDefault(-1)
    }

    private fun safeMoveServo(
        motorId: Int,
        fromDeg: Int,
        toDeg: Int,
        minAllowed: Int,
        maxAllowed: Int
    ): Int {
        val target = toDeg.coerceIn(minAllowed, maxAllowed)
        val delta = abs(target - fromDeg)
        if (delta == 0) return target
        val durationMs = maxOf(
            MIN_MOVE_MS,
            ceil(delta / MAX_DEG_PER_SEC * 1000.0).toInt()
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
        latch.await((durationMs + 2500).toLong(), TimeUnit.MILLISECONDS)
        sleepSafe(200)
        val actual = readAngleSafe(motorId)
        logLine("[MOTOR] id=$motorId $fromDeg->$target (${durationMs}ms) status=$moveStatus readback=$actual")
        return if (actual in 1..239) actual else target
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
            cancelled = true
        }
    }
}
