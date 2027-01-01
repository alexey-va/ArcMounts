package ru.arc.mounts

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Signed thrust and independent lift. A camera target never feeds back into the manual rudder. */
internal data class CraftDrive(
    val yaw: Float,
    val speed: Double = 0.0,
    val rise: Double = 0.0,
    val rudder: Float = 0f,
    val lookTarget: Float? = null,
) {
    val forward: MotionVector
        get() {
            val a = Math.toRadians(yaw.toDouble())
            return MotionVector(-sin(a), 0.0, cos(a))
        }

    fun advance(
        craft: Craft, input: MountInputState, pitch: Float, grounded: Boolean, limit: Double,
        timing: MountMotionTiming, handling: Double, maximumVerticalSpeed: Double, verticalRatio: Double,
        lookYaw: Float? = null,
    ): CraftDrive {
        val jet = craft == Craft.JET
        val throttle = input.forwardAxis
        val braking = jet && !grounded && throttle < 0
        val demand = when {
            braking -> 0.0
            throttle < 0 -> -limit * if (jet) .25 else .48
            else -> throttle * limit
        }
        val nextSpeed = MountMotion.advance(
            MountMotionState(MotionVector(0.0, 0.0, speed), abs(speed)),
            MotionVector(0.0, 0.0, demand), timing, handling * if (braking) 2.2 else 1.0,
        ).velocity.z.coerceIn(-limit, limit)
        val camera = lookYaw?.takeIf { it.isFinite() && !input.left && !input.right }
        val targetYaw = camera?.takeIf { throttle > 0 && nextSpeed > 0 }
        val helm = rudder + (input.strafeAxis.toFloat() - rudder) * (if (jet) .32f else .24f)
        val turn = if (camera != null || abs(helm) < .002f) 0f else helm
        val rate = (90.0 * handling * 50.0 / timing.turnTime.toMillis().coerceAtLeast(50L)).coerceAtMost(12.0)
        val step = if (targetYaw == null) turn * rate else {
            ((targetYaw.toDouble() - yaw + 180.0).mod(360.0) - 180.0).coerceIn(-rate, rate)
        }
        val nextYaw = ((yaw + step + 180.0).mod(360.0) - 180.0).toFloat()
        // A dead zone keeps small changes of view from bleeding altitude or changing trim.
        val aim = (-pitch.toDouble() / 65.0).coerceIn(-1.0, 1.0)
        val incline = ((abs(aim) - .10).coerceAtLeast(0.0) / .90) * kotlin.math.sign(aim)
        val climb = minOf(maximumVerticalSpeed, limit * verticalRatio, if (jet) 1.3 else .43)
        val target = when {
            input.jump -> climb
            throttle > 0 && (!grounded || incline > 0) -> climb * incline * (nextSpeed / .28).coerceIn(0.0, 1.0)
            !jet || grounded -> 0.0
            braking -> -minOf(.33, climb)
            else -> -minOf(.14, climb)
        }
        val lift = rise + (target - rise) * (if (jet) .28 else .22)
        return CraftDrive(nextYaw, nextSpeed, if (abs(lift) < .002) 0.0 else lift.coerceIn(-climb, climb), turn, targetYaw)
    }

    /** Share the speed budget between climb and forward thrust, including on the very first dive. */
    fun velocity(limit: Double): MotionVector {
        val y = rise.coerceIn(-limit, limit)
        val horizontal = sqrt((limit * limit - y * y).coerceAtLeast(0.0))
        return (forward * speed.coerceIn(-horizontal, horizontal)).copy(y = y)
    }
}

/** Compatible with the 28-tick ignition and four overlapping 20-tick takes in sky_sea_sounds.py. */
internal class CraftEngine(val craft: Craft) {
    private var mode = ""
    private var part = 0
    private val volume = if (craft == Craft.JET) .75f else .8f
    fun start() = EngineSound("start", volume)

    fun advance(tick: Long, moving: Boolean, boost: Boolean): EngineSound? {
        if (tick < 28 || (tick - 28) % 20L != 0L) return null
        val next = when {
            !moving -> "idle"
            craft == Craft.JET && boost -> "boost"
            else -> "drive"
        }
        part = if (next == mode) (part + 1) % 4 else 0
        mode = next
        return EngineSound(next, volume, part = part)
    }
}
