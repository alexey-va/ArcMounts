package ru.arc.mounts

import kotlin.math.abs
import kotlin.math.roundToInt

internal data class EngineSound(val cue: String, val volume: Float, val pitch: Float = 1f, val part: Int = 0) {
    // Part zero keeps the original event name so the same pack also works with the previous plugin.
    val sample: String get() = if (part == 0) cue else "${cue}_${'a' + part}"
}

/**
 * The client cannot bend a playing world sound. Each pull is split at known crank speeds so
 * we can join it to the next part, a steady loop, a shift or the overrun within a few ticks.
 * Only measured wheel travel can load a gear. The gearbox never drives the carrier.
 */
internal class RoadEngine(vehicle: RoadVehicle) {
    private val bike = vehicle == RoadVehicle.DUCATI
    private val limits = if (bike) BIKE_SPEEDS else CAR_SPEEDS
    private var next = if (bike) 15L else 17L
    private var idling = true
    private var overrunPitch: Float? = null
    private var idlePart = 0
    private var drivePart = 0
    var gear = 1
        private set
    var revs = 0f // fraction of the shift point at the end of the current sound
        private set

    fun advance(tick: Long, travel: Float, pedal: Double): EngineSound? {
        val speed = abs(travel)
        val pulling = speed >= .04f && pedal * travel > 0
        // Let the starter catch first. A quiet idle can overlap the initial throttle attack.
        if (tick < next && !(idling && pulling && tick >= (if (bike) 8 else 10))) return null
        idling = false

        fun play(cue: String, ticks: Int, end: Float, volume: Float, pitch: Float = 1f): EngineSound {
            next = tick + ticks
            revs = end
            // Each segment continues the same long recording, including the wrap back to part zero.
            val part = when (cue) {
                "idle" -> idlePart.also { idlePart = (it + 1) % 8 }
                "drive" -> drivePart.also { drivePart = (it + 1) % 12 }
                else -> 0
            }
            return EngineSound(cue, volume, pitch, part)
        }

        // Release in two halves. Tapping the pedal again can catch the engine in gear
        // before it winds all the way down to idle.
        val tail = overrunPitch
        overrunPitch = null
        if (!pulling) {
            if (speed < .04f) gear = 1
            if (tail != null) return play("overrun", (3 / tail).roundToInt(), .25f, .29f, tail)
            if (revs > .42f) {
                val pitch = (revs / .8f).coerceIn(.75f, 1.2f)
                overrunPitch = pitch
                return play("lift", (3 / pitch).roundToInt(), .5f * pitch, .29f, pitch)
            }
            idling = true
            return play("idle", 10, .16f, if (bike) .112f else .082f)
        }

        if (travel < 0f) gear = 1
        while (gear > 1 && speed < limits[gear - 2] * .8f) gear--
        val demand = if (travel < 0f) (.30f + speed).coerceAtMost(.62f) else speed / limits[gear - 1]
        if (travel > 0f) {
            if (gear == 1 && revs < .32f) return play("launch", if (bike) 5 else 6, .6f, .39f)
            val tall = gear >= 3
            if (revs < .75f && (demand >= .75f || tail != null && demand >= .65f)) {
                val ticks = (if (bike) 4 else 5) + if (tall) 2 else 0
                return play(if (tall) "climb" else "pull", ticks, .8f, .40f)
            }
            if (gear < limits.size && demand >= 1f) {
                if (revs < 1f) {
                    val ticks = (if (bike) 5 else 6) + if (tall) 1 else 0
                    return play(if (tall) "stretch" else "power", ticks, 1f, .42f)
                }
                gear++
                return play("shift", if (bike) 3 else 4, .6f, .38f)
            }
        }

        // Land on the next 0.4 s slice at a tick boundary, even when pitch changes.
        val ticks = (4.8f / demand).roundToInt().coerceIn(6, 12)
        val pitch = 8f / ticks
        return play("drive", ticks, .6f * pitch, if (travel < 0f) .17f else .24f, pitch)
    }

    private companion object {
        // Blocks per tick at the shift point, independent of level and sprint toggles.
        val BIKE_SPEEDS = floatArrayOf(.414f, .653f, 1.023f, 1.558f, 2.278f)
        val CAR_SPEEDS = floatArrayOf(.528f, .834f, 1.35f, 2.025f)
    }
}
