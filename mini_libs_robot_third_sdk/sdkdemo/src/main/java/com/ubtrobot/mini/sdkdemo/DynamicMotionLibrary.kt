package com.ubtrobot.mini.sdkdemo

import com.ubtrobot.commons.ResponseListener
import com.ubtrobot.express.ExpressApi
import com.ubtrobot.led.ColorUtil
import com.ubtrobot.led.LightApi
import com.ubtrobot.master.component.ResourcePolicy
import com.ubtrobot.masterevent.protos.RobotGestures
import com.ubtrobot.motion.protos.Motion
import com.ubtrobot.motor.MotorApi
import com.ubtrobot.motor.RunMode
import ubtechinc.com.standupsdk.StandUpApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Choreographed dynamic motions and live upper-body pose controller for Ao.
 *
 * All leg movements enforce strict standing posture gating (`StandUpApi.robotGesture` +
 * legs 5..10 within 105..135), synchronized `RunMode.CURVE` multi-servo trajectories,
 * two-stage chunking for shoulder swings > 60 deg, and guaranteed return to baseline.
 */
class DynamicMotionLibrary(
    private val logger: (String) -> Unit
) {

    companion object {
        const val SERVO_R_SHOULDER = 1
        const val SERVO_R_ARM = 2
        const val SERVO_L_SHOULDER = 3
        const val SERVO_L_ARM = 4
        const val SERVO_R_THIGH = 5
        const val SERVO_R_KNEE = 6
        const val SERVO_R_FOOT = 7
        const val SERVO_L_THIGH = 8
        const val SERVO_L_KNEE = 9
        const val SERVO_L_FOOT = 10
        const val SERVO_HEAD = 11
        const val SERVO_NECK = 13
        const val SERVO_WAIST = 14

        private val ALL_MONITORED_IDS = intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 14)

        private val NON_STANDING_GESTURES = setOf(
            RobotGestures.GestureType.SQUATDOWN,
            RobotGestures.GestureType.SITDOWN,
            RobotGestures.GestureType.KNEELING,
            RobotGestures.GestureType.LYING,
            RobotGestures.GestureType.LYINGDOWN,
            RobotGestures.GestureType.SPLITS_LEFT,
            RobotGestures.GestureType.SPLITS_RIGHT,
            RobotGestures.GestureType.SPLITS_LEFT_1,
            RobotGestures.GestureType.SPLITS_RIGHT_2,
            RobotGestures.GestureType.BEND
        )
    }

    private data class SnapshotPose(
        val angles: Map<Int, Int>,
        val gesture: RobotGestures.GestureType?,
        val legsEligible: Boolean
    )

    fun playMotion(motionId: String, shouldContinue: () -> Boolean = { true }) {
        val snap = captureSnapshot()
        logger(
            "[MOTION] start id=$motionId gesture=${snap.gesture?.name ?: "UNKNOWN"} " +
                "legsEligible=${snap.legsEligible} baseline=${formatPose(snap.angles)}"
        )

        try {
            when (motionId) {
                "friendly_bow" -> runFriendlyBow(snap, shouldContinue)
                "tai_chi_flow" -> runTaiChiFlow(snap, shouldContinue)
                "celebration_cheer" -> runCelebrationCheer(snap, shouldContinue)
                "happy_groove" -> runHappyGroove(snap, shouldContinue)
                "curious_explorer" -> runCuriousExplorer(snap, shouldContinue)
                "double_wave" -> runDoubleWave(snap, shouldContinue)
                "stretch_refresh" -> runStretchRefresh(snap, shouldContinue)
                "martial_salute" -> runMartialSalute(snap, shouldContinue)
                else -> {
                    logger("[MOTION] unknown motionId=$motionId")
                }
            }
        } finally {
            Thread.interrupted()
            restoreBaseline(snap)
            setChestLed(25, 25, 25)
            runCatching { LightApi.getInstance().mouthOff() }
            setExpression("001_face")
            val endAngles = ALL_MONITORED_IDS.associateWith { readAngleSafe(it) }
            logger("[MOTION] restored baseline -> ${formatPose(endAngles)}")
        }
    }

    fun applyUpperPose(
        reset: Boolean,
        neck: Int?,
        head: Int?,
        waist: Int?,
        rShoulder: Int?,
        rArm: Int?,
        lShoulder: Int?,
        lArm: Int?,
        durationMs: Int = 1400,
        expression: String? = null,
        ledRgb: Triple<Int, Int, Int>? = null
    ) {
        ensurePowerOn()
        val dur = durationMs.coerceIn(700, 4000)

        if (!expression.isNullOrBlank()) {
            setExpression(expression)
        }
        if (ledRgb != null) {
            setChestLed(ledRgb.first, ledRgb.second, ledRgb.third)
        }

        val desired: Map<Int, Int> = if (reset) {
            mapOf(
                SERVO_R_SHOULDER to 150,
                SERVO_R_ARM to 120,
                SERVO_L_SHOULDER to 90,
                SERVO_L_ARM to 120,
                SERVO_WAIST to 120,
                SERVO_HEAD to 120,
                SERVO_NECK to 120
            )
        } else {
            buildMap {
                neck?.let { put(SERVO_NECK, it.coerceIn(75, 165)) }
                head?.let { put(SERVO_HEAD, it.coerceIn(112, 128)) }
                waist?.let { put(SERVO_WAIST, it.coerceIn(85, 155)) }
                rShoulder?.let { put(SERVO_R_SHOULDER, it.coerceIn(30, 210)) }
                rArm?.let { put(SERVO_R_ARM, it.coerceIn(75, 165)) }
                lShoulder?.let { put(SERVO_L_SHOULDER, it.coerceIn(30, 210)) }
                lArm?.let { put(SERVO_L_ARM, it.coerceIn(75, 165)) }
            }
        }

        if (desired.isEmpty()) {
            logger("[POSE] updated expression/LED only")
            return
        }

        val current = desired.keys.associateWith { readAngleSafe(it) }.filterValues { it in 1..239 }
        val maxTravel = desired.entries.maxOfOrNull { (id, tgt) ->
            abs(tgt - (current[id] ?: tgt))
        } ?: 0

        if (maxTravel > 60) {
            val mid = desired.mapValues { (id, tgt) ->
                val cur = current[id] ?: tgt
                (cur + tgt) / 2
            }
            val s1 = sendTargets(mid, current, dur)
            val s2 = sendTargets(desired, current, dur)
            logger("[POSE] 2-stage apply targets=$desired status=$s1/$s2")
        } else {
            val st = sendTargets(desired, current, dur)
            logger("[POSE] apply targets=$desired status=$st")
        }
    }

    // ---- 8 Dynamic Choreographies ----

    private fun runFriendlyBow(snap: SnapshotPose, shouldContinue: () -> Boolean) {
        setChestLed(0, 140, 80)
        setExpression("emo_007")
        runCatching { LightApi.getInstance().mouthOn(170) }

        val openTargets = mapOf(
            SERVO_R_SHOULDER to 170, SERVO_R_ARM to 145,
            SERVO_L_SHOULDER to 70, SERVO_L_ARM to 95,
            SERVO_NECK to 120, SERVO_HEAD to 122
        )
        moveSync(snap, openTargets, 1400, "bow_open", shouldContinue)

        val bowTargets = mutableMapOf(
            SERVO_R_SHOULDER to 132, SERVO_R_ARM to 105,
            SERVO_L_SHOULDER to 108, SERVO_L_ARM to 135,
            SERVO_HEAD to 128, SERVO_WAIST to 120
        )
        if (snap.legsEligible) {
            bowTargets[SERVO_R_THIGH] = 117
            bowTargets[SERVO_R_KNEE] = 114
            bowTargets[SERVO_R_FOOT] = 123
            bowTargets[SERVO_L_THIGH] = 123
            bowTargets[SERVO_L_KNEE] = 126
            bowTargets[SERVO_L_FOOT] = 117
        }
        moveSync(snap, bowTargets, 1800, "bow_dip", shouldContinue)
        sleepHold(700, shouldContinue)

        setChestLed(40, 160, 120)
        moveSync(snap, snap.angles, 1800, "bow_rise", shouldContinue)
    }

    private fun runTaiChiFlow(snap: SnapshotPose, shouldContinue: () -> Boolean) {
        setChestLed(0, 145, 175)
        setExpression("001blink")

        val leftFlow = mutableMapOf(
            SERVO_R_SHOULDER to 105, SERVO_R_ARM to 98,
            SERVO_L_SHOULDER to 58, SERVO_L_ARM to 148,
            SERVO_WAIST to 135, SERVO_NECK to 136, SERVO_HEAD to 118
        )
        if (snap.legsEligible) {
            leftFlow[SERVO_R_THIGH] = 118
            leftFlow[SERVO_R_KNEE] = 115
            leftFlow[SERVO_R_FOOT] = 115
            leftFlow[SERVO_L_THIGH] = 118
            leftFlow[SERVO_L_KNEE] = 125
            leftFlow[SERVO_L_FOOT] = 125
        }
        moveSync(snap, leftFlow, 2400, "tai_chi_left", shouldContinue)
        sleepHold(350, shouldContinue)

        val centerPass = mutableMapOf(
            SERVO_R_SHOULDER to 135, SERVO_R_ARM to 120,
            SERVO_L_SHOULDER to 105, SERVO_L_ARM to 120,
            SERVO_WAIST to 120, SERVO_NECK to 120, SERVO_HEAD to 120
        )
        if (snap.legsEligible) {
            centerPass[SERVO_R_THIGH] = 120
            centerPass[SERVO_R_KNEE] = 117
            centerPass[SERVO_R_FOOT] = 120
            centerPass[SERVO_L_THIGH] = 120
            centerPass[SERVO_L_KNEE] = 123
            centerPass[SERVO_L_FOOT] = 120
        }
        moveSync(snap, centerPass, 1800, "tai_chi_center", shouldContinue)

        val rightFlow = mutableMapOf(
            SERVO_R_SHOULDER to 182, SERVO_R_ARM to 92,
            SERVO_L_SHOULDER to 135, SERVO_L_ARM to 142,
            SERVO_WAIST to 105, SERVO_NECK to 104, SERVO_HEAD to 118
        )
        if (snap.legsEligible) {
            rightFlow[SERVO_R_THIGH] = 122
            rightFlow[SERVO_R_KNEE] = 115
            rightFlow[SERVO_R_FOOT] = 125
            rightFlow[SERVO_L_THIGH] = 122
            rightFlow[SERVO_L_KNEE] = 125
            rightFlow[SERVO_L_FOOT] = 115
        }
        moveSync(snap, rightFlow, 2400, "tai_chi_right", shouldContinue)
        sleepHold(350, shouldContinue)
    }

    private fun runCelebrationCheer(snap: SnapshotPose, shouldContinue: () -> Boolean) {
        setChestLed(0, 180, 60)
        setExpression("emo_007")
        runCatching { LightApi.getInstance().mouthOn(200) }

        // Stage 1: shoulders to horizontal mid-lift
        moveSync(
            snap,
            mapOf(
                SERVO_R_SHOULDER to 90, SERVO_R_ARM to 140,
                SERVO_L_SHOULDER to 150, SERVO_L_ARM to 100,
                SERVO_HEAD to 114, SERVO_NECK to 120
            ),
            2000,
            "cheer_stage1",
            shouldContinue
        )

        // Stage 2: raise arms high + gentle symmetric knee bend
        val cheerHigh = mutableMapOf(
            SERVO_R_SHOULDER to 42, SERVO_R_ARM to 150,
            SERVO_L_SHOULDER to 198, SERVO_L_ARM to 90,
            SERVO_HEAD to 112
        )
        if (snap.legsEligible) {
            cheerHigh[SERVO_R_THIGH] = 118
            cheerHigh[SERVO_R_KNEE] = 115
            cheerHigh[SERVO_R_FOOT] = 122
            cheerHigh[SERVO_L_THIGH] = 122
            cheerHigh[SERVO_L_KNEE] = 125
            cheerHigh[SERVO_L_FOOT] = 118
        }
        moveSync(snap, cheerHigh, 1900, "cheer_high", shouldContinue)

        // Two joyful elbow pumps
        repeat(2) { idx ->
            if (!shouldContinue()) return
            setChestLed(if (idx % 2 == 0) 200 else 0, 180, 40)
            moveSync(
                snap,
                mapOf(SERVO_R_ARM to 164, SERVO_L_ARM to 76, SERVO_WAIST to 126),
                750,
                "cheer_pump_in_$idx",
                shouldContinue
            )
            moveSync(
                snap,
                mapOf(SERVO_R_ARM to 132, SERVO_L_ARM to 108, SERVO_WAIST to 114),
                750,
                "cheer_pump_out_$idx",
                shouldContinue
            )
        }

        // Smooth Stage 1 lower before finally restores baseline
        moveSync(
            snap,
            mapOf(
                SERVO_R_SHOULDER to 95, SERVO_R_ARM to 120,
                SERVO_L_SHOULDER to 145, SERVO_L_ARM to 120,
                SERVO_WAIST to 120
            ),
            1800,
            "cheer_lower_mid",
            shouldContinue
        )
    }

    private fun runHappyGroove(snap: SnapshotPose, shouldContinue: () -> Boolean) {
        setExpression("emo_009")
        runCatching { LightApi.getInstance().mouthOn(180) }

        repeat(2) { beat ->
            if (!shouldContinue()) return
            setChestLed(0, 140, 180)
            val leftBeat = mutableMapOf(
                SERVO_R_SHOULDER to 135, SERVO_R_ARM to 150,
                SERVO_L_SHOULDER to 75, SERVO_L_ARM to 92,
                SERVO_WAIST to 130, SERVO_NECK to 132, SERVO_HEAD to 115
            )
            if (snap.legsEligible) {
                leftBeat[SERVO_R_THIGH] = 118
                leftBeat[SERVO_R_KNEE] = 116
                leftBeat[SERVO_R_FOOT] = 116
                leftBeat[SERVO_L_THIGH] = 118
                leftBeat[SERVO_L_KNEE] = 124
                leftBeat[SERVO_L_FOOT] = 124
            }
            moveSync(snap, leftBeat, 1400, "groove_L_$beat", shouldContinue)

            setChestLed(160, 80, 190)
            val rightBeat = mutableMapOf(
                SERVO_R_SHOULDER to 165, SERVO_R_ARM to 148,
                SERVO_L_SHOULDER to 105, SERVO_L_ARM to 90,
                SERVO_WAIST to 110, SERVO_NECK to 108, SERVO_HEAD to 124
            )
            if (snap.legsEligible) {
                rightBeat[SERVO_R_THIGH] = 122
                rightBeat[SERVO_R_KNEE] = 116
                rightBeat[SERVO_R_FOOT] = 124
                rightBeat[SERVO_L_THIGH] = 122
                rightBeat[SERVO_L_KNEE] = 124
                rightBeat[SERVO_L_FOOT] = 116
            }
            moveSync(snap, rightBeat, 1400, "groove_R_$beat", shouldContinue)
        }
    }

    private fun runCuriousExplorer(snap: SnapshotPose, shouldContinue: () -> Boolean) {
        setChestLed(180, 120, 0)
        setExpression("emo_013")

        val lookLeft = mutableMapOf(
            SERVO_NECK to 152, SERVO_HEAD to 114, SERVO_WAIST to 132,
            SERVO_R_SHOULDER to 160, SERVO_R_ARM to 102,
            SERVO_L_SHOULDER to 85, SERVO_L_ARM to 135
        )
        if (snap.legsEligible) {
            lookLeft[SERVO_R_THIGH] = 118
            lookLeft[SERVO_R_FOOT] = 116
            lookLeft[SERVO_L_THIGH] = 118
            lookLeft[SERVO_L_FOOT] = 124
        }
        moveSync(snap, lookLeft, 1700, "curious_left", shouldContinue)
        sleepHold(500, shouldContinue)

        val lookRight = mutableMapOf(
            SERVO_NECK to 88, SERVO_HEAD to 126, SERVO_WAIST to 108,
            SERVO_R_SHOULDER to 155, SERVO_R_ARM to 135,
            SERVO_L_SHOULDER to 80, SERVO_L_ARM to 102
        )
        if (snap.legsEligible) {
            lookRight[SERVO_R_THIGH] = 122
            lookRight[SERVO_R_FOOT] = 124
            lookRight[SERVO_L_THIGH] = 122
            lookRight[SERVO_L_FOOT] = 116
        }
        moveSync(snap, lookRight, 2000, "curious_right", shouldContinue)
        sleepHold(500, shouldContinue)
    }

    private fun runDoubleWave(snap: SnapshotPose, shouldContinue: () -> Boolean) {
        setChestLed(0, 160, 70)
        setExpression("emo_007")
        runCatching { LightApi.getInstance().mouthOn(190) }

        // Smooth 2-stage lift of both shoulders + forearms
        moveSync(
            snap,
            mapOf(
                SERVO_R_SHOULDER to 90, SERVO_R_ARM to 145,
                SERVO_L_SHOULDER to 150, SERVO_L_ARM to 95,
                SERVO_HEAD to 116
            ),
            2000,
            "double_wave_mid",
            shouldContinue
        )
        moveSync(
            snap,
            mapOf(SERVO_R_SHOULDER to 40, SERVO_L_SHOULDER to 200),
            2000,
            "double_wave_up",
            shouldContinue
        )
        repeat(2) { idx ->
            if (!shouldContinue()) return
            moveSync(
                snap,
                mapOf(SERVO_R_ARM to 162, SERVO_L_ARM to 78),
                750,
                "double_wave_in_$idx",
                shouldContinue
            )
            moveSync(
                snap,
                mapOf(SERVO_R_ARM to 132, SERVO_L_ARM to 108),
                750,
                "double_wave_out_$idx",
                shouldContinue
            )
        }
        moveSync(
            snap,
            mapOf(SERVO_R_SHOULDER to 90, SERVO_R_ARM to 135, SERVO_L_SHOULDER to 150, SERVO_L_ARM to 105),
            1900,
            "double_wave_down_mid",
            shouldContinue
        )
    }

    private fun runStretchRefresh(snap: SnapshotPose, shouldContinue: () -> Boolean) {
        setChestLed(90, 160, 220)
        setExpression("001blink")

        moveSync(
            snap,
            mapOf(
                SERVO_R_SHOULDER to 95, SERVO_R_ARM to 155,
                SERVO_L_SHOULDER to 145, SERVO_L_ARM to 85,
                SERVO_HEAD to 115
            ),
            1900,
            "stretch_stage1",
            shouldContinue
        )

        val stretchPeak = mutableMapOf(
            SERVO_R_SHOULDER to 52, SERVO_R_ARM to 162,
            SERVO_L_SHOULDER to 188, SERVO_L_ARM to 78,
            SERVO_HEAD to 112
        )
        if (snap.legsEligible) {
            stretchPeak[SERVO_R_KNEE] = 115
            stretchPeak[SERVO_L_KNEE] = 125
        }
        moveSync(snap, stretchPeak, 2100, "stretch_peak", shouldContinue)
        sleepHold(700, shouldContinue)

        moveSync(
            snap,
            mapOf(
                SERVO_R_SHOULDER to 95, SERVO_R_ARM to 125,
                SERVO_L_SHOULDER to 145, SERVO_L_ARM to 115,
                SERVO_HEAD to 120
            ),
            1900,
            "stretch_release_mid",
            shouldContinue
        )
    }

    private fun runMartialSalute(snap: SnapshotPose, shouldContinue: () -> Boolean) {
        setChestLed(200, 110, 0)
        setExpression("emo_011")

        val saluteTargets = mutableMapOf(
            SERVO_R_SHOULDER to 112, SERVO_R_ARM to 160,
            SERVO_L_SHOULDER to 128, SERVO_L_ARM to 80,
            SERVO_WAIST to 120, SERVO_NECK to 120, SERVO_HEAD to 126
        )
        if (snap.legsEligible) {
            saluteTargets[SERVO_R_THIGH] = 118
            saluteTargets[SERVO_R_KNEE] = 116
            saluteTargets[SERVO_R_FOOT] = 122
            saluteTargets[SERVO_L_THIGH] = 122
            saluteTargets[SERVO_L_KNEE] = 124
            saluteTargets[SERVO_L_FOOT] = 118
        }
        moveSync(snap, saluteTargets, 1800, "salute_hold", shouldContinue)
        sleepHold(1200, shouldContinue)
    }

    // ---- Hardware helpers ----

    private fun captureSnapshot(): SnapshotPose {
        ensurePowerOn()
        val angles = ALL_MONITORED_IDS.associateWith { readAngleSafe(it) }
        val gesture = runCatching { StandUpApi.getInstance().robotGesture }.getOrNull()
        val gestureSafe = gesture == null || gesture !in NON_STANDING_GESTURES
        val legsSafe = (5..10).all { (angles[it] ?: -1) in 105..135 }
        return SnapshotPose(
            angles = angles,
            gesture = gesture,
            legsEligible = gestureSafe && legsSafe
        )
    }

    private fun restoreBaseline(snap: SnapshotPose) {
        val current = ALL_MONITORED_IDS.associateWith { readAngleSafe(it) }
        // First safely bring shoulders back through midpoints if any shoulder is far from baseline
        val curRSh = current[SERVO_R_SHOULDER] ?: -1
        val baseRSh = snap.angles[SERVO_R_SHOULDER] ?: -1
        val curLSh = current[SERVO_L_SHOULDER] ?: -1
        val baseLSh = snap.angles[SERVO_L_SHOULDER] ?: -1

        if ((curRSh in 1..239 && baseRSh in 1..239 && abs(curRSh - baseRSh) > 60) ||
            (curLSh in 1..239 && baseLSh in 1..239 && abs(curLSh - baseLSh) > 60)
        ) {
            val mid = buildMap {
                if (curRSh in 1..239 && baseRSh in 1..239) put(SERVO_R_SHOULDER, (curRSh + baseRSh) / 2)
                if (curLSh in 1..239 && baseLSh in 1..239) put(SERVO_L_SHOULDER, (curLSh + baseLSh) / 2)
                snap.angles[SERVO_R_ARM]?.let { if (it in 1..239) put(SERVO_R_ARM, it) }
                snap.angles[SERVO_L_ARM]?.let { if (it in 1..239) put(SERVO_L_ARM, it) }
            }
            sendTargets(mid, current, 1700)
        }

        val restoreMap = buildMap {
            for ((id, ang) in snap.angles) {
                if (ang in 1..239 && (id !in 5..10 || snap.legsEligible)) {
                    put(id, ang)
                }
            }
        }
        sendTargets(restoreMap, current, 1800)
    }

    private fun moveSync(
        snap: SnapshotPose,
        targets: Map<Int, Int>,
        durationMs: Int,
        label: String,
        shouldContinue: () -> Boolean
    ) {
        if (!shouldContinue()) return
        val status = sendTargets(targets, snap.angles, durationMs)
        logger("[MOTION] step=$label servos=${targets.size} status=$status")
    }

    private fun sendTargets(
        targets: Map<Int, Int>,
        validRef: Map<Int, Int>,
        durationMs: Int
    ): String {
        val dur = durationMs.coerceIn(500, 4500)
        val args = ArrayList<Motion.MotorArg>(targets.size)
        for ((id, rawAngle) in targets) {
            val ref = validRef[id] ?: readAngleSafe(id)
            if (ref !in 1..239 || rawAngle !in 1..239) continue
            val clamped = clampServoAngle(id, rawAngle)
            args.add(
                Motion.MotorArg.newBuilder()
                    .setId(id)
                    .setAngle(clamped)
                    .setRunMode(RunMode.CURVE.intValue)
                    .setRunTime(dur)
                    .build()
            )
        }
        if (args.isEmpty()) return "noop"

        val latch = CountDownLatch(1)
        var status = "timeout"
        MotorApi.get().moveToAbsoluteAngle(
            args,
            ResourcePolicy.Exclusive,
            object : ResponseListener<Void> {
                override fun onResponseSuccess(result: Void?) {
                    status = "ok"
                    latch.countDown()
                }

                override fun onFailure(code: Int, msg: String) {
                    status = "err($code:$msg)"
                    latch.countDown()
                }
            }
        )
        try {
            latch.await(dur + 1800L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            status = "interrupted"
        }
        return status
    }

    private fun clampServoAngle(id: Int, angle: Int): Int = when (id) {
        SERVO_R_SHOULDER, SERVO_L_SHOULDER -> angle.coerceIn(25, 215)
        SERVO_R_ARM, SERVO_L_ARM -> angle.coerceIn(72, 168)
        SERVO_R_THIGH, SERVO_R_KNEE, SERVO_L_THIGH, SERVO_L_KNEE -> angle.coerceIn(105, 135)
        SERVO_R_FOOT, SERVO_L_FOOT -> angle.coerceIn(105, 130)
        SERVO_HEAD -> angle.coerceIn(112, 128)
        SERVO_NECK -> angle.coerceIn(75, 165)
        SERVO_WAIST -> angle.coerceIn(85, 155)
        else -> angle.coerceIn(30, 210)
    }

    private fun ensurePowerOn() {
        val motorApi = MotorApi.get()
        if (!runCatching { motorApi.isPowerOn }.getOrDefault(false)) {
            runCatching { motorApi.powerOn() }
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun readAngleSafe(motorId: Int): Int =
        runCatching { MotorApi.get().readAbsoluteAngle(motorId, false) }.getOrDefault(-1)

    private fun setExpression(name: String) {
        runCatching { ExpressApi.get().doExpress(name, 1, ResourcePolicy.Exclusive) }
    }

    private fun setChestLed(r: Int, g: Int, b: Int) {
        runCatching {
            LightApi.getInstance().normalEffect(
                listOf(0, 1, 2, 3, 4, 5, 6, 7),
                ColorUtil.rgbColor(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255)),
                0,
                false
            )
        }
    }

    private fun sleepHold(ms: Long, shouldContinue: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (shouldContinue() && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(minOf(120L, end - System.currentTimeMillis()).coerceAtLeast(10L))
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun formatPose(angles: Map<Int, Int>): String =
        "neck=${angles[SERVO_NECK]} head=${angles[SERVO_HEAD]} waist=${angles[SERVO_WAIST]} " +
            "arms=(${angles[SERVO_R_SHOULDER]},${angles[SERVO_R_ARM]},${angles[SERVO_L_SHOULDER]},${angles[SERVO_L_ARM]}) " +
            "legs=(${angles[SERVO_R_THIGH]},${angles[SERVO_R_KNEE]},${angles[SERVO_R_FOOT]},${angles[SERVO_L_THIGH]},${angles[SERVO_L_KNEE]},${angles[SERVO_L_FOOT]})"
}
