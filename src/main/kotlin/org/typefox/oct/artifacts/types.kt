package org.typefox.oct.artifacts

/**
 * A file (usually a library jar) that a host can describe and serve, and a guest can resolve.
 * See "Artifact transfer from the host" in docs/exec-plans/active/java-library-sharing.md.
 *
 * Deserialized by Gson, which ignores Kotlin's nullability: guests only use artifacts after
 * [Artifacts.sanitize].
 */
data class Artifact(
    /** Identity of the artifact, lower case hex; key of the guest cache. */
    val sha256: String,
    /** Lower case hex; used to look the artifact up in Gradle caches. */
    val sha1: String,
    val size: Long,
    val fileName: String,
    val coordinates: Coordinates?,
    /** Repository id, e.g. "central", from Maven's `_remote.repositories`. Never a URL. */
    val repositoryHint: String?,
)

data class Coordinates(
    val group: String,
    val artifact: String,
    val version: String,
    val classifier: String?,
    val extension: String,
)

data class ReadArtifactParams(val sha256: String, val offset: Long, val length: Int)

/** Result of `artifact/read`. Sent as binary data (see `binaryDataTypes`). */
class ArtifactChunk(val data: ByteArray, val totalSize: Long)

/** Maximum chunk size of `artifact/read`. See "Artifact transfer from the host" in the plan. */
const val ARTIFACT_CHUNK_SIZE = 256 * 1024
