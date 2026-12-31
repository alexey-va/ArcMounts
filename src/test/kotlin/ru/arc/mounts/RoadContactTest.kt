package ru.arc.mounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.util.BoundingBox
import java.time.Duration
import kotlin.math.abs

class RoadContactTest : StringSpec({
    "an open road uses the original velocity and steering and a stop requires no world query" {
        val drive = RoadDrive(179f, .8)
        val desired = RoadDrive(-176f, .82, .5f)
        val track = ContactTrack(RoadVehicle.VESTA, drive)
        val motion = track.motion(desired)
        motion.drive shouldBe desired
        motion.velocity shouldBe desired.forward * desired.speed
        track.probes shouldBe 3
        val stopped = drive.copy(speed = 0.0)
        track.motion(stopped).drive shouldBe stopped
        track.probes shouldBe 3
    }

    for (type in RoadVehicle.entries) {
        for (direction in listOf(1, -1)) {
            val gas = MountInputState(forward = direction > 0, backward = direction < 0)
            val speed = if (direction > 0) .8 else -.256

            "$type keeps moving along a wall on repeated glancing contact, direction $direction" {
                val track = ContactTrack(type, RoadDrive(-15f * direction, speed))
                track.sideWall()
                repeat(16) { track.step(gas) }
                track.at.x shouldBe (0.0 plusOrMinus 1e-8)
                (track.at.z * direction > abs(speed) * 12) shouldBe true
                (track.drive.speed * direction > 0) shouldBe true
            }

            "$type can steer away from a wall even when its opposite end swings into it, direction $direction" {
                for (side in listOf(-1, 1)) {
                    val track = ContactTrack(type, RoadDrive(0f))
                    track.sideWall(side)
                    repeat(15) { track.step(gas.copy(right = side > 0, left = side < 0)) }
                    (track.at.x * side < -.5) shouldBe true
                    (track.drive.yaw * direction * side > 10f) shouldBe true
                }
            }

            "$type can drive straight out of a tight gap while steering, direction $direction" {
                val track = ContactTrack(type, RoadDrive(0f))
                track.sideWall()
                track.sideWall(-1)
                repeat(10) { track.step(gas.copy(right = true)) }
                (abs(track.at.x) < .001) shouldBe true
                (track.at.z * direction > 1.0) shouldBe true
                track.drive.yaw shouldBe 0f
            }
        }

        "$type resumes the requested heading as soon as the corner is clear" {
            val track = ContactTrack(type, RoadDrive(-15f, .8))
            track.sideWall(end = 2.0)
            track.step(MountInputState(forward = true))
            track.at.x shouldBe (0.0 plusOrMinus 1e-8)
            repeat(10) { track.step(MountInputState(forward = true)) }
            (track.at.x > .5) shouldBe true
            track.drive.yaw shouldBe -15f
        }

        "$type stops at a solid wall and can back straight out" {
            val track = ContactTrack(type, RoadDrive(0f, .8))
            track.frontWall()
            repeat(5) { track.step(MountInputState(forward = true)) }
            track.drive.speed shouldBe 0.0
            track.at.z shouldBe 0.0
            repeat(5) { track.step(MountInputState(backward = true)) }
            (track.at.z < -.3) shouldBe true
        }

        "$type can turn either way after a head-on stop" {
            for (right in listOf(false, true)) {
                val track = ContactTrack(type, RoadDrive(0f))
                track.frontWall()
                repeat(15) { track.step(MountInputState(forward = true, left = !right, right = right)) }
                (abs(track.drive.yaw) > 15f) shouldBe true
                (abs(track.at.x) > .5) shouldBe true
            }
        }

        "$type cannot slide through a closed corner and can reverse out" {
            val track = ContactTrack(type, RoadDrive(-35f, .8))
            track.sideWall()
            track.frontWall()
            repeat(5) { track.step(MountInputState(forward = true)) }
            track.drive.speed shouldBe 0.0
            track.at.x shouldBe 0.0
            track.at.z shouldBe 0.0
            repeat(6) { track.step(MountInputState(backward = true)) }
            (track.at.x < 0.0 && track.at.z < 0.0) shouldBe true
        }

        "$type keeps low steps native and respects both a low ceiling and unloaded chunks" {
            val gas = MountInputState(forward = true)
            val step = ContactTrack(type, RoadDrive(0f, .8))
            step.frontWall(top = 65.0)
            step.step(gas)
            step.at.z shouldBe .8

            val roof = ContactTrack(type, RoadDrive(0f, .8))
            roof.lowCeiling()
            roof.step(gas)
            roof.at.z shouldBe 0.0

            val edge = ContactTrack(type, RoadDrive(0f, .8))
            edge.unloadedAhead()
            val start = edge.at.z
            repeat(3) { edge.step(gas) }
            edge.at.z shouldBe start
        }
    }
})

/** Re-run the actual three clearance checks after every carrier step, including the asymmetric driver seat. */
private class ContactTrack(type: RoadVehicle, var drive: RoadDrive) {
    private val geometry = RoadGeometry(type)
    private val world = mockk<World>()
    val at = Location(world, 0.0, 64.0, 0.0)
    private val barriers = mutableListOf<BoundingBox>()
    private val start = mutableListOf<BoundingBox>()
    var probes = 0
        private set
    private val timing = if (geometry.bike) {
        MountMotionTiming(Duration.ofMillis(800), Duration.ofMillis(350), Duration.ofMillis(350))
    } else {
        MountMotionTiming(Duration.ofMillis(1150), Duration.ofMillis(450), Duration.ofMillis(500))
    }

    init {
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        every { world.hasCollisionsIn(any()) } answers {
            val box = firstArg<BoundingBox>()
            probes++
            if (start.size < 3) start += box
            barriers.any(box::overlaps)
        }
        geometry.fits(at, drive.yaw) shouldBe true
        probes = 0
    }

    fun sideWall(side: Int = 1, end: Double = 100.0) {
        val x = if (side > 0) start.maxOf { it.maxX } + .0005 else start.minOf { it.minX } - 1.0005
        barriers += BoundingBox(x, 64.0, -100.0, x + 1.0, 68.0, end)
    }

    fun frontWall(top: Double = 68.0) {
        val z = start.maxOf { it.maxZ } + .0005
        barriers += BoundingBox(-100.0, 64.0, z, 100.0, top, z + 1.0)
    }

    fun lowCeiling() {
        val z = start.first().maxZ + .0005
        barriers += BoundingBox(-100.0, 65.5, z, 100.0, 66.5, z + 1.0)
    }

    fun unloadedAhead() {
        at.z = 16.0 - start.maxOf { it.maxZ } - .0005
        every { world.isChunkLoaded(any<Int>(), 1) } returns false
        every { world.hasCollisionsIn(match { it.maxZ >= 16 }) } throws AssertionError("query in unloaded chunk")
    }

    fun motion(desired: RoadDrive) = geometry.constrainRoadMotion(at, drive, desired)

    fun step(input: MountInputState) {
        val desired = drive.advance(input, .8, timing, 1.0)
        val motion = motion(desired)
        (motion.velocity.length <= abs(desired.speed) + 1e-9) shouldBe true
        at.add(motion.velocity.x, 0.0, motion.velocity.z)
        drive = motion.drive
        geometry.fits(at, drive.yaw) shouldBe true
    }
}
