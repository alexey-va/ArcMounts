package ru.arc.mounts

import org.bukkit.Location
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

internal class RoadTurn(val tangent: MotionVector, val normal: MotionVector) {
    var sliding = false
    var leaving = false

    // Looking along the opposite side of the same wall also requests an exit.
    fun steeringAway(aim: MotionVector) = aim.dot(normal) <= .01 || aim.dot(tangent) < -.4
}

internal fun RoadGeometry.constrainRoadMotion(
    at: Location, current: RoadDrive, desired: RoadDrive, input: MountInputState, landed: Boolean = false,
): RoadMotion {
    checkStepSeat = false
    val pending = rollOut
    rollOut = null
    if (pending != null && pending.world === at.world && abs(pending.y - at.y) < .01) {
        easeOut(at, pending, current, desired, input)?.let { return it }
    }
    val checkCurb = landed || input.forwardAxis != 0.0 && retryTicks == 0
    val motion = planRoadMotion(at, current, desired, input)
    val travel = protectSeat(at, current.yaw, motion, input.forwardAxis * desired.speed > 0.0)
    if (!checkCurb || motion.velocity != MotionVector.ZERO) return travel
    // On landing, a wheel can already overlap a high curb. Every swept box
    // then includes that contact, even while reversing. Ease the rider out
    // on the same level with the same clearance checks as reboarding.
    if (!overhangCaught(at, current.yaw) || !at.ground(at.x, at.z)) return motion
    val origin = at.clone().also { it.yaw = current.yaw }
    val road = boardingSpot(origin) { exit ->
        if (exit.y != at.y) return@boardingSpot false
        val delta = MotionVector(exit.x - at.x, 0.0, exit.z - at.z)
        val direction = delta * (1.0 / delta.horizontalLength)
        hasShoulder(at, direction, delta.horizontalLength) && wheelsSupported(exit, current.yaw, direction) &&
            clearExit(at, current.yaw, delta)
    } ?: return motion
    return easeOut(at, road, current, desired, input) ?: motion
}

private fun RoadGeometry.easeOut(
    at: Location, road: Location, current: RoadDrive, desired: RoadDrive, input: MountInputState,
): RoadMotion? {
    val delta = MotionVector(road.x - at.x, 0.0, road.z - at.z)
    val left = delta.horizontalLength
    if (left < .001 || left > 1.501 || !fits(road, current.yaw)) return null
    val direction = delta * (1.0 / left)
    if (!hasShoulder(at, direction, left) || !wheelsSupported(road, current.yaw, direction) ||
        !clearExit(at, current.yaw, delta)) return null
    val pushing = input.forwardAxis != 0.0 && desired.speed != 0.0
    val distance = minOf(left, if (pushing) minOf(.25, abs(desired.speed)) else .20)
    if (distance + .001 < left) rollOut = road
    bypass = null
    wallCourse = null
    retryTicks = 0
    val speed = if (pushing) distance.withSign(desired.speed) else 0.0
    return RoadMotion(current.copy(speed = speed), direction * distance)
}

