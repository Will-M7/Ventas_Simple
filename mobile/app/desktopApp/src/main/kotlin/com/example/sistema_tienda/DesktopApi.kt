package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions

/**
 * Atomic files avoid the 8192-character java.util.prefs limit for multi-store sessions and drafts.
 */
class DesktopLocalStore(
    private val directory: Path = Path.of(System.getProperty("user.home"), ".sistematienda", "v2")
) : LocalStore {
    private fun file(key: String): Path {
        require(key.matches(Regex("[a-zA-Z0-9_]+")))
        return directory.resolve("$key.json")
    }

    @Synchronized
    override fun read(key: String): String? =
        file(key).let { if (Files.exists(it)) Files.readString(it) else null }

    @Synchronized
    override fun write(key: String, value: String?) {
        Files.createDirectories(directory)
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        } catch (_: UnsupportedOperationException) {}
        val path = file(key)
        if (value == null) {
            Files.deleteIfExists(path)
            return
        }
        val temporary = Files.createTempFile(directory, "write-", ".tmp")
        try {
            try {
                Files.setPosixFilePermissions(
                    temporary,
                    PosixFilePermissions.fromString("rw-------"),
                )
            } catch (_: UnsupportedOperationException) {}
            java.nio.channels.FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                val buffer = java.nio.ByteBuffer.wrap(value.toByteArray(Charsets.UTF_8))
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(
                    temporary,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}

/** Inherits the same process-wide 30s OkHttp pool and closed/consumed responses as Android. */
class DesktopApi(local: LocalStore = DesktopLocalStore()) : ErpClient(local)

object AppContainer {
    val api = DesktopApi()
}
