package ru.arc.mounts

import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PaperPacketDisplays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

internal val VehiclePart.wheel get() = name == "front" || name == "rear" || name == "wheel"

internal class RoadGeometry(val vehicle: RoadVehicle) {
    // Each ride owns its geometry. A fresh summon (including remount) starts without a turn.
    var bypass: RoadBypass? = null
    var wallCourse: RoadTurn? = null
    var retryTicks = 0
    var rollOut: Location? = null
    val bike = vehicle == RoadVehicle.DUCATI
    val scale = if (bike) 1f else 2f
    val radius = if (bike) .36f else .397f
    val clearance = if (bike) .4 else .94
    // Include the handlebars and mirrors only when looking for room to bend.
    // The existing chassis still determines which tight roads can be driven.
    val shoulder = if (bike) .14 else .4
    private val zones = if (bike) floatArrayOf(0f, .78f, -.72f) else floatArrayOf(0f, 1.49f, -1.49f)
    val parts = buildList {
        add(VehiclePart("body", 0f, 0f, 0f))
        if (bike) {
            add(VehiclePart("trunk", 0f, 1.015f, -.42f))
            add(VehiclePart("front", 0f, radius, .88f))
            add(VehiclePart("rear", 0f, radius, -.78f))
        } else {
            add(VehiclePart("trunk", 0f, 1.174f, -1.835f))
            for (x in listOf(-.9f, .9f)) for (z in listOf(-1.5f, 1.5f)) add(VehiclePart("wheel", x, radius, z))
        }
    }

    // The front tyre is narrower. Across the 1.66-block wheelbase the shoulders
    // support the leaning bike at about .068 (front) and .110 (rear) blocks off centre.
    private fun tyrePitch(bank: Float) = .025f * abs(sin(bank))

    /** Local +Z points forward. The native carrier stands directly below the driver's pelvis. */
    fun offset(x: Float, y: Float, z: Float, yaw: Float, bank: Float = 0f): Vector3f {
        val p = if (bike) Vector3f(x, y, z) else Vector3f(x - .46f, y, z - .24f)
        if (bike && bank != 0f) {
            // Centre the seat pan under the rider and roll onto the shoulders of both tyres.
            val lean = sin(bank)
            p.rotateZ(bank).rotateX(tyrePitch(bank)).add(.83f * lean, .09f * abs(lean), 0f)
        }
        return p.rotateY(-yaw.radians())
    }

    fun trailingOffset(speed: Double, yaw: Float) = offset(0f, 0f, if (speed > 0) zones[2] else zones[1], yaw)

    private fun leadingZone(speed: Double) = if (speed > 0) zones[1] else zones[2]

    fun leadingBox(at: Location, drive: RoadDrive) = bounds(at, drive.yaw, leadingZone(drive.speed))

    private fun bounds(at: Location, yaw: Float, z: Float): BoundingBox {
        val point = offset(0f, 0f, z, yaw)
        val x = at.x + point.x
        val y = at.y
        val zWorld = at.z + point.z
        val height = if (z == 0f) (if (bike) 2.15 else 1.74) else 1.14
        return BoundingBox(x - clearance, y + 1.01, zWorld - clearance, x + clearance, y + height, zWorld + clearance)
    }

    /** A drop can leave an overhang in a curb even though the carrier itself is clear. */
    fun overhangCaught(at: Location, yaw: Float): Boolean {
        val space = VehicleClearance(at.world)
        var caught = false
        for (z in zones) {
            val box = bounds(at, yaw, z)
            if (!space.inside(box) || !at.world.loaded(box)) return false
            if (at.world.hasCollisionsIn(box)) {
                if (z == 0f) return false
                caught = true
            }
        }
        return caught
    }

    /** Only the already clipped end may come out of a block. Check the rider for the full sweep. */
    fun clearExit(at: Location, yaw: Float, delta: MotionVector): Boolean {
        val space = VehicleClearance(at.world)
        if (!space.path(seatBox(at), delta)) return false
        return zones.all { z ->
            val box = bounds(at, yaw, z)
            if (!space.inside(box) || !at.world.loaded(box)) return@all false
            z != 0f && at.world.hasCollisionsIn(box) || space.path(box, delta)
        }
    }

