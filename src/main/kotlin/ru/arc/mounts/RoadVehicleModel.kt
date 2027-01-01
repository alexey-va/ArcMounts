package ru.arc.mounts

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.SoundCategory
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PaperPacketDisplays
import kotlin.math.PI
import kotlin.math.abs

internal data class RoadPart(val name: String, val x: Float, val y: Float, val z: Float) {
    val wheel get() = name == "front" || name == "rear" || name == "wheel"
}

internal class RoadGeometry(val vehicle: RoadVehicle) {
    // Each ride owns its geometry. A fresh summon (including remount) starts without a turn.
    var bypass: RoadBypass? = null
    var stoppedAgainst = 0.0
    val bike = vehicle == RoadVehicle.DUCATI
    val scale = if (bike) 1f else 2f
    val radius = if (bike) .36f else .397f
    val clearance = if (bike) .4 else .94
    // Include the handlebars and mirrors only when looking for room to bend.
    // The existing chassis still determines which tight roads can be driven.
    val shoulder = if (bike) .14 else .4
    private val zones = if (bike) floatArrayOf(0f, .78f, -.72f) else floatArrayOf(0f, 1.49f, -1.49f)
    val parts = buildList {
        add(RoadPart("body", 0f, 0f, 0f))
        if (bike) {
            add(RoadPart("trunk", 0f, 1.015f, -.42f))
            add(RoadPart("front", 0f, radius, .88f))
            add(RoadPart("rear", 0f, radius, -.78f))
        } else {
            add(RoadPart("trunk", 0f, 1.174f, -1.835f))
            for (x in listOf(-.9f, .9f)) for (z in listOf(-1.5f, 1.5f)) add(RoadPart("wheel", x, radius, z))
        }
    }

