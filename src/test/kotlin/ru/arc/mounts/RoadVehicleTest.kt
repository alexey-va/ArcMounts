package ru.arc.mounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Server
import org.bukkit.SoundCategory
import org.bukkit.World
import org.bukkit.WorldBorder
import org.bukkit.attribute.Attribute
import org.bukkit.attribute.AttributeInstance
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Interaction
import org.bukkit.entity.Pig
import org.bukkit.entity.Player
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import org.joml.Vector3f
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.time.Duration
import java.util.UUID
import java.util.function.Consumer
import java.util.logging.Logger

class RoadVehicleTest : StringSpec({
    "front wheels follow the assisted turn across north and keep manual steering in reverse" {
        val start = RoadDrive(177f, 1.0)
        val bend = RoadDrive(-176.5f, 1.0)
        start.wheelTurnTo(bend, bike = true) shouldBe .5f
        bend.wheelTurnTo(start, bike = true) shouldBe -.5f
        start.wheelTurnTo(bend.copy(speed = -.3), bike = true) shouldBe -.5f
        start.wheelTurnTo(bend.copy(speed = 0.0), bike = true) shouldBe 0f
        start.wheelTurnTo(bend.copy(speed = -.3, steering = .8f), bike = false) shouldBe .8f
        start.wheelTurnTo(bend.copy(yaw = -155f), bike = false) shouldBe 1f
        bend.steering shouldBe 0f
    }

    "both drives brake before reversing, steer without strafing and coast to a stop" {
        for (type in RoadVehicle.entries) {
            val timing = MountMotionTiming(Duration.ofMillis(if (type == RoadVehicle.DUCATI) 800 else 1150),
                Duration.ofMillis(350), Duration.ofMillis(350))
            var drive = RoadDrive(0f)
            fun step(input: MountInputState) { drive = drive.advance(input, 1.0, timing, 1.0) }
            step(MountInputState(right = true))
            drive.yaw shouldBe 0f
            drive.speed shouldBe 0.0
            repeat(60) { step(MountInputState(forward = true)) }
            (drive.speed in .999..1.0) shouldBe true
            val yaw = drive.yaw
            step(MountInputState(backward = true))
            (drive.speed > 0) shouldBe true
            repeat(80) { step(MountInputState(backward = true)) }
            drive.speed shouldBe (-.32 plusOrMinus .001)
            drive.yaw shouldBe yaw
            step(MountInputState(right = true, backward = true))
            (drive.yaw < yaw) shouldBe true
            repeat(50) { step(MountInputState()) }
            drive.speed shouldBe 0.0
            val seam = RoadDrive(179f, 1.0).advance(MountInputState(right = true, forward = true), 1.0, timing, 1.0)
            (seam.yaw in -180f..-160f) shouldBe true
        }
    }

    "wheels stay on the ground, steering follows the chassis and the rear edge lifts around a fixed hinge" {
        for (type in RoadVehicle.entries) {
            val geometry = RoadGeometry(type)
            for (yaw in listOf(0f, 90f, -179f, 180f, 360f)) {
                val seat = if (geometry.bike) .91f else .435f
                val wheels = geometry.parts.filter { it.wheel }
                wheels.size shouldBe if (geometry.bike) 2 else 4
                for (part in wheels) {
                    val mounted = geometry.transform(part, yaw, seat, 1.2f, 0f, .8f, false)
                    val parked = geometry.transform(part, yaw, 0f, 1.2f, 0f, 0f, false)
                    (mounted.translation.y + seat - geometry.radius).toDouble() shouldBe (0.0 plusOrMinus .00001)
                    (Vector3f(parked.translation).sub(0f, seat, 0f)).distance(mounted.translation).toDouble() shouldBe
                        (0.0 plusOrMinus .00001)
                }
                val lid = geometry.parts.single { it.name == "trunk" }
                val closed = geometry.transform(lid, yaw, seat, 0f, 0f, 0f, false)
                val raised = geometry.transform(lid, yaw, seat, 0f, 0f, 0f, true)
                raised.translation shouldBe closed.translation
                // The native renderer contributes Y(π), so +Z here refers to the rear of the raw model.
                (raised.rightRotation.transform(Vector3f(0f, 0f, 1f)).y > .8f) shouldBe true
            }
        }
    }

    "both vehicles park without a live pig, lock cargo to the driver and restore the same seat on boarding" {
        MockBukkitTestRuntime.open().use {
            for (type in RoadVehicle.entries) {
                val f = RoadFixture(type)
                f.summon() shouldBe MountSpawnResult.SUCCESS
                val count = if (type == RoadVehicle.DUCATI) 4 else 6
                f.handles.size shouldBe count
                val pig = f.pigs.single()
                verify { pig.isInvisible = true; pig.isSilent = true }
                verify(exactly = 1) {
                    f.world.playSound(f.owner, "arc:mounts_${type.id}_start", SoundCategory.NEUTRAL, .52f, 1f)
                }
                f.handles.forEach { display ->
                    verify(exactly = 1) { display.attachTo(pig, any<Vector>()) }
                    verify(exactly = 0) { display.teleport(any<Location>()) }
                }
                f.controller.remove(f.owner.uniqueId, MountRemovalReason.DOUBLE_SNEAK)
                f.controller.activeSessionCount() shouldBe 0
                f.controller.parkedCount() shouldBe 1
                verify { pig.remove() }
                f.handles.forEach { display -> verify { display.detach() } }
                f.click(f.stranger, f.controls.last())
                verify(exactly = 0) { f.trunks.open(any(), any(), any(), any()) }
                f.click(f.owner, f.controls.last())
                verify(exactly = 1) { f.trunks.open(f.owner, type.id, any(), any()) }
                every { f.owner.isSneaking } returns true
                f.click(f.owner, f.controls.first())
                verify(exactly = 2) { f.trunks.open(f.owner, type.id, any(), any()) }
                every { f.owner.isSneaking } returns false
                every { f.owner.hasLineOfSight(any<Entity>()) } returns false
                f.click(f.owner, f.controls.first())
                f.pigs.size shouldBe 1
                every { f.owner.hasLineOfSight(any<Entity>()) } returns true
                // A visible bumper may be on the near side of a wall while the driver seat is behind it.
                every { f.owner.hasLineOfSight(any<Location>()) } returns false
                f.click(f.owner, f.controls.first())
                f.pigs.size shouldBe 1
                every { f.owner.hasLineOfSight(any<Location>()) } returns true
                f.click(f.owner, f.controls.first())
                f.controller.activeSessionCount() shouldBe 1
                f.controller.parkedCount() shouldBe 0
                f.spawns.last() shouldBe f.stop
                f.controls.forEach { target -> verify(exactly = 1) { target.remove() } }
                f.controller.shutdown()
                f.handles.forEach { display -> verify(exactly = 1) { display.remove() } }
                f.parking.close()
            }
        }
    }

    "both chassis ends respect walls, roofs and unloaded terrain" {
        val world = mockk<World>()
        val at = Location(world, 0.0, 64.0, 0.0)
        val border = mockk<WorldBorder>()
        every { world.worldBorder } returns border
        every { border.center } returns Location(world, 0.0, 0.0, 0.0)
        every { border.size } returns 1000.0
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        val car = RoadGeometry(RoadVehicle.VESTA)
        val bike = RoadGeometry(RoadVehicle.DUCATI)
        var wall = BoundingBox(-2.0, 64.0, 1.8, 2.0, 67.0, 2.0)
        every { world.hasCollisionsIn(any()) } answers { firstArg<BoundingBox>().overlaps(wall) }
        car.fits(at, 0f) shouldBe false
        bike.fits(at, 0f) shouldBe true
        car.fits(at, 90f) shouldBe true
        wall = BoundingBox(-2.0, 64.0, -2.0, 2.0, 67.0, -1.8)
        car.fits(at, 0f) shouldBe false
        wall = BoundingBox(-2.0, 64.0, -2.0, 2.0, 65.0, 2.0)
        car.fits(at, 0f) shouldBe true
        wall = BoundingBox(-2.0, 66.0, -2.0, 2.0, 67.0, 2.0)
        bike.fits(at, 0f) shouldBe false
        every { world.isChunkLoaded(-1, any<Int>()) } returns false
        car.fits(at, 0f) shouldBe false
    }

    "expiry and shutdown retire parked controls, without parking on logout or leaking failed spawns" {
        MockBukkitTestRuntime.open().use {
            val f = RoadFixture(RoadVehicle.VESTA)
            f.summon() shouldBe MountSpawnResult.SUCCESS
            val before = System.currentTimeMillis()
            f.controller.remove(f.owner.uniqueId, MountRemovalReason.DOUBLE_SNEAK)
            f.parking.tick(before + PARKING_MILLIS - 1)
            f.parking.size shouldBe 1
            f.parking.tick(System.currentTimeMillis() + PARKING_MILLIS)
            f.parking.size shouldBe 0
            verify { f.trunks.closeFor(f.owner.uniqueId) }
            f.controls.forEach { target -> verify { target.remove() } }
            f.handles.forEach { display -> verify(exactly = 1) { display.remove() } }
            f.parking.close()

            val leave = RoadFixture(RoadVehicle.DUCATI)
            leave.summon() shouldBe MountSpawnResult.SUCCESS
            leave.controller.remove(leave.owner.uniqueId, MountRemovalReason.QUIT)
            leave.parking.size shouldBe 0
            leave.controls.size shouldBe 0
            leave.handles.forEach { display -> verify(exactly = 1) { display.remove() } }
            leave.parking.close()

            val airborne = RoadFixture(RoadVehicle.VESTA)
            airborne.summon() shouldBe MountSpawnResult.SUCCESS
            every { airborne.pigs.single().isOnGround } returns false
            airborne.controller.remove(airborne.owner.uniqueId, MountRemovalReason.DOUBLE_SNEAK)
            airborne.parking.size shouldBe 0
            airborne.parking.close()

            val failed = RoadFixture(RoadVehicle.DUCATI, failPart = 3)
            failed.summon() shouldBe MountSpawnResult.SPAWN_FAILED
            failed.controller.activeSessionCount() shouldBe 0
            failed.handles.size shouldBe 2
            failed.handles.forEach { display -> verify(exactly = 1) { display.remove() } }
            verify(exactly = 1) { failed.pigs.single().remove() }
            failed.parking.close()
        }
    }
})

