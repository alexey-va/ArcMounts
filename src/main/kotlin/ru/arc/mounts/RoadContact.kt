package ru.arc.mounts

import org.bukkit.Location
import org.bukkit.World
import org.bukkit.util.BoundingBox
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.math.withSign

internal data class RoadMotion(val drive: RoadDrive, val velocity: MotionVector)

/** A single local lane change. The driver can take over on any tick. */
internal class RoadBypass(val yaw: Float, val forward: Boolean, val shift: Double, val length: Double) {
    var travelled = 0.0
}

internal fun RoadGeometry.constrainRoadMotion(at: Location, current: RoadDrive, desired: RoadDrive): RoadMotion {
    val turn = bypass
    bypass = null
    val stopped = stoppedAgainst
    stoppedAgainst = 0.0
    if (desired.speed == 0.0) return RoadMotion(desired, MotionVector.ZERO)
    if (desired.steering == 0f && desired.yaw == current.yaw) {
        // Holding the same throttle into a wall only needs the original direct
        // check. Releasing it, reversing or steering allows a fresh approach.
        if (current.speed == 0.0 && stopped * desired.speed > 0) {
            val direct = slideRoadMotion(at, current, desired)
            if (direct.drive.speed == 0.0) stoppedAgainst = desired.speed
            return direct
        }
        if (turn != null && turn.forward == (desired.speed > 0)) {
            val straight = desired.copy(yaw = turn.yaw)
            follow(at, current, straight, turn)?.let { return it }
            // If the shoulder changed mid-turn, unwind at the same steering rate.
            // Keep checking both ground and body before resuming held throttle.
            if (turn.travelled < turn.length) {
                turn.travelled = turn.length
                follow(at, current, straight, turn)?.let { return it }
            }
            bypass = turn
            return RoadMotion(current.copy(speed = 0.0), MotionVector.ZERO)
        }
        // A little over a third of a second at speed, with room for a gradual turn at a crawl.
        val distance = maxOf(abs(desired.speed) * 7.0, 4.0 + 2.0 * clearance)
        val wanted = desired.forward * desired.speed
        val next = at.clone().add(wanted.x, 0.0, wanted.z)
        // Extend just the leading clearance check. An empty road still costs three boxes.
        if (fits(next, desired.yaw, distance.withSign(desired.speed))) return RoadMotion(desired, wanted)
        val direct = slideRoadMotion(at, current, desired)
        if (direct.velocity != wanted && direct.velocity != MotionVector.ZERO) return direct
        startBypass(at, current, desired, distance)?.let { return it }
        if (direct.drive.speed == 0.0) stoppedAgainst = desired.speed
        return direct
    }
    return slideRoadMotion(at, current, desired)
}

private fun RoadGeometry.startBypass(at: Location, current: RoadDrive, drive: RoadDrive, distance: Double): RoadMotion? {
    val world = at.world
    val axis = drive.forward
    val along = axis * sign(drive.speed)
    val across = MotionVector(axis.z, 0.0, -axis.x)
    // On a diagonal the square box already reaches farther across the road.
    val margin = ((clearance + shoulder) / (abs(axis.x) + abs(axis.z)) - clearance).coerceIn(0.0, shoulder)
    val lead = leadingBox(at, drive).expand(margin, 0.0, margin)
    // A diagonal bounding box can include blocks beside the path. Confirm a real hit
    // with overlapping bumper samples before taking any lateral action.
    var ahead = abs(drive.speed)
    val end = ahead + distance
    while (true) {
        val hit = lead.clone().shift(along.x * ahead, 0.0, along.z * ahead)
        if (!world.loaded(hit)) return null
        if (world.hasCollisionsIn(hit)) {
            // A glancing hit on a long fence is for ordinary sliding. A local
            // deflection needs a far edge, or it would keep steering down the road.
            val past = ahead + 2.0 * clearance + 2.5
            if (!world.clearRoadBox(leadingBox(at, drive).shift(along.x * past, 0.0, along.z * past))) return null
            // Prefer a small correction. Never keep searching down a long wall.
            val through = along * ((clearance + .5) * .5)
            for (step in 1..(if (bike) 5 else 7)) {
                for (side in -1..1 step 2) {
                    val shift = .36 * step * side
                    val lane = hit.clone().shift(across.x * shift, 0.0, across.z * shift)
                        .expand(shoulder - margin, 0.0, shoulder - margin)
                    if (!world.clearRoadBox(lane)) continue
                    // A diagonal approach reaches the widest part of a square post
                    // after its leading corner. The exit also needs solid ground.
                    if ((1..4).any { !world.clearRoadBox(lane.shift(through.x, 0.0, through.z)) }) continue
                    if (!supported(at, lane, across, side, along, ahead + 2.0 * clearance + 1.0)) continue
                    // A car starting nose-to-post has less room. Keep the curve
                    // long enough that its peak slope (1.5 * shift / length) fits.
                    val length = maxOf(1.9 * abs(shift), minOf(ahead, distance))
                    val turn = RoadBypass(drive.yaw, drive.speed > 0, shift, length)
                    // A clear exit is useless if the first step pins the tail.
                    follow(at, current, drive, turn)?.let { return it }
                }
            }
            return null
        }
        if (ahead >= end) return null
        ahead = minOf(end, ahead + clearance * 1.8)
    }
}