private fun RoadGeometry.planRoadMotion(
    at: Location, current: RoadDrive, desired: RoadDrive, input: MountInputState,
): RoadMotion {
    val gaze = desired.lookTarget
    val turn = bypass?.takeIf { gaze == null || abs((gaze - it.yaw + 180f).mod(360f) - 180f) < 12f }
    // Discard a pending return to the camera heading if the rider switches to keys.
    // Keep the support check during a lift or brake, until the vehicle stops.
    val course = wallCourse?.takeUnless { it.leaving && gaze == null && input.forwardAxis > 0.0 }
    val retry = retryTicks
    bypass = null
    wallCourse = null
    retryTicks = 0
    if (desired.speed == 0.0) return RoadMotion(desired, MotionVector.ZERO)
    if (input.left || input.right || desired.steering != 0f || gaze == null && desired.yaw != current.yaw) {
        return slideRoadMotion(at, current, desired)
    }
    // Keep checking the arc while rolling forward, even before first contact.
    // Releasing W or braking takes several ticks to stop a fast vehicle.
    val coasting = course != null && desired.speed > 0.0 && input.forwardAxis <= 0.0
    if (!coasting && input.forwardAxis * desired.speed <= 0.0) return slideRoadMotion(at, current, desired)
    if (desired.speed > 0.0 && course != null) {
        val aim = gaze?.let { RoadDrive(it).forward }
        if (course.leaving || aim != null && !course.blocksLook(this, at, current, desired, aim)) {
            return leaveWall(at, current, desired, course, aim)
        }
        // Never hand an automatically chosen heading back to unrestricted
        // motion at the edge of a bridge. A/D and reverse remain available.
        if (!hasShoulder(at, course.tangent, maxOf(1.0, desired.speed))) {
            if (!coasting) wallCourse = course
            return RoadMotion(current.copy(speed = 0.0), MotionVector.ZERO)
        }
        followWall(at, current, desired, course)?.let { return it }
        // A second wall may offer another supported exit. Never fall through
        // to an untested lateral slide when the outside wheel has lost ground.
        if (!coasting) {
            startWallTurn(at, current, desired, slideRoadMotion(at, current, desired))?.let { return it }
            wallCourse = course
        }
        return RoadMotion(current.copy(speed = 0.0), MotionVector.ZERO)
    }
    if (turn != null && turn.forward == (desired.speed > 0)) {
        val straight = desired.copy(yaw = turn.yaw)
        follow(at, current, straight, turn)?.let { return it }
        // Unwind at the usual rate if the shoulder has changed. A failed
        // manoeuvre must not permanently consume every subsequent input.
        turn.travelled = turn.length
        follow(at, current, straight, turn)?.let { return it }
    }
    val wanted = desired.forward * desired.speed
    val next = at.clone().add(wanted.x, 0.0, wanted.z)
    val distance = maxOf(abs(desired.speed) * 7.0, 4.0 + 2.0 * clearance)
    if (fitsSweep(at, current.yaw, next, desired.yaw, preview = distance.withSign(desired.speed))) {
        return RoadMotion(desired, wanted)
    }
    val direct = slideRoadMotion(at, current, desired)
    if (retry > 0 && current.speed == 0.0 && direct.drive.speed == 0.0) {
        retryTicks = retry - 1
        return direct
    }
    // A post has a reachable far edge. Take the small S bend and keep the original road.
    if (direct.velocity == wanted || direct.velocity == MotionVector.ZERO) {
        startBypass(at, current, desired, distance)?.let { return it }
    }
    if (desired.speed > 0.0) {
        startWallTurn(at, current, desired, direct)?.let { return it }
    }
    if (direct.drive.speed == 0.0) retryTicks = 5
    return direct
}

/** With a fixed camera, don't steer straight back into the same wall every tick. */
private fun RoadTurn.blocksLook(
    geometry: RoadGeometry, at: Location, current: RoadDrive, desired: RoadDrive, aim: MotionVector,
): Boolean {
    if (steeringAway(aim)) return false
    if (current.forward.dot(tangent) < .9999) return true
    val forward = normal * (maxOf(desired.speed, 1.0) * 3.2)
    val exit = at.clone().add(forward.x, 0.0, forward.z)
    return !geometry.fitsSweep(at, current.yaw, exit, current.yaw)
}

