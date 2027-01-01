package ru.arc.mounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.WorldBorder
import org.bukkit.entity.Entity
import org.bukkit.event.player.PlayerInteractAtEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import ru.arc.paper.testing.MockBukkitTestRuntime

class RoadParkingTest : StringSpec({
    "a parked Ducati can roll back down the lip under leaves, but never through a wall or past the border" {
        val bike = RoadGeometry(RoadVehicle.DUCATI)
        val world = mockk<World>()
        val border = mockk<WorldBorder>()
        every { world.worldBorder } returns border
        every { border.center } returns Location(world, 0.0, 0.0, 0.0)
        every { border.size } returns 200.0
        every { border.isInside(any<Location>()) } returns true
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        val at = Location(world, .86, 65.0, 19.72)
        val obstacles = mutableListOf(
            BoundingBox(-5.0, 63.0, 15.0, 5.0, 64.0, 25.0),
            BoundingBox(0.0, 64.0, 20.0, 6.0, 65.0, 25.0),
            BoundingBox(-1.0, 64.0, 19.0, 0.0, 69.0, 20.0),
        )
        every { world.hasCollisionsIn(any()) } answers { obstacles.any(firstArg<BoundingBox>()::overlaps) }
        bike.boardingSpot(at) shouldBe at
        val ledge = obstacles.removeAt(1)
        bike.boardingSpot(at) shouldBe null
        obstacles.add(ledge)
        obstacles += BoundingBox(-3.0, 67.0, 16.0, 4.0, 68.0, 23.0)
        val exit = checkNotNull(bike.boardingSpot(at))
        exit shouldBe at.clone().subtract(0.0, 1.0, 1.0)
        bike.fits(exit, exit.yaw) shouldBe true
        bike.boardingSpot(at) { false } shouldBe null
        every { border.isInside(any<Location>()) } returns false
        bike.boardingSpot(at) shouldBe null
        every { border.isInside(any<Location>()) } returns true
        obstacles += BoundingBox(-3.0, 64.0, 19.0, 4.0, 67.0, 19.22)
        bike.boardingSpot(at) shouldBe null
    }

    "the side of a curb cannot support a parked Ducati when the floor disappears" {
        val bike = RoadGeometry(RoadVehicle.DUCATI)
        val world = mockk<World>()
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        val ledge = BoundingBox(-1.0, 63.0, -3.0, 0.0, 65.1875, 5.0)
        every { world.hasCollisionsIn(any()) } answers { ledge.overlaps(firstArg()) }
        val seat = Location(world, .47136688232422, 64.0, .267495, 180f, 0f)
        bike.boardingSpot(seat) shouldBe null
    }

    "a side click reaches the Ducati frame, tank, bars and front fairing while the tail still opens cargo" {
        val bike = RoadGeometry(RoadVehicle.DUCATI)
        for (yaw in 0 until 360 step 15) {
            fun point(x: Float, y: Float, z: Float) = Vector.fromJOML(bike.offset(x, y, z, yaw.toFloat()))
            val boxes = parkingTargets(bike.vehicle).map { target ->
                val base = point(0f, .02f, target.z)
                val r = target.width / 2.0
                val h = target.height / 2.0
                BoundingBox.of(base.add(Vector(0.0, h, 0.0)), r, h, r) to target.trunk
            }
            val direction = point(-1f, 0f, 0f)
            fun hitsTrunk(y: Float, z: Float): Boolean? {
                val eye = point(2f, y, z)
                return boxes.mapNotNull { (box, trunk) ->
                    box.rayTrace(eye, direction, 2.0)?.hitPosition?.distanceSquared(eye)?.let { it to trunk }
                }.minByOrNull { it.first }?.second
            }
            hitsTrunk(.68f, -.25f) shouldBe false
            hitsTrunk(1.13f, .33f) shouldBe false
            hitsTrunk(1.25f, .73f) shouldBe false
            hitsTrunk(1f, 1.09f) shouldBe false
            hitsTrunk(1.08f, -.6f) shouldBe true
        }
    }

    "a visible side above a ledge is usable even if the control centre is hidden, but a wall still blocks the seat" {
        MockBukkitTestRuntime.open().use {
            val f = RoadFixture(RoadVehicle.DUCATI)
            f.summon() shouldBe MountSpawnResult.SUCCESS
            f.controller.remove(f.owner.uniqueId, MountRemovalReason.DISMOUNTED)
            val body = f.controls.first()
            val at = body.location.clone()
            val shape = parkingTargets(RoadVehicle.DUCATI).first()
            val r = shape.width / 2.0
            every { body.location } answers { at.clone() }
            every { body.boundingBox } answers {
                BoundingBox(at.x - r, at.y, at.z - r, at.x + r, at.y + shape.height, at.z + r)
            }
            // The client encodes the hit relative to the entity base and rounds it on the wire.
            val hit = Vector(0.0, 1.1, r + .00003)
            val seat = f.stop.clone().add(0.0, 1.2, 0.0)
            fun click(offset: Vector = hit, hand: EquipmentSlot = EquipmentSlot.HAND) =
                f.parking.onInteractAt(PlayerInteractAtEntityEvent(f.owner, body, offset, hand))

            every { f.owner.hasLineOfSight(any<Location>()) } answers { firstArg<Location>() != at.clone().add(hit) }
            click() // visible centre, occluded click
            click(Vector(0.0, 1.1, r + .1))
            click(Vector(Double.NaN, 1.1, r))
            click(hand = EquipmentSlot.OFF_HAND)
            f.pigs.size shouldBe 1
            every { f.owner.hasLineOfSight(any<Entity>()) } returns false
            every { f.owner.hasLineOfSight(any<Location>()) } answers { firstArg<Location>() != seat }
            click()
            f.pigs.size shouldBe 1
            every { f.owner.hasLineOfSight(any<Location>()) } returns true
            every { f.owner.world } returns mockk<World>()
            click()
            every { f.owner.world } returns f.world
            every { f.owner.eyeLocation } answers { at.clone().add(0.0, 1.1, r + 3.01) }
            click()
            f.pigs.size shouldBe 1
            every { f.owner.eyeLocation } answers { at.clone().add(0.0, 1.1, r + 2.9) }
            click(Vector(0.0, 1.1, -r)) // the near face is in reach, the hit is not
            f.pigs.size shouldBe 1
            every { f.owner.isSneaking } returns true
            click()
            verify(exactly = 1) { f.trunks.open(f.owner, RoadVehicle.DUCATI.id, any(), any()) }
            every { f.owner.hasLineOfSight(any<Entity>()) } returns true
            click(Vector())
            verify(exactly = 2) { f.trunks.open(f.owner, RoadVehicle.DUCATI.id, any(), any()) }
            every { f.owner.hasLineOfSight(any<Entity>()) } returns false
            every { f.owner.isSneaking } returns false
            click()
            f.controller.activeSessionCount() shouldBe 1
            f.controller.parkedCount() shouldBe 0
            f.controller.shutdown()
            f.parking.close()
        }
    }
})
