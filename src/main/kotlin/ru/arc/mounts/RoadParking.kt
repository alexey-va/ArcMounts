package ru.arc.mounts

import org.bukkit.Location
import org.bukkit.Sound
import org.bukkit.attribute.Attribute
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerInteractAtEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.plugin.Plugin
import ru.arc.logging.ArcLogging.warn
import java.util.UUID

internal const val PARKING_MILLIS = 120_000L

internal data class ParkingTarget(val z: Float, val width: Float, val height: Float, val trunk: Boolean = false)

internal fun parkingTargets(type: MountVehicle) = when (type) {
    Craft.JET -> listOf(
        ParkingTarget(0f, 1.8f, 2.1f), ParkingTarget(1.75f, 1.55f, 1.38f),
        ParkingTarget(-1.5f, 1.6f, 1.58f), ParkingTarget(-3.12f, 1.6f, 1.53f, true),
    )
    Craft.SUBMARINE -> listOf(
        ParkingTarget(.23f, 1.86f, 2.1f), ParkingTarget(1.74f, 1.42f, 1.52f),
        ParkingTarget(-1.45f, 1.59f, 1.72f, true),
    )
    RoadVehicle.DUCATI -> listOf(
        ParkingTarget(.06f, .92f, 1.22f), ParkingTarget(.73f, 1.06f, 1.34f),
        ParkingTarget(-.78f, .8f, 1.2f, true),
    )
    RoadVehicle.VESTA -> listOf(
        ParkingTarget(.08f, 1.98f, 1.72f), ParkingTarget(1.7f, 1.54f, 1.13f),
        ParkingTarget(-1.69f, 1.56f, 1.25f, true),
    )
}

/** Parked visuals have no live mount, passenger graph, motion, quest distance or chunk ticket. */
internal class RoadParking(
    plugin: Plugin,
    private val trunks: MountTrunks,
    private val config: MountModuleConfig,
    private val canUse: (Player, MountDefinition) -> Boolean,
) : Listener, AutoCloseable {
    private class Parked(
        val owner: UUID,
        val seat: Location,
        val definition: MountDefinition,
        val model: VehicleModel,
        val expires: Long,
        val board: (Player) -> MountSpawnResult,
    ) {
        val controls = mutableListOf<Interaction>()
    }

    private val byOwner = mutableMapOf<UUID, Parked>()
    private val byTarget = mutableMapOf<UUID, Pair<Parked, Boolean>>()
    val size get() = byOwner.size

    init {
        plugin.server.pluginManager.registerEvents(this, plugin)
    }

    fun park(
        player: Player, definition: MountDefinition, location: Location, model: VehicleModel,
        expires: Long, board: (Player) -> MountSpawnResult,
    ) {
        remove(player.uniqueId)
        val parked = Parked(player.uniqueId, location.clone().add(0.0, 1.2, 0.0), definition, model, expires, board)
        byOwner[player.uniqueId] = parked
        try {
            model.park(location)
            for (target in parkingTargets(model.type)) {
                val point = model.parkingOffset(target.z, location.yaw)
                val center = location.clone().add(point.x.toDouble(), point.y.toDouble(), point.z.toDouble())
                check(center.world.isChunkLoaded(center.blockX shr 4, center.blockZ shr 4))
                val control = center.world.spawn(center, Interaction::class.java) {
                    it.isPersistent = false
                    it.isInvulnerable = true
                    it.interactionWidth = target.width
                    it.interactionHeight = target.height
                    it.isResponsive = true
                }
                check(control.isValid)
                parked.controls.add(control)
                byTarget[control.uniqueId] = parked to target.trunk
            }
            player.sendActionBar(mountText(config.message("road-parked",
                "<green>Стоянка 2 мин <rmb><gray> сесть <aqua>Багажник <rmb><gray> сзади / <shift>+<rmb>")))
        } catch (failure: Exception) {
            remove(player.uniqueId)
            warn("Unable to park {}: {}", definition.id, failure.javaClass.simpleName)
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onInteract(event: PlayerInteractEntityEvent) = interact(event)

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onInteractAt(event: PlayerInteractAtEntityEvent) = interact(event)

    private fun interact(event: PlayerInteractEntityEvent) {
        val (parked, rear) = byTarget[event.rightClicked.uniqueId] ?: return
        event.isCancelled = true
        if (event.hand != EquipmentSlot.HAND) return
        val player = event.player
        if (player.uniqueId != parked.owner) {
            player.sendActionBar(mountText(config.message("road-locked", "<gray>Транспорт закрыт владельцем.")))
            return
        }
        val target = event.rightClicked as? Interaction ?: return
        val offset = (event as? PlayerInteractAtEntityEvent)?.clickedPosition
        val hit = if (offset == null || offset.isZero) null else target.location.add(offset)
        fun eligible(point: Location? = null) = byOwner[parked.owner] === parked && player.isOnline && !player.isDead &&
            player.vehicle == null && target.isValid && player.world == target.world && target.world == parked.seat.world &&
            System.currentTimeMillis() < parked.expires && inReach(player, target, point) && canUse(player, parked.definition)
        if (!eligible(hit)) return
        // A step can hide the centre of an Interaction while leaving its clicked face visible.
        val visible = if (hit == null) player.hasLineOfSight(target) else player.hasLineOfSight(hit)
        if (!visible) return
        if (rear || player.isSneaking) {
            trunks.open(player, parked.definition.id, { eligible() }) { open ->
                if (byOwner[parked.owner] === parked) {
                    parked.model.lid(open)
                    val sound = if (open) Sound.BLOCK_IRON_TRAPDOOR_OPEN else Sound.BLOCK_IRON_TRAPDOOR_CLOSE
                    target.world.playSound(target.location, sound, .6f, .86f)
                }
            }
        } else if (!player.hasLineOfSight(parked.seat) || parked.board(player) != MountSpawnResult.SUCCESS) {
            player.sendActionBar(mountText(config.message("road-blocked", "<yellow>Не удалось сесть. Проверьте место у руля.")))
        }
    }

    private fun inReach(player: Player, target: Interaction, hit: Location?): Boolean {
        val eye = player.eyeLocation
        val box = target.boundingBox
        // The client sends a quantized relative vector. Allow rounding on a face, never a point outside the control.
        if (hit != null && !box.expand(.0001).contains(hit.x, hit.y, hit.z)) return false
        val range = player.getAttribute(Attribute.ENTITY_INTERACTION_RANGE)?.value ?: 3.0
        return eye.distanceSquared(hit ?: Location(
            eye.world, eye.x.coerceIn(box.minX, box.maxX), eye.y.coerceIn(box.minY, box.maxY), eye.z.coerceIn(box.minZ, box.maxZ),
        )) <= range * range
    }

    fun tick(now: Long) {
        if (byOwner.isEmpty()) return
        byOwner.values.filter { it.expires <= now || it.controls.any { target -> !target.isValid } }
            .forEach { remove(it.owner) }
    }

    fun remove(owner: UUID) {
        val parked = byOwner.remove(owner) ?: return
        try {
            trunks.closeFor(owner)
        } finally {
            parked.controls.forEach { byTarget.remove(it.uniqueId); it.remove() }
            parked.model.close()
        }
    }

    fun clear() = byOwner.keys.toList().forEach(::remove)

    override fun close() {
        HandlerList.unregisterAll(this)
        clear()
        trunks.close()
    }
}