/** Keep the bridge guard until the chassis catches up with the new camera heading. */
private fun RoadGeometry.leaveWall(
    at: Location, current: RoadDrive, desired: RoadDrive, turn: RoadTurn, aim: MotionVector?,
): RoadMotion {
    fun supported(motion: RoadMotion): Boolean {
        val delta = motion.velocity
        val end = at.clone().add(delta.x, 0.0, delta.z)
        val side = turn.tangent
        return end.ground(end.x, end.z) && wheelsSupported(end, motion.drive.yaw, side) &&
            (current.yaw == motion.drive.yaw || wheelsSupported(end, current.yaw, side))
    }
    fun drift(delta: MotionVector): RoadMotion? {
        val end = at.clone().add(delta.x, 0.0, delta.z)
        fun tryHeading(yaw: Float): RoadMotion? {
            val step = RoadMotion(desired.copy(yaw = yaw, speed = delta.horizontalLength), delta)
            return step.takeIf { supported(it) && fitsSweep(at, current.yaw, end, yaw) }
        }
        // The rotation happens before the carrier moves. Free a pinned nose on the old heading first.
        return tryHeading(desired.yaw) ?: if (desired.yaw != current.yaw) tryHeading(current.yaw) else null
    }
    turn.leaving = true
    wallCourse = turn
    val normal = turn.normal
    val axis = desired.forward
    val aligned = aim != null && axis.dot(aim) > .99999999
    if (aim != null && !aligned && turn.steeringAway(aim)) {
        val wanted = axis * desired.speed
        val inward = wanted.dot(normal)
        // Preserve the tangential component as the nose swings across the wall.
        // Moving the other way at full speed before the car has turned can pin the outside corner.
        if (inward > .001) drift(wanted + normal * (-inward - minOf(.18, inward)))?.let { return it }
    }
    val motion = slideRoadMotion(at, current, desired)
    // A clipped tail may need a translation before the new yaw fits. Keep the safe pivot
    // when it actually moves towards the gaze, never a slide back along the old course.
    val pivoting = aim != null && motion.velocity.dot(aim) > .05 * desired.speed
    if (motion.velocity != MotionVector.ZERO && (motion.drive.yaw == desired.yaw || pivoting) && supported(motion)) {
        if (aligned && motion.drive.yaw == desired.yaw) wallCourse = null
        return motion
    }
    // Ease back from the lip while turning. A stationary turn can leave a wheel over the edge.
    if (aim != null) drift((turn.tangent + normal) * -minOf(.18, desired.speed * .5))?.let { return it }
    return RoadMotion(current.copy(speed = 0.0), MotionVector.ZERO)
}

/** Once a long wall is confirmed, turn the actual chassis onto the open axis.
 *  Steering or reversing cancels the course immediately. */
private fun RoadGeometry.startWallTurn(
    at: Location, current: RoadDrive, drive: RoadDrive, direct: RoadMotion,
): RoadMotion? {
    val axis = drive.forward
    val wanted = axis * drive.speed
    // Allow room for the first few degrees of the arc, even at full throttle.
    val look = if (direct.velocity == wanted) drive.copy(speed = drive.speed * 3.2) else drive
    val blocked = if (look == drive) direct else slideRoadMotion(at, current, look)
    if (blocked.velocity == axis * look.speed) return null
    val contact = at.clone().add(axis.x * look.speed, 0.0, axis.z * look.speed)
    if (!at.world.loaded(leadingBox(contact, look))) return null

    val projection = blocked.velocity
    val alongX = if (projection.horizontalLength > 1e-6) abs(projection.x) > abs(projection.z) else abs(axis.z) >= abs(axis.x)
    val along = if (alongX) MotionVector(1.0.withSign(axis.x), 0.0, 0.0) else MotionVector(0.0, 0.0, 1.0.withSign(axis.z))
    // A one-tick brush at the very end of a fence should not take the wheel.
    if (projection.horizontalLength > .65 * look.speed) {
        val past = at.clone().add(along.x * 2.75, 0.0, along.z * 2.75)
        val probe = axis * look.speed
        if (fitsSweep(past, drive.yaw, past.clone().add(probe.x, 0.0, probe.z), drive.yaw)) return null
    }
    fun begin(side: MotionVector): RoadMotion? {
        val room = maxOf(2.0, drive.speed * 1.5)
        val exit = at.clone().add(side.x * room, 0.0, side.z * room)
        if (!fitsSweep(at, current.yaw, exit, current.yaw) || !hasShoulder(at, side, room)) return null
        val normal = if (side.x != 0.0) MotionVector(0.0, 0.0, 1.0.withSign(axis.z))
            else MotionVector(1.0.withSign(axis.x), 0.0, 0.0)
        return followWall(at, current, drive, RoadTurn(side, normal))
    }
    // Prefer a supported short exit, then a longer road along the wall.
    // Air beyond a bridge railing must never win over a road.
    fun exitQuality(side: MotionVector): Int {
        val reach = 3.4 + clearance + shoulder
        if (!hasShoulder(at, side, reach)) return -1
        val offset = side * reach
        val lane = at.clone().add(offset.x, 0.0, offset.z)
        val through = axis * (look.speed + 1.0)
        return if (fitsSweep(lane, drive.yaw, lane.clone().add(through.x, 0.0, through.z), drive.yaw)) 1 else 0
    }
    val square = abs(axis.x * along.x + axis.z * along.z) < .035
    val preferred = if (square && exitQuality(along * -1.0) > exitQuality(along)) along * -1.0 else along
    return begin(preferred) ?: if (projection.horizontalLength < .45 * look.speed) begin(preferred * -1.0) else null
}

