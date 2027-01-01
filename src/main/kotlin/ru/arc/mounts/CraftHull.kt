package ru.arc.mounts

import org.bukkit.Fluid
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.util.BoundingBox
import java.time.Duration
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.withSign

internal data class CraftMotion(val drive: CraftDrive, val velocity: MotionVector)

/**
 * The physical cabin includes the pilot and the carrier. Narrower sections allow a raised
 * nose or tail to clear a low quay. Sweep the entire length during yaw changes too.
 */
internal class CraftHull(val craft: Craft) {
    private val jet = craft == Craft.JET
    private val sections = if (jet) JET else SUBMARINE
    private var wallCourse: WallCourse? = null
    private var bypass: Bypass? = null

    private data class Bypass(val start: Location, val axis: MotionVector, val side: MotionVector, val shift: Double)
    private data class WallCourse(val side: MotionVector, val normal: MotionVector)

    private data class Section(
        val z: Double, val half: Double, val bottom: Double, val top: Double, val side: Double = 0.0,
    ) {
        fun box(at: Location, axis: MotionVector, low: Double = bottom, high: Double = top): BoundingBox {
            val x = at.x + axis.x * z + axis.z * side
            val y = at.y
            val z = at.z + axis.z * z - axis.x * side
            return BoundingBox(x - half, y + low, z - half, x + half, y + high, z + half)
        }

        fun sweep(at: Location, from: MotionVector, to: MotionVector): BoundingBox {
            val start = box(at, from)
            if (from == to) return start
            val end = box(at, to)
            // A wing crossing the centreline reaches its furthest extent between poses.
            val x0 = start.centerX - at.x
            val z0 = start.centerZ - at.z
            if (x0 * (end.centerX - at.x) < 0) {
                start.union(at.x, start.minY, at.z + (hypot(z, side) + half).withSign(z0))
            }
            if (z0 * (end.centerZ - at.z) < 0) {
                start.union(at.x + (hypot(z, side) + half).withSign(x0), start.minY, at.z)
            }
            return start.union(end)
        }

        /** The outer corner of a turn's bounding box need not lie on the arc of a wing. */
        fun canTurn(at: Location, from: MotionVector, to: MotionVector, space: VehicleClearance, splits: Int = 6): Boolean {
            if (space.clear(sweep(at, from, to))) return true
            if (splits == 0 || !space.clear(box(at, to))) return false
            val middle = (from + to).normalizedHorizontal()
            return canTurn(at, from, middle, space, splits - 1) && canTurn(at, middle, to, space, splits - 1)
        }
    }

    /** Test water specifically. Lava also satisfies Block.isLiquid and must not qualify. */
    fun waterAt(at: Location, delta: MotionVector = MotionVector.ZERO, depth: Double = 0.0): Boolean {
        val y = at.y + delta.y + depth
        return y < waterLevel(at.world, at.x + delta.x, y, at.z + delta.z)
    }

    private fun waterLevel(world: World, px: Double, py: Double, pz: Double): Double {
        val x = Location.locToBlock(px)
        val y = Location.locToBlock(py)
        val z = Location.locToBlock(pz)
        if (y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(x shr 4, z shr 4)) {
            return Double.NEGATIVE_INFINITY
        }
        val fluid = world.getFluidData(x, y, z)
        if (fluid.fluidType != Fluid.WATER && fluid.fluidType != Fluid.FLOWING_WATER) return Double.NEGATIVE_INFINITY
        // A flowing sheet can occupy as little as a ninth of its block. Neither the keel
        // nor the waterline can float in the empty part above it.
        val height = fluid.computeHeight(Location(world, x.toDouble(), y.toDouble(), z.toDouble()))
        return y + height.toDouble()
    }

    /** Visit every crossed cell, including a short diagonal crossing and a partial flowing layer. */
    private fun validWaterPath(at: Location, delta: MotionVector, depth: Double): Boolean {
        fun firstEdge(p: Double, d: Double) = when {
            d > 0 -> (floor(p) + 1 - p) / d
            d < 0 -> (floor(p) - p) / d
            else -> Double.POSITIVE_INFINITY
        }
        val y = at.y + depth
        var tx = firstEdge(at.x, delta.x)
        var ty = firstEdge(y, delta.y)
        var tz = firstEdge(at.z, delta.z)
        var from = 0.0
        while (from < 1.0) {
            val boundary = minOf(tx, ty, tz)
            val to = minOf(boundary, 1.0)
            if (to > from) {
                val mid = (from + to) * .5
                val level = waterLevel(at.world, at.x + delta.x * mid, y + delta.y * mid, at.z + delta.z * mid)
                // Check the lowest point of a flight or the highest point of a dive in this cell.
                val start = y + delta.y * from
                val end = y + delta.y * to
                if (jet && minOf(start, end) < level) return false
                if (!jet && (maxOf(start, end) > level || start == end && end == level)) return false
                if (boundary > 1.0) return jet || end < level
            }
            if (tx == to) tx += abs(1 / delta.x)
            if (ty == to) ty += abs(1 / delta.y)
            if (tz == to) tz += abs(1 / delta.z)
            from = to
        }
        // The end itself may be the first point in a new block.
        return waterAt(at, delta, depth) != jet
    }

