package ru.arc.mounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.time.Duration

class RoadEngineTest : StringSpec({
    for (vehicle in RoadVehicle.entries) {
        val bike = vehicle == RoadVehicle.DUCATI
        val top = if (bike) 1.44 else 1.248
        val timing = MountMotionTiming(
            Duration.ofMillis(if (bike) 800 else 1150),
            Duration.ofMillis(if (bike) 350 else 450),
            Duration.ofMillis(if (bike) 350 else 500),
        )

        "$vehicle plays contiguous parts at idle and full throttle without delaying lift" {
            val engine = RoadEngine(vehicle)
            fun sequence(name: String, count: Int) =
                listOf(name) + (1 until count).map { "${name}_${'a' + it}" }

            val idle = (1L..190L).mapNotNull { engine.advance(it, 0f, 0.0)?.sample }
            val idleLoop = sequence("idle", 8)
            idle.take(16) shouldBe idleLoop + idleLoop

            val notes = (191L..500L).mapNotNull { tick ->
                engine.advance(tick, (top * 1.15).toFloat(), 1.0)?.let { tick to it }
            }
            val cruise = notes.dropWhile { it.second.cue != "drive" }
            val driveLoop = sequence("drive", 12)
            cruise.take(24).map { it.second.sample } shouldBe driveLoop + driveLoop
            cruise.zipWithNext { (start, sound), (end, _) ->
                ((end - start) * sound.pitch) shouldBe 8f
            }
            val lift = (501L..520L).first { engine.advance(it, .5f, 0.0)?.sample == "lift" }
            (lift - cruise.last().first <= 8) shouldBe true
        }

        "$vehicle accelerates through distinct ratios, cruises, shifts on sprint and winds down once" {
            val engine = RoadEngine(vehicle)
            var drive = RoadDrive(0f)
            var tick = 0L
            fun run(ticks: Int, input: MountInputState): List<String> = buildList {
                repeat(ticks) {
                    val previous = engine.revs
                    val gear = engine.gear
                    val sound = engine.advance(++tick, drive.speed.toFloat(), input.forwardAxis)
                    drive = drive.advance(input, top * if (input.sprint) 1.15 else 1.0, timing, 1.0)
                    if (sound != null) {
                        (sound.pitch in .5f..2f && sound.volume in 0.01f..0.45f) shouldBe true
                        when (sound.cue) {
                            "launch", "pull", "power", "climb", "stretch" -> (engine.revs > previous) shouldBe true
                            "shift" -> {
                                previous shouldBe 1f
                                engine.revs shouldBe .6f
                                engine.gear shouldBe gear + 1
                            }
                        }
                        add(sound.cue)
                    }
                }
            }

            val w = MountInputState(forward = true)
            run(20, MountInputState()) shouldBe listOf("idle")
            val pull = run(75, w)
            pull.take(5) shouldBe listOf("launch", "pull", "power", "shift", "pull")
            pull.count { it == "shift" } shouldBe if (bike) 3 else 2
            run(80, w).toSet() shouldBe setOf("drive")
            val boost = run(75, w.copy(sprint = true))
            boost.filter { it != "drive" } shouldBe listOf("stretch", "shift")
            run(40, MountInputState()).distinct() shouldBe listOf("lift", "overrun", "idle")
            engine.gear shouldBe 1
            run(12, w).first() shouldBe "launch"
        }

        "$vehicle stops shifting at a wall, on the brake and when the wheels roll backwards" {
            val engine = RoadEngine(vehicle)
            fun run(ticks: LongRange, travel: Float, pedal: Double) =
                ticks.mapNotNull { engine.advance(it, travel, pedal)?.cue }

            run(1L..60L, 0f, 1.0).toSet() shouldBe setOf("idle")
            run(61L..70L, .7f, 1.0).first() shouldBe "launch"
            run(71L..120L, 0f, 1.0).distinct() shouldBe listOf("lift", "overrun", "idle")
            engine.gear shouldBe 1
            run(121L..144L, .85f, 1.0).contains("shift") shouldBe true
            run(145L..165L, .45f, -1.0).distinct() shouldBe listOf("lift", "overrun", "idle")
            run(166L..230L, -.32f, -1.0).toSet() shouldBe setOf("drive")
            engine.gear shouldBe 1
        }

        "$vehicle picks up in gear after a one tick lift on a steady sound boundary" {
            val engine = RoadEngine(vehicle)
            var drive = RoadDrive(0f)
            val release = if (bike) 74L else 67L
            val recovery = mutableListOf<String>()
            for (tick in 1L..release + 25) {
                val input = MountInputState(forward = tick >= 23 && tick != release)
                val note = engine.advance(tick, drive.speed.toFloat(), input.forwardAxis)
                if (tick >= release && note != null) recovery += note.cue
                drive = drive.advance(input, top, timing, 1.0)
            }
            recovery.take(2) shouldBe listOf("lift", "climb")
            recovery.drop(2).toSet() shouldBe setOf("drive")
            engine.gear shouldBe if (bike) 4 else 3
        }

        "$vehicle ignores speed jitter near a shift and permits a downshift on a real slowdown" {
            val engine = RoadEngine(vehicle)
            val limit = if (bike) .414f else .528f
            val cues = (1L..160L).mapNotNull { tick ->
                val speed = if (tick < 40 || tick % 2L == 0L) limit + .01f else limit - .01f
                engine.advance(tick, speed, 1.0)?.cue
            }
            cues.count { it == "shift" } shouldBe 1
            engine.gear shouldBe 2
            (161L..185L).forEach { engine.advance(it, .12f, 1.0) }
            engine.gear shouldBe 1
            val crawl = (186L..300L).mapNotNull { engine.advance(it, .12f, 1.0)?.cue }
            crawl.toSet() shouldBe setOf("drive")
        }
    }
})
