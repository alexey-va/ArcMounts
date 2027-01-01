package ru.arc.mounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.joml.Vector3f
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

class RoadLeanTest : StringSpec({
    "a fast Ducati leans progressively past one block per tick without tipping over" {
        fun peak(speed: Float, turn: Float = 12.85f): Double {
            val start = RoadDrive(0f, speed.toDouble())
            val bend = start.copy(yaw = turn)
            var lean = 0f
            repeat(20) { lean = start.bikeLeanTo(bend, speed, lean) }
            return Math.toDegrees(lean.toDouble())
        }

        val samples = listOf(.15f, .72f, 1f, 1.15f, 1.44f, 1.656f).map { peak(it) }
        samples.zipWithNext().all { (slower, faster) -> faster > slower + 2.0 } shouldBe true
        (samples.first() < 4.0) shouldBe true
        (samples[4] in 29.0..32.0) shouldBe true
        (samples.last() in 33.0..34.01) shouldBe true
        (peak(100f) <= 34.01) shouldBe true
        (peak(1.44f, 4f) in 9.0..12.0) shouldBe true
        peak(1.44f, -12.85f) shouldBe (-samples[4] plusOrMinus .0001)
    }

    "lean follows actual yaw through north, reverse and a camera turn, even without steering input" {
        val north = RoadDrive(175f, 1.44)
        val right = north.copy(yaw = -173f, lookTarget = -90f)
        val bank = north.bikeLeanTo(right, 1.44f, 0f)
        (bank > 0f) shouldBe true
        north.bikeLeanTo(right.copy(steering = -1f), 1.44f, 0f) shouldBe bank
        right.bikeLeanTo(north, 1.44f, 0f) shouldBe -bank
        (north.bikeLeanTo(north.copy(yaw = 163f, speed = -.46), -.46f, 0f) > 0f) shouldBe true
        north.bikeLeanTo(right, 0f, 0f) shouldBe 0f
        north.bikeLeanTo(right.copy(speed = 0.0), 1.44f, 0f) shouldBe 0f
        north.bikeLeanTo(north.copy(steering = 1f), 1.44f, 0f) shouldBe 0f
    }

    "a fast countersteer rolls through level and a stopped bike settles even with the key held" {
        val start = RoadDrive(0f, 1.65)
        val turn = start.copy(yaw = 13f)
        var lean = 0f
        repeat(15) { lean = start.bikeLeanTo(turn, 1.65f, lean) }
        (lean > .56f) shouldBe true
        repeat(10) {
            val previous = lean
            lean = turn.bikeLeanTo(start, 1.65f, lean)
            (previous - lean in 0f..0.161f) shouldBe true
        }
        (lean < -.55f) shouldBe true
        repeat(15) {
            val previous = lean
            lean = start.bikeLeanTo(start.copy(steering = -1f), 0f, lean)
            (lean in previous..0f) shouldBe true
        }
        lean shouldBe 0f
    }

    "both tyre shoulders meet the road through the lean and the saddle stays under the rider" {
        val bike = RoadGeometry(RoadVehicle.DUCATI)
        val seat = .91f
        for (yaw in listOf(0f, 90f, -179f)) for (degrees in -34..34) {
            val bank = Math.toRadians(degrees.toDouble()).toFloat()
            val steer = degrees / 34f
            fun pose(part: VehiclePart) = bike.transform(part, yaw, seat, 1.3f, bank, steer, false)
            for (wheel in bike.parts.filter { it.wheel }) {
                val frame = pose(wheel)
                val axle = abs(frame.leftRotation.transform(Vector3f(1f, 0f, 0f)).y.toDouble())
                val vertical = sqrt(1 - axle * axle)
                // Envelope of the two 24-sided tyre rings in the resource pack.
                val front = wheel.name == "front"
                val crown = .36 * vertical + (if (front) .0622 else .1022) * axle
                val side = .351 / cos(Math.PI / 24) * vertical + (if (front) .0762 else .1197) * axle
                (frame.translation.y + seat - max(crown, side)) shouldBe (0.0 plusOrMinus .005)
            }
            val body = pose(bike.parts.first())
            fun riderOffset(x: Float) = body.leftRotation.transform(Vector3f(x, .909f, 0f)).add(body.translation)
            val centre = riderOffset(0f)
            (centre.x * centre.x + centre.z * centre.z < .06f * .06f) shouldBe true
            val highEdge = max(riderOffset(-.189f).y, riderOffset(.189f).y)
            (highEdge.toDouble() in -0.02..0.065) shouldBe true
            val lid = pose(bike.parts.single { it.name == "trunk" })
            val hinge = body.leftRotation.transform(Vector3f(0f, 1.015f, -.42f)).add(body.translation)
            hinge.distance(lid.translation).toDouble() shouldBe (0.0 plusOrMinus .00001)
        }
    }
})