    fun canFloat(at: Location) = waterAt(at, depth = .04) && waterAt(at, depth = DRAFT)

    fun aboveGround(at: Location, distance: Double): Boolean {
        val box = BoundingBox(at.x - .56, at.y - distance, at.z - .56, at.x + .56, at.y + .008, at.z + .56)
        fun supported(area: BoundingBox) = at.world.loaded(area) && at.world.hasCollisionsIn(area)
        if (supported(box)) return true
        val axis = CraftDrive(at.yaw).forward
        return WHEELS.any { supported(it.box(at, axis, -distance, .008)) }
    }

    fun fits(at: Location, yaw: Float): Boolean {
        val axis = CraftDrive(yaw).forward
        val space = VehicleClearance(at.world)
        return sections.all { space.clear(it.box(at, axis)) }
    }

    fun move(
        at: Location, current: CraftDrive, desired: CraftDrive, limit: Double, ceiling: Double, assist: Boolean = false,
    ): CraftMotion {
        val automatic = assist && desired.speed > 0
        val course = wallCourse.takeIf { automatic }
        val bend = bypass.takeIf { automatic }
        wallCourse = null
        bypass = null
        val world = at.world
        val space = VehicleClearance(world)
        val previousAxis = current.forward
        val axis = desired.forward
        val turning = desired.yaw != current.yaw
        // Smooth a glancing strike into a slide. A turn that would sweep a tail into a
        // wall is dropped independently, so backing out is still possible.
        val turn = turning && sections.all { it.canTurn(at, previousAxis, axis, space) }
        val next = if (turn || !turning) desired else desired.copy(yaw = current.yaw, rudder = 0f)
        val direction = if (turn) axis else previousAxis
        // When looking away from a wall the wing may need room before it can swing.
        // Try the intended step with the existing hull orientation in that case.
        val requested = if (automatic && desired.lookTarget != null) desired.velocity(limit) else next.velocity(limit)
        val wanted = requested.copy(y = min(requested.y, (ceiling - at.y).coerceAtLeast(0.0)))
        if (wanted == MotionVector.ZERO) return CraftMotion(next.copy(rise = 0.0), wanted)

        // Extend the normal level-flight checks. No extra block queries on an open course.
        val look = if (automatic && course == null && bend == null && !turning && wanted.y == 0.0) {
            direction * maxOf(if (jet) 11.0 else 7.0, 5 * wanted.horizontalLength + 2.5)
        } else null
        var obstacle = false
        fun obstructed(delta: MotionVector, facing: MotionVector = direction): Boolean {
            val end = at.clone().add(delta.x, delta.y, delta.z)
            if (end.y < world.minHeight || !world.worldBorder.isInside(end)) return true
            if (!jet && (!validWaterPath(at, delta, .04) || !validWaterPath(at, delta, DRAFT))) return true
            for (section in sections) {
                val box = section.sweep(at, previousAxis, facing)
                if (look != null && !obstacle && delta == wanted &&
                    (section === sections.first() || section.side != 0.0 && section.bottom > .7)) {
                    if (space.path(box, look)) continue
                    obstacle = true
                }
                if (!space.path(box, delta)) return true
            }
            return jet && !validWaterPath(at, delta, .01)
        }

        var safe = constrainVelocity(wanted) { obstructed(it) }
        // Do not hover a whole velocity step above the runway or below the surface.
        // Narrow just the last blocked vertical step, leaving horizontal travel untouched.
        val probe = .005.withSign(wanted.y)
        if (safe.y == 0.0 && abs(wanted.y) > .005 && !obstructed(safe.copy(y = probe))) {
            var free = probe
            var blocked = wanted.y
            repeat(6) {
                val mid = (free + blocked) * .5
                if (obstructed(safe.copy(y = mid))) blocked = mid else free = mid
            }
            safe = safe.copy(y = free)
        }
        val blocked = safe.horizontalLength + 1e-6 < wanted.horizontalLength
        if (automatic && wanted.horizontalLength > 1e-6) {
            val glancing = blocked && safe.horizontalLength >= .7 * wanted.horizontalLength
            val gaze = desired.lookTarget?.takeIf { blocked || course != null || bend != null }
                ?.let { CraftDrive(it).forward }
            val route = when {
                bend != null -> bend.takeIf { gaze == null || it.axis.x * gaze.x + it.axis.z * gaze.z > .98 }
                obstacle && look != null && !glancing -> findBypass(at, direction, look, space)
                else -> null
            }
            if (route != null) {
                followBypass(at, current, route, wanted.horizontalLength, safe.y, ::obstructed)?.let { return it }
            }
            if (blocked || course != null) {
                followWall(current, course, gaze, wanted, safe, ::obstructed)?.let { return it }
            }
        }
        // Preserve the climb budget, but a wall must dissipate the blocked component.
        // Otherwise even a slow scrape launches the pilot forward at the far corner.
        val speed = if (blocked) {
            safe.horizontalLength.withSign(next.speed)
        } else next.speed
        return CraftMotion(next.copy(speed = speed, rise = safe.y), safe)
    }

