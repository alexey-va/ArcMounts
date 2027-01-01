package ru.arc.mounts

import io.kotest.assertions.withClue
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
        val straight = ContactTrack(RoadVehicle.DUCATI, RoadDrive(-45f, 1.05))
        straight.motion(straight.drive).drive shouldBe straight.drive
        straight.probes shouldBe 3
    }

    "Vesta leaves room for its rear to swing at the start of the tick in a one-sided turn" {
        // The driver is .46 blocks off centre, leaving only .10 at the left wall.
        val track = ContactTrack(RoadVehicle.VESTA, RoadDrive(0f, .876251537))
        track.at.z = 12.380318707
        track.obstacle(-2.5, -1.5, z = 8.0, depth = 17.0)
        track.obstacle(-10.5, .5, z = 20.0)
        repeat(24) {
            track.step(MountInputState(forward = true), .9568)
            (track.drive.speed > .85) shouldBe true
        }
        (track.at.x in 2.21..2.55 && track.at.z > 30) shouldBe true
        track.drive.yaw shouldBe 0f
    }

    "Vesta gives its mirrors space at the entrance and exit of the same turn" {
        val track = ContactTrack(RoadVehicle.VESTA, RoadDrive(0f))
        val car = RoadGeometry(RoadVehicle.VESTA)
        track.at.z = .5
        track.obstacle(-2.5, -1.5, z = 8.0, depth = 17.0)
        track.obstacle(-10.5, .5, z = 20.0)
        repeat(46) {
            val before = track.at.x
            track.step(MountInputState(forward = true), .9568)
            if (track.at.z in 7.0..11.0) (track.at.x > .21) shouldBe true
            if (track.at.z in 10.0..17.0) {
                val rear = car.trailingOffset(track.drive.speed, track.drive.yaw)
                // Include the visible body while checking rotation at the old position.
                (before + rear.x - car.clearance - car.shoulder >= -1.5) shouldBe true
            }
            if (track.at.z in 19.0..22.0) (track.at.x > 2.21) shouldBe true
        }
        (track.at.z > 30) shouldBe true
        track.drive.yaw shouldBe 0f
    }

    "Ducati chooses the supported side before a missing block on the approach" {
        val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(0f, .8))
        track.at.x = .5
        track.obstacle(0.0, 1.0)
        track.pothole = true
        repeat(30) {
            track.step(MountInputState(forward = true))
            (track.at.x >= .5) shouldBe true
        }
        (track.at.x > 1.5 && track.at.z > 20.0) shouldBe true
        track.drive.yaw shouldBe 0f
    }

    "Ducati levels out gradually if support disappears during a bend" {
        val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(0f, .8))
        track.at.x = .5
        track.obstacle(0.0, 1.0)
        val gas = MountInputState(forward = true)
        repeat(9) { track.step(gas) }
        (track.drive.yaw > 12f) shouldBe true
        track.pothole = true
        repeat(20) {
            track.step(gas)
            if (track.at.z in 8.0..9.0) (track.at.x >= 0.0) shouldBe true
        }
        (track.at.z > 15.0) shouldBe true
        track.drive.yaw shouldBe 0f
    }

    "Vesta tries the other side when a free lane would pin its rear on the first step" {
        val track = ContactTrack(RoadVehicle.VESTA, RoadDrive(0f))
        track.at.x = .4005
        track.at.z = .8095
        track.obstacle(-2.0, -1.0, z = -4.0, depth = 4.0)
        track.obstacle(0.0, 1.0, z = 3.0)
        repeat(40) { track.step(MountInputState(forward = true)) }
        withClue("finished at ${track.at.x}, ${track.at.z}") {
            (track.at.x > 2.8 && track.at.z > 6.0) shouldBe true
            track.drive.yaw shouldBe 0f
        }
    }

    "a thin obstacle across a diagonal still blocks the sweep when both endpoints fit" {
        val bike = RoadGeometry(RoadVehicle.DUCATI)
        val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(-45f))
        track.obstacle(1.15, 1.16, z = .69, depth = .01)
        val end = track.at.clone().add(.7, 0.0, .7)
        bike.fits(track.at, -45f) shouldBe true
        bike.fits(end, -45f) shouldBe true
        bike.fitsSweep(track.at, -45f, end, -45f) shouldBe false
    }

    for ((type, drive, offset) in listOf(
        Triple(RoadVehicle.DUCATI, RoadDrive(12f, .904), -.1),
        Triple(RoadVehicle.VESTA, RoadDrive(28f, .9568), -.7),
    )) {
        "$type keeps rolling when a diagonal exit only clips the corner of the enclosing box" {
            val track = ContactTrack(type, drive)
            val axis = drive.forward
            track.at.x = .5 - axis.x * 12 + offset * axis.z
            track.at.z = .5 - axis.z * 12 - offset * axis.x
            track.obstacle(0.0, 1.0, z = 0.0)
            repeat(22) { tick ->
                track.step(MountInputState(forward = true), drive.speed)
                withClue("tick ${tick + 1} at ${track.at.x}, ${track.at.z}") {
                    track.drive.speed shouldBe (drive.speed plusOrMinus 1e-8)
                }
            }
            track.drive.yaw shouldBe drive.yaw
        }
    }

    for (type in RoadVehicle.entries) {
        for (direction in listOf(1, -1)) {
            val gas = MountInputState(forward = direction > 0, backward = direction < 0)
            val speed = if (direction > 0) .8 else -.256

            "$type bends smoothly around a post before contact and straightens out, direction $direction" {
                val cruise = if (direction > 0) 1.05 else -.336
                val track = ContactTrack(type, RoadDrive(0f, cruise))
                track.obstacle(-.5, .5, direction)
                val lateral = mutableListOf(0.0)
                var startedAt = Double.POSITIVE_INFINITY
                repeat(if (direction > 0) 22 else 64) {
                    val x = track.at.x
                    track.step(gas, 1.05)
                    lateral += track.at.x - x
                    if (abs(track.at.x) > .001) startedAt = minOf(startedAt, track.at.z * direction)
                }
                withClue("finished at ${track.at.x}, ${track.at.z} after lateral steps $lateral") {
                    (track.at.z * direction > 19) shouldBe true
                    (startedAt < 9.0) shouldBe true
                    val minShift = if (type == RoadVehicle.DUCATI) 1.0 else 1.30
                    (abs(track.at.x) in minShift..2.55) shouldBe true
                    (lateral.all { it * track.at.x >= -1e-8 }) shouldBe true
                    (lateral.zipWithNext().maxOf { (a, b) -> abs(b - a) } < .35) shouldBe true
                    lateral.last() shouldBe (0.0 plusOrMinus 1e-8)
                    track.drive.yaw shouldBe 0f
                    track.drive.speed shouldBe (cruise plusOrMinus 1e-8)
                }
            }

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

        "$type takes the free side of a wall end and never assists towards missing ground" {
            val gas = MountInputState(forward = true)
            for (edge in listOf(false, true)) {
                val track = ContactTrack(type, RoadDrive(0f, .8))
                track.obstacle(if (edge) -100.0 else -.5, .5)
                if (!edge) track.road(min = if (type == RoadVehicle.DUCATI) -.5 else -1.45)
                repeat(27) { track.step(gas) }
                withClue("edge=$edge finished at ${track.at.x}, ${track.at.z}") {
                    (track.at.x > .9) shouldBe true
                    (track.at.z > 18.0) shouldBe true
                    track.drive.yaw shouldBe 0f
                }
            }

            val bridge = ContactTrack(type, RoadDrive(0f, .8))
            bridge.obstacle(-.5, .5)
            bridge.road(min = if (type == RoadVehicle.DUCATI) -.5 else -1.45, max = .5)
            repeat(27) { bridge.step(gas) }
            bridge.at.x shouldBe 0.0
            (bridge.at.z in 8.0..12.0) shouldBe true
            bridge.drive.speed shouldBe 0.0
        }

        "$type clears a post even when starting with the bumper touching it" {
            val track = ContactTrack(type, RoadDrive(0f))
            track.obstacle(-.5, .5, z = track.nose + .0005)
            repeat(36) { track.step(MountInputState(forward = true)) }
            withClue("finished at ${track.at.x}, ${track.at.z}") {
                (abs(track.at.x) in .9..2.35) shouldBe true
                (track.at.z > 5.0) shouldBe true
            }
        }

        "$type clears the far corner of an oblique post and does not steer at empty diagonals" {
            val gas = MountInputState(forward = true)
            val track = ContactTrack(type, RoadDrive(-45f, .8))
            track.obstacle(8.5, 9.5, z = 8.5)
            repeat(27) { track.step(gas) }
            withClue("finished at ${track.at.x}, ${track.at.z}, ${track.drive.yaw}") {
                (track.at.x > 12.0 && track.at.z > 12.0) shouldBe true
                track.drive.yaw shouldBe -45f
            }
            val clear = ContactTrack(type, RoadDrive(-45f, .8))
            clear.obstacle(6.0, 7.0, z = 10.0)
            repeat(27) { clear.step(gas) }
            clear.at.x shouldBe (clear.at.z plusOrMinus 1e-8)
        }

        "$type gives steering back immediately during a bypass" {
            val track = ContactTrack(type, RoadDrive(0f, .8))
            track.obstacle(-.5, .5)
            repeat(12) { if (track.drive.yaw == 0f) track.step(MountInputState(forward = true)) }
            (abs(track.drive.yaw) > 1f) shouldBe true
            val manual = track.drive.copy(yaw = track.drive.yaw - 4f, steering = -.45f)
            track.motion(manual) shouldBe RoadMotion(manual, manual.forward * manual.speed)
            track.drive = manual
            track.motion(manual).drive shouldBe manual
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

        "$type settles against a continuous wall instead of repeatedly steering away from it" {
            val track = ContactTrack(type, RoadDrive(-15f))
            track.obstacle(3.25, 4.25, z = -10.0, depth = 85.0)
            val gas = MountInputState(forward = true)
            repeat(22) { track.step(gas) }
            val x = track.at.x
            val z = track.at.z
            repeat(20) { track.step(gas) }
            withClue("slid from ($x, $z) to (${track.at.x}, ${track.at.z}) with yaw ${track.drive.yaw}") {
                (abs(track.at.x - x) < .28) shouldBe true
                (track.at.z - z > 8) shouldBe true
                track.drive.yaw shouldBe -15f
            }
        }

        "$type stops at a solid wall and can back straight out" {
            val track = ContactTrack(type, RoadDrive(0f, .8))
            track.frontWall()
            repeat(5) { track.step(MountInputState(forward = true)) }
            track.drive.speed shouldBe 0.0
            track.at.z shouldBe 0.0
            val before = track.probes
            track.motion(RoadDrive(0f, .1)).drive.speed shouldBe 0.0
            (track.probes - before <= 3) shouldBe true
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
    private var ground = BoundingBox(-100.0, 63.0, -100.0, 100.0, 64.0, 100.0)
    var pothole = false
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
            val overHole = pothole && box.minX >= -1.0 && box.maxX <= 0.0 && box.minZ >= 8.0 && box.maxZ <= 9.0
            (!overHole && ground.overlaps(box)) || barriers.any(box::overlaps)
        }
        geometry.fits(at, drive.yaw) shouldBe true
        probes = 0
    }

    fun road(min: Double, max: Double = 100.0) {
        ground = BoundingBox(min, 63.0, -100.0, max, 64.0, 100.0)
    }

    val nose get() = start.maxOf { it.maxZ }

    fun obstacle(min: Double, max: Double, direction: Int = 1, z: Double = if (direction > 0) 12.0 else -13.0, depth: Double = 1.0) {
        barriers += BoundingBox(min, 64.0, z, max, 68.0, z + depth)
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

    fun step(input: MountInputState, limit: Double = .8) {
        val desired = drive.advance(input, limit, timing, 1.0)
        val motion = motion(desired)
        (motion.velocity.length <= abs(desired.speed) + 1e-9) shouldBe true
        if (desired.steering == 0f) {
            // Paper sets the new rotation immediately and integrates velocity later.
            withClue("at ${at.x}, ${at.z} turning from ${drive.yaw} to ${motion.drive.yaw}") {
                geometry.fits(at, motion.drive.yaw) shouldBe true
                val angle = (motion.drive.yaw - drive.yaw + 540.0).mod(360.0) - 180.0
                (abs(angle) <= if (geometry.bike) 12.001 else 9.001) shouldBe true
            }
        }
        at.add(motion.velocity.x, 0.0, motion.velocity.z)
        drive = motion.drive
        geometry.fits(at, drive.yaw) shouldBe true
    }
}
