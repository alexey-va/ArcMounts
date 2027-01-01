package ru.arc.mounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.papermc.paper.block.fluid.FluidData
import org.bukkit.Fluid
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.WorldBorder
import org.bukkit.util.BoundingBox
import org.joml.Vector3f
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.time.Duration
import kotlin.math.abs

class CraftTest : StringSpec({
    "level flight, independent lift and a dive share one bounded speed budget" {
        for (craft in Craft.entries) {
            var drive = CraftDrive(0f)
            repeat(80) {
                drive = drive.step(craft, MountInputState(forward = true), 4f)
                drive.rise shouldBe 0.0
                (drive.velocity(1.0).length <= 1.0) shouldBe true
            }
            (drive.speed > .99) shouldBe true
            repeat(50) {
                drive = drive.step(craft, MountInputState(forward = true), 65f)
                (drive.velocity(1.0).length <= 1.000001) shouldBe true
            }
            (drive.rise < -.4) shouldBe true
            repeat(40) {
                drive = drive.step(craft, MountInputState(jump = true), 65f)
                (drive.velocity(1.0).length <= 1.000001) shouldBe true
            }
            (drive.rise > .4) shouldBe true
            repeat(60) { drive = drive.step(craft, MountInputState(sneak = true)) }
            drive.speed shouldBe 0.0
            if (craft == Craft.JET) (drive.rise < -.13) shouldBe true else drive.rise shouldBe 0.0
        }
    }

    "the jet brakes in the air but can reverse on the runway, and the boat can back out underwater" {
        for (craft in Craft.entries) {
            val reverse = MountInputState(backward = true)
            var drive = CraftDrive(90f, .8)
            repeat(60) { drive = drive.step(craft, reverse) }
            if (craft == Craft.JET) {
                drive.speed shouldBe 0.0
                (drive.rise < 0) shouldBe true
                repeat(60) { drive = drive.step(craft, reverse, grounded = true) }
            }
            (drive.velocity(1.0).x > .2) shouldBe true
            drive.yaw shouldBe 90f
            drive = CraftDrive(179.9f).step(craft, MountInputState(right = true))
            (drive.yaw < -175f) shouldBe true
            val stopped = CraftDrive(-23f)
            stopped.step(craft, MountInputState(sneak = true), grounded = true) shouldBe stopped
        }
    }

    "vertical takeoff keeps the horizon visible and looking into a climb permits full pitch" {
        val jet = CraftGeometry(Craft.JET)
        jet.pitchLimit(0f) shouldBe .23f
        jet.pitchLimit(-23f) shouldBe .54f
        jet.pitchLimit(10f) shouldBe .10f
        val runway = CraftDrive(8f)
        runway.step(Craft.JET, MountInputState(forward = true), 70f, true).rise shouldBe 0.0
        val up = runway.step(Craft.JET, MountInputState(jump = true), 0f, true)
        (up.rise > 0) shouldBe true
        up.speed shouldBe 0.0
    }

    "pilot, hinge and propeller keep their local pivots across roll, yaw and parking" {
        for (craft in Craft.entries) {
            val geometry = CraftGeometry(craft)
            val seat = geometry.seat
            seat.toDouble() shouldBe ((if (craft == Craft.JET) 1.12 else 1.10) plusOrMinus .00001)
            val hinge = geometry.parts.single { it.name == "trunk" }
            for (yaw in listOf(0f, 90f, -179f, 180f, 360f)) {
                val frame = geometry.frame(yaw, .22f, -.3f)
                geometry.offset(VehiclePart("pilot", 0f, seat, 0f), frame, seat).length() shouldBe 0f
                val level = geometry.frame(yaw, 0f, 0f)
                val riding = geometry.transform(hinge, level, seat, 0f, 1f, 0f, false)
                val closed = geometry.transform(hinge, level, 0f, 0f, 1f, 0f, false)
                val open = geometry.transform(hinge, level, 0f, 0f, 1f, 0f, true)
                open.translation shouldBe closed.translation
                (open.rightRotation.transform(Vector3f(0f, 0f, 1f)).y > .9f) shouldBe true
                Vector3f(riding.translation).add(0f, seat, 0f).distance(closed.translation).toDouble() shouldBe
                    (0.0 plusOrMinus .00001)
                if (craft == Craft.SUBMARINE) {
                    val screw = geometry.parts.single { it.name == "propeller" }
                    val moving = geometry.transform(screw, frame, seat, 1.8f, 0f, 0f, false)
                    moving.translation shouldBe geometry.offset(screw, frame, seat)
                    moving.rightRotation.transform(Vector3f(0f, 0f, 1f)).z.toDouble() shouldBe (-1.0 plusOrMinus .00001)
                } else {
                    val gear = geometry.parts.single { it.name == "gear" }
                    val boost = geometry.parts.single { it.name == "boost" }
                    geometry.transform(gear, frame, seat, 0f, 0f, 1f, false).scale.length() shouldBe 0f
                    geometry.transform(boost, level, 0f, 0f, 1f, 0f, false).scale.length() shouldBe 0f
                }
            }
        }
    }

    "the five-blade propeller cannot alias into reverse at sprint and backs up when commanded" {
        for (speed in listOf(.12, .52, .96255, 1.05)) {
            propellerStep(speed, 0.0).toDouble() shouldBe (speed * .56 plusOrMinus .00001)
            propellerStep(-speed, 0.0) shouldBe -propellerStep(speed, 0.0)
            (propellerStep(speed, .65) < Math.PI / 5) shouldBe true
        }
    }

    "the engine starts once, sequences four overlapping takes and restarts each new mode at part zero" {
        for (craft in Craft.entries) {
            val engine = CraftEngine(craft)
            engine.start().sample shouldBe "start"
            val clips = (1L..208L).mapNotNull { tick ->
                engine.advance(tick, moving = tick in 128L..187L, boost = tick >= 168L)?.let { tick to it.sample }
            }
            clips.map { it.first } shouldBe (28L..208L step 20L).toList()
            clips.map { it.second } shouldBe listOf(
                "idle", "idle_b", "idle_c", "idle_d", "idle", "drive", "drive_b",
                if (craft == Craft.JET) "boost" else "drive_c", "idle", "idle_b",
            )
        }
    }

    "a wing, cabin roof, unloaded chunk or border blocks travel without trapping the other axes" {
        MockBukkitTestRuntime.open().use {
            val sea = CraftTrack(Craft.JET)
            val drive = CraftDrive(0f, 1.0, .35)
            sea.solid = BoundingBox(1.4, 64.8, -.92, 2.45, 65.2, -.82)
            val slide = sea.move(drive)
            slide.velocity.z shouldBe 0.0
            slide.velocity.y shouldBe .35
            sea.solid = BoundingBox(-2.0, 66.49, -2.0, 2.0, 66.7, 2.0)
            val under = sea.move(drive)
            (under.velocity.z > .9 && under.velocity.y in .12.. .131) shouldBe true
            sea.solid = null
            sea.at.z = 12.5
            every { sea.world.isChunkLoaded(any<Int>(), 1) } returns false
            every { sea.world.hasCollisionsIn(match { it.maxZ >= 16 }) } throws AssertionError("loaded a chunk")
            sea.move(drive).velocity.z shouldBe 0.0
            sea.at.z = 0.0
            every { sea.border.isInside(any<Location>()) } returns false
            sea.move(drive).velocity shouldBe MotionVector.ZERO
        }
    }

    "the tail cannot spawn or swing over the border while the seat remains inside" {
        MockBukkitTestRuntime.open().use {
            val runway = CraftTrack(Craft.JET)
            runway.at.x = 99.0
            runway.hull.fits(runway.at, 90f) shouldBe false
            runway.at.x = 97.0
            runway.hull.fits(runway.at, 0f) shouldBe true
            runway.move(CraftDrive(90f)).drive.yaw shouldBe 0f
            runway.at.x = 95.0
            runway.move(CraftDrive(90f)).drive.yaw shouldBe 90f
        }
    }

    "glancing hits keep only the unblocked speed and cannot slingshot the pilot past the wall" {
        MockBukkitTestRuntime.open().use {
            val runway = CraftTrack(Craft.JET)
            runway.solid = BoundingBox(-5.0, 64.0, 3.0, 5.0, 70.0, 4.0)
            val hit = runway.move(CraftDrive(5f, .9))
            hit.velocity.z shouldBe 0.0
            (abs(hit.velocity.x) in .07.. .09) shouldBe true
            hit.drive.speed shouldBe (abs(hit.velocity.x) plusOrMinus .00001)
            (hit.drive.step(Craft.JET, MountInputState()).speed < .08) shouldBe true
            runway.solid = null
            val climb = CraftDrive(0f, .97, .64)
            runway.move(climb).drive.speed shouldBe climb.speed
        }
    }

    "each extended wheel clears its own piece of runway and detects a raised half slab" {
        MockBukkitTestRuntime.open().use {
            val runway = CraftTrack(Craft.JET)
            for ((x, z) in listOf(0.0 to 1.172, -.826 to -1.757, .826 to -1.757)) {
                runway.solid = BoundingBox(x - .1, 64.0, z - .1, x + .1, 64.5, z + .1)
                runway.hull.fits(runway.at, 0f) shouldBe false
                runway.at.y += .5
                runway.hull.fits(runway.at, 0f) shouldBe true
                runway.hull.aboveGround(runway.at, .065) shouldBe true
                runway.at.y -= .5
            }
        }
    }

    "landing and surfacing use a partial last step, and a submarine cannot sail onto land or lava" {
        MockBukkitTestRuntime.open().use {
            val runway = CraftTrack(Craft.JET)
            runway.solid = BoundingBox(-8.0, 62.0, -8.0, 8.0, 63.88, 8.0)
            val descent = runway.move(CraftDrive(0f, .4, -.56)).velocity
            (abs(descent.y + .12) < .01) shouldBe true
            runway.at.y += descent.y
            runway.hull.aboveGround(runway.at, .065) shouldBe true
            val sea = CraftTrack(Craft.SUBMARINE)
            sea.water = { _, y, z -> y <= 64 && z <= 0 }
            val surfacing = sea.move(CraftDrive(0f, .54, .4)).velocity
            (surfacing.y in .23.. .24) shouldBe true
            sea.at.y += surfacing.y
            sea.at.z = .92
            sea.hull.canFloat(sea.at) shouldBe true
            sea.move(CraftDrive(0f, .65)).velocity.z shouldBe 0.0
            (sea.move(CraftDrive(0f, -.34)).velocity.z < 0) shouldBe true
            every { sea.wet.fluidType } returns Fluid.FLOWING_WATER
            every { sea.wet.computeHeight(any()) } returns 1f / 9f
            sea.at.y = 64.0
            sea.hull.canFloat(sea.at) shouldBe false
            every { sea.wet.computeHeight(any()) } returns 8f / 9f
            sea.at.y = 64.10
            sea.hull.canFloat(sea.at) shouldBe true
            every { sea.wet.fluidType } returns Fluid.LAVA
            sea.hull.canFloat(sea.at) shouldBe false
        }
    }
})

