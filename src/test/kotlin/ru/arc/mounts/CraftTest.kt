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
    "looking back across a wall turn clears either end without hooking a wing" {
        MockBukkitTestRuntime.open().use {
            for (craft in Craft.entries) for (mirror in listOf(1, -1)) {
                val jet = craft == Craft.JET
                val limit = if (jet) 3.22575 else 1.39725
                val track = CraftTrack(craft)
                every { track.border.size } returns 1000.0
                track.at.x = (if (jet) -87.5 else 88.5) * mirror
                track.at.y = if (jet) -43.10891232664946 else -54.0
                track.at.z = if (jet) 94.814665680746 else 97.57912440203262
                track.water = { _, _, _ -> !jet }
                track.solid = BoundingBox(track.at.x - 7.5, -60.0, 100.0, track.at.x + 7.5, -24.0, 101.0)
                val initial = if (mirror == 1) 0f else -.01f
                var drive = CraftDrive(initial, if (jet) 3.187458153229423 else 1.3971564300891852)
                repeat(4) { drive = track.steer(drive, initial, limit).drive }
                (drive.yaw * mirror in 35.9f..36.1f) shouldBe true
                val target = -115f * mirror
                repeat(36) {
                    drive = track.steer(drive, target, limit).drive
                    (drive.speed > .01) shouldBe true
                    track.hull.fits(track.at, drive.yaw) shouldBe true
                }
                drive.yaw shouldBe target
                (track.at.z < 96 && drive.speed > limit * .6) shouldBe true
            }
        }
    }

    "the jet can turn free from the recorded wingtip position beside a square corner" {
        MockBukkitTestRuntime.open().use {
            val track = CraftTrack(Craft.JET)
            every { track.border.size } returns 1000.0
            track.at.x = -95.05856247584873
            track.at.y = -43.10891232664946
            track.at.z = 101.80250645471423
            // Both poses fit in both scenes. Moving the corner by .02 blocks
            // catches the wing strictly between them and must veto the turn.
            val before = CraftDrive(-56.25f)
            val after = CraftDrive(-61.875f)
            track.solid = BoundingBox(-95.0, -60.0, 99.98, -80.0, -24.0, 101.0)
            track.hull.fits(track.at, before.yaw) shouldBe true
            track.hull.fits(track.at, after.yaw) shouldBe true
            track.hull.move(track.at, before, after, 3.22575, 352.0).drive.yaw shouldBe before.yaw
            track.solid = BoundingBox(-95.0, -60.0, 100.0, -80.0, -24.0, 101.0)
            track.hull.move(track.at, before, after, 3.22575, 352.0).drive.yaw shouldBe after.yaw
            val start = track.at.clone()
            var drive = before
            repeat(12) {
                drive = track.steer(drive, -115f, 3.22575).drive
                track.hull.fits(track.at, drive.yaw) shouldBe true
            }
            (track.at.distance(start) > 1.0) shouldBe true
        }
    }

    "a nearly parallel opposite gaze reverses a wall course on either side" {
        MockBukkitTestRuntime.open().use {
            for (craft in Craft.entries) for (mirror in listOf(1, -1)) {
                val track = CraftTrack(craft)
                val limit = if (craft == Craft.JET) 3.22575 else 1.39725
                track.water = { _, _, _ -> craft == Craft.SUBMARINE }
                track.solid = BoundingBox(-95.0, 62.0, 2.85, 95.0, 69.0, 3.0)
                val initial = if (mirror == 1) 0f else -.01f
                var drive = CraftDrive(initial, limit)
                repeat(12) { drive = track.steer(drive, initial, limit).drive }
                drive.yaw shouldBe 90f * mirror
                repeat(25) { tick ->
                    val motion = track.steer(drive, -85f * mirror, limit)
                    if (tick >= 15) (motion.velocity.x * mirror > .1) shouldBe true
                    drive = motion.drive
                    track.hull.fits(track.at, drive.yaw) shouldBe true
                }
                (drive.forward.x * mirror > .9 && drive.speed > .1) shouldBe true
            }
        }
    }

    "look steering takes the short arc under thrust and never carries over into braking or manual input" {
        val thrust = MountInputState(forward = true)
        for (craft in Craft.entries) {
            val drive = CraftDrive(179f, .8)
            val free = drive.step(craft, thrust)
            free.yaw shouldBe 179f
            val north = drive.step(craft, thrust, lookYaw = -179f)
            north.yaw shouldBe -179f
            north.rudder shouldBe 0f
            north.speed shouldBe free.speed
            (CraftGeometry(craft).bankTarget(drive, north, .8) > 0) shouldBe true
            north.step(craft, thrust, lookYaw = 179f).yaw shouldBe 179f
            val aiming = CraftDrive(0f, .8).step(craft, thrust, lookYaw = 70f)
            (aiming.yaw in 1f..6f) shouldBe true
            val manual = aiming.step(craft, thrust.copy(left = true), lookYaw = 70f)
            (manual.yaw < aiming.yaw) shouldBe true
            manual.step(craft, MountInputState(backward = true), lookYaw = 70f).yaw shouldBe manual.yaw
            (aiming.step(craft, thrust.copy(right = true), lookYaw = -70f).yaw > aiming.yaw) shouldBe true
            for (input in listOf(MountInputState(), MountInputState(backward = true), thrust.copy(backward = true))) {
                aiming.step(craft, input, lookYaw = 130f) shouldBe aiming.step(craft, input)
            }
            aiming.step(craft, thrust, lookYaw = Float.NaN) shouldBe aiming.step(craft, thrust)
        }
    }

    "a camera aimed into a wall cannot pull the craft back off the tangent and looking away releases it" {
        MockBukkitTestRuntime.open().use {
            for (moveCamera in listOf(false, true)) for (craft in Craft.entries) {
                val track = CraftTrack(craft)
                val limit = if (craft == Craft.JET) 3.22575 else 1.39725
                track.water = { _, _, _ -> craft == Craft.SUBMARINE }
                track.solid = BoundingBox(-95.0, 62.0, 2.85, 95.0, 69.0, 3.0)
                var drive = CraftDrive(0f, limit)
                repeat(22) { tick ->
                    val motion = track.steer(drive, 0f, limit)
                    if (tick >= 10) {
                        abs(motion.drive.yaw) shouldBe 90f
                        motion.velocity.z shouldBe (0.0 plusOrMinus .00001)
                    }
                    (motion.velocity.horizontalLength > .01) shouldBe true
                    drive = motion.drive
                }
                if (!moveCamera) track.solid = null
                val motion = track.steer(drive, if (moveCamera) 180f else 0f, limit)
                (if (moveCamera) motion.velocity.z < 0 else motion.velocity.z > 0) shouldBe true
                track.hull.fits(track.at, motion.drive.yaw) shouldBe true
            }
        }
    }

    "a steady camera keeps the short bypass and a new heading can cancel it immediately" {
        MockBukkitTestRuntime.open().use {
            for (craft in Craft.entries) {
                val track = CraftTrack(craft)
                val limit = if (craft == Craft.JET) 3.22575 else 1.39725
                track.water = { _, _, _ -> craft == Craft.SUBMARINE }
                track.solid = BoundingBox(-.5, 62.0, 20.0, .5, 69.0, 21.0)
                var drive = CraftDrive(0f, limit)
                repeat(22) {
                    val motion = track.steer(drive, 0f, limit)
                    (motion.velocity.z > .75 * limit) shouldBe true
                    drive = motion.drive
                    track.hull.fits(track.at, drive.yaw) shouldBe true
                }
                drive.yaw shouldBe 0f
                (abs(track.at.x) in 1.4..6.0 && track.at.z > 25) shouldBe true
                track.at.x = 0.0
                track.at.z = 20.0 - limit * 5
                val entered = track.steer(drive, 0f, limit).drive
                (abs(entered.yaw) > 1f) shouldBe true
                val redirected = track.steer(entered, if (entered.yaw > 0) -60f else 60f, limit)
                (abs(redirected.drive.yaw) < abs(entered.yaw)) shouldBe true
            }
        }
    }

    "a turn across north banks the visible jet without holding the rudder" {
        val jet = CraftGeometry(Craft.JET)
        val before = CraftDrive(177f, 3.2)
        val turn = before.copy(yaw = -174f)
        jet.bankTarget(before, turn, 3.2) shouldBe .24f
        jet.bankTarget(turn, before, 3.2) shouldBe -.24f
        jet.bankTarget(turn, turn, 3.2) shouldBe 0f
        jet.bankTarget(before, turn, 0.0) shouldBe 0f
        jet.bankTarget(before, turn.copy(rudder = 1f), 3.2) shouldBe .64f
        turn.rudder shouldBe 0f
    }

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

    "an off-course block inside the broad phase does not steer a jet on a clear diagonal" {
        MockBukkitTestRuntime.open().use {
            val track = CraftTrack(Craft.JET)
            track.at.y = 63.70
            track.solid = BoundingBox(4.0, 65.0, 1.0, 5.0, 66.0, 2.0)
            val drive = CraftDrive(-45f, 3.22575)
            val (course, displacement) = track.hull.move(track.at, drive, drive, drive.speed, 352.0, true)
            course shouldBe drive
            displacement shouldBe drive.velocity(drive.speed)
        }
    }

    "a head-on pilot takes the nearer open end of a broad wall from either side" {
        MockBukkitTestRuntime.open().use {
            for (craft in Craft.entries) for (direction in listOf(-1, 1)) {
                val track = CraftTrack(craft)
                val limit = if (craft == Craft.JET) 3.22575 else 1.39725
                track.at.x = 5.0 * direction
                track.water = { _, _, _ -> craft == Craft.SUBMARINE }
                track.solid = BoundingBox(-7.5, 62.0, 25.0, 7.5, 69.0, 26.0)
                var drive = CraftDrive(0f, limit)
                repeat(27) {
                    val (next, step) = track.hull.move(track.at, drive, drive, limit, 352.0, true)
                    track.at.add(step.x, step.y, step.z)
                    drive = next
                    track.hull.fits(track.at, next.yaw) shouldBe true
                }
                (track.at.x * direction > 8.0) shouldBe true
            }
        }
    }

    "holding thrust steers the whole craft along a solid wall without repeated stops" {
        MockBukkitTestRuntime.open().use {
            for (craft in Craft.entries) for (yaw in listOf(0f, -32f)) {
                val track = CraftTrack(craft)
                val limit = if (craft == Craft.JET) 3.4 else 1.4
                track.water = { _, _, _ -> craft == Craft.SUBMARINE }
                track.solid = BoundingBox(-90.0, 62.0, 2.85, 90.0, 69.0, 3.0)
                var drive = CraftDrive(yaw, limit)
                repeat(15) {
                    val next = drive.advance(craft, MountInputState(forward = true), 0f, false, limit,
                        MountMotionTiming(Duration.ofMillis(1200), Duration.ofMillis(720), Duration.ofMillis(800)),
                        1.0, .65, .75)
                    val (turned, travel) = track.hull.move(track.at, drive, next, limit, 352.0, assist = true)
                    (abs(turned.yaw - drive.yaw) <= 12.01) shouldBe true
                    turned.rudder shouldBe 0f
                    (travel.horizontalLength > .01 && travel.length <= limit + 1e-6) shouldBe true
                    turned.speed shouldBe (travel.horizontalLength plusOrMinus .00001)
                    if (yaw < 0f) (travel.x > 0) shouldBe true
                    track.at.add(travel.x, travel.y, travel.z)
                    track.hull.fits(track.at, turned.yaw) shouldBe true
                    drive = turned
                }
                abs(drive.yaw) shouldBe 90f
                (abs(track.at.x) > limit * 5) shouldBe true
            }
        }
    }

    "a boosted craft bends around one post then resumes the original heading" {
        MockBukkitTestRuntime.open().use {
            for (craft in Craft.entries) {
                val track = CraftTrack(craft)
                val limit = if (craft == Craft.JET) 3.4 else 1.4
                every { track.border.size } returns 1000.0
                track.at.z = 94.815 - limit * 5
                track.water = { _, _, _ -> craft == Craft.SUBMARINE }
                track.solid = BoundingBox(-.5, 62.0, 100.0, .5, 69.0, 101.0)
                var drive = CraftDrive(0f, limit)
                var turned = false
                repeat(22) {
                    val (next, step) = track.hull.move(track.at, drive, drive, limit, 352.0, true)
                    (abs(next.yaw - drive.yaw) <= 9.01) shouldBe true
                    (step.z > limit * .75) shouldBe true
                    (step.length <= limit + 1e-6) shouldBe true
                    if (abs(next.yaw) > 1f) turned = true
                    track.at.add(step.x, step.y, step.z)
                    track.hull.fits(track.at, next.yaw) shouldBe true
                    drive = next
                }
                turned shouldBe true
                drive.yaw shouldBe 0f
                (abs(track.at.x) in 1.4..6.0 && track.at.z > 110) shouldBe true
            }
        }
    }

    "a close post with a blocked left lane leaves room for the wing and the pilot can take over" {
        MockBukkitTestRuntime.open().use {
            val track = CraftTrack(Craft.JET)
            every { track.border.size } returns 1000.0
            track.at.z = 94.815
            track.solid = BoundingBox(-.5, 62.0, 100.0, .5, 69.0, 101.0)
            track.sides = listOf(BoundingBox(-8.0, 62.0, 85.0, -2.78, 69.0, 105.0))
            var drive = CraftDrive(0f, 3.4)
            repeat(12) {
                val (next, step) = track.hull.move(track.at, drive, drive.copy(speed = 3.4), 3.4, 352.0, true)
                if (it == 0) (step.x > 0 && step.z > 0) shouldBe true
                (step.horizontalLength > .01) shouldBe true
                track.at.add(step.x, step.y, step.z)
                track.hull.fits(track.at, next.yaw) shouldBe true
                drive = next
            }
            drive.yaw shouldBe 0f
            (track.at.z > 110 && track.at.x in 3.2..6.0) shouldBe true
            track.at.x = 0.0
            track.at.z = 84.0
            track.sides = emptyList()
            val turn = track.hull.move(track.at, drive, drive, 3.4, 352.0, true).drive
            (turn.yaw != 0f) shouldBe true
            val manual = turn.copy(yaw = turn.yaw - 3f, rudder = -.5f)
            track.hull.move(track.at, turn, manual, 3.4, 352.0).drive shouldBe manual
            track.solid = null
            val released = manual.copy(rudder = 0f)
            track.hull.move(track.at, manual, released, 3.4, 352.0, true).drive shouldBe released
        }
    }

    "the outer lights and tailplanes have clearance checks and an open course costs no extra scans" {
        MockBukkitTestRuntime.open().use {
            val track = CraftTrack(Craft.JET)
            for ((x, z) in listOf(2.65 to -1.87, 1.77 to -3.70)) for (sign in listOf(-1, 1)) {
                track.solid = BoundingBox(x * sign - .01, 65.0, z - .01, x * sign + .01, 65.18, z + .01)
                track.hull.fits(track.at, 0f) shouldBe false
            }
            var calls = 0
            every { track.world.hasCollisionsIn(any()) } answers { calls++; false }
            val drive = CraftDrive(0f, 3.4)
            val straight = track.hull.move(track.at, drive, drive, 3.4, 352.0)
            val baseline = calls
            calls = 0
            track.hull.move(track.at, drive, drive, 3.4, 352.0, true) shouldBe straight
            calls shouldBe baseline
        }
    }

    "a boosted craft cannot cross a single cell of the wrong fluid between valid endpoints" {
        MockBukkitTestRuntime.open().use {
            for (craft in Craft.entries) {
                val track = CraftTrack(craft)
                val limit = if (craft == Craft.JET) 3.4 else 1.4
                track.at.z = .85
                track.water = { _, _, z -> (z == 1) == (craft == Craft.JET) }
                val drive = CraftDrive(0f, limit)
                track.hull.move(track.at, drive, drive, limit, 352.0).velocity shouldBe MotionVector.ZERO
                val shore = track.hull.move(track.at, drive, drive, limit, 352.0, assist = true)
                shore.velocity.z shouldBe 0.0
                (abs(shore.velocity.x) > .1 && abs(shore.drive.yaw) > 0) shouldBe true

                // Only .01 of a block in the wrong cell on a diagonal.
                track.at.x = .86
                track.water = { x, _, z -> (x == 1 && z == 0) == (craft == Craft.JET) }
                val diagonal = drive.copy(yaw = -45f)
                val slide = track.hull.move(track.at, diagonal, diagonal, limit, 352.0).velocity
                slide.x shouldBe 0.0
                (slide.z > .9) shouldBe true
            }
        }
    }

    "the jet takes the open side, yields to manual steering and stays put in a blind alley" {
        MockBukkitTestRuntime.open().use {
            val track = CraftTrack(Craft.JET)
            track.solid = BoundingBox(-90.0, 62.0, 2.85, 90.0, 69.0, 3.0)
            val left = BoundingBox(-3.0, 62.0, -6.0, -2.71, 69.0, 6.0)
            val right = BoundingBox(2.71, 62.0, -6.0, 3.0, 69.0, 6.0)
            track.sides = listOf(left, right)
            val straight = CraftDrive(0f, 3.4)
            track.hull.move(track.at, straight, straight, 3.4, 352.0, true).velocity shouldBe MotionVector.ZERO
            // A short first step fits to the left but the exit is on the right.
            track.sides = listOf(left.clone().shift(-.8, 0.0, 0.0))
            val tilted = CraftDrive(2f, 3.4)
            (track.hull.move(track.at, tilted, tilted, 3.4, 352.0, true).velocity.x > 0) shouldBe true
            track.hull.move(track.at, straight, straight.copy(speed = -.4), 3.4, 352.0).velocity.z shouldBe -.4
            track.sides = listOf(left)
            var drive = straight
            repeat(3) {
                val motion = track.hull.move(track.at, drive, drive, 3.4, 352.0, true)
                (motion.velocity.x > 0) shouldBe true
                track.at.add(motion.velocity.x, 0.0, motion.velocity.z)
                track.hull.fits(track.at, motion.drive.yaw) shouldBe true
                drive = motion.drive
            }
            (drive.yaw < 0) shouldBe true
            track.solid = null
            val manual = drive.copy(yaw = drive.yaw + 4f, rudder = .7f)
            track.hull.move(track.at, drive, manual, 3.4, 352.0).drive shouldBe manual
            val level = manual.copy(rudder = 0f)
            track.hull.move(track.at, manual, level, 3.4, 352.0, true).drive shouldBe level
        }
    }

    "a wing pressed against the wall clears it before turning and a northbound turn wraps at 180" {
        MockBukkitTestRuntime.open().use {
            val track = CraftTrack(Craft.JET)
            track.solid = BoundingBox(-90.0, 62.0, 1.95, 90.0, 69.0, 2.0)
            var drive = CraftDrive(-70f, 3.4)
            repeat(6) {
                val motion = track.hull.move(track.at, drive, drive, 3.4, 352.0, true)
                (motion.velocity.x > 2.9) shouldBe true
                for (i in 0..4) {
                    val t = i / 4.0
                    val pose = track.at.clone().add(motion.velocity.x * t, 0.0, motion.velocity.z * t)
                    track.hull.fits(pose, drive.yaw + (motion.drive.yaw - drive.yaw) * t.toFloat()) shouldBe true
                }
                track.at.add(motion.velocity.x, 0.0, motion.velocity.z)
                drive = motion.drive
            }
            drive.yaw shouldBe -90f
            track.at.x = 0.0
            track.solid = BoundingBox(-3.0, 62.0, -50.0, -2.75, 69.0, 50.0)
            val north = CraftDrive(175f, 3.4)
            val aligned = track.hull.move(track.at, north, north, 3.4, 352.0, true)
            aligned.drive.yaw shouldBe -180f
            (aligned.velocity.z < -3.3) shouldBe true
        }
    }

    "a thin step under a wheel, unloaded chunks, height and the border constrain assisted flight" {
        MockBukkitTestRuntime.open().use {
            val track = CraftTrack(Craft.JET)
            val drive = CraftDrive(0f, 3.4, .5)
            track.solid = BoundingBox(-.9, 64.12, -.2, -.8, 64.43, -.19)
            val hit = track.hull.move(track.at, drive, drive, 3.4, 64.125, true)
            hit.velocity.z shouldBe 0.0
            hit.velocity.y shouldBe .125
            track.solid = null
            track.at.z = 13.0
            every { track.world.isChunkLoaded(any<Int>(), 1) } returns false
            every { track.world.hasCollisionsIn(match { it.maxZ >= 16 }) } throws AssertionError("loaded a chunk")
            val edge = CraftTrack(Craft.JET)
            edge.at.z = 97.0
            for (scene in listOf(track, edge)) {
                scene.hull.move(scene.at, drive, drive, 3.4, 352.0) // release assist
                val motion = scene.hull.move(scene.at, drive, drive, 3.4, 352.0, true)
                motion.velocity.z shouldBe 0.0
                (abs(motion.velocity.x) > .1) shouldBe true
            }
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

private fun CraftDrive.step(
    craft: Craft, input: MountInputState, pitch: Float = 0f, grounded: Boolean = false,
    lookYaw: Float? = null,
) = advance(craft, input, pitch, grounded, 1.0,
    MountMotionTiming(Duration.ofMillis(1200), Duration.ofMillis(720), Duration.ofMillis(800)), 1.0, .65, .75, lookYaw)

private class CraftTrack(craft: Craft) {
    val world = mockk<World>()
    val border = mockk<WorldBorder>()
    val at = Location(world, 0.0, 64.0, 0.0)
    val hull = CraftHull(craft)
    val wet = mockk<FluidData>()
    private val dry = mockk<FluidData>()
    var solid: BoundingBox? = null
    var sides = emptyList<BoundingBox>()
    var water: (Int, Int, Int) -> Boolean = { _, _, _ -> false }

    init {
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        every { world.minHeight } returns -64
        every { world.maxHeight } returns 320
        every { world.worldBorder } returns border
        every { border.center } returns Location(world, 0.0, 0.0, 0.0)
        every { border.size } returns 200.0
        every { border.isInside(any<Location>()) } returns true
        every { world.hasCollisionsIn(any()) } answers {
            val box = firstArg<BoundingBox>()
            solid?.overlaps(box) == true || sides.any { it.overlaps(box) }
        }
        every { wet.fluidType } returns Fluid.WATER
        every { wet.computeHeight(any()) } returns 1f
        every { dry.fluidType } returns Fluid.EMPTY
        every { world.getFluidData(any<Int>(), any<Int>(), any<Int>()) } answers {
            if (water(firstArg(), secondArg(), thirdArg())) wet else dry
        }
    }

    fun move(next: CraftDrive) = hull.move(at, CraftDrive(0f), next, 1.0, 352.0)

    fun steer(current: CraftDrive, lookYaw: Float, limit: Double): CraftMotion {
        val timing = if (hull.craft == Craft.JET) {
            MountMotionTiming(Duration.ofMillis(1250), Duration.ofMillis(950), Duration.ofMillis(800))
        } else MountMotionTiming(Duration.ofMillis(1200), Duration.ofMillis(720), Duration.ofMillis(1150))
        val next = current.advance(hull.craft, MountInputState(forward = true), 0f, false, limit, timing,
            1.0, .65, .75, lookYaw)
        val motion = hull.move(at, current, next, limit, 352.0, assist = true)
        at.add(motion.velocity.x, motion.velocity.y, motion.velocity.z)
        return motion
    }
}
