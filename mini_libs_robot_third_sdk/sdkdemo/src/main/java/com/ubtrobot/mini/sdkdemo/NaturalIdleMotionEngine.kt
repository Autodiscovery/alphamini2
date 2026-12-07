package com.ubtrobot.mini.sdkdemo

import com.ubtrobot.commons.ResponseListener
import com.ubtrobot.master.component.ResourcePolicy
import com.ubtrobot.masterevent.protos.RobotGestures
import com.ubtrobot.motion.protos.Motion
import com.ubtrobot.motor.MotorApi
import com.ubtrobot.motor.RunMode
import ubtechinc.com.standupsdk.StandUpApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Natural, slow, physically balanced idle motion for Ao's arms (1..4), waist (14),
 * and legs (5..10) using synchronized RunMode.CURVE multi-servo commands.
 *
 * Never drives neck (13) or head (11), which remain exclusively owned by tracking/scanning.
 */
class NaturalIdleMotionEngine(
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
        const val SERVO_WAIST = 14

        const val DEFAULT_PHASE_DURATION_MS = 2400

        private val LEG_IDS = intArrayOf(
            SERVO_R_THIGH,
            SERVO_R_KNEE,
            SERVO_R_FOOT,
            SERVO_L_THIGH,
            SERVO_L_KNEE,
            SERVO_L_FOOT
        )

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

    data class FullBodyBaseline(
        val rShoulder: Int,
        val rArm: Int,
        val lShoulder: Int,
        val lArm: Int,
        val rThigh: Int,
        val rKnee: Int,
        val rFoot: Int,
        val lThigh: Int,
        val lKnee: Int,
        val lFoot: Int,
        val waist: Int,
        val gesture: RobotGestures.GestureType?,
        val legsEligible: Boolean
    )

    private data class PhaseDeltas(
        val name: String,
        val rShoulder: Int,
        val rArm: Int,
        val lShoulder: Int,
        val lArm: Int,
        val waist: Int,
        val rThigh: Int,
        val rKnee: Int,
        val rFoot: Int,
        val lThigh: Int,
        val lKnee: Int,
        val lFoot: Int
    )

    // Calibrated from factory w_stand_005.ubx sway symmetry at slow, gentle amplitudes.
    private val phases = listOf(
        PhaseDeltas(
            name = "left_sway_soft_knees",
            rShoulder = 6, rArm = -4, lShoulder = -10, lArm = -5, waist = 5,
            rThigh = -2, rKnee = -4, rFoot = -4, lThigh = -2, lKnee = 4, lFoot = 4
        ),
        PhaseDeltas(
            name = "center_breath",
            rShoulder = 0, rArm = 2, lShoulder = 0, lArm = -2, waist = 0,
            rThigh = 0, rKnee = -2, rFoot = 0, lThigh = 0, lKnee = 2, lFoot = 0
        ),
        PhaseDeltas(
            name = "right_sway_soft_knees",
            rShoulder = 10, rArm = 4, lShoulder = -6, lArm = 5, waist = -5,
            rThigh = 2, rKnee = -4, rFoot = 4, lThigh = 2, lKnee = 4, lFoot = -4
        ),
        PhaseDeltas(
            name = "neutral_return",
            rShoulder = 0, rArm = 0, lShoulder = 0, lArm = 0, waist = 0,
            rThigh = 0, rKnee = 0, rFoot = 0, lThigh = 0, lKnee = 0, lFoot = 0
        )
    )

    @Volatile
    private var baseline: FullBodyBaseline? = null

    @Volatile
    var isDisplaced: Boolean = false
        private set

    private var phaseIndex = 0
    private val lock = Any()

    fun captureBaseline(allowLegs: Boolean = true): FullBodyBaseline {
        val motorApi = MotorApi.get()
        if (!runCatching { motorApi.isPowerOn }.getOrDefault(false)) {
            runCatching { motorApi.powerOn() }
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
            }
        }

        val rShoulder = readAngleSafe(SERVO_R_SHOULDER)
        val rArm = readAngleSafe(SERVO_R_ARM)
        val lShoulder = readAngleSafe(SERVO_L_SHOULDER)
        val lArm = readAngleSafe(SERVO_L_ARM)
        val rThigh = readAngleSafe(SERVO_R_THIGH)
        val rKnee = readAngleSafe(SERVO_R_KNEE)
        val rFoot = readAngleSafe(SERVO_R_FOOT)
        val lThigh = readAngleSafe(SERVO_L_THIGH)
        val lKnee = readAngleSafe(SERVO_L_KNEE)
        val lFoot = readAngleSafe(SERVO_L_FOOT)
        val waist = readAngleSafe(SERVO_WAIST)

        val gesture = runCatching { StandUpApi.getInstance().robotGesture }.getOrNull()
        val gestureSafe = gesture == null || gesture !in NON_STANDING_GESTURES
        val legAngles = intArrayOf(rThigh, rKnee, rFoot, lThigh, lKnee, lFoot)
        val legsInNeutralRange = legAngles.all { it in 105..135 }
        val legsEligible = allowLegs && gestureSafe && legsInNeutralRange

        val captured = FullBodyBaseline(
            rShoulder = rShoulder,
            rArm = rArm,
            lShoulder = lShoulder,
            lArm = lArm,
            rThigh = rThigh,
            rKnee = rKnee,
            rFoot = rFoot,
            lThigh = lThigh,
            lKnee = lKnee,
            lFoot = lFoot,
            waist = waist,
            gesture = gesture,
            legsEligible = legsEligible
        )
        baseline = captured
        phaseIndex = 0
        isDisplaced = false

        logger(
            "[IDLE-BODY] baseline gesture=${gesture?.name ?: "UNKNOWN"} legsEligible=$legsEligible " +
                "arms=($rShoulder,$rArm,$lShoulder,$lArm) waist=$waist " +
                "legs=($rThigh,$rKnee,$rFoot,$lThigh,$lKnee,$lFoot)"
        )
        if (!legsEligible) {
            logger("[IDLE-BODY] legs gated off (allowLegs=$allowLegs gestureSafe=$gestureSafe neutralRange=$legsInNeutralRange) -> arms+waist only")
        }
        return captured
    }

    fun stepNextPhase(shouldContinue: () -> Boolean = { true }): Boolean {
        if (!shouldContinue()) return false
        synchronized(lock) {
            val base = baseline ?: captureBaseline(allowLegs = true)
            val idx = phaseIndex % phases.size
            phaseIndex++
            val p = phases[idx]
            val args = buildPhaseArgs(base, p, DEFAULT_PHASE_DURATION_MS)
            if (args.isEmpty()) return false

            val status = sendSyncMove(args, DEFAULT_PHASE_DURATION_MS + 1500L)
            isDisplaced = idx != phases.lastIndex
            logger("[IDLE-BODY] phase=${p.name} servos=${args.size} legs=${base.legsEligible} status=$status")
            return status == "ok"
        }
    }

    fun restoreNeutralSync(durationMs: Int = 1600): Boolean {
        synchronized(lock) {
            val base = baseline ?: return true
            val args = buildPhaseArgs(base, phases.last(), durationMs.coerceIn(600, 4000))
            if (args.isEmpty()) {
                isDisplaced = false
                phaseIndex = 0
                return true
            }
            val status = sendSyncMove(args, durationMs + 1500L)
            isDisplaced = false
            phaseIndex = 0
            logger("[IDLE-BODY] restored neutral (duration=${durationMs}ms status=$status)")
            return status == "ok"
        }
    }

    fun runDemoCycle(cycles: Int = 1, shouldContinue: () -> Boolean = { true }) {
        val base = captureBaseline(allowLegs = true)
        try {
            val totalSteps = cycles.coerceAtLeast(1) * phases.size
            for (step in 0 until totalSteps) {
                if (!shouldContinue()) break
                stepNextPhase(shouldContinue)
                try {
                    Thread.sleep(600)
                } catch (_: InterruptedException) {
                    break
                }
            }
        } finally {
            Thread.interrupted()
            if (isDisplaced) {
                restoreNeutralSync(1600)
            }
            val rBack = readBodySummary()
            logger("[IDLE-BODY] endPose (baseline arms=${base.rShoulder},${base.rArm},${base.lShoulder},${base.lArm}) -> $rBack")
        }
    }

    private fun buildPhaseArgs(base: FullBodyBaseline, p: PhaseDeltas, durationMs: Int): List<Motion.MotorArg> {
        val args = ArrayList<Motion.MotorArg>(11)
        val clampedDuration = durationMs.coerceIn(400, 4800)

        val rShDelta = if (base.rShoulder in 110..190) p.rShoulder else p.rShoulder.coerceIn(-4, 4)
        val lShDelta = if (base.lShoulder in 50..130) p.lShoulder else p.lShoulder.coerceIn(-4, 4)

        addArgIfValid(args, SERVO_R_SHOULDER, base.rShoulder, rShDelta, 20, 220, clampedDuration)
        addArgIfValid(args, SERVO_R_ARM, base.rArm, p.rArm, 75, 165, clampedDuration)
        addArgIfValid(args, SERVO_L_SHOULDER, base.lShoulder, lShDelta, 20, 220, clampedDuration)
        addArgIfValid(args, SERVO_L_ARM, base.lArm, p.lArm, 75, 165, clampedDuration)
        addArgIfValid(args, SERVO_WAIST, base.waist, p.waist, 85, 155, clampedDuration)

        if (base.legsEligible) {
            addArgIfValid(args, SERVO_R_THIGH, base.rThigh, p.rThigh, 100, 140, clampedDuration)
            addArgIfValid(args, SERVO_R_KNEE, base.rKnee, p.rKnee, 100, 140, clampedDuration)
            addArgIfValid(args, SERVO_R_FOOT, base.rFoot, p.rFoot, 105, 130, clampedDuration)
            addArgIfValid(args, SERVO_L_THIGH, base.lThigh, p.lThigh, 100, 140, clampedDuration)
            addArgIfValid(args, SERVO_L_KNEE, base.lKnee, p.lKnee, 100, 140, clampedDuration)
            addArgIfValid(args, SERVO_L_FOOT, base.lFoot, p.lFoot, 105, 130, clampedDuration)
        }
        return args
    }

    private fun addArgIfValid(
        out: MutableList<Motion.MotorArg>,
        motorId: Int,
        baseAngle: Int,
        delta: Int,
        minAngle: Int,
        maxAngle: Int,
        durationMs: Int
    ) {
        if (baseAngle !in 1..239) return
        val target = (baseAngle + delta).coerceIn(minAngle, maxAngle)
        out.add(
            Motion.MotorArg.newBuilder()
                .setId(motorId)
                .setAngle(target)
                .setRunMode(RunMode.CURVE.intValue)
                .setRunTime(durationMs)
                .build()
        )
    }

    private fun sendSyncMove(args: List<Motion.MotorArg>, timeoutMs: Long): String {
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
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            status = "interrupted"
        }
        return status
    }

    private fun readAngleSafe(motorId: Int): Int =
        runCatching { MotorApi.get().readAbsoluteAngle(motorId, false) }.getOrDefault(-1)

    private fun readBodySummary(): String {
        val arms = "${readAngleSafe(1)},${readAngleSafe(2)},${readAngleSafe(3)},${readAngleSafe(4)}"
        val waist = readAngleSafe(SERVO_WAIST)
        val legs = LEG_IDS.joinToString(",") { readAngleSafe(it).toString() }
        return "arms=($arms) waist=$waist legs=($legs)"
    }
}
