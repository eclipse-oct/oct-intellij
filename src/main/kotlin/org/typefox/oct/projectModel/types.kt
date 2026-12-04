package org.typefox.oct.projectModel

/**
 * The resolved JVM project model a host sends to its guests (`jvm/getProjectModel`,
 * `jvm/projectModelChanged`). See docs/exec-plans/active/jvm-library-sharing.md.
 *
 * Contains no absolute host paths: roots are protocol paths ("<sharedFolder>/<relativePath>"), jars
 * are identified by checksum and file name.
 *
 * The types are deserialized by Gson, which ignores Kotlin's nullability: a field missing from the
 * JSON is `null` even if declared non-null. Guests therefore only use a model after
 * [JvmProjectModels.sanitize].
 */
data class JvmProjectModel(
    /** [JVM_PROJECT_MODEL_SCHEMA_VERSION]. Guests ignore models with an unknown version. */
    val schemaVersion: Int,
    val jdk: JdkInfo?,
    val modules: List<JvmModule>,
    /** Key: library id, referenced from [JvmDependency.library]. */
    val libraries: Map<String, JvmLibrary>,
)

const val JVM_PROJECT_MODEL_SCHEMA_VERSION = 1

data class JdkInfo(
    /** Feature version, e.g. "21". */
    val version: String,
    val vendor: String?,
)

data class JvmModule(
    val name: String,
    /** [com.intellij.pom.java.LanguageLevel] name, e.g. "JDK_21". */
    val languageLevel: String?,
    /** Protocol paths. */
    val contentRoots: List<String>,
    val sourceRoots: List<SourceRoot>,
    /** Protocol paths. */
    val excludedRoots: List<String>,
    val dependencies: List<JvmDependency>,
)

data class SourceRoot(
    /** Protocol path. */
    val path: String,
    /** One of [SourceRootKind]. */
    val kind: String,
    val generated: Boolean,
    val packagePrefix: String?,
)

object SourceRootKind {
    const val SOURCE = "source"
    const val TEST = "test"
    const val RESOURCE = "resource"
    const val TEST_RESOURCE = "testResource"
}

/** Exactly one of [module] and [library] is set. */
data class JvmDependency(
    val module: String?,
    /** Key into [JvmProjectModel.libraries]. */
    val library: String?,
    /** One of [DependencyScopes]. */
    val scope: String,
    val exported: Boolean,
)

object DependencyScopes {
    const val COMPILE = "compile"
    const val TEST = "test"
    const val RUNTIME = "runtime"
    const val PROVIDED = "provided"
}

data class JvmLibrary(
    val name: String,
    val classes: List<Artifact>,
    val sources: List<Artifact>,
)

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

/** Parameters of `jvm/getProjectModel`: the newest schema version the guest understands. */
data class GetProjectModelParams(val schemaVersion: Int)

data class ReadArtifactParams(val sha256: String, val offset: Long, val length: Int)

/** Result of `jvm/readArtifact`. Sent as binary data (see `binaryDataTypes`). */
class ArtifactChunk(val data: ByteArray, val totalSize: Long)

/** Maximum chunk size of `jvm/readArtifact`. See "Artifact transfer from the host" in the plan. */
const val ARTIFACT_CHUNK_SIZE = 256 * 1024
