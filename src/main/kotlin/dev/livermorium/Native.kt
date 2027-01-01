package dev.livermorium

import java.nio.file.Files
import java.nio.file.Path

object Native {
    fun load(temp: Path) {
        val os = when {
            System.getProperty("os.name").startsWith("Windows") -> "windows"
            System.getProperty("os.name") == "Linux" -> "linux"
            else -> error("Unsupported operating system")
        }
        val name = System.mapLibraryName("livermorium")
        val resource = checkNotNull(javaClass.getResourceAsStream("/natives/$os/$name")) {
            "Install the $os build"
        }
        resource.use { input ->
            val dir = Files.createTempDirectory(Files.createDirectories(temp), "lv-")
            dir.toFile().deleteOnExit()
            val file = dir.resolve(name)
            Files.copy(input, file)
            file.toFile().deleteOnExit()
            System.load(file.toAbsolutePath().toString())
        }
        check(abi() == 12)
    }

    external fun abi(): Int
    external fun resolutionStep(fps: Int, level: Int, samples: LongArray): Int
    /** One decision per local send batch. Zero keeps the game's selection. */
    external fun chunkLimit(credit: Float, outstanding: Int, previous: Int, elapsed: Long, age: Long): Int
    external fun plan(source: String): String
    /** Pack one frame of schema-ordered values into the plan's std140 block. */
    external fun uniforms(id: Long, values: FloatArray): ByteArray
    external fun asset(path: String, name: String): ByteArray
    /** [limits] holds the workgroup dimensions, then binding and byte size of each storage buffer. Returns "valid" and the bytes of shared memory. */
    external fun validateCompute(code: ByteArray, bindings: Long, limits: IntArray): String
    external fun validateRaster(code: ByteArray, bindings: Long, model: Int, sizes: IntArray): String
    external fun validate(code: ByteArray, bindings: Long): String
    external fun release(id: Long)
    external fun submit(width: Int, height: Int, reset: Boolean, times: LongArray): String
    external fun trace(handles: LongArray, code: ByteArray, metrics: LongArray): String
    /** Returns the id of a new ray scene. [table] holds the material and light level of every block state. */
    external fun sceneOpen(handles: LongArray, table: IntArray, decode: ByteArray, objects: ByteArray, screens: Array<ByteArray>): String
    /** Returns an empty string or an error. [out] receives the frame slot to retire or -1, the sections and their bytes. */
    external fun sceneRecord(id: Long, rows: LongArray, count: Int, block: FloatArray, lights: FloatArray, lit: Int,
        objects: LongArray, batches: Int, skins: Int, commands: Long, out: LongArray): String
    /** Runs ray programs over a recorded frame. [passes] holds the command buffer and three samplers, then 17 values per program. */
    external fun sceneScreen(id: Long, slot: Int, passes: LongArray): String
    external fun sceneRetire(id: Long, frame: Int)
    external fun sceneClose(id: Long)
    /** Extensions that DLSS needs, separated by spaces: of the instance while [physical] is zero, else of the device. */
    external fun dlssExtensions(library: String, data: String, instance: Long, physical: Long): String
    /** [handles] holds the loader function, instance, physical device and device. One runtime at a time. */
    external fun dlssOpen(handles: LongArray, library: String, data: String): String
    /** Best, smallest and largest render size for an output size, separated by spaces. */
    external fun dlssSizes(width: Int, height: Int, quality: Int): String
    /** [shape] holds render size, output size, quality and whether the color is linear. Returns an id. */
    external fun dlssCreate(commands: Long, shape: LongArray): String
    /** [images] holds view, image and format of color, depth, motion and output. [values] holds jitter, milliseconds and reset. */
    external fun dlssRun(id: Long, commands: Long, images: LongArray, values: FloatArray): String
    external fun dlssRelease(id: Long)
    external fun dlssClose()
    /** [handles] as in [dlssOpen]. Returns the version of FSR that will run. */
    external fun fsrOpen(handles: LongArray, folder: String): String
    /** [shape] holds the render size, the output size and 1 for linear color. Returns id, version and bytes of GPU memory. */
    external fun fsrCreate(shape: LongArray): String
    /** As [dlssRun], with near plane, far plane and vertical field of view after the other [values]. Returns new warnings. */
    external fun fsrRun(id: Long, commands: Long, images: LongArray, values: FloatArray): String
    external fun fsrRelease(id: Long)
    external fun fsrClose()
    external fun probe(handles: LongArray, code: ByteArray): String
    external fun inspect(path: String): String
    /** Load in percent, used and total bytes, degrees, milliwatts and megahertz from the NVIDIA driver, -1 where unknown. Empty for other GPUs. */
    external fun gpu(name: String): LongArray
    external fun stop()
}
