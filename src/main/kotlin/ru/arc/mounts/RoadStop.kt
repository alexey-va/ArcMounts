package ru.arc.mounts

import org.bukkit.Location
import org.bukkit.util.BoundingBox

/** At rest the preview radius can overlap a touching wall by less than .001 blocks. */
internal fun RoadGeometry.seatBox(at: Location): BoundingBox {
    val r = carrierRadius - .001
    return BoundingBox(at.x - r, at.y + .01, at.z - r, at.x + r, at.y + 1.8, at.z + r)
}

/**
 * A branch may have grown over a parked bike. Roll it off the lip of the same
 * step, never through a wall, up a ledge, across a gap or into an unloaded chunk.
 * The caller checks the original interaction and the view of the replacement seat.
 */
internal fun RoadGeometry.boardingSpot(at: Location, visible: (Location) -> Boolean = { true }): Location? {
    val world = at.world
    val body = seatBox(at)
    // A parked display may outlive the floor it was parked on. The whole
    // footprint counts here because a carrier can be resting on the lip.
    val support = BoundingBox(body.minX, at.y - .06, body.minZ, body.maxX, at.y, body.maxZ)
    if (!world.loaded(support) || !world.hasCollisionsIn(support)) return null
    if (fits(at, at.yaw)) return at
    if (!world.clearRoadBox(body)) return null
    val axis = RoadDrive(at.yaw).forward
    val side = MotionVector(axis.z, 0.0, -axis.x)
    val along = listOf(axis * -1.0, axis)
    val exits = listOf(along.first(), side, side * -1.0, axis)
    // At a two-block step the Vesta's tail can project 2.67 blocks past
    // the carrier. Allow the car to roll straight back onto the same road.
    val maxHalfSteps = if (bike) 3 else 6
    for (halfSteps in 1..maxHalfSteps) {
        val longExit = halfSteps > 3
        for (direction in if (longExit) along else exits) {
            val delta = direction * (halfSteps * .5)
            val exit = at.clone().add(delta.x, 0.0, delta.z)
            if (!world.worldBorder.isInside(exit) || !world.clearRoadPath(body, delta.x, delta.z)) continue
            if ((1 until halfSteps).any { n ->
                val x = at.x + direction.x * n * .5
                val z = at.z + direction.z * n * .5
                val depth = if (longExit) .06 else 1.06
                !world.hasCollisionsIn(BoundingBox(x - .1, at.y - depth, z - .1, x + .1, at.y, z + .1))
            }) continue
            val space = body.clone().shift(delta.x, 0.0, delta.z)
            // A recess under a slab is allowed only if the entire descent is clear.
            val maxDrop = if (longExit) 0 else 2
            for (drop in 0..maxDrop) {
                val point = exit.clone().subtract(0.0, .5 * drop, 0.0)
                if (drop > 0 && !world.clearRoadBox(space.clone().expandDirectional(0.0, -.5 * drop, 0.0))) break
                val foot = BoundingBox(point.x - .1, point.y - .06, point.z - .1, point.x + .1, point.y, point.z + .1)
                if (!world.hasCollisionsIn(foot) || !fits(point, at.yaw)) continue
                val chassis = leadingBox(point, RoadDrive(at.yaw, 1.0)).union(leadingBox(point, RoadDrive(at.yaw, -1.0)))
                if (world.clearRoadBox(chassis.shift(0.0, -1.0, 0.0)) && visible(point)) return point
            }
        }
    }
    return null
}
