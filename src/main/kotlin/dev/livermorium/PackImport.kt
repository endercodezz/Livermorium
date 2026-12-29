package dev.livermorium

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

private const val MAX_BYTES = 64L shl 20

/** Inspect the exact bytes that will be installed. Never unpack or replace a pack. */
internal fun importPack(source: Path, folder: Path): String {
    val name = source.fileName?.toString() ?: return "invalid"
    if (!name.endsWith(".zip", true) || name.any(Char::isISOControl) ||
        !Files.isRegularFile(source, NOFOLLOW_LINKS)) return "invalid"
    if (Files.size(source) > MAX_BYTES) return "large"
    Files.createDirectories(folder)
    val target = folder.resolve(name)
    if (Files.exists(target, NOFOLLOW_LINKS)) return "duplicate"
    if (Files.list(folder).use { paths ->
        paths.filter { it.fileName.toString().endsWith(".zip", true) && Files.isRegularFile(it) }
            .limit(32).count() >= 32
    }) return "full"
    val temp = Files.createTempFile(folder, ".import-", ".tmp")
    try {
        Files.newInputStream(source, NOFOLLOW_LINKS).use { input ->
            Files.newOutputStream(temp).use { output ->
                val buffer = ByteArray(65536)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_BYTES) return "large"
                    output.write(buffer, 0, count)
                }
            }
        }
        if (Native.inspect(temp.toAbsolutePath().toString()).startsWith("Error:")) return "invalid"
        Files.move(temp, target)
        return "installed"
    } finally {
        Files.deleteIfExists(temp)
    }
}
