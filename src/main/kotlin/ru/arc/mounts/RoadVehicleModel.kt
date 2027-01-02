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
    var stepHeight = MIN_ROAD_STEP_HUNDREDTHS / 100.0
    var checkStepSeat = false
    private var held = MotionVector.ZERO
    private val riderHeight = if (bike) 2.15 else 1.74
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
        val height = if (z == 0f) riderHeight else 1.14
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

    // At rest keep both ends clear. Only a moving carrier can climb a riser.
    fun fits(at: Location, yaw: Float): Boolean {
        val space = VehicleClearance(at.world)
        return zones.all { space.clear(bounds(at, yaw, it)) }
    }

    fun fitsSweep(
        from: Location, yaw: Float, to: Location, straight: Float, turn: Float = straight, preview: Double = 0.0,
    ): Boolean {
        val world = from.world
        val space = VehicleClearance(world)
        var rise = 0.0
        var touching = false
        for (z in zones) {
            // Rotation takes effect before Paper integrates the impending velocity.
            val box = bounds(from, yaw, z).union(bounds(to, straight, z))
            if (turn != yaw) box.union(bounds(from, turn, z))
            if (turn != straight) box.union(bounds(to, turn, z)).expand(shoulder, 0.0, shoulder)
            if (preview != 0.0 && z == leadingZone(preview)) {
                box.union(bounds(to, straight, z + preview.toFloat())).expand(shoulder, 0.0, shoulder)
            }
            if (!space.inside(box) || !world.loaded(box)) return false
            if (!world.hasCollisionsIn(box)) continue
            if (preview == 0.0 && turn == straight && from.x != to.x && from.z != to.z) {
                // Rule out the two empty corners of a diagonal before measuring a real contact.
                val rotated = bounds(from, turn, z)
                if ((turn == yaw || world.clearRoadBox(bounds(from, yaw, z).union(rotated))) &&
                    world.clearRoadPath(rotated, to.x - from.x, to.z - from.z)) continue
            }
            val lift = world.roadStep(box, from.y, stepHeight, riderHeight) ?: return false
            rise = maxOf(rise, lift)
            touching = touching || world.hasCollisionsIn(bounds(from, yaw, z))
        }
        if (rise == 0.0) return stepClear(from, to, turn)
        // The long preview can include both sides of an alley and a distant
        // riser. Only a step in the immediate path may admit the actual body.
        if (preview != 0.0) return fitsSweep(from, yaw, to, straight, turn)
        val travel = MotionVector(to.x - from.x, 0.0, to.z - from.z)
        val distance = travel.horizontalLength
        if (distance < .000001) return false
        val axis = travel * (1.0 / distance)
        val reach = if (bike) 1.4 else 3.1
        val onPath = approach(from, axis, distance + reach, space)
        if (!onPath && !(touching && space.path(seatBox(from), travel) && approach(from, axis * -1.0, reach, space))) return false

        // Support is required at the actual end of this tick too, even when
        // the next sample ahead has already reached the far side of a gap.
        val end = seatBox(to)
        if (!space.inside(end) || !world.loaded(end) ||
            !world.hasCollisionsIn(end.resize(end.minX, to.y - .06, end.minZ, end.maxX, to.y + .01, end.maxZ))) return false
        // Paper raises the seat before moving across the top. Check the
        // ceiling above the driver's starting position and the full landing.
        val seat = seatBox(from)
        val head = from.y + riderHeight
        if (!space.clear(seat.resize(seat.minX, head, seat.minZ, seat.maxX, head + rise, seat.maxZ))) return false
        if (!bike) checkStepSeat = true
        return zones.all { z ->
            val top = bounds(to, turn, z).union(bounds(from, turn, z))
            space.clear(top.resize(top.minX, from.y + rise, top.minZ, top.maxX, top.maxY + rise, top.maxZ))
        }
    }

    val carrierRadius = if (bike) .472 else .226

    /** The broad bumper can cover a low block beside a branch. Check that the
     * narrow native carrier will meet a solid riser on the same supported path. */
    private fun approach(at: Location, axis: MotionVector, reach: Double, space: VehicleClearance): Boolean {
        val r = carrierRadius - .001
        val probe = seatBox(at)
        val y = at.y
        val stride = minOf(.5, 2 * r)
        var distance = 0.0
        while (distance < reach) {
            distance = minOf(distance + stride, reach)
            val x = at.x + axis.x * distance
            val z = at.z + axis.z * distance
            probe.resize(x - r, y + 1.01, z - r, x + r, y + 1.02, z + r)
            if (!space.inside(probe) || !at.world.loaded(probe)) return false
            if (at.world.hasCollisionsIn(probe)) return at.world.roadStep(probe, y, stepHeight, riderHeight) != null
            if (!at.world.hasCollisionsIn(probe.resize(x - .04, y - .56, z - .04, x + .04, y, z + .04))) return false
        }
        return false
    }

    // The Vesta seat is .45 wide but the rider is .60 wide. At low speed
    // the rider may touch a riser one tick before Paper would lift the seat.
    // Stop at the last clear point. Only spend the unused part of the move
    // if the driver keeps pushing that way and the full new sweep still fits.
    fun protectSeat(at: Location, yaw: Float, motion: RoadMotion, pushing: Boolean): RoadMotion {
        val remaining = held
        held = MotionVector.ZERO
        if (!checkStepSeat || motion.velocity == MotionVector.ZERO) return motion
        var delta = motion.velocity
        if (pushing && remaining.dot(delta) > .98 * remaining.horizontalLength * delta.horizontalLength) {
            val extended = delta + remaining
            if (fitsSweep(at, yaw, at.clone().add(extended.x, 0.0, extended.z), motion.drive.yaw)) delta = extended
        }
        val probe = seatBox(at)
        fun clear(fraction: Double, radius: Double, bottom: Double, top: Double): Boolean {
            val x = at.x + delta.x * fraction
            val z = at.z + delta.z * fraction
            return at.world.clearRoadBox(probe.resize(x - radius, at.y + bottom, z - radius, x + radius, at.y + top, z + radius))
        }
        if (clear(1.0, .301, 1.01, riderHeight) || !clear(1.0, carrierRadius - .001, .01, .4)) {
            return if (delta == motion.velocity) motion else motion.copy(velocity = delta)
        }
        var lo = 0.0
        var hi = 1.0
        repeat(8) {
            val mid = (lo + hi) * .5
            if (clear(mid, .301, 1.01, riderHeight)) lo = mid else hi = mid
        }
        if (pushing) held = delta * minOf(1.0 - lo, .16 / delta.horizontalLength)
        return motion.copy(velocity = delta * lo)
    }

    // Paper steps the carrier AFTER this tick's horizontal velocity is applied.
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