    // The carrier is deliberately narrow to set the seat height. Check both ends of the vehicle
    // as well, leaving the bottom block to Paper's own step and slab handling.
    fun fits(at: Location, yaw: Float): Boolean {
        val space = VehicleClearance(at.world)
        return zones.all { space.clear(bounds(at, yaw, it)) }
    }

    fun fitsSweep(
        from: Location, yaw: Float, to: Location, straight: Float, turn: Float = straight, preview: Double = 0.0,
    ): Boolean {
        val space = VehicleClearance(from.world)
        for (z in zones) {
            // Rotation takes effect before Paper integrates the impending velocity.
            val box = bounds(from, yaw, z).union(bounds(to, straight, z))
            if (turn != yaw) box.union(bounds(from, turn, z))
            if (turn != straight) box.union(bounds(to, turn, z)).expand(shoulder, 0.0, shoulder)
            if (preview != 0.0 && z == leadingZone(preview)) {
                box.union(bounds(to, straight, z + preview.toFloat())).expand(shoulder, 0.0, shoulder)
            }
            if (!space.inside(box)) return false
            if (from.world.clearRoadBox(box)) continue
            if (preview != 0.0 || turn != straight || from.x == to.x || from.z == to.z) return false
            // The enclosing box includes two empty corners on a diagonal. Keep
            // the in-place rotation check, then narrow only the rejected sweep.
            val rotated = bounds(from, turn, z)
            if (turn != yaw && !from.world.clearRoadBox(bounds(from, yaw, z).union(rotated))) return false
            if (!from.world.clearRoadPath(rotated, to.x - from.x, to.z - from.z)) return false
        }
        return stepClear(from, to, turn)
    }

    val carrierRadius = if (bike) .472 else .226

    // Paper can raise the carrier a full block AFTER this tick's velocity is applied.
    // Probe the carrier and the leading wheel. If there is no headroom on the step,
    // start the turn before the wheel sinks into the side of the block.
    private fun stepClear(from: Location, to: Location, yaw: Float): Boolean {
        val r = carrierRadius
        val world = from.world
        val dx = to.x - from.x
        val dz = to.z - from.z
        val footprint = BoundingBox(from.x - r, from.y + .01, from.z - r, from.x + r, from.y + 1.0, from.z + r)
        val feet = footprint.clone().expandDirectional(dx, 0.0, dz)
        val axis = RoadDrive(yaw).forward
        val forward = dx * axis.x + dz * axis.z
        val wheel = if (bike && forward > 0.0) {
            val x = to.x + .88 * axis.x
            val z = to.z + .88 * axis.z
            BoundingBox(x - .36, feet.minY, z - .36, x + .36, feet.maxY, z + .36)
        } else null
        val probe = if (wheel != null) feet.clone().union(wheel) else feet
        if (!world.loaded(probe)) return false
        if (!world.hasCollisionsIn(probe)) return true
        fun raisedFits(lift: Double) = zones.all { z ->
            val top = bounds(to, yaw, z).union(bounds(from, yaw, z))
            world.clearRoadBox(top.shift(0.0, lift, 0.0))
        }
        if (raisedFits(1.0)) return true
        // Discard the empty corners of the broad phase before measuring the rise.
        val carrierHit = !world.clearRoadPath(footprint, dx, dz, splits = 6)
        val wheelHit = wheel != null && world.hasCollisionsIn(wheel)
        if (!carrierHit && !wheelHit) return true
        // Slabs, snow and other partial steps need less clearance than a block.
        var lower = 0
        var upper = 16
        repeat(4) {
            val mid = (lower + upper) / 2
            val band = probe.clone().resize(probe.minX, from.y + mid / 16.0, probe.minZ, probe.maxX, probe.maxY, probe.maxZ)
            if (world.hasCollisionsIn(band)) lower = mid else upper = mid
        }
        return upper < 16 && raisedFits(upper / 16.0)
    }

