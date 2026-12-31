package ru.arc.mounts

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.SoundCategory
import org.bukkit.entity.LivingEntity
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
    val bike = vehicle == RoadVehicle.DUCATI
    val scale = if (bike) 1f else 2f
    val radius = if (bike) .36f else .397f
    private val clearance = if (bike) .4 else .94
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

    // The carrier is deliberately narrow to set the seat height. Check both ends of the vehicle
    // as well, leaving the bottom block to Paper's own step and slab handling.
    fun fits(at: Location, yaw: Float): Boolean {
        val world = at.world
        for (z in zones) {
            val point = offset(0f, 0f, z, yaw)
            val x = at.x + point.x
            val y = at.y
            val zWorld = at.z + point.z
            val height = if (z == 0f) (if (bike) 2.15 else 1.74) else 1.14
            val bounds = BoundingBox(x - clearance, y + 1.01, zWorld - clearance, x + clearance, y + height, zWorld + clearance)
            for (cx in (bounds.min.blockX shr 4)..(bounds.max.blockX shr 4)) {
                for (cz in (bounds.min.blockZ shr 4)..(bounds.max.blockZ shr 4)) {
                    if (!world.isChunkLoaded(cx, cz)) return false
                }
            }
            if (world.hasCollisionsIn(bounds)) return false
        }
        return true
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
        geometry.transform(part, drive.yaw, passengerY, spin, bank, drive.steering, open)

    fun move(location: Location, next: RoadDrive, input: MountInputState, tick: Long) {
        val axis = drive.forward
        val travel = (location.x - last.x) * axis.x + (location.z - last.z) * axis.z
        last = location
        // Travel measured at the carrier stops the wheels at walls and reverses the spokes when backing up.
        val rolled = travel.coerceIn(-1.05, 1.05).toFloat()
        spin = (spin + rolled / geometry.radius) % (2 * PI.toFloat())
        val previousBank = bank
        val targetBank = if (geometry.bike) next.steering * abs(rolled).coerceAtMost(1f) * .32f else 0f
        bank += (targetBank - bank) * .35f
        if (abs(bank) < .001f) bank = 0f
        val changed = bank != previousBank || drive != next || rolled != 0f
        drive = next
        if (changed) handles.forEach { (part, handle) -> handle.transformation = pose(part) }

        val gas = input.forwardAxis != 0.0
        engine.advance(tick, rolled, input.forwardAxis)?.let { sound ->
            location.world.playSound(
                location, "arc:mounts_${geometry.vehicle.id}_${sound.cue}", SoundCategory.NEUTRAL, sound.volume, sound.pitch,
            )
        }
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