private fun CraftDrive.step(craft: Craft, input: MountInputState, pitch: Float = 0f, grounded: Boolean = false) =
    advance(craft, input, pitch, grounded, 1.0,
        MountMotionTiming(Duration.ofMillis(1200), Duration.ofMillis(720), Duration.ofMillis(800)), 1.0, .65, .75)

private class CraftTrack(craft: Craft) {
    val world = mockk<World>()
    val border = mockk<WorldBorder>()
    val at = Location(world, 0.0, 64.0, 0.0)
    val hull = CraftHull(craft)
    val wet = mockk<FluidData>()
    private val dry = mockk<FluidData>()
    var solid: BoundingBox? = null
    var water: (Int, Int, Int) -> Boolean = { _, _, _ -> false }

    init {
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        every { world.minHeight } returns -64
        every { world.maxHeight } returns 320
        every { world.worldBorder } returns border
        every { border.center } returns Location(world, 0.0, 0.0, 0.0)
        every { border.size } returns 200.0
        every { border.isInside(any<Location>()) } returns true
        every { world.hasCollisionsIn(any()) } answers { solid?.overlaps(firstArg<BoundingBox>()) ?: false }
        every { wet.fluidType } returns Fluid.WATER
        every { wet.computeHeight(any()) } returns 1f
        every { dry.fluidType } returns Fluid.EMPTY
        every { world.getFluidData(any<Int>(), any<Int>(), any<Int>()) } answers {
            if (water(firstArg(), secondArg(), thirdArg())) wet else dry
        }
    }

    fun move(next: CraftDrive) = hull.move(at, CraftDrive(0f), next, 1.0, 352.0)
}
