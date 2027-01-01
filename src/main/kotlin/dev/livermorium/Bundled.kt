package dev.livermorium

import net.fabricmc.loader.api.FabricLoader
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Libraries of other vendors inside the JAR of the mod. Windows loads them only from files. */
internal class Bundled(private val name: String, private val source: String, private val files: List<String>) {
    private val log = LoggerFactory.getLogger("Livermorium")
    val data: Path = FabricLoader.getInstance().gameDir.toAbsolutePath().resolve(".tmp/livermorium/$name")
    val included by lazy { files.all { javaClass.getResource("$source/$it") != null } }

    fun complete(folder: Path) = files.all { Files.isRegularFile(folder.resolve(it)) }

    /** Unpacks the files on first use, to a folder named after their hash. */
    fun unpack(): Path {
        val hash = javaClass.getResourceAsStream("$source/$name.sha256")?.use { String(it.readNBytes(64)) }
        check(hash != null && included) { "${files.first()} is missing" }
        val libraries = data.resolve("library")
        val target = libraries.resolve(hash.take(16))
        if (complete(target)) return target
        val start = System.nanoTime()
        Files.createDirectories(target)
        for (file in files) {
            // A library takes its name only once it is complete. Two clients may do this at once.
            val part = Files.createTempFile(target, "part-", ".tmp")
            try {
                checkNotNull(javaClass.getResourceAsStream("$source/$file")).use { Files.copy(it, part, StandardCopyOption.REPLACE_EXISTING) }
                try { Files.move(part, target.resolve(file), StandardCopyOption.ATOMIC_MOVE) } catch (e: IOException) {
                    if (!Files.isRegularFile(target.resolve(file))) throw e
                }
            } finally { Files.deleteIfExists(part) }
        }
        log.info("Unpacked {} in {} ms", files, (System.nanoTime() - start) / 1_000_000)
        // Libraries of older versions of the mod. One that another client still uses stays.
        libraries.toFile().listFiles().orEmpty().filter { it.name.matches(Regex("[0-9a-f]{16}")) && it.name != target.fileName.toString() }.forEach {
            if (files.map { file -> it.resolve(file) }.all { file -> !file.exists() || file.delete() }) it.delete()
        }
        return target
    }
}
