package org.typefox.oct.artifacts

import java.nio.file.Path

object Artifacts {

    private val SHA256 = Regex("[0-9a-f]{64}")
    private val SHA1 = Regex("[0-9a-f]{40}")
    /** A plain file name: no separators, not `.` or `..`. */
    private val FILE_NAME = Regex("[A-Za-z0-9_.+\\-]+")

    /**
     * Guest: checks artifacts a host sent. Drops artifacts with invalid checksums or file names, and
     * coordinates or repository hints that could escape a directory: they become parts of local paths
     * and URLs.
     */
    fun sanitize(artifacts: List<Artifact?>?): List<Artifact> =
        (artifacts ?: emptyList()).filterNotNull().filter { artifact ->
            n(artifact.sha256)?.matches(SHA256) == true &&
                n(artifact.sha1)?.matches(SHA1) == true &&
                artifact.size >= 0 &&
                n(artifact.fileName)?.matches(FILE_NAME) == true && artifact.fileName != "." && artifact.fileName != ".."
        }.map { artifact ->
            artifact.copy(
                coordinates = artifact.coordinates?.takeIf { isSafe(it) },
                repositoryHint = artifact.repositoryHint?.takeIf { it.matches(CoordinatesParser.SAFE_SEGMENT) },
            )
        }

    private fun isSafe(coordinates: Coordinates): Boolean {
        fun safe(value: String?) = value != null && value.matches(CoordinatesParser.SAFE_SEGMENT) && !value.contains("..")
        return safe(coordinates.group) && safe(coordinates.artifact) && safe(coordinates.version) &&
            safe(coordinates.extension) && (coordinates.classifier == null || safe(coordinates.classifier))
    }

    /**
     * Gson ignores Kotlin's nullability, so a declared non-null field can still be `null`. Reading it
     * through this function keeps the compiler from dropping the null check.
     */
    private fun <T> n(value: T): T? = value
}

/** Host: describes a local jar, so that guests can find or fetch it. */
fun interface ArtifactDescriber {
    /** Returns `null` if [path] isn't a readable file. [libraryName] helps to find the coordinates. */
    fun describe(path: Path, libraryName: String?): Artifact?
}

/**
 * Hashes the jar through [hashes] and derives its coordinates, in the order of the plan: library
 * name, location in a Maven repository or the Gradle cache, `pom.properties` inside the jar.
 */
class LocalArtifactDescriber(private val hashes: ArtifactHashes) : ArtifactDescriber {

    override fun describe(path: Path, libraryName: String?): Artifact? {
        val fileHashes = hashes.hash(path) ?: return null
        val fileName = path.fileName.toString()
        val coordinates = CoordinatesParser.fromLibraryName(libraryName, fileName)
            ?: CoordinatesParser.fromPath(path)
            ?: CoordinatesParser.fromPomProperties(path)
        return Artifact(fileHashes.sha256, fileHashes.sha1, fileHashes.size, fileName, coordinates,
            CoordinatesParser.repositoryHint(path))
    }
}
