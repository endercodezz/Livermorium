package dev.livermorium

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTextureView
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.TextureAtlas
import org.joml.Vector4f
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import java.util.Random

/** The color buffer behind a storage image of a fullscreen program. */
internal fun colorStore(name: String) = if (name.startsWith("colorimg")) name.substringBefore('.').drop(8).toInt() else null

/** Everything pack programs read by name: uniforms, tables, textures, images and storage buffers. */
internal class Resources(private val canvas: Canvas, private val source: Prepared, private val targets: Targets,
    private val shadows: ShadowImages) {
    private val device = canvas.device
    private val plan = source.plan
    private val uniforms = canvas.own(device.createBuffer({ "Livermorium uniforms" },
        GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_COPY_DST, 16384))
    private var uniformSize = 16L
    private val flat = pixel("lv-flat", 0.5f, 0.5f, 1f, 1f)
    val black = pixel("lv-missing", 0f, 0f, 0f, 0f)
    val white = pixel("lv-lit", 1f, 1f, 1f, 1f)
    val noise: Image
    /** Pack id and light level of every block state. */
    val blocks = if (source.shadow == null && source.terrain == null) null else canvas.own(device.createBuffer(
        { "Livermorium blocks" }, GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER or GpuBuffer.USAGE_COPY_DST, source.blockIds.size * 4L))
    val tags = if (source.features.isEmpty() && source.caster == null) null else canvas.own(device.createBuffer(
        { "Livermorium tags" }, GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER or GpuBuffer.USAGE_COPY_DST, Features.TAGS * 16L))
    // The table often stays identical for many frames. Its GPU buffer lives as long as this chain.
    private var uploadedTags: IntArray? = null
    /** Raw 3D textures and the pack's own images, by the names programs bind. */
    private val images = HashMap<String, PackImage>()
    private val custom = ArrayList<Pair<TexturePlan, Image>>()
    private val storage = HashMap<Int, GpuBuffer>()
    /** What "depthtex0" holds: 0 for the opaque world, 1 for the finished one. */
    var phase = 0
    var waterMask: GpuTextureView? = null

    init {
        blocks?.let {
            val data = MemoryUtil.memAlloc(source.blockIds.size * 4)
            try {
                data.asIntBuffer().put(source.blockTable)
                device.createCommandEncoder().writeToBuffer(it.slice(), data)
            } finally { MemoryUtil.memFree(data) }
        }
        noise = canvas.own(Image(device, "lv-noise", GpuFormat.RGBA8_UNORM, plan.noise, plan.noise))
        val random = ByteArray(plan.noise * plan.noise * 4)
        Random(0).nextBytes(random)
        canvas.upload(noise, random)
        for ((texture, bytes) in source.images) {
            if (texture.format.isNotEmpty()) {
                val type = if (texture.format == "RGB16_FLOAT") GpuFormat.RGBA16_FLOAT else GpuFormat.valueOf(texture.format)
                images[texture.resource] = canvas.own(PackImage(device, "lv-volume", type, texture.width, texture.height, texture.depth,
                    storage = false, texture.clamp, texture.blur)).apply { upload(bytes) }
                continue
            }
            NativeImage.read(bytes).use { image ->
                val target = canvas.own(Image(device, "lv-custom", GpuFormat.RGBA8_UNORM, image.width, image.height))
                device.createCommandEncoder().writeToTexture(target.texture, image.pixelBytes, 0, 0, 0, 0, image.width, image.height)
                custom += texture to target
            }
        }
        checkSupport()
        for (buffer in source.stages.flatMap { it.plan.storage }) allocate(buffer)
        for (image in plan.images) images[image.name] = canvas.own(PackImage(device, "lv-" + image.name, GpuFormat.valueOf(image.format),
            image.width, image.height, image.depth, storage = true, clamp = true, blur = true))
    }

    private fun pixel(label: String, red: Float, green: Float, blue: Float, alpha: Float) =
        canvas.own(Image(device, label, GpuFormat.RGBA8_UNORM, 1, 1)).also {
            device.createCommandEncoder().clearColorTexture(it.texture, Vector4f(red, green, blue, alpha))
        }

    private fun checkSupport() {
        val programs = source.stages
        require(programs.all { it.plan.storage.isEmpty() } || Volumes.supports(device, Compute.robustness)) {
            "Graphics storage needs VK_EXT_pipeline_robustness" }
        require(source.shadow?.geometry == null || Volumes.supports(device, Volumes.geometry)) { "Shadow geometry shaders unavailable" }
        Volumes.checkLimits(device, programs)
        val mixed = programs.firstOrNull { (source.isCamera(it) || source.isSky(it) || it in source.features.values) &&
            it.plan.blend.distinct().size > 1 }
        require(mixed == null || Volumes.supports(device, Volumes.blending)) {
            "${mixed?.plan?.name}: this GPU blends all targets alike" }
        require(plan.images.isEmpty() || Volumes.supports(device, Volumes.features)) { "This GPU cannot write images from every shader stage" }
    }

    fun allocate(buffer: StoragePlan) {
        if (buffer.slot !in storage) storage[buffer.slot] = Compute.writable {
            canvas.own(device.createBuffer({ "lv-storage" }, GpuBuffer.USAGE_COPY_DST or GpuBuffer.USAGE_UNIFORM, buffer.bytes.toLong())) }
    }

    /** Upload the object tags when they changed. */
    fun writeTags() {
        if (tags == null || Features.table.contentEquals(uploadedTags)) return
        val data = MemoryUtil.memAlloc(Features.TAGS * 16)
        try {
            data.asIntBuffer().put(Features.table)
            device.createCommandEncoder().writeToBuffer(tags.slice(), data)
            uploadedTags = Features.table.copyInto(uploadedTags ?: IntArray(Features.table.size))
        } finally { MemoryUtil.memFree(data) }
    }

    fun writeUniforms(block: ByteArray) {
        uniformSize = block.size.toLong()
        val data = MemoryUtil.memAlloc(block.size).put(block).flip()
        try {
            device.createCommandEncoder().writeToBuffer(uniforms.slice(0, uniformSize), data)
        } finally { MemoryUtil.memFree(data) }
    }

    fun clearStorage() {
        if (storage.isNotEmpty()) Compute.zero(device, storage.values)
    }

    fun clearImages(all: Boolean) {
        val cleared = plan.images.filter { all || it.clear }
        if (cleared.isEmpty()) return
        val commands = Volumes.commands(device)
        MemoryStack.stackPush().use { stack ->
            Compute.sync(commands, stack)
            cleared.forEach { images.getValue(it.name).clear(commands, stack) }
            Compute.sync(commands, stack)
        }
    }

    fun atlas(): GpuTextureView = Minecraft.getInstance().textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS).textureView()

    /** What a sampler of a program reads now. [texture] is the one of the object being drawn. */
    private fun find(name: String, stage: Stage, texture: Pair<GpuTextureView, GpuSampler>?): Pair<GpuTextureView, GpuSampler> {
        images[name]?.let { return it.view to it.sampler }
        custom.lastOrNull { (t, _) -> t.resource == name && stage.plan.name.startsWith(t.prefix) }
            ?.let { return it.second.view to canvas.repeat }
        val objects = source.isSky(stage) || source.isFeature(stage)
        return when {
            name.startsWith("colortex") -> {
                val index = name.drop(8).toInt()
                // Geometry draws into the current image, which cannot be read at the same time.
                val attached = (objects || source.isCamera(stage)) && index in stage.plan.targets
                (if (attached) targets.back(index) else targets.front(index)).view to canvas.linear
            }
            name == "depthtex0" -> targets.depth(phase) to canvas.nearest
            name == "depthtex1" -> targets.depth(0) to canvas.nearest
            name == "depthtex2" -> targets.depth(2) to canvas.nearest
            name == "shadowtex1" -> (shadows.solid ?: shadows.depth ?: white).view to canvas.nearest
            name.startsWith("shadowtex") -> (shadows.depth ?: white).view to canvas.nearest
            name.startsWith("shadowcolor") -> (shadows.colors[name.drop(11).toInt()] ?: white).view to canvas.linear
            name == "noisetex" -> noise.view to canvas.repeat
            name == "atlas" && objects -> texture ?: (white.view to canvas.nearest)
            name == "atlas" -> atlas() to when {
                !source.isCamera(stage) -> canvas.nearest
                WorldEffects.worldTarget != null -> canvas.sharpTerrain
                else -> canvas.terrain
            }
            name == "lightmap" -> Minecraft.getInstance().gameRenderer.levelLightmap() to canvas.linear
            name == "normals" -> flat.view to canvas.nearest
            name == "watermask" -> (waterMask ?: black.view) to canvas.nearest
            else -> black.view to canvas.nearest
        }
    }

    fun bind(pass: RenderPass, stage: Stage, texture: Pair<GpuTextureView, GpuSampler>? = null) {
        pass.setUniform("LvUniforms", uniforms.slice(0, uniformSize))
        for (buffer in stage.plan.storage) pass.setUniform(Volumes.BUFFER + buffer.slot, storage.getValue(buffer.slot))
        for (image in stage.plan.images) {
            val view = colorStore(image.name)?.let { targets.front(it).levels[0] } ?: images.getValue(image.name).view
            pass.setUniform(Volumes.STORE + image.name, view, canvas.nearest)
        }
        for (sampler in stage.plan.samplers) {
            val (view, filter) = find(sampler.name, stage, texture)
            pass.setUniform(sampler.name, view, filter)
        }
    }

    fun run(kernel: Kernel, stage: Stage) = kernel.run(targets.width, targets.height, uniforms, uniformSize, storage,
        { targets.front(it).levels[0] }, { images.getValue(it).view }) { find(it, stage, null) }

    /** Later passes see what this program stored. */
    fun sync(stage: Stage) {
        if (stage.plan.images.isNotEmpty() || stage.plan.storage.isNotEmpty()) Volumes.sync(device)
    }
}