private fun RoadGeometry.followWall(
    at: Location, current: RoadDrive, drive: RoadDrive, turn: RoadTurn,
): RoadMotion? {
    val side = turn.tangent
    val time = if (bike) BIKE_TURN else CAR_TURN
    val away = turn.normal * -1.0
    val yaw = MountMotion.facingYaw(side, current.yaw, time, 1.0)
    val heading = drive.copy(yaw = yaw)
    val axis = heading.forward
    val distance = drive.speed
    fun attempt(travel: MotionVector, steer: RoadDrive = heading): RoadMotion? {
        val end = at.clone().add(travel.x, 0.0, travel.z)
        if (!fitsSweep(at, current.yaw, end, steer.yaw)) return null
        if (!end.ground(end.x, end.z)) return null
        // At a bridge edge, check the visible tyres in both poses. The
        // display can still be pointing one tick behind the carrier.
        if (!wheelsSupported(end, steer.yaw, side) ||
            steer.yaw != current.yaw && !wheelsSupported(end, current.yaw, side)) return null
        if (!bike && travel.x * away.x + travel.z * away.z < -.01) {
            val nose = leadingBox(end, steer).union(leadingBox(end, current))
            if (!end.world.clearRoadBox(nose.expandDirectional(-away.x * .36, 0.0, -away.z * .36))) return null
        }
        if (drive.lookTarget != null || steer.yaw != MountMotion.facingYaw(side, steer.yaw, time, 1.0) ||
            !hasShoulder(end, side, maxOf(2.0, distance * 1.5))) wallCourse = turn
        return RoadMotion(steer.copy(speed = travel.horizontalLength), travel)
    }
    // Take the arc while there is space. At contact keep tangential momentum
    // instead of accelerating into the wall or instantly snapping ninety degrees.
    if (!turn.sliding) attempt(axis * distance)?.let { return it }
    // Project the impact once. Keep accelerating along the same tangent until
    // aligned, even if the nose briefly clears the lip of a step mid-turn.
    val tangent = if (turn.sliding) 1.0 else (axis.x * side.x + axis.z * side.z).coerceIn(.18, 1.0)
    turn.sliding = true
    val drift = side * (distance * tangent)
    attempt(drift)?.let { return it }
    // The asymmetric driver's seat can put the outside corner in the wall
    // before Paper moves the carrier. Make a little space, then resume the turn.
    val back = minOf(.18, distance * .5)
    return attempt(side * minOf(drift.horizontalLength, distance * .8) + away * back, drive.copy(yaw = current.yaw))
}

private val BIKE_TURN = java.time.Duration.ofMillis(375)
private val CAR_TURN = java.time.Duration.ofMillis(500)

private fun RoadGeometry.wheelsSupported(end: Location, yaw: Float, side: MotionVector): Boolean {
    val margin = if (bike) .45 else .59
    for (part in parts) {
        if (!part.wheel) continue
        val wheel = offset(part.x, 0f, part.z, yaw)
        val x = end.x + wheel.x
        val z = end.z + wheel.z
        if (!end.ground(x, z) || !end.ground(x + side.x * margin, z + side.z * margin)) return false
    }
    return true
}

private fun RoadGeometry.hasShoulder(at: Location, side: MotionVector, room: Double): Boolean {
    var distance = room + if (bike) 0.0 else .9
    while (distance > 0.0) {
        if (!at.ground(at.x + side.x * distance, at.z + side.z * distance)) return false
        distance -= .65
    }
    return at.ground(at.x, at.z)
}

