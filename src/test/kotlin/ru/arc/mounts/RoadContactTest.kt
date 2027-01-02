package ru.arc.mounts

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.WorldBorder
import org.bukkit.util.BoundingBox
import java.lang.reflect.Proxy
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
        track.probes shouldBe 4
        val stopped = drive.copy(speed = 0.0)
        track.motion(stopped).drive shouldBe stopped
        track.probes shouldBe 4
        val straight = ContactTrack(RoadVehicle.DUCATI, RoadDrive(-45f, 1.05))
        straight.motion(straight.drive).drive shouldBe straight.drive
        straight.probes shouldBe 4
    }

    "look steering follows the shortest arc only on forward throttle, and yields to the keys" {
        for (type in RoadVehicle.entries) {
            val track = ContactTrack(type, RoadDrive(179f, 1.2))
            val gas = MountInputState(forward = true)
            track.step(gas, 1.2, lookYaw = -179f)
            track.drive.yaw shouldBe -179f
            repeat(13) { track.step(gas, 1.2, lookYaw = -90f) }
            track.drive.yaw shouldBe -90f
            val x = track.at.x
            repeat(5) { track.step(gas, 1.2, lookYaw = -90f) }
            track.at.x shouldBe (x + 6.0 plusOrMinus .001)
            track.step(gas.copy(left = true), 1.2, lookYaw = 0f)
            (track.drive.yaw < -90f) shouldBe true
            val manual = track.drive.yaw
            repeat(12) { track.step(MountInputState(backward = true), 1.2, lookYaw = 60f) }
            track.drive.yaw shouldBe manual
            repeat(5) { track.step(MountInputState(), 1.2, lookYaw = 0f) }
            track.drive.yaw shouldBe manual
            repeat(8) { track.step(gas, 1.2) }
            track.drive.yaw shouldBe manual
        }
    }

    "a camera aimed into a long wall follows the wall and resumes its course beyond the corner" {
        for (type in RoadVehicle.entries) for (side in listOf(1, -1)) {
            val track = ContactTrack(type, RoadDrive(0f))
            track.at.x = side * .5
            track.at.z = .5
            track.obstacle(-22.0, 22.0, z = 20.0)
            var parallelTicks = 0
            repeat(76) { tick ->
                track.step(MountInputState(forward = true), if (type == RoadVehicle.DUCATI) 1.44 else 1.248, lookYaw = 0f)
                withClue("$type $tick ${track.at.x},${track.at.z} ${track.drive}") {
                    (track.drive.speed > 0) shouldBe true
                    if (abs(track.at.x) < 22.0) (track.at.z < 20.0) shouldBe true
                }
                if (abs(track.drive.yaw) == 90f) parallelTicks++
            }
            (parallelTicks > 4) shouldBe true
            withClue("$type $side at ${track.at.x},${track.at.z} after ${track.drive}") {
                (track.at.z > 40.0) shouldBe true
                track.drive.yaw shouldBe 0f
            }
        }
    }

    "looking out of the wall releases the automatic turn without waiting for the end" {
        for (type in RoadVehicle.entries) {
            val track = ContactTrack(type, RoadDrive(0f, .9))
            track.frontWall()
            val gas = MountInputState(forward = true)
            repeat(13) { track.step(gas, .9, lookYaw = 0f) }
            abs(track.drive.yaw) shouldBe 90f
            val start = track.at.z
            repeat(15) { track.step(gas, .9, lookYaw = 180f) }
            (track.at.z < start - 4.0) shouldBe true
            abs(track.drive.yaw) shouldBe 180f
        }
    }

    "a deliberate look back along a wall turns the chassis out and takes the other direction" {
        for (type in RoadVehicle.entries) for (side in listOf(-1, 1)) for (angle in listOf(85f, 90f, 115f)) {
            val track = ContactTrack(type, RoadDrive(side * .5f, .9))
            track.frontWall()
            val gas = MountInputState(forward = true)
            repeat(17) { track.step(gas, .9, lookYaw = 0f) }
            val initial = track.drive.yaw
            abs(initial) shouldBe 90f
            val target = -initial / 90f * angle
            val start = track.at.x
            repeat(41) { track.step(gas, .9, lookYaw = target) }
            withClue("$type $initial to $target, x=$start -> ${track.at.x}, ${track.drive}") {
                ((track.at.x - start) * initial / 90.0 > 5.0) shouldBe true
                (abs(track.drive.yaw - target) < 6.0f) shouldBe true
            }
        }
    }

    "looking across a turn at full throttle cannot pin the nose or alternate the steering lock" {
        for (type in RoadVehicle.entries) for (shift in listOf(-.35, .35)) {
            val bike = type == RoadVehicle.DUCATI
            val limit = if (bike) 1.656 else 1.4352
            val track = ContactTrack(type, RoadDrive(0f, limit))
            val gas = MountInputState(forward = true)
            track.at.x = shift + if (bike) 0.0 else .46
            track.at.z = if (bike) 95.1297 else 93.5184
            track.obstacle(-7.5, 7.5, z = 100.0)
            repeat(4) { track.step(gas, limit, lookYaw = 0f) }
            val side = if (track.drive.yaw > 0) 1 else -1
            abs(track.drive.yaw) shouldBe if (bike) 48f else 36f
            repeat(40) { tick ->
                val before = track.drive.yaw
                track.step(gas, limit, lookYaw = -115f * side)
                withClue("$type $shift tick $tick, yaw $before to ${track.drive}") {
                    ((track.drive.yaw - before) * side <= .001) shouldBe true
                    (track.drive.speed > .015) shouldBe true
                }
            }
            track.drive.yaw shouldBe -115f * side
            (track.at.z < 92.0) shouldBe true
        }
    }

    "reversing the camera from a tight parallel start never traps the outside corner of the Vesta" {
        for (side in listOf(1, -1)) for (angle in listOf(80f, 60f)) {
            val track = ContactTrack(RoadVehicle.VESTA, RoadDrive(side * 90f))
            val gas = MountInputState(forward = true)
            track.at.x = side * 5.5
            track.at.z = 100.0 - (.94 - .46 * side) - .065
            track.obstacle(-7.5, 7.5, z = 100.0)
            repeat(4) { track.step(gas, 1.4352, lookYaw = side * 90f) }
            val start = track.at.x
            val target = -side * angle
            var opposite = false
            repeat(38) { tick ->
                val old = track.drive.yaw
                track.step(gas, 1.4352, lookYaw = target)
                withClue("$side $angle tick $tick, old $old new ${track.drive} x=${track.at.x}") {
                    (track.drive.speed > 0) shouldBe true
                    if (track.drive.yaw * side < 0) opposite = true
                    if (opposite) (track.drive.yaw * side < 0) shouldBe true
                }
            }
            (side * (track.at.x - start) > 3.0) shouldBe true
            track.drive.yaw shouldBe target
        }
    }

    "a diagonal return to a long fence keeps a single smooth curve past the corner" {
        for (side in listOf(1, -1)) {
            val aim = -60f * side
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(aim, .719))
            track.at.x = -12.0938 * side
            track.at.z = 96.1023
            track.obstacle(-7.5, 7.5, z = 100.0)
            var last = 0
            var reversals = 0
            val headings = mutableListOf<Float>()
            repeat(28) {
                val yaw = track.drive.yaw
                track.step(MountInputState(forward = true), 1.656, lookYaw = aim)
                val change = track.drive.yaw - yaw
                headings += track.drive.yaw
                if (abs(change) > .05) {
                    if (change * last < 0) reversals++
                    last = if (change > 0) 1 else -1
                }
            }
            withClue(headings) {
                (reversals <= 1) shouldBe true
                (track.at.x * side > 14.0) shouldBe true
                track.drive.yaw shouldBe aim
            }
        }
    }

    "switching to keys while turning away still lets the next wall change the course" {
        for (type in RoadVehicle.entries) {
            val track = ContactTrack(type, RoadDrive(0f, .9))
            val gas = MountInputState(forward = true)
            track.frontWall()
            repeat(15) { track.step(gas, .9, lookYaw = 0f) }
            abs(track.drive.yaw) shouldBe 90f
            track.step(gas, .9, lookYaw = 180f)
            val left = track.drive.yaw > 0
            val barrier = track.at.x + if (left) -6.0 else 5.0
            track.obstacle(barrier, barrier + 1.0, z = -60.0, depth = 70.0)
            val before = track.at.z
            repeat(27) { track.step(gas, .9) }
            withClue("$type ${track.drive} at ${track.at.x},${track.at.z}") {
                abs(track.drive.yaw) shouldBe 180f
                (track.at.z < before - 10.0) shouldBe true
            }
        }
    }

    "looking back along a narrow bridge cannot carry the turning Ducati off either edge" {
        for (side in listOf(-1, 1)) {
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(-12f * side, 1.656))
            val shape = RoadGeometry(RoadVehicle.DUCATI)
            val gas = MountInputState(forward = true)
            track.road(min = -4.0, max = 4.0)
            track.obstacle(-90.0, 90.0, z = 6.3)
            repeat(3) { track.step(gas, 1.656, lookYaw = -12f * side) }
            track.drive.yaw shouldBe -48f * side
            repeat(28) { tick ->
                val old = track.drive.yaw
                track.step(gas, 1.656, lookYaw = 180f)
                for (yaw in listOf(old, track.drive.yaw)) for (wheel in shape.parts.filter { it.wheel }) {
                    val x = track.at.x + shape.offset(wheel.x, 0f, wheel.z, yaw).x
                    withClue("tick $tick, yaw $yaw, wheel $x") { (abs(x) + .32 < 4.0) shouldBe true }
                }
            }
            abs(track.drive.yaw) shouldBe 180f
            (track.at.z < -5.0) shouldBe true
        }
    }

    "the look control does not force the bike back into a single post" {
        val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(0f))
        track.obstacle(-.5, .5, z = 19.0)
        var lateral = 0.0
        repeat(50) {
            track.step(MountInputState(forward = true), 1.44, lookYaw = 0f)
            lateral = maxOf(lateral, abs(track.at.x))
        }
        (lateral in .95..1.95) shouldBe true
        (track.at.z > 40.0) shouldBe true
        track.drive.yaw shouldBe 0f
    }

    "at the very edge of the spawn curb the rider can look across the road and pull away from rest" {
        for (side in listOf(1, -1)) for (end in listOf(-2.0, -70.0)) {
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(-180f))
            track.at.x = .47136688232422 * side
            track.at.z = .267495009582074
            val left = if (side > 0) -1.0 else 0.0
            track.block(left, left + 1.0, end, 7.0, 0.0, 1.1875)
            val aim = -90f * side
            repeat(15) { n ->
                track.step(MountInputState(forward = true), 1.44, lookYaw = aim)
                withClue("$side $end step $n at ${track.at.x},${track.at.z} after ${track.drive}") {
                    (track.drive.speed > 0) shouldBe true
                    (track.at.x * side >= .47136) shouldBe true
                }
            }
            track.drive.yaw shouldBe aim
            (track.at.x * side > 5.0) shouldBe true
        }
    }

    "a stopped Ducati can now take the uncovered spawn curb in either gear" {
        for (reverse in listOf(false, true)) {
            val yaw = if (reverse) -90f else 90f
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(yaw))
            track.at.x = .47136688232422
            track.at.z = .267495009582074
            track.block(-1.0, 0.0, -2.0, 7.0, 0.0, 1.0)
            track.block(-1.0, 0.0, -2.0, 7.0, 1.0, 1.1875)
            val drive = RoadDrive(yaw, if (reverse) -.15 else .25)
            track.motion(drive).velocity shouldBe drive.forward * drive.speed
        }
    }

    "a wheel caught on the trapdoor rolls back onto the road when a canopy blocks the climb" {
        for (yaw in listOf(90f, -90f, 15f, -15f, 161.84238f, -135f, 135f)) {
            for (reverse in listOf(false, true)) {
                val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(yaw))
                track.at.x = .47136688232422
                track.at.z = .267495009582074
                track.block(-1.0, 0.0, -2.0, 7.0, 0.0, 1.0)
                track.block(-1.0, 0.0, -2.0, 7.0, 1.0, 1.1875)
                track.block(-1.0, 0.0, -2.0, 7.0, 2.5, 3.5)
                val input = MountInputState(forward = !reverse, backward = reverse)
                var moved = false
                repeat(24) {
                    track.step(input, 1.44, wedged = true)
                    withClue("angle $yaw reverse $reverse tick $it at ${track.at.x},${track.at.z}") {
                        (track.at.x >= .47136 || track.at.z !in -2.5..7.5) shouldBe true
                    }
                    if (track.at.x >= 1.2 || abs(track.at.z - .267495) > .75) moved = true
                }
                withClue("angle $yaw reverse $reverse") { moved shouldBe true }
            }
        }
    }

    "a curb exit cannot sweep the rider through a narrow overhead trapdoor" {
        val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(90f))
        track.at.x = .47136688232422
        track.block(-1.0, 0.0, -10.0, 10.0, 0.0, 1.1875)
        track.block(1.0, 1.1875, -10.0, 10.0, 2.0, 3.0)
        repeat(12) {
            track.step(MountInputState(forward = it > 0), wedged = true, landed = it == 0)
            track.at.x shouldBe .47136688232422
        }
    }

    "a short coast off a high curb settles both wheels before the next key press" {
        for (yaw in listOf(90f, -90f)) {
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(yaw))
            track.at.x = .47136688232422
            track.at.z = .267495009582074
            track.block(-1.0, 0.0, -2.0, 7.0, 0.0, 1.1875)
            repeat(10) { track.step(MountInputState(), wedged = true, landed = it == 0) }
            (track.at.x in 1.35..1.55) shouldBe true
            val stopped = track.at.clone()
            repeat(6) { track.step(MountInputState()) }
            track.at.x shouldBe stopped.x
            track.at.z shouldBe stopped.z
        }
    }

    "a wedged wheel cannot pull a vehicle through a second wall or off a narrow ledge" {
        for (drop in listOf(false, true)) {
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(90f))
            track.at.x = .47136688232422
            track.block(-1.0, 0.0, -10.0, 10.0, 0.0, 1.1875)
            track.block(-1.0, 0.0, -10.0, 10.0, 2.5, 3.5)
            if (drop) track.road(0.0, .98) else track.block(1.0, 1.40, -10.0, 10.0, 0.0, 3.0)
            repeat(18) {
                track.step(MountInputState(forward = true), 1.44, wedged = true)
                (track.at.x in .47136..0.55) shouldBe true
            }
        }
    }

    "both drivers take a clear two-block step instead of turning along it" {
        for (type in RoadVehicle.entries) for (yaw in listOf(0f, 180f)) {
            val drive = RoadDrive(yaw, if (yaw == 0f) .8 else -.32)
            val track = ContactTrack(type, drive)
            track.frontWall(top = 66.0)
            val ascent = track.motion(drive)
            withClue("$type $yaw: $ascent") {
                ascent.drive shouldBe drive
                ascent.velocity shouldBe drive.forward * drive.speed
            }
        }
    }

    "a low roof, hanging obstruction and wall just taller than two blocks are not steps" {
        for (type in RoadVehicle.entries) for (obstacle in listOf("roof", "overhang", "wall")) {
            val drive = RoadDrive(0f, .8)
            val track = ContactTrack(type, drive)
            val near = track.nose + .001
            when (obstacle) {
                "roof" -> {
                    track.frontWall(top = 66.0)
                    track.block(-8.0, 8.0, near, 8.0, 3.0, 4.0)
                }
                "overhang" -> track.block(-8.0, 8.0, near, 8.0, 1.0, 2.0)
                "wall" -> track.frontWall(top = 66.0625)
            }
            withClue("$type $obstacle") {
                (track.motion(drive).velocity.z < .01) shouldBe true
            }
        }
    }

    "Vesta does not stop with the driver inside a step before the seat can climb it" {
        for (reverse in listOf(true, false)) for (keepGoing in listOf(true, false)) {
            val drive = if (reverse) RoadDrive(180f, -.1109) else RoadDrive(0f, .1109)
            val track = ContactTrack(RoadVehicle.VESTA, drive)
            track.at.z = 19.65665
            track.block(-8.0, 8.0, 20.0, 28.0, .0, 2.0)
            val first = track.motion(drive)
            track.at.z += first.velocity.z
            (track.at.z in 19.65665..19.699) shouldBe true
            val next = track.motion(if (keepGoing) drive else RoadDrive(drive.yaw))
            if (keepGoing) {
                (track.at.z + next.velocity.z > 19.775) shouldBe true
                first.velocity.z + next.velocity.z shouldBe (.2218 plusOrMinus .0001)
            } else next.velocity shouldBe MotionVector.ZERO
        }
    }

    "a Vesta bumper cannot turn side walls, a suspended block or a gap into a step" {
        for (case in listOf("corridor", "overhang", "gap")) {
            val track = ContactTrack(RoadVehicle.VESTA, RoadDrive(0f, .8))
            track.at.x = .5
            when (case) {
                "corridor" -> {
                    track.block(-4.0, 0.0, track.nose + .01, 12.0, .0, 2.0)
                    track.block(1.0, 4.0, track.nose + .01, 12.0, .0, 2.0)
                }
                "overhang" -> {
                    track.at.z = -.5
                    track.block(-1.0, 0.0, .0, 5.0, .0, 1.0)
                    track.block(.0, 1.0, .0, 5.0, 1.0, 2.0)
                }
                "gap" -> {
                    track.at.z = -1.2
                    track.floorEnds(-1.0)
                    track.block(-5.0, 5.0, .0, 5.0, .0, 2.0)
                }
            }
            withClue(case) { track.straightClear() shouldBe false }
        }
    }

    "a distant step at the end of a narrow alley does not make the entrance driveable" {
        val drive = RoadDrive(0f, .8)
        val track = ContactTrack(RoadVehicle.VESTA, drive)
        track.at.x = .5
        track.at.z = .03
        track.block(-4.0, 0.0, 3.0, 9.0, .0, 2.0)
        track.block(1.0, 4.0, 3.0, 9.0, .0, 2.0)
        track.block(-4.0, 4.0, 9.0, 10.0, .0, 2.0)
        (track.motion(drive).velocity.z < .8) shouldBe true
    }

    "the bike must have support at the end of this tick before a two-block step" {
        for (start in listOf(-.97, -1.47)) {
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(0f, -.5 - start))
            track.at.z = start
            track.floorEnds(-1.0)
            track.block(-5.0, 5.0, .0, 5.0, .0, 2.0)
            track.straightClear() shouldBe false
        }
    }

    "a higher setting does not reject a lower step with enough space under a roof" {
        for (vehicle in RoadVehicle.entries) for (limit in listOf(2.0, 4.0)) {
            val track = ContactTrack(vehicle, RoadDrive(0f, .8), limit)
            val height = if (vehicle == RoadVehicle.DUCATI) 1.5 else 2.0
            track.frontWall(top = 64.0 + height)
            track.block(-5.0, 5.0, track.nose + .001, 10.0, 4.0, 5.0)
            track.straightClear() shouldBe true
        }
    }

    "Vesta can park and board again just before the carrier reaches a broad two-block step" {
        for (yaw in listOf(0f, 180f)) {
            val track = ContactTrack(RoadVehicle.VESTA, RoadDrive(yaw))
            track.at.yaw = yaw
            track.at.z = -.24
            track.block(-10.0, 10.0, .0, 10.0, .0, 2.0)
            val exit = checkNotNull(track.boarding())
            exit.y shouldBe track.at.y
            (exit.z < -2.18 && exit.z >= -3.25) shouldBe true
            track.at.z = exit.z
            track.boarding() shouldBe track.at
        }
    }

    "a long parking correction never goes through a wall or over missing ground" {
        for (gap in listOf(true, false)) {
            val track = ContactTrack(RoadVehicle.VESTA, RoadDrive(0f))
            track.at.z = -.24
            track.block(-10.0, 10.0, .0, 10.0, .0, 2.0)
            if (gap) {
                track.floorEnds(-2.0)
                track.block(-10.0, 10.0, -1.0, 0.0, -1.0, .0)
            } else {
                track.block(-10.0, 10.0, -1.5, -1.0, .0, 2.0)
            }
            track.boarding() shouldBe null
        }
    }

    "higher road settings apply the selected limit to both the front and back of the vehicle" {
        for (type in RoadVehicle.entries) for (limit in listOf(2.0, 3.0, 4.0)) {
            for (height in listOf(1.5, limit, limit + .0625)) for (forward in listOf(true, false)) {
                val drive = if (forward) RoadDrive(0f, .8) else RoadDrive(180f, -.32)
                val track = ContactTrack(type, drive, limit)
                track.frontWall(top = 64.0 + height)
                withClue("$type $drive limit $limit obstacle $height") {
                    (track.motion(drive).velocity.z > .1) shouldBe (height <= limit)
                }
            }
        }
    }

    "a roof over the driver or a gap above a step must not be mistaken for a higher landing" {
        for (type in RoadVehicle.entries) for (limit in listOf(2.0, 4.0)) for (aboveRider in listOf(true, false)) {
            val drive = RoadDrive(0f, .8)
            val track = ContactTrack(type, drive, limit)
            track.frontWall(top = 66.0)
            if (aboveRider) track.block(-1.0, 1.0, -.5, .5, 3.0, 4.0)
            else track.block(-8.0, 8.0, track.nose + .001, 12.0, 3.0, 4.0)
            withClue("$type $limit above rider $aboveRider") {
                (track.motion(drive).velocity.z < .01) shouldBe true
            }
        }
    }

    "Ducati stays out of the low canopy on a native step and still climbs with clearance" {
        for (height in listOf(3.0, 4.0)) {
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(0f, .9))
            track.at.x = .86
            track.at.z = 18.738
            track.obstacle(-1.0, 0.0, z = 19.0)
            track.block(0.0, 2.0, 20.0, 25.0, 0.0, 1.0)
            track.block(-2.0, 2.0, 17.0, 22.0, height, height + 1)
            val gas = MountInputState(forward = true)
            track.step(gas, .9)
            if (height == 4.0) {
                (track.at.z > 19.6) shouldBe true
                track.drive.yaw shouldBe 0f
            } else {
                repeat(18) {
                    if (track.at.x < 2.472) (track.at.z <= 20.0 - .471) shouldBe true
                    track.step(gas, .9)
                }
                (track.at.x > 4.0) shouldBe true
            }
        }
    }

    "at road speed the Ducati wheel stays outside a step that would clip the rider" {
        for (limit in listOf(.904, 1.44, 1.656)) {
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(0f))
            track.at.x = .5
            track.at.z = .5
            track.obstacle(-1.0, 0.0, z = 19.0)
            track.block(0.0, 6.0, 20.0, 28.0, 0.0, 1.0)
            track.block(-3.0, 2.0, 17.0, 22.0, 3.0, 4.0)
            repeat(52) { tick ->
                track.step(MountInputState(forward = true), limit)
                val point = track.drive.forward
                val front = track.at.z + .88 * point.z + .36 * abs(point.z) + .09 * abs(point.x)
                withClue("tick $tick, limit $limit at ${track.at.x},${track.at.z} wheel $front ${track.drive}") {
                    if (track.at.x < 5.0) (front < 20.01) shouldBe true
                    (track.drive.speed > 0.0) shouldBe true
                }
            }
            (track.at.x > 8.0) shouldBe true
        }
    }

    "releasing W midway along the step keeps the coasting bike on the safe tangent" {
        for (release in 1..6) {
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(0f, 1.4))
            track.at.x = .86
            track.at.z = 18.268
            track.obstacle(-1.0, 0.0, z = 19.0)
            track.block(0.0, 6.0, 20.0, 28.0, 0.0, 1.0)
            track.block(-3.0, 2.0, 17.0, 22.0, 3.0, 4.0)
            repeat(30) { tick ->
                track.step(MountInputState(forward = tick < release), 1.44)
                val front = track.at.z + .88 * track.drive.forward.z + .36
                withClue("release $release, tick $tick, z=$front") { (front < 20.0) shouldBe true }
            }
            track.drive.speed shouldBe 0.0
        }
    }

    "the wall assist never drops the driver off a short bridge when its shoulder runs out" {
        for (type in RoadVehicle.entries) {
            val track = ContactTrack(type, RoadDrive(0f, 1.44))
            track.road(min = -3.0, max = 3.0)
            track.frontWall()
            repeat(32) {
                track.step(MountInputState(forward = true), 1.44)
                withClue("$type tick $it at ${track.at.x},${track.at.z} after ${track.drive}") {
                    (abs(track.at.x) < 3.0) shouldBe true
                }
            }
            track.drive.speed shouldBe 0.0
            val start = track.at.clone()
            repeat(6) { track.step(MountInputState(backward = true)) }
            (track.at.distanceSquared(start) > .12) shouldBe true
        }
    }

    "lifting off or braking during the first arc cannot carry a rider off a bridge" {
        for (brake in listOf(false, true)) {
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(-12f, 1.656))
            track.road(min = -4.0, max = 4.0)
            track.obstacle(-90.0, 90.0, z = 6.3)
            repeat(3) { track.step(MountInputState(forward = true), 1.656) }
            track.drive.yaw shouldBe -48f
            repeat(18) {
                track.step(MountInputState(backward = brake && it == 0), 1.656)
                withClue("tick $it x=${track.at.x}") { (track.at.x < 4.0) shouldBe true }
            }
            track.drive.speed shouldBe 0.0
            val x = track.at.x
            repeat(6) { track.step(MountInputState(backward = true), 1.656) }
            (track.at.x < x - .5) shouldBe true
        }
    }

    "a nearby wall end in mid-air is never preferred to the longer road" {
        for (side in listOf(-1, 1)) {
            val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(0f, 1.44))
            track.at.x = side * 5.0
            track.road(min = if (side > 0) -100.0 else -8.0, max = if (side > 0) 8.0 else 100.0)
            track.obstacle(-7.5, 7.5, z = 1.1805)
            repeat(35) { track.step(MountInputState(forward = true), 1.44) }
            (track.at.x * side < -8.0) shouldBe true
        }
    }

    "the outer tyre remains on six and seven block bridges throughout a turn" {
        for (type in RoadVehicle.entries) for (width in 6..7) for (yaw in listOf(0f, -.01f)) {
            val track = ContactTrack(type, RoadDrive(yaw))
            val shape = RoadGeometry(type)
            track.at.z = .5
            track.road(min = -width * .5, max = width * .5)
            track.obstacle(-12.0, 12.0, z = 20.0)
            repeat(60) { tick ->
                val old = track.drive.yaw
                track.step(MountInputState(forward = true), if (shape.bike) 1.44 else 1.248)
                for (angle in listOf(old, track.drive.yaw)) {
                    for (part in shape.parts.filter { it.wheel }) {
                        val x = track.at.x + shape.offset(part.x, 0f, part.z, angle).x
                        withClue("$type $width at tick $tick, yaw $angle, wheel at $x") {
                            (abs(x) + (if (shape.bike) .32 else .48) < width * .5) shouldBe true
                        }
                    }
                    if (!shape.bike) {
                        val heading = RoadDrive(angle).forward
                        val corner = if (heading.x < 0) .356 else -1.276
                        val nose = track.at.z + 2.16 * heading.z - corner * heading.x
                        withClue("$width at tick $tick, yaw $angle, bumper at $nose") { (nose < 20.0) shouldBe true }
                    }
                }
            }
        }
    }

    "the corner of the Vesta clears a grazing wall even a frame behind the driver" {
        for (side in listOf(-1, 1)) {
            val track = ContactTrack(RoadVehicle.VESTA, RoadDrive(-15f * side))
            track.at.z = .5
            track.obstacle(6.0 * side - .5, 6.0 * side + .5, z = 6.0, depth = 52.0)
            repeat(70) { tick ->
                val old = track.drive.forward
                track.step(MountInputState(forward = true), 1.248)
                for (heading in listOf(old, track.drive.forward)) {
                    // Outer front corner of the packed model, relative to the driver's seat.
                    val corner = if (side > 0) .592 else -1.512
                    val x = track.at.x + corner * heading.z + 1.738 * heading.x
                    withClue("side $side tick $tick, corner at $x") { (x * side < 5.5) shouldBe true }
                }
            }
            track.drive.yaw shouldBe 0f
            (track.at.z > 61.0) shouldBe true
        }
    }

    "a square approach near either end of a wall takes the short way around" {
        for (type in RoadVehicle.entries) for (direction in listOf(-1, 1)) {
            val track = ContactTrack(type, RoadDrive(0f))
            track.at.x = 5.0 * direction
            track.obstacle(-7.5, 7.5, z = 20.0)
            repeat(45) { track.step(MountInputState(forward = true), 1.44) }
            withClue("$type side $direction ended at ${track.at.x}") { (track.at.x * direction > 8.0) shouldBe true }
        }
    }

    "the bike turns before the world border even when all adjacent chunks are loaded" {
        val track = ContactTrack(RoadVehicle.DUCATI, RoadDrive(0f, 1.44))
        track.at.z = 98.7
        track.border(100.0)
        repeat(17) {
            track.step(MountInputState(forward = true), 1.44)
            (track.at.z + .78 * track.drive.forward.z + .4 <= 100) shouldBe true
        }
        (abs(track.at.x) > 10.0) shouldBe true
        abs(track.drive.yaw) shouldBe 90f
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
                repeat(8) { track.step(gas) }
                val clear = track.at.x
                repeat(8) { track.step(gas) }
                if (direction > 0) {
                    track.drive.yaw shouldBe 0f
                    // Allow two .18-block clearance steps for the asymmetric
                    // driver's seat. Once aligned there must be no lateral creep.
                    (abs(clear) <= 2 * .18 + 1e-8) shouldBe true
                    track.at.x shouldBe (clear plusOrMinus 1e-8)
                } else track.at.x shouldBe (0.0 plusOrMinus 1e-8)
                (track.at.z * direction > abs(speed) * 12) shouldBe true
                (track.drive.speed * direction > 0) shouldBe true
            }

            "$type can steer away from a wall even when its opposite end swings into it, direction $direction" {
                for (side in listOf(-1, 1)) {
                    val track = ContactTrack(type, RoadDrive(0f))
                    track.sideWall(side)
                    repeat(15) { track.step(gas.copy(right = side > 0, left = side < 0)) }
                    withClue("side=$side at ${track.at.x},${track.at.z} after ${track.drive}") {
                        (track.at.x * side < -.5) shouldBe true
                        (track.drive.yaw * direction * side > 10f) shouldBe true
                    }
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

        "$type matches the course of a continuous wall and holds the new heading" {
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
                track.drive.yaw shouldBe 0f
            }
        }

        "$type rounds a wide wall on held W, even from a full-speed head-on stop" {
            val limit = if (type == RoadVehicle.DUCATI) 1.656 else 1.4352
            for (yaw in listOf(0f, -10f, 10f)) {
                val track = ContactTrack(type, RoadDrive(yaw, limit))
                track.obstacle(-7.5, 7.5, z = 18.0)
                val headings = mutableListOf<Float>()
                repeat(28) {
                    track.step(MountInputState(forward = true), limit)
                    headings += track.drive.yaw
                }
                withClue("at ${track.at.x}, ${track.at.z} after $headings") {
                    (abs(track.at.x) > 10.0) shouldBe true
                    (abs(track.drive.yaw) >= 89f) shouldBe true
                    (track.drive.speed >= limit * .90) shouldBe true
                    if (yaw != 0f) (track.at.x * yaw < 0) shouldBe true
                }
            }
        }

        "$type redirects at a solid wall from rest and gives up the wheel as soon as the driver steers" {
            val track = ContactTrack(type, RoadDrive(0f, .8))
            track.frontWall()
            repeat(4) { track.step(MountInputState(forward = true)) }
            val yaw = track.drive.yaw
            (abs(yaw) >= 24f) shouldBe true
            (abs(track.at.x) > .3) shouldBe true
            track.step(MountInputState(forward = true, left = yaw > 0, right = yaw < 0))
            (abs(track.drive.yaw) < abs(yaw)) shouldBe true
            val reverse = ContactTrack(type, RoadDrive(0f))
            reverse.frontWall()
            repeat(6) { reverse.step(MountInputState(backward = true)) }
            (reverse.at.z < -.3) shouldBe true
            reverse.drive.yaw shouldBe 0f
        }

        "$type can turn either way after a head-on stop" {
            for (right in listOf(false, true)) {
                val track = ContactTrack(type, RoadDrive(0f))
                track.frontWall()
                repeat(15) { track.step(MountInputState(forward = true, left = !right, right = right)) }
                withClue("right=$right at ${track.at.x},${track.at.z} after ${track.drive}") {
                    (abs(track.drive.yaw) > 15f) shouldBe true
                    (abs(track.at.x) > .5) shouldBe true
                }
            }
        }

        "$type cannot slide through a closed corner and can reverse out" {
            val track = ContactTrack(type, RoadDrive(-35f, .8))
            track.sideWall()
            track.frontWall()
            repeat(25) { track.step(MountInputState(forward = true)) }
            withClue("at ${track.at.x},${track.at.z} after ${track.drive}") {
                (track.at.x < -2.0 || track.at.z < -2.0) shouldBe true
            }
            val reverse = ContactTrack(type, RoadDrive(-35f))
            reverse.sideWall()
            reverse.frontWall()
            repeat(6) { reverse.step(MountInputState(backward = true)) }
            (reverse.at.x < 0.0 && reverse.at.z < 0.0) shouldBe true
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
private class ContactTrack(type: RoadVehicle, var drive: RoadDrive, height: Double = 2.0) {
    private val geometry = RoadGeometry(type).also { it.stepHeight = height }
    private var radius = 500.0
    private var unloaded = false
    // Keep this long-running physics fixture stateless between probes. A recording
    // mock retains each queried box and its full invocation stack until the run ends.
    private val border = trackBorder()
    private val world = Proxy.newProxyInstance(World::class.java.classLoader, arrayOf(World::class.java)) { _, method, args ->
        when (method.name) {
            "getWorldBorder" -> border
            "isChunkLoaded" -> !unloaded || args[1] != 1
            "hasCollisionsIn" -> collision(args.first() as BoundingBox)
            else -> error("Unexpected world query $method")
        }
    } as World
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

    private fun trackBorder() = Proxy.newProxyInstance(
        WorldBorder::class.java.classLoader, arrayOf(WorldBorder::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getCenter" -> Location(null, 0.0, 0.0, 0.0)
            "getSize" -> radius * 2
            "isInside" -> (args.first() as Location).let { abs(it.x) <= radius && abs(it.z) <= radius }
            else -> error("Unexpected border query $method")
        }
    } as WorldBorder

    private fun collision(box: BoundingBox): Boolean {
        check(!unloaded || box.maxZ < 16) { "query in unloaded chunk" }
        probes++
        if (start.size < 3) start += box
        val overHole = pothole && box.minX >= -1.0 && box.maxX <= 0.0 && box.minZ >= 8.0 && box.maxZ <= 9.0
        return (!overHole && ground.overlaps(box)) || barriers.any(box::overlaps)
    }

    init {
        geometry.fits(at, drive.yaw) shouldBe true
        probes = 0
    }

    fun road(min: Double, max: Double = 100.0) {
        ground = BoundingBox(min, 63.0, -100.0, max, 64.0, 100.0)
    }

    fun floorEnds(z: Double) {
        ground = BoundingBox(-100.0, 63.0, -100.0, 100.0, 64.0, z)
    }

    fun straightClear() = geometry.fitsSweep(at, drive.yaw, at.clone().add(0.0, 0.0, drive.speed), drive.yaw)
    fun boarding() = geometry.boardingSpot(at)

    val nose get() = start.maxOf { it.maxZ }

    fun obstacle(min: Double, max: Double, direction: Int = 1, z: Double = if (direction > 0) 12.0 else -13.0, depth: Double = 1.0) {
        barriers += BoundingBox(min, 64.0, z, max, 68.0, z + depth)
    }

    fun block(min: Double, max: Double, near: Double, far: Double, bottom: Double, top: Double) {
        barriers += BoundingBox(min, 64.0 + bottom, near, max, 64.0 + top, far)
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

    fun border(radius: Double) {
        this.radius = radius
    }

    fun unloadedAhead() {
        at.z = 16.0 - start.maxOf { it.maxZ } - .0005
        unloaded = true
    }

    fun motion(desired: RoadDrive) =
        geometry.constrainRoadMotion(at, drive, desired, MountInputState(forward = desired.speed > 0, backward = desired.speed < 0))

    fun step(
        input: MountInputState, limit: Double = .8, wedged: Boolean = false, landed: Boolean = false, lookYaw: Float? = null,
    ) {
        val clipped = wedged && !geometry.fits(at, drive.yaw)
        val desired = drive.advance(input, limit, timing, 1.0, lookYaw)
        val motion = geometry.constrainRoadMotion(at, drive, desired, input, landed)
        val budget = if (wedged && input.forwardAxis == 0.0) .2 else abs(desired.speed)
        (motion.velocity.length <= budget + 1e-9) shouldBe true
        if (desired.steering == 0f && !clipped) {
            // Paper sets the new rotation immediately and integrates velocity later.
            withClue("at ${at.x}, ${at.z} turning from ${drive.yaw} to ${motion.drive.yaw}") {
                geometry.fits(at, motion.drive.yaw) shouldBe true
                val angle = (motion.drive.yaw - drive.yaw + 540.0).mod(360.0) - 180.0
                (abs(angle) <= if (geometry.bike) 12.001 else 9.001) shouldBe true
            }
        }
        at.add(motion.velocity.x, 0.0, motion.velocity.z)
        drive = motion.drive
        if (!clipped) geometry.fits(at, drive.yaw) shouldBe true
    }
}
