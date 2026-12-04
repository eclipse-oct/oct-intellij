package org.typefox.oct.projectModel

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class FileHashes(val sha256: String, val sha1: String, val size: Long)

/**
 * Hashes files, cached per (path, size, mtime) for the lifetime of the IDE, so that later models
 * and repeated checks don't hash the same jar again.
 */
@Service(Service.Level.APP)
class ArtifactHashes {

    private data class Key(val path: Path, val size: Long, val mtime: Long)

    private val cache = ConcurrentHashMap<Key, FileHashes>()

    /** Returns `null` if [path] isn't a readable regular file. */
    fun hash(path: Path): FileHashes? {
        val key = try {
            val absolute = path.toAbsolutePath().normalize()
            if (!Files.isRegularFile(absolute)) return null
            Key(absolute, Files.size(absolute), Files.getLastModifiedTime(absolute).toMillis())
        } catch (_: Exception) {
            return null
        }
        cache[key]?.let { return it }
        val hashes = try {
            computeHashes(key.path)
        } catch (_: Exception) {
            return null
        }
        cache[key] = hashes
        return hashes
    }

    /** Checks the file against [sha256] and, as a cheap first check, [size]. */
    fun matches(path: Path, sha256: String, size: Long): Boolean {
        val currentSize = try { Files.size(path) } catch (_: Exception) { return false }
        if (currentSize != size) return false
        return hash(path)?.sha256 == sha256
    }

    companion object {
        fun getInstance(): ArtifactHashes = service()

        fun computeHashes(path: Path): FileHashes {
            val sha256 = MessageDigest.getInstance("SHA-256")
            val sha1 = MessageDigest.getInstance("SHA-1")
            var size = 0L
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    sha256.update(buffer, 0, read)
                    sha1.update(buffer, 0, read)
                    size += read
                }
            }
            return FileHashes(sha256.digest().toHex(), sha1.digest().toHex(), size)
        }

        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