internal class RoadFixture(type: RoadVehicle, failPart: Int = 0) {
    val owner = mockk<Player>(relaxed = true)
    val stranger = mockk<Player>(relaxed = true)
    val trunks = mockk<MountTrunks>(relaxed = true)
    val handles = mutableListOf<PacketItemDisplay>()
    val controls = mutableListOf<Interaction>()
    val spawns = mutableListOf<Location>()
    val pigs = mutableListOf<Pig>()
    val controller: MountSessionController
    val parking: RoadParking
    val world = mockk<World>(relaxed = true)
    val stop = Location(world, 4.0, 64.0, 7.0, 90f, 0f)
    private val definition = MountDefinition(
        id = type.id, movement = MountMovement.WALKING, entityType = "PIG", iconMaterial = "PAPER",
        displayName = type.id, acquisition = "Тест", description = emptyList(), rarity = MountRarity.EPIC,
        levels = listOf(MountLevelDefinition(4.5, null)), glowPrice = null, vehicle = type,
    )

    init {
        val plugin = mockk<JavaPlugin>(relaxed = true)
        val server = mockk<Server>(relaxed = true)
        val config = mockk<MountModuleConfig>(relaxed = true)
        val displays = mockk<PaperPacketDisplays>(relaxed = true)
        every { plugin.name } returns "ArcMounts"
        every { plugin.logger } returns Logger.getLogger("RoadFixture")
        every { plugin.server } returns server
        every { owner.uniqueId } returns UUID.randomUUID()
        every { stranger.uniqueId } returns UUID.randomUUID()
        every { owner.name } returns "Driver"
        every { owner.isOnline } returns true
        every { owner.isDead } returns false
        every { owner.hasLineOfSight(any<Entity>()) } returns true
        every { owner.hasLineOfSight(any<Location>()) } returns true
        every { owner.getAttribute(Attribute.ENTITY_INTERACTION_RANGE) } returns null
        every { owner.world } returns world
        every { owner.location } answers { stop.clone().add(0.0, 0.0, .8) }
        every { owner.eyeLocation } answers { owner.location.add(0.0, 1.62, 0.0) }
        every { owner.vehicle } returns null
        every { server.getPlayer(owner.uniqueId) } returns owner
        val border = mockk<WorldBorder>()
        every { world.worldBorder } returns border
        every { border.center } returns Location(world, 0.0, 0.0, 0.0)
        every { border.size } returns 1000.0
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        every { world.hasCollisionsIn(any()) } answers { firstArg<BoundingBox>().minY < stop.y }
        every { config.allowedWorlds } returns emptySet()
        every { config.summonCooldown } returns Duration.ofSeconds(2)
        every { config.doubleSneakWindow } returns Duration.ofMillis(450)
        every { config.roadDoubleSneakWindow } returns Duration.ofSeconds(1)
        every { config.message(any(), any()) } answers { secondArg() }
        every { world.spawnEntity(any<Location>(), any<EntityType>(), any<CreatureSpawnEvent.SpawnReason>(), any<Consumer<Entity>>()) } answers {
            spawns.add(firstArg<Location>().clone())
            val pig = mockk<Pig>(relaxed = true)
            every { pig.uniqueId } returns UUID.randomUUID()
            every { pig.isInWorld } returns true
            every { pig.isValid } returns true
            every { pig.isOnGround } returns true
            every { pig.world } returns world
            every { pig.location } answers { stop.clone() }
            every { pig.yaw } returns stop.yaw
            every { pig.height } returns .9
            every { pig.boundingBox } returns BoundingBox(3.55, 64.0, 6.55, 4.45, 64.9, 7.45)
            every { pig.persistentDataContainer } returns mockk<PersistentDataContainer>(relaxed = true)
            every { pig.getAttribute(any<Attribute>()) } returns mockk<AttributeInstance>(relaxed = true)
            every { pig.addPassenger(owner) } returns true
            every { server.getEntity(pig.uniqueId) } returns pig
            pigs.add(pig)
            arg<Consumer<Entity>>(3).accept(pig)
            pig
        }
        every { world.spawn(any<Location>(), Interaction::class.java, any<Consumer<in Interaction>>()) } answers {
            val target = mockk<Interaction>(relaxed = true)
            val at = firstArg<Location>()
            every { target.uniqueId } returns UUID.randomUUID()
            every { target.location } returns at
            every { target.world } returns world
            every { target.isValid } returns true
            every { target.boundingBox } returns BoundingBox.of(at, .5, 1.0, .5)
            arg<Consumer<Interaction>>(2).accept(target)
            controls.add(target)
            target
        }
        every { displays.spawnItem(any<Location>(), any<ItemStack>()) } answers {
            if (handles.size + 1 == failPart) error("Rejected part")
            mockk<PacketItemDisplay>(relaxed = true).also(handles::add)
        }
        parking = RoadParking(plugin, trunks, config) { player, _ -> player === owner }
        controller = MountSessionController(plugin, TestTaskScheduler(), { config }, setOf(type.id), { _, _, _ -> },
            roadDisplays = { displays }, parking = parking, refreshRoad = { _, _, settings -> settings })
    }

    fun click(player: Player, target: Interaction) =
        parking.onInteract(PlayerInteractEntityEvent(player, target, EquipmentSlot.HAND))

    fun summon() = controller.spawn(
        owner, definition, MountRuntimeSettings(4.5, 1.1, 1.0, 1.0, 1.0, null, false, emptyList()), 600_000L,
    )
}
