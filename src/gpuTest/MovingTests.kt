// Motion of falling blocks, pistons, particles and water.
package dev.livermorium

import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.command
import dev.livermorium.WorldSmoke.index
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.ready
import dev.livermorium.WorldSmoke.select
import dev.livermorium.WorldSmoke.shoot
import dev.livermorium.WorldSmoke.shotWidth
import net.minecraft.client.particle.Particle
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.particles.SimpleParticleType
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.item.FallingBlockEntity
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.piston.MovingPistonBlock
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity
import net.minecraft.world.phys.Vec3
import kotlin.math.abs

/** Ticks are frozen, so the test moves things itself. */
private fun set(type: Class<*>, target: Any, name: String, value: Any) =
    type.getDeclaredField(name).apply { isAccessible = true }.set(target, value)

internal suspend fun SequenceScope<() -> Boolean>.moving() {
    packScene()
    command("gamemode spectator @s")
    command("fill -6 195 2 6 199 10 bricks")
    command("fill -5 196 3 5 199 9 water")
    command("tick unfreeze")
    yield(after(1000))
    command("tick freeze")
    mc.gui.hud.toggle()
    mc.options.bobView().set(false)
    val level = mc.level!!
    val pos = BlockPos(1, 201, 6)
    val piston = Blocks.MOVING_PISTON.defaultBlockState().setValue(MovingPistonBlock.FACING, Direction.EAST)
    level.setBlock(pos, piston, 3)
    val pushed = MovingPistonBlock.newMovingBlockEntity(pos, piston, Blocks.DIAMOND_BLOCK.defaultBlockState(), Direction.EAST, true, false)
    fun push(progress: Float) {
        for (name in listOf("progress", "progressO")) set(PistonMovingBlockEntity::class.java, pushed, name, progress)
    }
    push(0.25f)
    level.setBlockEntity(pushed)
    fun place(particle: Particle, x: Double, y: Double, z: Double) {
        for ((name, value) in listOf("x" to x, "xo" to x, "y" to y, "yo" to y, "z" to z, "zo" to z)) set(Particle::class.java, particle, name, value)
    }
    fun emit(type: SimpleParticleType) = checkNotNull(mc.particleEngine.createParticle(type, 0.5, 201.5, 3.5, 0.0, 0.0, 0.0)).also {
        it.setLifetime(Int.MAX_VALUE)
        // The game queues new particles until its next tick.
        mc.particleEngine.tick()
    }
    // Unknown to the server, which would put its own one back from time to time.
    val block = FallingBlockEntity(EntityTypes.FALLING_BLOCK, level)
    set(FallingBlockEntity::class.java, block, "blockState", Blocks.GOLD_BLOCK.defaultBlockState())
    block.id = 1_000_000
    block.snapTo(-1.5, 201.0, 6.5)
    level.addEntity(block)
    Motion.enabled = true
    look(0.5, 200.8, 0.5, 0f, 12f)
    select("Identity")
    yield(after(800))
    shoot("moving")

    /** Exactly one frame moves, and the pixel at [to] points back to [from]. Both are positions in the world. */
    suspend fun SequenceScope<() -> Boolean>.trace(name: String, from: Vec3, to: Vec3, change: () -> Unit) {
        val before = index(from.x, from.y, from.z)
        val frames = arrayOfNulls<MotionFrame>(6)
        for (i in frames.indices) {
            readMotion { frames[i] = it }
            if (i == 1) change()
            yield { true }
        }
        yield { frames.all { it != null } }
        val seen = frames.map { it!! }
        val now = index(to.x, to.y, to.z)
        val moved = seen.filter { it.longest > 0f }
        check(moved.size == 1) { "$name moved in frames ${seen.map { it.motionSummary() }}" }
        val frame = moved[0]
        // Rows of the motion image run from the bottom up.
        val i = (frame.height - 1 - now / shotWidth) * frame.width + now % shotWidth
        val x = (before % shotWidth - now % shotWidth).toFloat()
        val y = (now / shotWidth - before / shotWidth).toFloat()
        println("WORLD moving $name motion=${frame.x(i)},${frame.y(i)} expected=$x,$y known=${frame.known(i)} share=${frame.share}")
        check(frame.known(i) && abs(frame.x(i) - x) < 1.6f && abs(frame.y(i) - y) < 1.6f) { "$name has the wrong motion" }
        check(maxOf(abs(x), abs(y)) > 4f) { "$name hardly moved" }
    }

    trace("falling block", Vec3(-1.5, 201.5, 6.0), Vec3(-1.3, 201.2, 6.0)) { block.snapTo(-1.3, 200.7, 6.5) }
    trace("piston", Vec3(0.75, 201.5, 6.0), Vec3(1.0, 201.5, 6.0)) { push(0.5f) }
    for ((name, type) in listOf("flame" to ParticleTypes.FLAME, "smoke" to ParticleTypes.CAMPFIRE_COSY_SMOKE)) {
        val particle = emit(type)
        place(particle, 0.5, 201.0, 3.0)
        yield(after(200))
        shoot(name)
        trace(name, Vec3(0.5, 201.0, 3.0), Vec3(0.62, 201.1, 3.0)) { place(particle, 0.62, 201.1, 3.0) }
        // A particle that just appeared has no past and must not borrow one from another.
        particle.remove()
        mc.particleEngine.clearParticles()
        yield(after(100))
    }
    look(0.5, 201.5, 0.5, 0f, 35f)
    yield(after(200))
    shoot("water")
    // The surface seen from a moved camera, as if the surface had moved the other way.
    val surface = Vec3(0.5, 199.889, 4.5)
    trace("water", surface, surface) { look(0.7, 201.6, 0.5, 0f, 35f) }
    println("WORLD moving passed")
    ready = { false }
    mc.stop()
    yield { false }
}
