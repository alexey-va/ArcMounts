package ru.arc.mounts

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Signed speed follows the chassis. Braking through zero never turns the model around. */
internal data class RoadDrive(
    val yaw: Float,
    val speed: Double = 0.0,
    val steering: Float = 0f,
    val lookTarget: Float? = null,
) {
    val forward: MotionVector
        get() {
            val radians = Math.toRadians(yaw.toDouble())
            return MotionVector(-sin(radians), 0.0, cos(radians))
        }

    // A bend can turn the chassis without an A/D input. Show that turn on the
    // front wheels and bike lean, without feeding it into the driver's next input.
    fun wheelTurnTo(next: RoadDrive, bike: Boolean): Float {
        if (next.steering != 0f || next.speed == 0.0) return next.steering
        val delta = (next.yaw - yaw + 180f).mod(360f) - 180f
        val turn = (delta / if (bike) 13f else 9f).coerceIn(-1f, 1f)
        return if (next.speed < 0.0) -turn else turn
    }

    fun advance(
        input: MountInputState, limit: Double, timing: MountMotionTiming, handling: Double, lookYaw: Float? = null,
    ): RoadDrive {
        // Use the ordinary mount acceleration, coasting and brake response along the local axle.
        val requested = input.forwardAxis * limit * if (input.forwardAxis < 0) 0.32 else 1.0
        val longitudinal = MountMotion.advance(
            MountMotionState(MotionVector(0.0, 0.0, speed), abs(speed)),
            MotionVector(0.0, 0.0, requested), timing, handling,
        ).velocity.z
        val steer = steering + (input.strafeAxis.toFloat() - steering) * 0.45f
        val camera = lookYaw?.takeIf { it.isFinite() && !input.left && !input.right }
        val target = camera?.takeIf { input.forwardAxis > 0.0 && longitudinal > 0.0 }
        val turn = if (camera != null || abs(steer) < 0.01f) 0f else steer
        val degreesPerTick = 90.0 * handling * 50.0 / timing.turnTime.toMillis().coerceAtLeast(50L)
        val rate = degreesPerTick * (longitudinal / 0.45).coerceIn(-1.0, 1.0)
        val delta = if (target == null) turn * rate else {
            val step = minOf(rate, 12.0)
            ((target.toDouble() - yaw + 180.0).mod(360.0) - 180.0).coerceIn(-step, step)
        }
        return RoadDrive(((yaw + delta + 180.0).mod(360.0) - 180.0).toFloat(), longitudinal, turn, target)
    }
}
