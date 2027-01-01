package ru.arc.mounts

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.SoundCategory
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Vector3f
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PaperPacketDisplays

internal data class VehiclePart(val name: String, val x: Float, val y: Float, val z: Float)

/** Keep the same client entities when parking. While moving, native attachment owns all translation. */
internal sealed class VehicleModel(val type: MountVehicle, attachment: Float) : AutoCloseable {
    protected var passengerY = attachment
        private set
    protected val handles = linkedMapOf<VehiclePart, PacketItemDisplay>()

    protected fun attach(
        displays: PaperPacketDisplays, carrier: LivingEntity, parts: List<VehiclePart>, glow: Boolean,
    ) {
        try {
            val origin = carrier.location.clone().apply { yaw = 0f; pitch = 0f }
            for (part in parts) {
                val stack = ItemStack(Material.PAPER)
                stack.editMeta { it.itemModel = NamespacedKey("arc", "mounts/${type.id}_${part.name}") }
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

    protected abstract fun pose(part: VehiclePart, open: Boolean = false): Transformation
    protected abstract fun resetParked(yaw: Float)
    abstract fun parkingOffset(z: Float, yaw: Float): Vector3f
    abstract fun startEngine(driver: Player)

    fun setGlow(enabled: Boolean) = handles.values.forEach { it.isGlowing = enabled }

    protected fun playEngine(driver: Player, sound: EngineSound) {
        // EntityBoundSoundInstance rejects a silent carrier. The seated driver follows
        // the vehicle for the full clip and is also known to the client at ignition.
        driver.world.playSound(
            driver, "arc:mounts_${type.id}_${sound.sample}", SoundCategory.NEUTRAL, sound.volume, sound.pitch,
        )
    }

    fun park(location: Location) {
        val anchor = location.clone().apply { yaw = 0f; pitch = 0f }
        resetParked(location.yaw)
        passengerY = 0f
        for ((part, handle) in handles) {
            handle.teleport(anchor)
            handle.detach()
            handle.interpolationDuration = 0
            handle.transformation = pose(part)
        }
    }

    fun lid(open: Boolean) {
        val (part, handle) = handles.entries.first { it.key.name == "trunk" }
        handle.interpolationDuration = 5
        handle.transformation = pose(part, open)
    }

    override fun close() {
        handles.values.forEach { it.remove() }
        handles.clear()
    }
}
