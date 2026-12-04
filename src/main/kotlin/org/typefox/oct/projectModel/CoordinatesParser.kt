package org.typefox.oct.projectModel

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.zip.ZipFile

/**
 * Derives Maven coordinates of a jar on the host, in the order of the plan: library name, location
 * in a Maven repository or the Gradle cache, `pom.properties` inside the jar.
 */
object CoordinatesParser {

    /**
     * IntelliJ names imported libraries `Maven: g:a[:ext[:classifier]]:v` and `Gradle: g:a[:classifier]:v`
     * (older Gradle imports put an `@ext` after the version). Group, artifact and version are taken
     * from the name; classifier and extension from [fileName], since one library can contain several
     * jars (classes, sources). Returns `null` if [fileName] doesn't fit the name.
     */
    fun fromLibraryName(libraryName: String?, fileName: String): Coordinates? {
        if (libraryName == null) return null
        val spec = when {
            libraryName.startsWith("Maven: ") -> libraryName.removePrefix("Maven: ")
            libraryName.startsWith("Gradle: ") -> libraryName.removePrefix("Gradle: ")
            else -> return null
        }.trim().substringBefore('@')
        val parts = spec.split(':')
        if (parts.size !in 3..5 || parts.any { it.isEmpty() }) return null
        // The version is the last part, except in Gradle names with the classifier last.
        return listOf(parts.last(), parts[2]).distinct().firstNotNullOfOrNull { version ->
            fromFileName(parts[0], parts[1], version, fileName)
        }
    }

    /**
     * A jar in a Maven repository (`.../<g as path>/<a>/<v>/<a>-<v>[-classifier].<ext>`) or the
     * Gradle cache (`.../files-2.1/<g>/<a>/<v>/<sha1>/<file>`).
     */
    fun fromPath(path: Path): Coordinates? {
        val segments = path.toAbsolutePath().normalize().map { it.toString() }
        val fileName = segments.lastOrNull() ?: return null

        val filesIndex = segments.lastIndexOf("files-2.1")
        if (filesIndex >= 0 && segments.size == filesIndex + 6) {
            val group = segments[filesIndex + 1]
            val artifact = segments[filesIndex + 2]
            val version = segments[filesIndex + 3]
            return fromFileName(group, artifact, version, fileName)
        }

        // Maven layout: version dir, artifact dir, then group dirs up to the repository root.
        if (segments.size >= 5) {
            val version = segments[segments.size - 2]
            val artifact = segments[segments.size - 3]
            if (!fileName.startsWith("$artifact-")) return null
            val repositoryIndex = segments.lastIndexOf("repository")
            if (repositoryIndex < 0 || repositoryIndex >= segments.size - 4) return null
            val group = segments.subList(repositoryIndex + 1, segments.size - 3).joinToString(".")
            return fromFileName(group, artifact, version, fileName)
        }
        return null
    }

    /** `META-INF/maven/<g>/<a>/pom.properties`, only if the jar contains exactly one. */
    fun fromPomProperties(jar: Path): Coordinates? {
        return try {
            ZipFile(jar.toFile()).use { zip ->
                val entries = zip.entries().asSequence()
                    .filter { it.name.startsWith("META-INF/maven/") && it.name.endsWith("/pom.properties") }
                    .take(2).toList()
                if (entries.size != 1) return null
                val properties = Properties()
                zip.getInputStream(entries[0]).use { properties.load(it) }
                val group = properties.getProperty("groupId") ?: return null
                val artifact = properties.getProperty("artifactId") ?: return null
                val version = properties.getProperty("version") ?: return null
                fromFileName(group, artifact, version, jar.fileName.toString())
            }
        } catch (_: Exception) {
            null
        }
    }

    /** `_remote.repositories` next to a jar in a Maven repository: `<file>><repositoryId>=`. */
    fun repositoryHint(jar: Path): String? {
        val file = jar.resolveSibling("_remote.repositories")
        if (!Files.isRegularFile(file)) return null
        val fileName = jar.fileName.toString()
        return try {
            Files.readAllLines(file).asSequence()
                .filter { !it.startsWith("#") && it.startsWith("$fileName>") }
                .map { it.substringAfter('>').substringBefore('=') }
                .firstOrNull { it.isNotEmpty() && it.matches(SAFE_SEGMENT) }
        } catch (_: Exception) {
            null
        }
    }

    /** The file name Maven gives an artifact. */
    fun canonicalFileName(coordinates: Coordinates): String =
        "${coordinates.artifact}-${coordinates.version}" +
            (coordinates.classifier?.let { "-$it" } ?: "") + ".${coordinates.extension}"

    private fun fromFileName(group: String, artifact: String, version: String, fileName: String): Coordinates? {
        val extension = fileExtension(fileName)
        val baseName = fileName.removeSuffix(".$extension")
        val prefix = "$artifact-$version"
        val classifier = when {
            baseName == prefix -> null
            baseName.startsWith("$prefix-") -> baseName.removePrefix("$prefix-")
            // Unique snapshot versions: the file carries a timestamp instead of "-SNAPSHOT".
            version.endsWith("-SNAPSHOT") && baseName.startsWith("$artifact-${version.removeSuffix("-SNAPSHOT")}-") -> null
            else -> return null
        }
        return Coordinates(group, artifact, version, classifier, extension)
    }

    private fun fileExtension(fileName: String): String =
        fileName.substringAfterLast('.', "jar")

    /** Characters allowed in a coordinate or repository id. */
    val SAFE_SEGMENT = Regex("[A-Za-z0-9_.+\\-]+")
}
