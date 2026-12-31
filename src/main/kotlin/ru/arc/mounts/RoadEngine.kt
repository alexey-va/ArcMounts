package ru.arc.mounts

import kotlin.math.abs
import kotlin.math.roundToInt

internal data class EngineSound(val cue: String, val volume: Float, val pitch: Float = 1f)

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
            return EngineSound(cue, volume, pitch)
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
            return play("idle", 10, .16f, .072f)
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

        // Exactly one 0.4 s crank loop plus a crossfade, even when played back at a new pitch.
        val ticks = (4.8f / demand).roundToInt().coerceIn(6, 12)
        val pitch = 8f / ticks
        return play("drive", ticks, .6f * pitch, if (travel < 0f) .19f else .225f, pitch)
    }

    private companion object {
        // Blocks per tick at the shift point, independent of level and sprint toggles.
        val BIKE_SPEEDS = floatArrayOf(.26f, .41f, .642f, .978f, 1.43f)
        val CAR_SPEEDS = floatArrayOf(.352f, .556f, .90f, 1.35f)
    }
}
