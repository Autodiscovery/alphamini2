package com.ubtrobot.mini.sdkdemo

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Bundle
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
import com.ubtrobot.mini.voice.VoiceListener
import com.ubtrobot.mini.voice.VoicePool
import com.ubtrobot.motor.MotorApi
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Headless-operable verification demo for UBTECH Alpha Mini 2 voice I/O and bounded upper-body
 * movement. Intended to be launched via `adb shell am start` (see `run_voice_movement_demo.sh`).
 */
class VoiceMovementDemoActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "AlphaMiniDemo"
        private const val DEFAULT_TTS_TEXT =
            "Hello, I am Ao. Voice and movement verification test."
        private const val DEFAULT_LOCAL_AUDIO = "/odm/wk_res/localTts/bootspeak_001.mp3"
        private const val DEFAULT_ACTION = "011"

        private const val SERVO_R_SHOULDER = 1
        private const val SERVO_R_ARM = 2
        private const val SERVO_HEAD = 11
        private const val SERVO_NECK = 13

        // Safe angular speed ceiling <= 25 deg/s (~0.44 rad/s <= 0.50 rad/s).
        private const val MAX_DEG_PER_SEC = 25.0
        private const val MIN_MOVE_DURATION_MS = 800
        private const val MAX_MOVE_DURATION_MS = 4000
    }

    @Volatile
    private var cancelled = false
    private var workerThread: Thread? = null
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        statusView = TextView(this).apply {
            textSize = 14f
            setPadding(24, 24, 24, 24)
            text = "Ao Voice & Movement Demo starting...\n"
        }
        val scroll = ScrollView(this).apply { addView(statusView) }
        setContentView(scroll)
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
        val mode = launchIntent?.getStringExtra("mode")?.lowercase() ?: "all"
        if (mode == "stop") {
            cancelled = true
            workerThread?.interrupt()
            Thread {
                runCatching { ActionApi.get().stopAction() }
                runCatching { VoicePool.get().stopTTs(ResourcePolicy.Exclusive, null) }
                runCatching { LightApi.getInstance().mouthOff() }
                setChestLed(25, 25, 25)
                logLine("=== DEMO STOPPED ===")
            }.start()
            return
        }

        // Stop any prior run before starting a new sequence.
        cancelled = true
        workerThread?.join(1500)
        cancelled = false

        val ttsText = launchIntent?.getStringExtra("text") ?: DEFAULT_TTS_TEXT
        val localAudio = launchIntent?.getStringExtra("local_file") ?: DEFAULT_LOCAL_AUDIO
        val presetAction = launchIntent?.getStringExtra("action") ?: DEFAULT_ACTION

        workerThread = Thread {
            runDemoSequence(mode, ttsText, localAudio, presetAction)
        }.apply {
            name = "AlphaMiniDemoWorker"
            start()
        }
    }

    private fun runDemoSequence(
        mode: String,
        ttsText: String,
        localAudioPath: String,
        presetAction: String
    ) {
        logLine("=== DEMO START (mode=$mode) ===")
        // Allow Master/WkSdk binder connections to settle on cold start.
        try {
            Thread.sleep(800)
        } catch (_: InterruptedException) {
            logLine("=== DEMO COMPLETE ===")
            return
        }

        setChestLed(0, 80, 0)
        runCatching {
            ExpressApi.get().doExpress("emo_007", 1, ResourcePolicy.Exclusive)
        }.onFailure {
            logLine("[WARN] ExpressApi.doExpress failed: ${it.message}")
        }

        var voiceTtsStatus = "SKIPPED"
        var voiceLocalStatus = "SKIPPED"
        var micStatus = "SKIPPED"
        var servoStatus = "SKIPPED"
        var actionStatus = "SKIPPED"

        if (!cancelled && (mode == "all" || mode == "voice")) {
            val (ttsRes, localRes) = runVoiceOutputTest(ttsText, localAudioPath)
            voiceTtsStatus = ttsRes
            voiceLocalStatus = localRes
        }

        if (!cancelled && (mode == "all" || mode == "mic")) {
            micStatus = runMicTest()
        }

        if (!cancelled && (mode == "all" || mode == "move")) {
            val (sRes, aRes) = runMovementTest(presetAction)
            servoStatus = sRes
            actionStatus = aRes
        }

        setChestLed(25, 25, 25)
        logLine("=== DEMO SUMMARY ===")
        logLine("voiceTts=$voiceTtsStatus")
        logLine("voiceLocal=$voiceLocalStatus")
        logLine("mic=$micStatus")
        logLine("servos=$servoStatus")
        logLine("presetAction=$actionStatus")
        logLine("=== DEMO COMPLETE ===")
    }

    private fun setChestLed(r: Int, g: Int, b: Int) {
        runCatching {
            val leds = listOf(0, 1, 2, 3, 4, 5, 6, 7)
            LightApi.getInstance().normalEffect(leds, ColorUtil.rgbColor(r, g, b), 0, false)
        }.onFailure {
            logLine("[WARN] LightApi.normalEffect failed: ${it.message}")
        }
    }

    private fun runVoiceOutputTest(ttsText: String, localAudioPath: String): Pair<String, String> {
        logLine("--- Voice Output Test ---")
        runCatching { LightApi.getInstance().mouthOn(180) }
        try {
            val ttsResult = playVoiceTts(ttsText)
            if (cancelled) return ttsResult to "CANCELLED"

            val localResult = playLocalVoiceFile(localAudioPath)
            val finalLocal = if (!localResult.startsWith("PASS") && !ttsResult.startsWith("PASS")) {
                playMediaPlayerFallback(localAudioPath)
            } else {
                localResult
            }
            return ttsResult to finalLocal
        } finally {
            runCatching { LightApi.getInstance().mouthOff() }
        }
    }

    private fun playVoiceTts(text: String): String {
        val latch = CountDownLatch(1)
        var status = "WARN:timeout"
        try {
            VoicePool.get().playTTs(text, ResourcePolicy.Exclusive, object : VoiceListener {
                override fun onCompleted() {
                    status = "PASS"
                    latch.countDown()
                }

                override fun onError(code: Int, message: String?) {
                    status = "WARN:code=$code msg=$message"
                    latch.countDown()
                }
            })
            latch.await(8, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            status = "WARN:${t.javaClass.simpleName}:${t.message}"
        }
        logLine("[VOICE-TTS] $status (text='$text')")
        return status
    }

    private fun playLocalVoiceFile(path: String): String {
        val file = File(path)
        if (!file.exists()) {
            val msg = "WARN:missing_file:$path"
            logLine("[VOICE-LOCAL] $msg")
            return msg
        }
        val latch = CountDownLatch(1)
        var status = "WARN:timeout"
        try {
            VoicePool.get().playLocalTTs(file, ResourcePolicy.Exclusive, object : VoiceListener {
                override fun onCompleted() {
                    status = "PASS"
                    latch.countDown()
                }

                override fun onError(code: Int, message: String?) {
                    status = "WARN:code=$code msg=$message"
                    latch.countDown()
                }
            })
            latch.await(10, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            status = "WARN:${t.javaClass.simpleName}:${t.message}"
        }
        logLine("[VOICE-LOCAL] $status (file=$path)")
        return status
    }

    private fun playMediaPlayerFallback(path: String): String {
        val file = File(path)
        if (!file.exists()) return "FAIL:missing_file:$path"
        val latch = CountDownLatch(1)
        var status = "FAIL:timeout"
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
                    status = "PASS_MEDIA_PLAYER"
                    latch.countDown()
                }
                setOnErrorListener { _, what, extra ->
                    status = "FAIL:media_player what=$what extra=$extra"
                    latch.countDown()
                    true
                }
                prepare()
                start()
            }
            latch.await(10, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            status = "FAIL:${t.javaClass.simpleName}:${t.message}"
        } finally {
            runCatching { player?.release() }
        }
        logLine("[VOICE-FALLBACK] $status (file=$path)")
        return status
    }

    private fun runMicTest(): String {
        logLine("--- Microphone Capture Test ---")
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            logLine("[MIC] FAIL:RECORD_AUDIO permission not granted")
            return "FAIL:no_permission"
        }

        val sampleRate = 16000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        if (minBuf <= 0) {
            logLine("[MIC] FAIL:invalid_min_buffer=$minBuf")
            return "FAIL:invalid_min_buffer"
        }
        val bufBytes = maxOf(minBuf, 6400)
        val buffer = ShortArray(bufBytes / 2)

        var recorder: AudioRecord? = null
        try {
            recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                audioFormat,
                bufBytes
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                logLine("[MIC] FAIL:AudioRecord not initialized")
                return "FAIL:not_initialized"
            }
            recorder.startRecording()

            var totalSamples = 0L
            var sumSquares = 0.0
            var peak = 0
            val deadline = System.currentTimeMillis() + 2000L
            while (!cancelled && System.currentTimeMillis() < deadline) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    totalSamples += read
                    for (i in 0 until read) {
                        val s = buffer[i].toInt()
                        val absVal = abs(s)
                        if (absVal > peak) peak = absVal
                        sumSquares += s.toDouble() * s.toDouble()
                    }
                } else if (read < 0) {
                    logLine("[MIC] WARN:read returned $read")
                    break
                }
            }

            val totalBytes = totalSamples * 2L
            val rms = if (totalSamples > 0) sqrt(sumSquares / totalSamples) else 0.0
            val rmsDbfs = if (rms > 0.0) 20.0 * log10(rms / 32768.0) else -120.0
            val passed = totalBytes > 0 && peak > 0
            val summary = "${if (passed) "PASS" else "FAIL"}:bytes=$totalBytes,peak=$peak,rms_dbfs=${"%.1f".format(rmsDbfs)}"
            logLine("[MIC] $summary")
            return summary
        } catch (t: Throwable) {
            val err = "FAIL:${t.javaClass.simpleName}:${t.message}"
            logLine("[MIC] $err")
            return err
        } finally {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
        }
    }

    private fun readAngleSafe(motorId: Int): Int {
        // CRITICAL: Always pass adcump=false so the servo stays powered.
        return runCatching { MotorApi.get().readAbsoluteAngle(motorId, false) }
            .onFailure { logLine("[MOTOR] readAbsoluteAngle($motorId, false) failed: ${it.message}") }
            .getOrDefault(-1)
    }

    private fun runMovementTest(presetAction: String): Pair<String, String> {
        logLine("--- Movement Test (Bounded Upper-Body) ---")
        val motorApi = MotorApi.get()
        val motorCount = runCatching { motorApi.motorSum }.getOrDefault(-1)
        val powerOn = runCatching { motorApi.isPowerOn }.getOrDefault(false)
        logLine("[MOTOR] motorSum=$motorCount isPowerOn=$powerOn")

        if (!powerOn) {
            runCatching { motorApi.powerOn() }
            Thread.sleep(300)
            logLine("[MOTOR] after powerOn() isPowerOn=${runCatching { motorApi.isPowerOn }.getOrDefault(false)}")
        }

        val startNeck = readAngleSafe(SERVO_NECK)
        val startRShoulder = readAngleSafe(SERVO_R_SHOULDER)
        val startRArm = readAngleSafe(SERVO_R_ARM)
        val startHead = readAngleSafe(SERVO_HEAD)
        logLine(
            "[MOTOR] initial angles: neck(13)=$startNeck, rShoulder(1)=$startRShoulder, " +
                "rArm(2)=$startRArm, head(11)=$startHead"
        )

        var servoResult = "PASS"
        var actionResult = "SKIPPED"
        var curNeck = startNeck
        var curRShoulder = startRShoulder
        var curRArm = startRArm

        try {
            if (startNeck in 1..239) {
                val targetRight = (startNeck + 20).coerceIn(95, 145)
                val targetLeft = (startNeck - 20).coerceIn(95, 145)
                curNeck = safeMoveServo(SERVO_NECK, curNeck, targetRight, 95, 145)
                if (!cancelled) curNeck = safeMoveServo(SERVO_NECK, curNeck, targetLeft, 95, 145)
                if (!cancelled) curNeck = safeMoveServo(SERVO_NECK, curNeck, startNeck, 95, 145)
            } else {
                servoResult = "WARN:invalid_start_neck_$startNeck"
            }

            if (!cancelled && startRShoulder in 1..239 && startRArm in 1..239) {
                val raisedShoulder = if (startRShoulder >= 105) {
                    (startRShoulder - 25).coerceIn(80, 160)
                } else {
                    (startRShoulder + 25).coerceIn(80, 160)
                }
                curRShoulder = safeMoveServo(SERVO_R_SHOULDER, curRShoulder, raisedShoulder, 80, 160)

                val waveUp = (startRArm + 15).coerceIn(95, 145)
                val waveDown = (startRArm - 15).coerceIn(95, 145)
                if (!cancelled) curRArm = safeMoveServo(SERVO_R_ARM, curRArm, waveUp, 95, 145)
                if (!cancelled) curRArm = safeMoveServo(SERVO_R_ARM, curRArm, waveDown, 95, 145)
                if (!cancelled) curRArm = safeMoveServo(SERVO_R_ARM, curRArm, waveUp, 95, 145)
                if (!cancelled) curRArm = safeMoveServo(SERVO_R_ARM, curRArm, startRArm, 95, 145)
                if (!cancelled) curRShoulder = safeMoveServo(SERVO_R_SHOULDER, curRShoulder, startRShoulder, 80, 160)
            } else if (servoResult == "PASS") {
                servoResult = "WARN:invalid_start_arm_${startRShoulder}_$startRArm"
            }
        } catch (t: Throwable) {
            servoResult = "FAIL:${t.javaClass.simpleName}:${t.message}"
            logLine("[MOTOR] $servoResult")
        } finally {
            // Guard-proof homing: smoothly return moved upper-body servos to exact starting angles.
            if (startRArm in 1..239 && curRArm != startRArm) {
                safeMoveServo(SERVO_R_ARM, curRArm, startRArm, 70, 170)
            }
            if (startRShoulder in 1..239 && curRShoulder != startRShoulder) {
                safeMoveServo(SERVO_R_SHOULDER, curRShoulder, startRShoulder, 0, 240)
            }
            if (startNeck in 1..239 && curNeck != startNeck) {
                safeMoveServo(SERVO_NECK, curNeck, startNeck, 70, 170)
            }
            val endNeck = readAngleSafe(SERVO_NECK)
            val endRShoulder = readAngleSafe(SERVO_R_SHOULDER)
            val endRArm = readAngleSafe(SERVO_R_ARM)
            logLine("[MOTOR] final angles: neck(13)=$endNeck, rShoulder(1)=$endRShoulder, rArm(2)=$endRArm")
        }

        if (!cancelled) {
            actionResult = runSafePresetAction(presetAction)
        }
        return servoResult to actionResult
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
            MIN_MOVE_DURATION_MS,
            ceil(delta / MAX_DEG_PER_SEC * 1000.0).toInt()
        ).coerceAtMost(MAX_MOVE_DURATION_MS)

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
        Thread.sleep(250)
        val actual = readAngleSafe(motorId)
        logLine("[MOTOR] id=$motorId $fromDeg->$target (${durationMs}ms) status=$moveStatus readback=$actual")
        return if (actual in 1..239) actual else target
    }

    private fun runSafePresetAction(actionName: String): String {
        val actionApi = ActionApi.get()
        val isUnsafe = runCatching { actionApi.unsafeAction(actionName) }.getOrDefault(true)
        if (isUnsafe) {
            val msg = "SKIPPED:unsafe_action:$actionName"
            logLine("[ACTION] $msg")
            return msg
        }

        val latch = CountDownLatch(1)
        var status = "WARN:timeout"
        actionApi.playAction(actionName, ResourcePolicy.Exclusive, object : ResponseListener<Void> {
            override fun onResponseSuccess(result: Void?) {
                status = "PASS"
                latch.countDown()
            }

            override fun onFailure(code: Int, msg: String) {
                status = "FAIL:code=$code msg=$msg"
                latch.countDown()
            }
        })
        latch.await(10, TimeUnit.SECONDS)
        logLine("[ACTION] action=$actionName status=$status")
        return status
    }
}
