package ru.arc.mounts

import org.bukkit.Location
import org.bukkit.World
import org.bukkit.util.BoundingBox

/** Block collision checks exclude the world border. Check the extremities as well as the seat. */
internal class VehicleClearance(private val world: World) {
    private val center = world.worldBorder.center
    private val radius = world.worldBorder.size * .5
    fun inside(box: BoundingBox): Boolean =
        box.minX >= center.x - radius && box.maxX <= center.x + radius &&
        box.minZ >= center.z - radius && box.maxZ <= center.z + radius

    fun clear(box: BoundingBox) = inside(box) && world.clearRoadBox(box)

    fun path(box: BoundingBox, delta: MotionVector): Boolean {
        val span = box.clone().expandDirectional(delta.x, delta.y, delta.z)
        return inside(span) && world.clearRoadPath(box, delta.x, delta.z, splits = 6, dy = delta.y)
    }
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
internal fun World.clearRoadPath(
    start: BoundingBox, dx: Double, dz: Double, splits: Int = 4, dy: Double = 0.0,
): Boolean {
    if (clearRoadBox(start.clone().expandDirectional(dx, dy, dz))) return true
    // An axial sweep is exact. Only a diagonal can include empty corners.
    if (splits == 0 || (dx == 0.0 && dz == 0.0) || (dy == 0.0 && (dx == 0.0 || dz == 0.0))) return false
    val half = start.clone().shift(dx * .5, dy * .5, dz * .5)
    return clearRoadPath(start, dx * .5, dz * .5, splits - 1, dy * .5) &&
        clearRoadPath(half, dx * .5, dz * .5, splits - 1, dy * .5)
}

/** A loaded sweep hit above the usual single block. Check for a riser, not
 * a floating slab, and leave the actual ascent to the native step attribute. */
internal fun World.roadStep(box: BoundingBox, y: Double, limit: Double, headroom: Double): Double? {
    val probe = box.clone()
    fun hit(bottom: Double, top: Double) =
        hasCollisionsIn(probe.resize(box.minX, y + bottom, box.minZ, box.maxX, y + top, box.maxZ))
    // Reject a tall wall cheaply at the default height. With a higher limit a
    // block at the limit can instead be a ceiling above a lower, usable step.
    if (limit <= 2.0 && hit(limit, limit + .01)) return null
    if (!hit(.01, .02) || !hit(.50, .51) || !hit(1.0, 1.01)) return null
    // Stop at the first gap, even with a higher setting. A roof is not another step.
    var upper = minOf(1.5, limit)
    while (upper < limit && hit(upper, upper + .01)) upper = minOf(upper + .5, limit)
    // Common full blocks avoid the extra probes needed for stairs and slabs.
    if (!hit(upper - .001, upper)) {
        var lower = upper - .5
        repeat(3) {
            val mid = (lower + upper) * .5
            if (hit(mid, upper)) lower = mid else upper = mid
        }
    }
    return upper.takeUnless { hit(it, it + headroom) }
}
