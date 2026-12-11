package org.typefox.oct.javaProjectModel

import com.google.gson.Gson
import org.typefox.oct.artifacts.Artifact
import org.typefox.oct.artifacts.Artifacts
import java.security.MessageDigest

object JavaProjectModels {

    private val SOURCE_KINDS = setOf(SourceRootKind.SOURCE, SourceRootKind.TEST, SourceRootKind.RESOURCE, SourceRootKind.TEST_RESOURCE)
    private val SCOPES = setOf(DependencyScopes.COMPILE, DependencyScopes.TEST, DependencyScopes.RUNTIME, DependencyScopes.PROVIDED)

    /**
     * Guest: checks a model a host sent. Fills in fields Gson left `null`, and drops everything a
     * well-behaved host never sends, in particular anything that could escape a directory: protocol
     * paths become `oct://` paths, and artifacts are checked by [Artifacts.sanitize].
     * Returns `null` if the model has an unknown schema version.
     */
    fun sanitize(model: JavaProjectModel?): JavaProjectModel? {
        if (model == null || model.schemaVersion != JAVA_PROJECT_MODEL_SCHEMA_VERSION) return null

        val libraries = (n(model.libraries) ?: emptyMap()).mapNotNull { (id, library) ->
            if (n(id) == null || n(library) == null) return@mapNotNull null
            id to JavaLibrary(
                name = n(library.name) ?: id,
                classes = Artifacts.sanitize(library.classes),
                sources = Artifacts.sanitize(library.sources),
            )
        }.toMap()

        val modules = (n(model.modules) ?: emptyList()).filter { n(it) != null }
            .filter { !n(it.name).isNullOrBlank() }
            .distinctBy { it.name }
        val moduleNames = modules.map { it.name }.toSet()

        return JavaProjectModel(
            schemaVersion = model.schemaVersion,
            jdk = model.jdk?.takeIf { n(it.version)?.toIntOrNull() != null }?.let { JdkInfo(it.version, it.vendor) },
            modules = modules.map { module ->
                JavaModule(
                    name = module.name,
                    languageLevel = module.languageLevel,
                    contentRoots = (n(module.contentRoots) ?: emptyList()).filter { isSafeProtocolPath(it) },
                    sourceRoots = (n(module.sourceRoots) ?: emptyList()).filter { n(it) != null }
                        .filter { isSafeProtocolPath(it.path) && n(it.kind) in SOURCE_KINDS }
                        .map { SourceRoot(it.path, it.kind, it.generated, it.packagePrefix?.takeIf { prefix -> prefix.isNotBlank() }) },
                    excludedRoots = (n(module.excludedRoots) ?: emptyList()).filter { isSafeProtocolPath(it) },
                    dependencies = (n(module.dependencies) ?: emptyList()).filter { n(it) != null }.filter { dependency ->
                        (dependency.module != null) != (dependency.library != null) &&
                            (dependency.module == null || dependency.module in moduleNames) &&
                            (dependency.library == null || dependency.library in libraries) &&
                            n(dependency.scope) in SCOPES
                    },
                )
            },
            libraries = libraries,
        )
    }

    /**
     * Gson ignores Kotlin's nullability, so a declared non-null field can still be `null`. Reading it
     * through this function keeps the compiler from dropping the null check.
     */
    private fun <T> n(value: T): T? = value

    fun isSafeProtocolPath(path: String?): Boolean {
        if (path.isNullOrEmpty() || path.startsWith("/") || path.contains('\\')) return false
        return path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    /** Hash of the model's JSON. The host only broadcasts a model whose hash changed. */
    fun hash(model: JavaProjectModel): String {
        val json = Gson().toJson(model)
        return MessageDigest.getInstance("SHA-256").digest(json.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** All class artifacts of the model, once per SHA-256. */
    fun classArtifacts(model: JavaProjectModel): List<Artifact> =
        model.libraries.values.flatMap { it.classes }.distinctBy { it.sha256 }

    fun sourceArtifacts(model: JavaProjectModel): List<Artifact> =
        model.libraries.values.flatMap { it.sources }.distinctBy { it.sha256 }
}
