package dev.livermorium

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime

class PackWatchTest {
    @org.junit.Test
    fun reloadsOnlyStableChangesToTheSelectedFile() {
        val folder = Files.createTempDirectory(Path.of(".tmp"), "watch-")
        val pack = folder.resolve("selected.zip")
        val other = folder.resolve("other.zip")
        try {
            Files.writeString(pack, "original")
            val watch = PackWatch(pack) { it.run() }
            watch.start()
            var now = System.nanoTime()
            fun sample(): Boolean {
                now += 500_000_000L
                check(!watch.poll(now))
                return watch.poll(now)
            }
            Files.writeString(other, "ignored")
            check(!sample() && !sample())
            Files.writeString(pack, "part")
            check(!sample())
            Files.writeString(pack, "complete")
            check(!sample() && sample() && !sample())
            Files.setLastModifiedTime(pack, FileTime.fromMillis(1234567890000))
            check(!sample() && sample())
            Files.move(other, pack, StandardCopyOption.REPLACE_EXISTING)
            check(!sample() && sample())
            Files.delete(pack)
            check(!sample() && !sample())
            Files.writeString(pack, "back")
            check(!sample() && sample() && !sample())
        } finally {
            Files.deleteIfExists(other)
            Files.deleteIfExists(pack)
            Files.delete(folder)
        }
    }
}
