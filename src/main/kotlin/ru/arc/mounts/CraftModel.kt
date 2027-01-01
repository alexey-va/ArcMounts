package ru.arc.mounts

import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PaperPacketDisplays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2

/** Physical pivots in blocks, +Z forward. Pitch and roll share the pilot's seat as their fixed point. */
internal class CraftGeometry(val craft: Craft) {
    val jet = craft == Craft.JET
    val scale = if (jet) 3f else 2f
    // Purpur 26.3 native passenger attachment, before the player's 0.6-block mount offset.
    val seat = craft.scale.toFloat() * if (jet) .86875f else .60f
    val parts = if (jet) listOf(
        VehiclePart("body", 0f, 0f, 0f),
        VehiclePart("gear", 0f, 0f, 0f),
        VehiclePart("trunk", 0f, 1.36f, -2.62f),
        VehiclePart("boost", 0f, 1.02f, -3.93f),
    ) else listOf(
        VehiclePart("body", 0f, 0f, 0f),
        VehiclePart("propeller", 0f, .92f, -2.46f),
        VehiclePart("trunk", 0f, 1.58f, -1.12f),
    )

    // A vertical lift must not raise the nose across a level first-person view. Flight
    // physics is independent of this limit. Looking into the climb unlocks the full pitch.
    fun pitchLimit(look: Float) = if (jet) (.23f - look * .0135f).coerceIn(.1f, .54f) else .29f

    fun bankTarget(current: CraftDrive, next: CraftDrive, travel: Double): Float {
        val delta = (next.yaw - current.yaw + 540f).mod(360f) - 180f
        val roll = if (next.rudder != 0f) {
            next.rudder * if (jet) .64f else .12f
        } else {
            // Assisted turns lean with the visible change of course, without
            // writing a synthetic rudder input back into the pilot's controls.
            (delta / 9f).coerceIn(-1f, 1f) * if (jet) .24f else .08f
        }
        return roll * abs(travel).coerceAtMost(1.0).toFloat()
    }

    fun frame(yaw: Float, pitch: Float, bank: Float): Quaternionf =
        Quaternionf().rotationY(-yaw.radians()).rotateX(-pitch).rotateZ(bank)

    fun offset(part: VehiclePart, frame: Quaternionf, attachment: Float = 0f): Vector3f =
        Vector3f(part.x, part.y - seat, part.z).rotate(frame).add(0f, seat - attachment, 0f)

    fun transform(
        part: VehiclePart, frame: Quaternionf, attachment: Float, spin: Float, gear: Float, boost: Float, open: Boolean,
    ): Transformation {
        val position = offset(part, frame, attachment)
        val sizes = Vector3f(scale)
        val joint = Quaternionf()
        when (part.name) {
            "propeller" -> joint.rotateZ(spin)
            "trunk" -> if (open) joint.rotateX((if (jet) 68f else 72f).radians())
            "gear" -> {
                // Withdraw into the belly without bringing the three axles together.
                position.add(Vector3f(0f, (1f - gear) * .93f, 0f).rotate(frame))
                if (gear > 0) sizes.y *= (gear / .45f).coerceAtMost(1f) else sizes.zero()
            }
            "boost" -> if (boost > 0) sizes.z *= boost else sizes.zero()
        }
        // NONE still adds a half turn in the client item renderer.
        return Transformation(position, Quaternionf(frame), sizes, joint.rotateY(PI.toFloat()))
    }
}

internal fun propellerStep(travel: Double, rise: Double): Float =
    (travel * .56 + abs(rise) * .34).coerceIn(-.6, .6).toFloat()

private fun Float.radians() = this * (PI / 180).toFloat()