private fun Location.ground(x: Double, z: Double): Boolean {
    val foot = BoundingBox(x - .04, y - .56, z - .04, x + .04, y - .01, z + .04)
    return world.loaded(foot) && world.hasCollisionsIn(foot)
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
                    // A diagonal lane can clear the first corner but run straight into the
                    // same fence as soon as the steering returns to the camera heading.
                    if (drive.lookTarget != null && minOf(abs(along.x), abs(along.z)) > .035) {
                        val exit = along * maxOf(2.5, 3.2 * abs(drive.speed))
                        if (!world.clearRoadPath(lane, exit.x, exit.z)) continue
                    }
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
            if (travel == MotionVector.ZERO || !fitsLevel(travel)) return null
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
    if (!at.ground(at.x, at.z)) return false
    val outer = if (bike) 0.0 else .9 * side
    val x = front.centerX + across.x * outer
    val z = front.centerZ + across.z * outer
    // Sample the outside wheel's support back from the exit to the approach.
    // During the turn only the new wheel position needs rechecking.
    var back = 0.0
    while (back <= approach) {
        if (!at.ground(x - along.x * back, z - along.z * back)) return false
        back += .85
    }
    return true
}

private fun RoadGeometry.slideRoadMotion(at: Location, current: RoadDrive, desired: RoadDrive): RoadMotion {
    val wanted = desired.forward * desired.speed
    val trial = at.clone()
    fun clear(delta: MotionVector, yaw: Float): Boolean {
        trial.x = at.x + delta.x
        trial.z = at.z + delta.z
        return fitsSweep(at, current.yaw, trial, yaw)
    }

    fun slide(yaw: Float): MotionVector {
        if (clear(wanted, yaw)) return wanted
        // The combined step has already failed. Only probe the remaining axes.
        return constrainVelocity(wanted) { delta ->
            (delta.x == wanted.x && delta.z == wanted.z) || !clear(delta, yaw)
        }
    }

    fun withLock(travel: MotionVector, yaw: Float): MotionVector {
        // At very low speed a pinned bumper otherwise consumes the turn
        // every other tick. Spend a little of the throttle along the free axis.
        val drift = .42 * abs(desired.speed * desired.steering)
        if (travel == MotionVector.ZERO || travel.horizontalLength >= drift) return travel
        val shifted = travel * (drift / travel.horizontalLength)
        return if (clear(shifted, yaw)) shifted else travel
    }
    var heading = desired.yaw
    var travel = withLock(slide(heading), heading)
    if (travel == wanted) return RoadMotion(desired, wanted)
    if (travel == MotionVector.ZERO && heading != current.yaw) {
        // Steering away can swing the other end into the wall. Try a turn around
        // that end, then keep the previous heading until the turn fits.
        val pivot = pivotTravel(current.yaw, desired)
        if (pivot != null) {
            if (clear(pivot, heading)) return RoadMotion(desired, pivot)
            // Velocity is applied after rotation. Release the pinned end before turning.
            if (clear(pivot, current.yaw)) return RoadMotion(desired.copy(yaw = current.yaw), pivot)
        }
        travel = withLock(slide(current.yaw), current.yaw)
        if (!bike && travel != MotionVector.ZERO) {
            // At a head-on stop the off-centre driver's seat can push the nose into the wall
            // on just one steering lock. Keep the centre of the body on the clear axis.
            val centre = offset(0f, 0f, 0f, current.yaw).sub(offset(0f, 0f, 0f, heading))
            val turn = if (travel.z == 0.0) travel.copy(z = centre.z.toDouble()) else travel.copy(x = centre.x.toDouble())
            if (turn.horizontalLength <= abs(desired.speed)) {
                val turnSpeed = turn.horizontalLength.withSign(desired.speed)
                if (clear(turn, heading)) return RoadMotion(desired.copy(speed = turnSpeed), turn)
                if (clear(turn, current.yaw)) return RoadMotion(desired.copy(yaw = current.yaw, speed = turnSpeed), turn)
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
