package org.typefox.oct.javaProjectModel

import org.typefox.oct.artifacts.Artifact

/**
 * The resolved Java project model a host sends to its guests (`java/getProjectModel`,
 * `java/projectModelChanged`). See docs/exec-plans/active/java-library-sharing.md.
 *
 * Contains no absolute host paths: roots are protocol paths ("<sharedFolder>/<relativePath>"), jars
 * are identified by checksum and file name.
 *
 * The types are deserialized by Gson, which ignores Kotlin's nullability: a field missing from the
 * JSON is `null` even if declared non-null. Guests therefore only use a model after
 * [JavaProjectModels.sanitize].
 */
data class JavaProjectModel(
    /** [JAVA_PROJECT_MODEL_SCHEMA_VERSION]. Guests ignore models with an unknown version. */
    val schemaVersion: Int,
    val jdk: JdkInfo?,
    val modules: List<JavaModule>,
    /** Key: library id, referenced from [JavaDependency.library]. */
    val libraries: Map<String, JavaLibrary>,
)

const val JAVA_PROJECT_MODEL_SCHEMA_VERSION = 1

data class JdkInfo(
    /** Feature version, e.g. "21". */
    val version: String,
    val vendor: String?,
)

data class JavaModule(
    val name: String,
    /** [com.intellij.pom.java.LanguageLevel] name, e.g. "JDK_21". */
    val languageLevel: String?,
    /** Protocol paths. */
    val contentRoots: List<String>,
    val sourceRoots: List<SourceRoot>,
    /** Protocol paths. */
    val excludedRoots: List<String>,
    val dependencies: List<JavaDependency>,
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
data class JavaDependency(
    val module: String?,
    /** Key into [JavaProjectModel.libraries]. */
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

data class JavaLibrary(
    val name: String,
    val classes: List<Artifact>,
    val sources: List<Artifact>,
)

/** Parameters of `java/getProjectModel`: the newest schema version the guest understands. */
data class GetProjectModelParams(val schemaVersion: Int)