internal class CraftModel(
    displays: PaperPacketDisplays, carrier: LivingEntity, val hull: CraftHull, glow: Boolean,
    private val geometry: CraftGeometry = CraftGeometry(hull.craft),
) : VehicleModel(hull.craft, geometry.seat) {
    private val engine = CraftEngine(hull.craft)
    private var last = carrier.location
    var drive = CraftDrive(last.yaw)
        private set
    private var frame = geometry.frame(drive.yaw, 0f, 0f)
    private var pitch = 0f
    private var bank = 0f
    private var spin = 0f
    private var gear = if (geometry.jet && !hull.aboveGround(last, 2.45)) 0f else 1f
    private var boost = 0f

    init {
        attach(displays, carrier, geometry.parts, glow)
    }

    override fun startEngine(driver: Player) = playEngine(driver, engine.start())

    override fun pose(part: VehiclePart, open: Boolean) =
        geometry.transform(part, frame, passengerY, spin, gear, boost, open)

    override fun parkingOffset(z: Float, yaw: Float) = Vector3f(0f, .02f, z).rotateY(-yaw.radians())

    override fun resetParked(yaw: Float) {
        frame = geometry.frame(yaw, 0f, 0f)
        gear = 1f
        boost = 0f
    }

    fun move(driver: Player, at: Location, next: CraftDrive, input: MountInputState, tick: Long, grounded: Boolean) {
        val axis = drive.forward
        val travel = (at.x - last.x) * axis.x + (at.z - last.z) * axis.z
        val rise = at.y - last.y
        last = at
        val moving = abs(travel) > .025 || abs(rise) > .025
        val thrust = geometry.jet && input.sprint && input.forwardAxis > 0 && travel > .20
        val nearFloor = geometry.jet && (grounded || hull.aboveGround(at, 2.65))
        // Level by touchdown, including the last tick of native display interpolation.
        val landing = grounded || (nearFloor && rise < 0 && hull.aboveGround(at, -rise + .12))
        val nose = if (nearFloor) 0f else {
            val max = if (geometry.jet) .54f else .29f
            atan2(rise, abs(travel).coerceAtLeast(.34)).toFloat().coerceIn(-max, geometry.pitchLimit(driver.location.pitch))
        }
        val roll = if (nearFloor) 0f else geometry.bankTarget(drive, next, travel)
        val newPitch = if (landing) 0f else smooth(pitch, nose)
        val newBank = if (landing) 0f else smooth(bank, roll)
        val turn = drive.yaw != next.yaw || newPitch != pitch || newBank != bank
        drive = next
        pitch = newPitch
        bank = newBank
        if (turn) frame = geometry.frame(drive.yaw, pitch, bank)
        val oldGear = gear
        val oldBoost = boost
        val oldSpin = spin
        if (geometry.jet) {
            gear = if (landing) 1f else (gear + if (nearFloor) .25f else -.14f).coerceIn(0f, 1f)
            boost = (boost + if (thrust) .25f else -.25f).coerceIn(0f, 1f)
        } else if (moving) {
            // The five blades repeat every 2π/5. Stay below half that per tick so the
            // propeller cannot look stationary or turn backwards at full speed.
            spin = (spin + propellerStep(travel, rise)) % (2 * PI.toFloat())
            if (tick % 3L == 0L) {
                val point = geometry.offset(geometry.parts.first { it.name == "propeller" }, frame)
                val bubbles = at.clone().add(point.x.toDouble(), point.y.toDouble(), point.z.toDouble())
                if (hull.waterAt(bubbles)) at.world.spawnParticle(Particle.BUBBLE, bubbles, 3, .15, .12, .15, .018)
            }
        }
        for ((part, handle) in handles) {
            if (turn || (part.name == "gear" && gear != oldGear) || (part.name == "boost" && boost != oldBoost) ||
                (part.name == "propeller" && spin != oldSpin)) {
                handle.transformation = pose(part)
            }
        }
        engine.advance(tick, moving, thrust)?.let { playEngine(driver, it) }
        if (!geometry.jet && tick % 213L == 82L && driver.isInWater) playEngine(driver, EngineSound("sonar", .62f))
    }

    private fun smooth(current: Float, target: Float): Float =
        if (abs(current - target) < .001f) target else current + (target - current) * .24f
}
