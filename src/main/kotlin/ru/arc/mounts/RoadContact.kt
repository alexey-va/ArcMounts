package ru.arc.mounts

import org.bukkit.Location
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.withSign

internal data class RoadMotion(val drive: RoadDrive, val velocity: MotionVector)

internal fun RoadGeometry.constrainRoadMotion(at: Location, current: RoadDrive, desired: RoadDrive): RoadMotion {
    if (desired.speed == 0.0) return RoadMotion(desired, MotionVector.ZERO)
    val wanted = desired.forward * desired.speed
    val trial = at.clone()
    fun clear(delta: MotionVector, yaw: Float): Boolean {
        trial.x = at.x + delta.x
        trial.z = at.z + delta.z
        return fits(trial, yaw)
    }

    fun slide(yaw: Float): MotionVector {
        if (clear(wanted, yaw)) return wanted
        // The combined step has already failed. Only probe the remaining axes.
        return constrainVelocity(wanted) { delta ->
            (delta.x == wanted.x && delta.z == wanted.z) || !clear(delta, yaw)
        }
    }

    var heading = desired.yaw
    var travel = slide(heading)
    if (travel == wanted) return RoadMotion(desired, wanted)
    if (travel == MotionVector.ZERO && heading != current.yaw) {
        // Steering away can swing the other end into the wall. Try a turn around
        // that end, then keep the previous heading until the turn fits.
        val pivot = pivotTravel(current.yaw, desired)
        if (pivot != null && clear(pivot, heading)) return RoadMotion(desired, pivot)
        travel = slide(current.yaw)
        if (!bike && travel != MotionVector.ZERO) {
            // At a head-on stop the off-centre driver's seat can push the nose into the wall
            // on just one steering lock. Keep the centre of the body on the clear axis.
            val centre = offset(0f, 0f, 0f, current.yaw).sub(offset(0f, 0f, 0f, heading))
            val turn = if (travel.z == 0.0) travel.copy(z = centre.z.toDouble()) else travel.copy(x = centre.x.toDouble())
            if (turn.horizontalLength <= abs(desired.speed) && clear(turn, heading)) {
                return RoadMotion(desired.copy(speed = turn.horizontalLength.withSign(desired.speed)), turn)
            }
        }
        heading = current.yaw
    }
    val speed = if (travel == MotionVector.ZERO) 0.0 else travel.horizontalLength.withSign(desired.speed)
    return RoadMotion(desired.copy(yaw = heading, speed = speed), travel)
}

/** Spend part of this tick's travel on cancelling the trailing end's sideways swing. */
private fun RoadGeometry.pivotTravel(yaw: Float, desired: RoadDrive): MotionVector? {
    val shift = trailingOffset(desired.speed, yaw).sub(trailingOffset(desired.speed, desired.yaw))
    val forward = desired.forward
    val across = MotionVector(forward.z, 0.0, -forward.x)
    val lateral = shift.x * across.x + shift.z * across.z
    val remaining = desired.speed * desired.speed - lateral * lateral
    if (remaining <= 0.0) return null
    return forward * sqrt(remaining).withSign(desired.speed) + across * lateral
}