    /** A post has a nearby clear parallel course. A long wall has none. */
    private fun findBypass(at: Location, axis: MotionVector, look: MotionVector, space: VehicleClearance): Bypass? {
        val across = MotionVector(axis.z, 0.0, -axis.x)
        val width = sections.maxOf { abs(it.side) + it.half * (abs(axis.x) + abs(axis.z)) }
        val through = look + axis * if (jet) 4.2 else 2.4
        // On a square approach check one more lane for a nearby wall end.
        // Keep glancing turns in the direction the pilot is already travelling.
        val shifts = if (min(abs(axis.x), abs(axis.z)) < .035) {
            doubleArrayOf(width * .6, width + .9, width + 3.1)
        } else doubleArrayOf(width * .6, width + .9)
        for (shift in shifts) for (sign in -1..1 step 2) {
            val side = across * sign.toDouble()
            val lane = at.clone().add(side.x * shift, 0.0, side.z * shift)
            if (!sections.all { space.path(it.box(lane, axis), through) }) continue
            if (!jet && (!validWaterPath(lane, through, .04) || !validWaterPath(lane, through, DRAFT))) continue
            return Bypass(at.clone(), axis, side, shift)
        }
        return null
    }

    private fun followBypass(
        at: Location, current: CraftDrive, route: Bypass, speed: Double, rise: Double,
        obstructed: (MotionVector, MotionVector) -> Boolean,
    ): CraftMotion? {
        val (start, axis, side, shift) = route
        val remaining = shift - ((at.x - start.x) * side.x + (at.z - start.z) * side.z)
        val aim = if (remaining < .03) axis else axis + side * min(.65, remaining / speed)
        var yaw = MountMotion.facingYaw(aim, current.yaw, QUARTER_TURN, 1.0)
        var facing = CraftDrive(yaw).forward
        var travel = (facing * speed).copy(y = rise)
        if (obstructed(travel, facing)) {
            // Starting close to a post leaves less room than a full-speed arc needs.
            if (remaining < -1.0) return null
            if (obstructed(MotionVector.ZERO, facing)) {
                yaw = current.yaw
                facing = current.forward
            }
            val drift = (side * min(maxOf(.4, remaining), speed * .5)).copy(y = rise)
            travel = drift + axis * (speed * .5)
            if (obstructed(travel, facing)) {
                if (obstructed(drift, facing)) return null
                travel = drift
            }
        }
        if (aim != axis || yaw != MountMotion.facingYaw(axis, yaw, QUARTER_TURN, 1.0)) bypass = route
        return CraftMotion(CraftDrive(yaw, travel.horizontalLength, rise), travel)
    }

