package dev.livermorium

import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.world.level.Level
import net.minecraft.world.level.LightLayer
import net.minecraft.world.entity.HumanoidArm
import net.minecraft.world.entity.LightningBolt
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.material.FogType
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Matrix4fc
import org.joml.Vector3f
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sqrt

/** MC_HAND_DEPTH in pipeline/pack.rs. */
private const val HAND_DEPTH = 0.125f
/** Distance in blocks within which only a hand squeezed by [HAND_DEPTH] can be. */
private const val HAND_REACH = 0.12f

/** Camera, sky and history values for one plan. Render thread only. */
internal class FrameState(private val rotation: Float, private val shadowDistance: Float,
    private val itemIds: Map<Item, Int>?) {
    private class Slot(val offset: Int, val size: Int)

    private val slots = HashMap<String, Slot>()
    private val values: FloatArray
    private var started = System.nanoTime()
    private var last = started
    private var frame = 0
    private var bolt: Vec3? = null
    private var boltTick = -1L
    private var fresh = true

    fun forget() { fresh = true }
    private val lastModelView = Matrix4f()
    private val lastProjection = Matrix4f()
    private var lastX = 0.0
    private var lastY = 0.0
    private var lastZ = 0.0
    private var wetness = 0f
    private val eye = FloatArray(2)

    /** View of the captured frame, including bobbing. */
    val view: Matrix4fc get() = lastModelView
    val shadowView = Matrix4f()
    val shadowProjection: Matrix4f = Matrix4f().ortho(-shadowDistance, shadowDistance, -shadowDistance, shadowDistance, 0.05f, 256f)
    /** Terms that turn reversed-Z depth back into a view distance, then the near and far planes. */
    val depth = floatArrayOf(0f, 0.05f, 0.05f, 256f)
    /** Packs squeeze the hand in front of everything at this depth. */
    val handDepth get() = depth[1] / HAND_REACH - depth[0]
    val tanHalfFov = floatArrayOf(1f, 1f)
    /** View bobbing and nausea, which the game folds into the projection. */
    private val bobbing = Matrix4f()
    private val handProjection = Matrix4f()
    val block = IntArray(3)
    val offset = FloatArray(3)
    /** Toward the sun or moon in world space, and the camera's last movement. */
    private val light = Vector3f()
    private val sunward = Vector3f()
    private val moved = FloatArray(3)

    init {
        var size = 0
        for (line in Native.plan("schema").lines()) {
            val (name, count) = line.split(' ')
            slots[name] = Slot(size, count.toInt())
            size += count.toInt()
        }
        values = FloatArray(size)
    }

    private fun put(name: String, vararg data: Float) {
        val slot = slots.getValue(name)
        check(slot.size == data.size) { "Uniform schema mismatch: $name" }
        data.copyInto(values, slot.offset)
    }
    private fun put(name: String, matrix: Matrix4fc) {
        check(slots.getValue(name).size == 16)
        matrix.get(values, slots.getValue(name).offset)
    }
    private fun put(name: String, v: Vector3f) = put(name, v.x, v.y, v.z)

    /** The Frame block of rt/frame.glsl, then the camera's offset from its block. */
    fun rays(reset: Boolean, lit: Boolean): FloatArray {
        val data = FloatArray(123)
        fun value(name: String) = values[slots.getValue(name).offset]
        listOf("gbufferProjectionInverse", "gbufferModelViewInverse", "gbufferPreviousModelView", "gbufferPreviousProjection",
            "gbufferProjection", "gbufferModelView").forEachIndexed { i, name ->
            slots.getValue(name).let { values.copyInto(data, i * 16, it.offset, it.offset + 16) }
        }
        fun put(at: Int, vararg v: Float) { v.copyInto(data, 96 + at * 4) }
        put(0, light.x, light.y, light.z, 0.0093f) // Twice the sun's real angular radius, close to its size in the game's sky.
        put(1, moved[0], moved[1], moved[2], if (reset) 1f else 0f)
        put(2, (frame % 65536).toFloat(), 160f, value("frameTimeCounter"), value("rainStrength"))
        put(3, sunward.x, sunward.y, sunward.z, 0.0006f + 0.0054f * value("rainStrength"))
        val at = slots.getValue("cameraPosition").offset
        put(4, values[at], values[at + 1], values[at + 2], value("isEyeInWater"))
        put(5, offset[0], offset[1], offset[2], if (lit) 1f else 0f)
        offset.copyInto(data, 120)
        return data
    }

    /** Returns true when history from earlier frames must not be reused. */
    fun capture(width: Int, height: Int, strength: Float): Boolean {
        val mc = Minecraft.getInstance()
        val game = mc.gameRenderer.gameRenderState()
        val state = game.levelRenderState
        val camera = state.cameraRenderState
        val sky = state.skyRenderState
        val now = System.nanoTime()
        val elapsed = ((now - last) / 1e9f).coerceIn(0f, 1f)
        last = now

        // The level is drawn with view bobbing folded into the projection. Keep it in the view.
        val modelView = Matrix4f()
        val projection = Matrix4f()
        val far = if (camera.initialized) camera.depthFar else 256f
        val near = 0.05f
        if (camera.initialized) {
            val pure = camera.projectionMatrix
            WorldEffects.levelProjection?.let { modelView.set(pure).invert().mul(it) }
            bobbing.set(modelView)
            modelView.mul(camera.viewRotationMatrix)
            depth[0] = pure.m22()
            depth[1] = pure.m32()
            tanHalfFov[0] = 1f / kotlin.math.abs(pure.m00()).coerceAtLeast(1e-6f)
            tanHalfFov[1] = 1f / kotlin.math.abs(pure.m11()).coerceAtLeast(1e-6f)
            projection.set(pure)
            projection.m22(-(far + near) / (far - near)).m32(-2 * far * near / (far - near))
            // Packs find the hand by its depth, which OptiFine squeezes toward the camera.
            val window = game.windowRenderState
            handProjection.setPerspective(Math.toRadians(camera.hudFov.toDouble()).toFloat(),
                window.width.toFloat() / maxOf(window.height, 1), near, far)
            handProjection.m22(projection.m22() * HAND_DEPTH).m32(projection.m32() * HAND_DEPTH)
            // Pack programs must draw to the same place as the game.
            projection.set(WorldEffects.jittered(projection))
            handProjection.set(WorldEffects.jittered(handProjection))
        }
        depth[2] = near
        depth[3] = far
        val pos = camera.pos
        val dx = pos.x - lastX
        val dy = pos.y - lastY
        val dz = pos.z - lastZ
        val distanceSquared = dx * dx + dy * dy + dz * dz
        val jump = fresh || distanceSquared > 32.0 * 32.0
        if (jump) {
            lastModelView.set(modelView)
            lastProjection.set(projection)
        }
        moved[0] = dx.toFloat(); moved[1] = dy.toFloat(); moved[2] = dz.toFloat()
        val origin = camera.blockPos
        block[0] = origin.x; block[1] = origin.y; block[2] = origin.z
        offset[0] = (origin.x - pos.x).toFloat()
        offset[1] = (origin.y - pos.y).toFloat()
        offset[2] = (origin.z - pos.z).toFloat()

        // sunAngle is zero at noon. Packs count from sunrise and light the world by the moon at night.
        val turn = (sky.sunAngle / (2 * PI).toFloat()).let { it - floor(it) }
        val sun = (turn + 0.25f) % 1f
        val day = sun < 0.5f
        fun celestial(angle: Float) = Matrix4f().rotateX((PI / 2).toFloat())
            .rotateZ(-angle).rotateX(Math.toRadians(rotation.toDouble()).toFloat())
        val lightAngle = if (day) sky.sunAngle else sky.sunAngle + PI.toFloat()
        // Move the shadow camera in two-block steps so edges do not crawl with the player.
        fun step(v: Double) = (v - floor(v / 2) * 2 - 1).toFloat()
        shadowView.translation(0f, 0f, -100f).mul(celestial(lightAngle)).translate(step(pos.x), step(pos.y), step(pos.z))
        fun direction(angle: Float) = celestial(angle).invert().transformDirection(Vector3f(0f, 0f, 1f))
        fun view(v: Vector3f) = modelView.transformDirection(v).normalize(100f)

        val level = mc.level
        val clock = level?.overworldClockTime ?: 0
        val rain = level?.getRainLevel(state.worldPartialTicks) ?: 0f
        wetness = if (jump) rain else rain + (wetness - rain) * exp(-elapsed / 10)
        val levels = LightLayer.entries.associateWith { level?.getBrightness(it, camera.blockPos)?.times(16f) ?: 0f }
        val eyeNow = floatArrayOf(levels.getValue(LightLayer.BLOCK), levels.getValue(LightLayer.SKY))
        for (i in 0..1) eye[i] = if (jump) eyeNow[i] else eyeNow[i] + (eye[i] - eyeNow[i]) * exp(-elapsed / 3)
        val climate = level?.getBiome(camera.blockPos)
        val biome = climate?.unwrapKey()?.orElse(null)?.identifier()?.path.orEmpty()

        put("viewWidth", width.toFloat())
        put("viewHeight", height.toFloat())
        put("aspectRatio", width.toFloat() / height)
        put("near", near)
        put("far", if (camera.initialized) game.optionsRenderState.renderDistance * 16f else far)
        put("frameTime", elapsed)
        put("frameTimeCounter", ((now - started) / 1e9 % 3600).toFloat())
        put("frameCounter", (frame++ % 720720).toFloat())
        put("worldTime", (clock % 24000).toFloat())
        put("worldDay", (clock / 24000 % 16000000).toFloat())
        put("moonPhase", sky.moonPhase.index().toFloat())
        put("sunAngle", sun)
        put("shadowAngle", if (day) sun else sun - 0.5f)
        put("rainStrength", rain)
        put("wetness", wetness)
        put("isEyeInWater", when (camera.fogType) {
            FogType.WATER -> 1f
            FogType.LAVA -> 2f
            FogType.POWDER_SNOW -> 3f
            else -> 0f
        })
        put("nightVision", game.lightmapRenderState.nightVisionEffectIntensity)
        val effects = mc.player
        put("blindness", if (effects?.hasEffect(net.minecraft.world.effect.MobEffects.BLINDNESS) == true) 1f else 0f)
        put("darknessFactor", if (effects?.hasEffect(net.minecraft.world.effect.MobEffects.DARKNESS) == true) 1f else 0f)
        put("darknessLightFactor", game.lightmapRenderState.darknessEffectScale)
        put("screenBrightness", mc.options.gamma().get().toFloat())
        put("eyeAltitude", pos.y.toFloat())
        put("hideGUI", if (game.guiRenderState.isHudHidden) 1f else 0f)
        put("eyeBrightness", *eyeNow)
        put("eyeBrightnessSmooth", *eye)
        put("cloudHeight", state.cloudHeight)
        put("bedrockLevel", (level?.minY ?: 0).toFloat())
        put("biome", biomeHash(biome))
        // None, rain, snow.
        put("biome_precipitation", climate?.value()?.getPrecipitationAt(camera.blockPos, level.seaLevel)?.ordinal?.toFloat() ?: 0f)
        val fog = camera.fogData.color
        put("fogColor", fog.x, fog.y, fog.z)
        val fluid = camera.fogType != FogType.ATMOSPHERIC && camera.fogType != FogType.NONE
        put("fogStart", camera.fogData.run { if (fluid) environmentalStart else renderDistanceStart })
        put("fogEnd", camera.fogData.run { if (fluid) environmentalEnd else renderDistanceEnd })
        // The game leaves this unset until a level has been extracted.
        val color: org.joml.Vector3fc? = sky.skyColor
        put("skyColor", color?.x() ?: 0f, color?.y() ?: 0f, color?.z() ?: 0f)
        put("cameraPosition", pos.x.toFloat(), pos.y.toFloat(), pos.z.toFloat())
        if (jump) put("previousCameraPosition", pos.x.toFloat(), pos.y.toFloat(), pos.z.toFloat())
        else put("previousCameraPosition", lastX.toFloat(), lastY.toFloat(), lastZ.toFloat())
        // Subtract in world coordinates before narrowing to floats, even near the world border.
        val eyes = mc.cameraEntity?.getEyePosition(camera.cameraEntityPartialTicks) ?: pos
        put("relativeEyePosition", (pos.x - eyes.x).toFloat(), (pos.y - eyes.y).toFloat(), (pos.z - eyes.z).toFloat())
        put("eyePosition", eyes.x.toFloat(), eyes.y.toFloat(), eyes.z.toFloat())
        put("isRightHanded", if (mc.options.mainHand().get() == HumanoidArm.RIGHT) 1f else 0f)
        // Bolts appear on ticks, so frames in between reuse the last one found.
        if (level != null && level.gameTime != boltTick) {
            boltTick = level.gameTime
            bolt = level.entitiesForRendering().firstOrNull { it is LightningBolt }?.position()
        }
        val strike = bolt.takeIf { level != null }
        if (strike == null) put("lightningBoltPosition", 0f, 0f, 0f, 0f)
        else put("lightningBoltPosition", (strike.x - pos.x).toFloat(), (strike.y - pos.y).toFloat(), (strike.z - pos.z).toFloat(), 1f)
        // Packs use distance per frame and divide by frameTime themselves when needed.
        put("velocity", if (jump) 0f else sqrt(distanceSquared).toFloat())
        put("sunPosition", view(direction(sky.sunAngle)))
        put("moonPosition", view(direction(sky.sunAngle + PI.toFloat())))
        if (level?.dimension() == Level.END && level.endFlashState() != null) {
            // Like the sun and moon, the flash is a direction in view space, 100 units from the camera.
            val flash = Vec3.directionFromRotation(sky.endFlashXAngle, sky.endFlashYAngle)
            put("endFlashPosition", view(flash.toVector3f()))
            put("endFlashIntensity", sky.endFlashIntensity)
        } else {
            put("endFlashPosition", 0f, 0f, 0f)
            put("endFlashIntensity", 0f)
        }
        light.set(direction(lightAngle))
        sunward.set(direction(sky.sunAngle))
        put("shadowLightPosition", view(direction(lightAngle)))
        put("upPosition", view(Vector3f(0f, 1f, 0f)))
        put("gbufferModelView", modelView)
        put("gbufferModelViewInverse", Matrix4f(modelView).invert())
        put("gbufferPreviousModelView", lastModelView)
        put("gbufferProjection", projection)
        put("gbufferProjectionInverse", Matrix4f(projection).invert())
        put("gbufferPreviousProjection", lastProjection)
        put("shadowModelView", shadowView)
        put("shadowModelViewInverse", Matrix4f(shadowView).invert())
        put("shadowProjection", shadowProjection)
        put("shadowProjectionInverse", Matrix4f(shadowProjection).invert())
        put("strength", strength)
        val atlas = mc.textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS).textureView()
        put("atlasSize", atlas.getWidth(0).toFloat(), atlas.getHeight(0).toFloat())
        put("alphaTestRef", 0.1f)
        fun glow(item: ItemStack?) = (item?.item as? BlockItem)?.block?.defaultBlockState()?.lightEmission?.toFloat() ?: 0f
        fun held(stack: ItemStack?): Float {
            val ids = itemIds ?: return 0f
            if (stack == null || stack.isEmpty) return -1f
            return ids[stack.item]?.toFloat() ?: -1f
        }
        val main = mc.player?.mainHandItem
        val off = mc.player?.offhandItem
        put("heldBlockLightValue", glow(main))
        put("heldBlockLightValue2", glow(off))
        put("heldItemId", held(main))
        put("heldItemId2", held(off))
        put("lvDepthTerms", *depth)
        put("lvBobbing", bobbing)
        put("lvHandProjection", handProjection)

        lastModelView.set(modelView)
        lastProjection.set(projection)
        lastX = pos.x; lastY = pos.y; lastZ = pos.z
        fresh = false
        return jump
    }

    fun pack(id: Long): ByteArray = Native.uniforms(id, values)

    /** Matches the native planner: 24-bit FNV-1a, exact in a float. */
    private fun biomeHash(name: String): Float {
        var hash = 0x811c9dc5.toInt()
        for (byte in name.toByteArray()) hash = (hash xor (byte.toInt() and 255)) * 0x01000193
        return (hash and 0xffffff).toFloat()
    }
}
