package ru.arc.mounts

import org.bukkit.Fluid
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.util.BoundingBox
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.withSign

internal data class CraftMotion(val drive: CraftDrive, val velocity: MotionVector)

/**
 * The physical cabin includes the pilot and the carrier. Narrower sections allow a raised
 * nose or tail to clear a low quay. Sweep the entire length during yaw changes too.
 */
internal class CraftHull(val craft: Craft) {
    private val jet = craft == Craft.JET
    private val sections = if (jet) JET else SUBMARINE

    private data class Section(
        val z: Double, val half: Double, val bottom: Double, val top: Double, val side: Double = 0.0,
    ) {
        fun box(at: Location, axis: MotionVector, low: Double = bottom, high: Double = top): BoundingBox {
            val x = at.x + axis.x * z + axis.z * side
            val y = at.y
            val z = at.z + axis.z * z - axis.x * side
            return BoundingBox(x - half, y + low, z - half, x + half, y + high, z + half)
        }
    }

    /** Block collision checks exclude the world border. Check the extremities as well as the seat. */
    private class Clearance(val world: World) {
        private val center = world.worldBorder.center
        private val radius = world.worldBorder.size * .5
        fun clear(box: BoundingBox): Boolean =
            box.minX >= center.x - radius && box.maxX <= center.x + radius &&
            box.minZ >= center.z - radius && box.maxZ <= center.z + radius && world.clearRoadBox(box)
    }

    /** Test water specifically. Lava also satisfies Block.isLiquid and must not qualify. */
    fun waterAt(at: Location, delta: MotionVector = MotionVector.ZERO, depth: Double = 0.0): Boolean {
        val x = Location.locToBlock(at.x + delta.x)
        val y = Location.locToBlock(at.y + delta.y + depth)
        val z = Location.locToBlock(at.z + delta.z)
        val world = at.world
        if (!world.isChunkLoaded(x shr 4, z shr 4) || y !in world.minHeight until world.maxHeight) return false
        val fluid = world.getFluidData(x, y, z)
        if (fluid.fluidType != Fluid.WATER && fluid.fluidType != Fluid.FLOWING_WATER) return false
        // A flowing sheet can occupy as little as a ninth of its block. Neither the keel
        // nor the waterline can float in the empty part above it.
        val height = fluid.computeHeight(Location(world, x.toDouble(), y.toDouble(), z.toDouble()))
        return at.y + delta.y + depth < y + height.toDouble()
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
        val space = Clearance(at.world)
        return sections.all { space.clear(it.box(at, axis)) }
    }

    fun move(
        at: Location, current: CraftDrive, desired: CraftDrive, limit: Double, ceiling: Double,
    ): CraftMotion {
        val world = at.world
        val space = Clearance(world)
        val previousAxis = current.forward
        val axis = desired.forward
        val turning = desired.yaw != current.yaw
        // Smooth a glancing strike into a slide. A turn that would sweep a tail into a
        // wall is dropped independently, so backing out is still possible.
        val turn = turning && sections.all {
            space.clear(it.box(at, previousAxis).union(it.box(at, axis)))
        }
        val next = if (turn || !turning) desired else desired.copy(yaw = current.yaw, rudder = 0f)
        val direction = if (turn) axis else previousAxis
        val requested = next.velocity(limit)
        val wanted = requested.copy(y = min(requested.y, (ceiling - at.y).coerceAtLeast(0.0)))
        if (wanted == MotionVector.ZERO) return CraftMotion(next.copy(rise = 0.0), wanted)

        fun obstructed(delta: MotionVector): Boolean {
            val end = at.clone().add(delta.x, delta.y, delta.z)
            if (end.y < world.minHeight || !world.worldBorder.isInside(end)) return true
            // Reject an attempt to surface or move ashore before scanning the whole hull.
            if (!jet && !canFloat(end)) return true
            for (section in sections) {
                val swept = section.box(at, direction).expandDirectional(delta.x, delta.y, delta.z)
                if (!space.clear(swept)) return true
            }
            return jet && waterAt(at, delta, .01)
        }

        var safe = constrainVelocity(wanted, ::obstructed)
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
        // Preserve the climb budget, but a wall must dissipate the blocked component.
        // Otherwise even a slow scrape launches the pilot forward at the far corner.
        val speed = if (safe.horizontalLength + 1e-6 < wanted.horizontalLength) {
            safe.horizontalLength.withSign(next.speed)
        } else next.speed
        return CraftMotion(next.copy(speed = speed, rise = safe.y), safe)
    }

    companion object {
        const val DRAFT = .76
        private val WHEELS = listOf(
            Section(1.172, .2, .008, .66),
            Section(-1.757, .21, .008, .66, -.826), Section(-1.757, .21, .008, .66, .826),
        )
        private val JET = listOf(
            Section(0.0, .7, .008, 2.36),
            Section(1.17, .61, .57, 1.52), Section(2.26, .55, .82, 1.35),
            Section(-1.48, .98, .5, 1.59), Section(-3.23, .86, .55, 1.60),
            Section(-1.93, .69, .81, 1.2, 1.79), Section(-1.93, .69, .81, 1.2, -1.79),
        ) + WHEELS
        private val SUBMARINE = listOf(
            Section(0.0, .985, .008, 2.37), Section(1.52, .87, .18, 1.77), Section(-1.52, .87, .18, 1.85),
        )
    }
}