    fun transform(
        part: VehiclePart, yaw: Float, passengerY: Float, spin: Float, bank: Float, steer: Float, open: Boolean,
    ): Transformation {
        val position = offset(part.x, part.y, part.z, yaw, bank).sub(0f, passengerY, 0f)
        val frame = Quaternionf().rotationY(-yaw.radians())
        if (bike && bank != 0f) frame.rotateX(tyrePitch(bank)).rotateZ(bank)
        val joint = Quaternionf()
        if (part.wheel) {
            if (part.z > 0) frame.rotateY(-steer * (if (bike) 7f else 21f).radians())
            joint.rotateX(spin)
        } else if (part.name == "trunk" && open) {
            joint.rotateX((if (bike) 55f else 68f).radians())
        }
        // DisplayRenderer.ItemDisplayRenderer rotates the raw mesh around Y by π even in NONE.
        return Transformation(position, frame, Vector3f(scale), joint.rotateY(PI.toFloat()))
    }
}

private fun Float.radians() = this * (PI / 180).toFloat()

internal class RoadVehicleModel(
    displays: PaperPacketDisplays,
    carrier: LivingEntity,
    val geometry: RoadGeometry,
    carrierScale: Double,
    glow: Boolean,
) : VehicleModel(geometry.vehicle, .86875f * carrierScale.toFloat()) {
    // EntityTypes.PIG in 26.3 declares passengerAttachments(0.86875f), below the 0.9 block top.
    private var last = carrier.location
    private var spin = 0f
    private var bank = 0f
    private var wheelTurn = 0f
    private val engine = RoadEngine(geometry.vehicle)
    private var throttling = false
    var drive = RoadDrive(last.yaw)
        private set

    init {
        attach(displays, carrier, geometry.parts, glow)
    }

    override fun pose(part: VehiclePart, open: Boolean) =
        geometry.transform(part, drive.yaw, passengerY, spin, bank, wheelTurn, open)

    override fun parkingOffset(z: Float, yaw: Float) = geometry.offset(0f, .02f, z, yaw)

    override fun startEngine(driver: Player) = playEngine(driver, EngineSound("start", .52f))

    fun descendedTo(location: Location): Boolean = last.y > location.y + .001

    fun move(driver: Player, location: Location, next: RoadDrive, input: MountInputState, tick: Long) {
        val axis = drive.forward
        val travel = (location.x - last.x) * axis.x + (location.z - last.z) * axis.z
        last = location
        // Travel measured at the carrier stops the wheels at walls and reverses the spokes when backing up.
        val rolled = travel.coerceIn(-1.05, 1.05).toFloat()
        spin = (spin + rolled / geometry.radius) % (2 * PI.toFloat())
        val previousBank = bank
        val previousTurn = wheelTurn
        wheelTurn = drive.wheelTurnTo(next, geometry.bike)
        if (geometry.bike) bank = drive.bikeLeanTo(next, travel.toFloat(), bank)
        val changed = bank != previousBank || wheelTurn != previousTurn || drive != next || rolled != 0f
        drive = next
        if (changed) handles.forEach { (part, handle) -> handle.transformation = pose(part) }

        val gas = input.forwardAxis != 0.0
        // Cap spoke rotation below half a revolution per tick for client interpolation.
        // The gearbox still needs the full measured distance at the higher road speeds.
        engine.advance(tick, travel.toFloat(), input.forwardAxis)?.let { playEngine(driver, it) }
        if (geometry.bike && throttling && !gas && rolled > .65f) {
            for (x in listOf(-.265f, .265f)) {
                val tail = geometry.offset(x, .36f, -.59f, drive.yaw, bank)
                val exhaust = location.clone().add(tail.x.toDouble(), tail.y.toDouble(), tail.z.toDouble())
                location.world.spawnParticle(Particle.SMALL_FLAME, exhaust, 0, -axis.x, .38, -axis.z, .08)
            }
        }
        throttling = gas
    }

    override fun resetParked(yaw: Float) {
        drive = RoadDrive(yaw)
        bank = 0f
        wheelTurn = 0f
    }
}