    /** Local +Z points forward. The native carrier stands directly below the driver's pelvis. */
    fun offset(x: Float, y: Float, z: Float, yaw: Float, bank: Float = 0f): Vector3f {
        val p = if (bike) Vector3f(x, y, z) else Vector3f(x - .46f, y, z - .24f)
        if (bike && bank != 0f) p.add(0f, -.91f, 0f).rotateZ(bank).add(0f, .91f, 0f)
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

    // The carrier is deliberately narrow to set the seat height. Check both ends of the vehicle
    // as well, leaving the bottom block to Paper's own step and slab handling.
    @JvmOverloads
    fun fits(at: Location, yaw: Float, preview: Double = 0.0): Boolean {
        val world = at.world
        for (z in zones) {
            val box = bounds(at, yaw, z)
            if (preview != 0.0 && z == leadingZone(preview)) {
                box.union(bounds(at, yaw, z + preview.toFloat())).expand(shoulder, 0.0, shoulder)
            }
            if (!world.clearRoadBox(box)) return false
        }
        return true
    }

    fun fitsSweep(from: Location, yaw: Float, to: Location, straight: Float, turn: Float = straight) = zones.all { z ->
        // Rotation takes effect before Paper integrates the impending velocity.
        val box = bounds(from, yaw, z).union(bounds(to, straight, z))
        if (turn != yaw) box.union(bounds(from, turn, z))
        if (turn != straight) box.union(bounds(to, turn, z)).expand(shoulder, 0.0, shoulder)
        if (from.world.clearRoadBox(box)) return@all true
        if (turn != straight || from.x == to.x || from.z == to.z) return@all false
        // The enclosing box includes two empty corners on a diagonal. Keep
        // the in-place rotation check, then narrow only the rejected sweep.
        val rotated = bounds(from, turn, z)
        if (turn != yaw && !from.world.clearRoadBox(bounds(from, yaw, z).union(rotated))) return@all false
        from.world.clearRoadPath(rotated, to.x - from.x, to.z - from.z)
    }

    fun transform(
        part: RoadPart, yaw: Float, passengerY: Float, spin: Float, bank: Float, steer: Float, open: Boolean,
    ): Transformation {
        val position = offset(part.x, part.y, part.z, yaw, bank).sub(0f, passengerY, 0f)
        val frame = Quaternionf().rotationY(-yaw.radians()).rotateZ(bank)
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

/** One set of client-side parts for the ride and its parked state. Never teleport a moving part. */
internal class RoadVehicleModel(
    displays: PaperPacketDisplays,
    carrier: LivingEntity,
    val geometry: RoadGeometry,
    carrierScale: Double,
    glow: Boolean,
) : AutoCloseable {
    private val handles = linkedMapOf<RoadPart, PacketItemDisplay>()
    // EntityTypes.PIG in 26.3 declares passengerAttachments(0.86875f), below the 0.9 block top.
    private var passengerY = .86875f * carrierScale.toFloat()
    private var last = carrier.location
    private var spin = 0f
    private var bank = 0f
    private var wheelTurn = 0f
    private val engine = RoadEngine(geometry.vehicle)
    private var throttling = false
    var drive = RoadDrive(last.yaw)
        private set

    init {
        try {
            val origin = last.clone().apply { yaw = 0f; pitch = 0f }
            for (part in geometry.parts) {
                val stack = ItemStack(Material.PAPER)
                stack.editMeta { it.itemModel = NamespacedKey("arc", "mounts/${geometry.vehicle.id}_${part.name}") }
                val handle = displays.spawnItem(origin, stack)
                handles[part] = handle
                handle.pauseWhenNotObserved = false
                handle.interpolationDuration = 1
                handle.isGlowing = glow
                handle.transformation = pose(part)
                handle.attachTo(carrier, Vector(0.0, passengerY.toDouble(), 0.0))
            }
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    fun setGlow(enabled: Boolean) = handles.values.forEach { it.isGlowing = enabled }

    private fun pose(part: RoadPart, open: Boolean = false) =
        geometry.transform(part, drive.yaw, passengerY, spin, bank, wheelTurn, open)

    fun startEngine(driver: Player) = playEngine(driver, EngineSound("start", .52f))

    private fun playEngine(driver: Player, sound: EngineSound) {
        // EntityBoundSoundInstance rejects the silent pig. The seated driver follows
        // the vehicle for the full clip and is also known to the client at ignition.
        driver.world.playSound(
            driver, "arc:mounts_${geometry.vehicle.id}_${sound.sample}", SoundCategory.NEUTRAL, sound.volume, sound.pitch,
        )
    }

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
        val targetBank = if (geometry.bike) wheelTurn * abs(rolled).coerceAtMost(1f) * .32f else 0f
        bank += (targetBank - bank) * .35f
        if (abs(bank) < .001f) bank = 0f
        val changed = bank != previousBank || wheelTurn != previousTurn || drive != next || rolled != 0f
        drive = next
        if (changed) handles.forEach { (part, handle) -> handle.transformation = pose(part) }

        val gas = input.forwardAxis != 0.0
        engine.advance(tick, rolled, input.forwardAxis)?.let { playEngine(driver, it) }
        if (geometry.bike && throttling && !gas && rolled > .65f) {
            for (x in listOf(-.265f, .265f)) {
                val tail = geometry.offset(x, .36f, -.59f, drive.yaw, bank)
                val exhaust = location.clone().add(tail.x.toDouble(), tail.y.toDouble(), tail.z.toDouble())
                location.world.spawnParticle(Particle.SMALL_FLAME, exhaust, 0, -axis.x, .38, -axis.z, .08)
            }
        }
        throttling = gas
    }

    fun park(location: Location) {
        val anchor = location.clone().apply { yaw = 0f; pitch = 0f }
        drive = RoadDrive(location.yaw)
        passengerY = 0f
        bank = 0f
        wheelTurn = 0f
        for ((part, handle) in handles) {
            handle.teleport(anchor)
            handle.detach()
            handle.interpolationDuration = 0
            handle.transformation = pose(part)
        }
    }

    fun lid(open: Boolean) {
        val part = geometry.parts.first { it.name == "trunk" }
        handles[part]?.apply {
            interpolationDuration = 5
            transformation = pose(part, open)
        }
    }

    override fun close() {
        handles.values.forEach { it.remove() }
        handles.clear()
    }
}