    private fun followWall(
        current: CraftDrive, course: WallCourse?, gaze: MotionVector?, wanted: MotionVector, safe: MotionVector,
        obstructed: (MotionVector, MotionVector) -> Boolean,
    ): CraftMotion? {
        val alongX = if (safe.horizontalLength > 1e-6) abs(safe.x) > abs(safe.z) else abs(wanted.z) >= abs(wanted.x)
        val along = course?.side ?: if (alongX) MotionVector(1.0.withSign(wanted.x), 0.0, 0.0)
            else MotionVector(0.0, 0.0, 1.0.withSign(wanted.z))
        val normal = course?.normal ?: if (along.x != 0.0) MotionVector(0.0, 0.0, 1.0.withSign(wanted.z))
            else MotionVector(1.0.withSign(wanted.x), 0.0, 0.0)
        if (gaze != null) {
            if (course != null && gaze.x * along.x + gaze.z * along.z < -.5) {
                // While reversing along the wall the nose sweeps through it. Keep the
                // tangential motion but spend a little thrust on clearance for the tail.
                val yaw = MountMotion.facingYaw(gaze, current.yaw, QUARTER_TURN, 1.0)
                val facing = CraftDrive(yaw).forward
                val inward = (facing.x * normal.x + facing.z * normal.z) * wanted.horizontalLength
                if (yaw == current.yaw || inward <= 0.0) return null
                val drift = (facing * wanted.horizontalLength + normal * (-inward - min(.22, inward))).copy(y = safe.y)
                val heading = when {
                    !obstructed(drift, facing) -> yaw
                    !obstructed(drift, current.forward) -> current.yaw
                    else -> return null
                }
                if (heading != yaw || facing.x * along.x + facing.z * along.z > -.95) wallCourse = course
                return CraftMotion(CraftDrive(heading, drift.horizontalLength, drift.y), drift)
            }
            // Hold the tangent only while the camera still points into this wall.
            if (gaze.x * normal.x + gaze.z * normal.z <= .01) return null
            if (course != null && safe.horizontalLength + 1e-6 >= wanted.horizontalLength &&
                !obstructed(normal * (wanted.horizontalLength + 1.8), current.forward)) return null
        }
        // Lose the normal component once. Start a head-on turn with the lateral share of a 9° step.
        val headOn = course == null && safe.horizontalLength < wanted.horizontalLength * .16
        val distance = when {
            course != null -> wanted.horizontalLength
            headOn -> wanted.horizontalLength * .16
            else -> safe.horizontalLength
        }
        fun follow(side: MotionVector): CraftMotion? {
            // A first nudge into a dead end may fit even when the next tick cannot.
            if (headOn && obstructed(side * maxOf(1.4, wanted.horizontalLength), current.forward)) return null
            val yaw = MountMotion.facingYaw(side, current.yaw, QUARTER_TURN, 1.0)
            val facing = CraftDrive(yaw).forward
            val approach = if (headOn) (facing * (wanted.horizontalLength * .5)).copy(y = safe.y) else null
            var travel = (side * distance).copy(y = safe.y)
            var heading = yaw
            if (approach != null && !obstructed(approach, facing)) {
                travel = approach
            } else if (obstructed(travel, facing)) {
                // Make room for a trailing wing before turning. Never pivot through the wall.
                val shift = min(.4, distance * .5)
                travel = (side * sqrt(distance * distance - shift * shift) + normal * -shift).copy(y = safe.y)
                if (obstructed(travel, current.forward)) return null
                heading = current.yaw
            }
            // Finish aligning even when the retracting nose briefly frees the forward path.
            if (gaze != null || heading != MountMotion.facingYaw(side, heading, QUARTER_TURN, 1.0)) {
                wallCourse = course ?: WallCourse(side, normal)
            }
            return CraftMotion(CraftDrive(heading, travel.horizontalLength, travel.y), travel)
        }
        return follow(along) ?: if (headOn) follow(along * -1.0) else null
    }

    companion object {
        private val QUARTER_TURN = Duration.ofMillis(500)
        const val DRAFT = .76
        private val WHEELS = listOf(
            Section(1.172, .2, .008, .66),
            Section(-1.757, .21, .008, .66, -.826), Section(-1.757, .21, .008, .66, .826),
        )
        private val JET = listOf(
            Section(0.0, .7, .008, 2.36),
            Section(1.17, .61, .57, 1.52), Section(2.26, .55, .82, 1.35),
            Section(-1.48, .98, .5, 1.59), Section(-3.23, .86, .55, 1.60),
            // The position lights on the tips of the mainplanes reach 2.70 blocks either side.
            Section(-1.93, .80, .81, 1.21, 1.90), Section(-1.93, .80, .81, 1.21, -1.90),
            Section(-3.59, .61, .96, 1.08, 1.20), Section(-3.59, .61, .96, 1.08, -1.20),
        ) + WHEELS
        private val SUBMARINE = listOf(
            Section(0.0, .985, .008, 2.37), Section(1.52, .87, .18, 1.77), Section(-1.52, .87, .18, 1.85),
        )
    }
}