private fun RoadGeometry.follow(at: Location, current: RoadDrive, drive: RoadDrive, turn: RoadBypass): RoadMotion? {
    // Cubic ease-in/out has zero lateral velocity at both ends. Spend the same
    // distance as an unassisted tick and point the body along the tangent.
    fun displacement(s: Double): Double {
        val t = s / turn.length
        return turn.shift * t * t * (3 - 2 * t)
    }
    val next = minOf(turn.length, turn.travelled + abs(drive.speed))
    val lateral = displacement(next) - displacement(turn.travelled)
    val axis = drive.forward
    val across = MotionVector(axis.z, 0.0, -axis.x)
    val along = sqrt(drive.speed * drive.speed - lateral * lateral).withSign(drive.speed)
    var travel = axis * along + across * lateral
    // Respect the normal steering rate, including across the -180/180 seam.
    val limit = if (bike) 12.0 else 9.0
    fun towards(offset: Double): Float {
        val delta = (drive.yaw.toDouble() - current.yaw + offset + 540.0).mod(360.0) - 180.0
        return ((current.yaw + delta.coerceIn(-limit, limit) + 540.0).mod(360.0) - 180.0).toFloat()
    }
    val yaw = towards(-Math.toDegrees(asin(lateral / drive.speed)))
    val level = towards(0.0)
    val target = at.clone().add(travel.x, 0.0, travel.z)
    fun fitsLevel(delta: MotionVector): Boolean {
        target.x = at.x + delta.x
        target.z = at.z + delta.z
        return fitsSweep(at, current.yaw, target, drive.yaw, level)
    }
    // Keep room to straighten the chassis. Otherwise a tilted nose can clear
    // the corner for one tick and pin the middle of the bike on the next.
    val heading = when {
        fitsSweep(at, current.yaw, target, drive.yaw, yaw) -> yaw
        yaw != level && fitsLevel(travel) -> level
        else -> {
            // Once the bend is complete there is no lateral component left.
            // For real glancing contact keep the clear axis, as in ordinary driving.
            travel = if (abs(lateral) < 1e-9) {
                constrainVelocity(travel) { it == travel || !fitsLevel(it) }
            } else across * lateral
            if (!fitsLevel(travel)) return null
            level
        }
    }
    val actual = drive.copy(yaw = heading, speed = travel.horizontalLength.withSign(drive.speed))
    if (!supported(target, leadingBox(target, actual), across, turn.shift.sign.toInt())) return null
    turn.travelled = next
    if (next < turn.length || heading != turn.yaw) bypass = turn
    return RoadMotion(actual, travel)
}

private fun RoadGeometry.supported(
    at: Location, front: BoundingBox, across: MotionVector, side: Int,
    along: MotionVector = MotionVector.ZERO, approach: Double = 0.0,
): Boolean {
    fun ground(x: Double, z: Double): Boolean {
        val foot = BoundingBox(x - .04, at.y - .56, z - .04, x + .04, at.y - .01, z + .04)
        return at.world.loaded(foot) && at.world.hasCollisionsIn(foot)
    }
    if (!ground(at.x, at.z)) return false
    val outer = if (bike) 0.0 else .9 * side
    val x = front.centerX + across.x * outer
    val z = front.centerZ + across.z * outer
    // Sample the outside wheel's support back from the exit to the approach.
    // During the turn only the new wheel position needs rechecking.
    var back = 0.0
    while (back <= approach) {
        if (!ground(x - along.x * back, z - along.z * back)) return false
        back += .85
    }
    return true
}

internal fun World.loaded(box: BoundingBox): Boolean {
    for (cx in (Location.locToBlock(box.minX) shr 4)..(Location.locToBlock(box.maxX) shr 4)) {
        for (cz in (Location.locToBlock(box.minZ) shr 4)..(Location.locToBlock(box.maxZ) shr 4)) {
            if (!isChunkLoaded(cx, cz)) return false
        }
    }
    return true
}

internal fun World.clearRoadBox(box: BoundingBox) = loaded(box) && !hasCollisionsIn(box)

/** Bisect only ambiguous spans. Each probe covers its entire substep, including thin obstacles. */
internal fun World.clearRoadPath(start: BoundingBox, dx: Double, dz: Double, splits: Int = 4): Boolean {
    if (clearRoadBox(start.clone().expandDirectional(dx, 0.0, dz))) return true
    if (splits == 0) return false
    return clearRoadPath(start, dx * .5, dz * .5, splits - 1) &&
        clearRoadPath(start.clone().shift(dx * .5, 0.0, dz * .5), dx * .5, dz * .5, splits - 1)
}

private fun RoadGeometry.slideRoadMotion(at: Location, current: RoadDrive, desired: RoadDrive): RoadMotion {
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
