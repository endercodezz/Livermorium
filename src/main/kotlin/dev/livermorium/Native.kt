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
        check(abi() == 2)
    }

    external fun abi(): Int
    external fun plan(source: String): String
    external fun submit(width: Int, height: Int, reset: Boolean, times: LongArray): String
    external fun probe(handles: LongArray, code: ByteArray): String
    external fun inspect(path: String): String
    external fun stop()
}
