package org.typefox.oct.projectModel

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.util.io.HttpRequests
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

private val LOG = logger<ArtifactResolver>()

/** A place where the guest may already have an artifact. Returned files are checked by the resolver. */
interface ArtifactSource {
    fun find(artifact: Artifact): Path?
}

/**
 * Guest: finds the jars of a model, from the cheapest source that has them (see "Guest: applying the
 * model" in the plan): the guest cache, the local Maven repository and Gradle cache, public
 * repositories, and the host. Every file is checked against the SHA-256 of the model.
 */
class ArtifactResolver(
    /** `<cacheDir>/<sha256>/<fileName>`; files are only moved there after their checksum was checked. */
    private val cacheDir: Path,
    private val hashes: ArtifactHashes,
    private val localSources: List<ArtifactSource>,
    /** `null`: downloads from public repositories are turned off. */
    private val repositories: PublicRepositories?,
    /** `null`: the host doesn't serve artifacts (or there is no host to ask). */
    private val host: HostArtifactFetcher?,
) {

    class Result(
        /** Key: SHA-256. */
        val resolved: Map<String, Path>,
        /** Class artifacts that no source had. */
        val missing: List<Artifact>,
    )

    /**
     * Resolves [classes] from every source, and [sources] only from local ones (they are never
     * downloaded automatically). [confirmHostFetch] is asked with the number and total size of the
     * artifacts only the host has, if [hostFetchLimit] (bytes) is exceeded.
     */
    fun resolve(
        classes: List<Artifact>,
        sources: List<Artifact>,
        indicator: ProgressIndicator?,
        hostFetchLimit: Long,
        confirmHostFetch: (count: Int, bytes: Long) -> Boolean,
    ): Result {
        val resolved = LinkedHashMap<String, Path>()
        val hostOnly = mutableListOf<Artifact>()
        val total = classes.size + sources.size
        var done = 0

        fun progress(artifact: Artifact) {
            indicator?.checkCanceled()
            indicator?.text = "Fetching libraries (${++done}/$total)"
            indicator?.text2 = artifact.fileName
            if (total > 0) indicator?.fraction = done.toDouble() / total
        }

        for (artifact in classes) {
            progress(artifact)
            val path = findLocally(artifact) ?: download(artifact, indicator)
            if (path != null) resolved[artifact.sha256] = path else hostOnly.add(artifact)
        }
        for (artifact in sources) {
            progress(artifact)
            findLocally(artifact)?.let { resolved[artifact.sha256] = it }
        }

        val missing = mutableListOf<Artifact>()
        if (hostOnly.isNotEmpty() && host != null) {
            val bytes = hostOnly.sumOf { it.size }
            if (bytes <= hostFetchLimit || confirmHostFetch(hostOnly.size, bytes)) {
                hostOnly.forEachIndexed { index, artifact ->
                    indicator?.checkCanceled()
                    indicator?.text = "Fetching libraries from the host (${index + 1}/${hostOnly.size})"
                    indicator?.text2 = artifact.fileName
                    val path = try {
                        fetchFromHost(artifact, indicator)
                    } catch (e: Exception) {
                        if (e is com.intellij.openapi.progress.ProcessCanceledException) throw e
                        LOG.warn("Could not fetch ${artifact.fileName} from the host: ${e.message}")
                        null
                    }
                    if (path != null) resolved[artifact.sha256] = path else missing.add(artifact)
                }
            } else {
                missing.addAll(hostOnly)
            }
        } else {
            missing.addAll(hostOnly)
        }
        return Result(resolved, missing)
    }

    private fun cachePath(artifact: Artifact): Path = cacheDir.resolve(artifact.sha256).resolve(artifact.fileName)

    private fun findLocally(artifact: Artifact): Path? {
        val cached = cachePath(artifact)
        // Only checked files are moved into the guest cache, so the size check is enough.
        if (Files.isRegularFile(cached) && Files.size(cached) == artifact.size) return cached
        for (source in localSources) {
            val candidate = try { source.find(artifact) } catch (_: Exception) { null } ?: continue
            if (hashes.matches(candidate, artifact.sha256, artifact.size)) return candidate
        }
        return null
    }

    private fun download(artifact: Artifact, indicator: ProgressIndicator?): Path? {
        val repositories = repositories ?: return null
        val coordinates = artifact.coordinates ?: return null
        for (url in repositories.urls(coordinates, artifact.repositoryHint)) {
            indicator?.checkCanceled()
            Files.createDirectories(cacheDir)
            // In the cache directory, so that moving it into the cache is atomic.
            val temp = Files.createTempFile(cacheDir, "download", ".tmp")
            try {
                if (!repositories.download(url, temp, artifact.size)) continue
                if (hashes.matches(temp, artifact.sha256, artifact.size)) {
                    return moveIntoCache(temp, artifact)
                }
                LOG.warn("Checksum of $url doesn't match the host's ${artifact.fileName}")
            } catch (e: IOException) {
                LOG.info("Could not download $url: ${e.message}")
            } finally {
                Files.deleteIfExists(temp)
            }
        }
        return null
    }

    private fun fetchFromHost(artifact: Artifact, indicator: ProgressIndicator?): Path? {
        val host = host ?: return null
        Files.createDirectories(cacheDir)
        val part = cacheDir.resolve("${artifact.sha256}.part")
        host.fetch(artifact, part, indicator)
        if (!hashes.matches(part, artifact.sha256, artifact.size)) {
            Files.deleteIfExists(part)
            LOG.warn("Checksum of ${artifact.fileName} from the host doesn't match the model")
            return null
        }
        return moveIntoCache(part, artifact)
    }

    private fun moveIntoCache(file: Path, artifact: Artifact): Path {
        val target = cachePath(artifact)
        Files.createDirectories(target.parent)
        try {
            Files.move(file, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: IOException) {
            Files.move(file, target, StandardCopyOption.REPLACE_EXISTING)
        }
        return target
    }

    companion object {
        fun defaultCacheDir(): Path = Paths.get(PathManager.getSystemPath(), "oct", "artifacts")
    }
}

/** `~/.m2/repository`, or `localRepository` from `~/.m2/settings.xml`. */
class MavenLocalRepositorySource(private val repository: Path) : ArtifactSource {

    override fun find(artifact: Artifact): Path? {
        val coordinates = artifact.coordinates ?: return null
        val dir = repository.resolve(coordinates.group.replace('.', '/'))
            .resolve(coordinates.artifact).resolve(coordinates.version)
        return listOf(artifact.fileName, CoordinatesParser.canonicalFileName(coordinates)).distinct()
            .map { dir.resolve(it) }
            .firstOrNull { Files.isRegularFile(it) && Files.size(it) == artifact.size }
    }

    companion object {
        fun default(): MavenLocalRepositorySource {
            val home = Paths.get(System.getProperty("user.home"))
            val configured = readLocalRepository(home.resolve(".m2").resolve("settings.xml"), home)
            return MavenLocalRepositorySource(configured ?: home.resolve(".m2").resolve("repository"))
        }

        fun readLocalRepository(settings: Path, home: Path): Path? {
            if (!Files.isRegularFile(settings)) return null
            return try {
                val factory = DocumentBuilderFactory.newInstance()
                factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                val document = Files.newInputStream(settings).use { factory.newDocumentBuilder().parse(it) }
                val value = document.getElementsByTagName("localRepository").item(0)?.textContent?.trim()
                    ?.replace("\${user.home}", home.toString())
                    ?.takeIf { it.isNotEmpty() && !it.contains("\${") }
                value?.let { Paths.get(it) }
            } catch (e: Exception) {
                LOG.info("Could not read $settings: ${e.message}")
                null
            }
        }
    }
}

/** `$GRADLE_USER_HOME/caches/modules-2/files-2.1/<g>/<a>/<v>/<sha1>/<file>`. */
class GradleCacheSource(private val filesDir: Path) : ArtifactSource {

    override fun find(artifact: Artifact): Path? {
        val coordinates = artifact.coordinates ?: return null
        val versionDir = filesDir.resolve(coordinates.group).resolve(coordinates.artifact).resolve(coordinates.version)
        if (!Files.isDirectory(versionDir)) return null
        // Gradle names the directory after the SHA-1, without leading zeros.
        val preferred = listOf(artifact.sha1, artifact.sha1.trimStart('0'))
        val dirs = Files.list(versionDir).use { stream -> stream.filter { Files.isDirectory(it) }.toList() }
            .sortedBy { if (it.fileName.toString() in preferred) 0 else 1 }
        val names = listOf(artifact.fileName, CoordinatesParser.canonicalFileName(coordinates)).distinct()
        return dirs.asSequence().flatMap { dir -> names.asSequence().map { dir.resolve(it) } }
            .firstOrNull { Files.isRegularFile(it) && Files.size(it) == artifact.size }
    }

    companion object {
        fun default(): GradleCacheSource {
            val gradleHome = System.getenv("GRADLE_USER_HOME")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
                ?: Paths.get(System.getProperty("user.home"), ".gradle")
            return GradleCacheSource(gradleHome.resolve("caches").resolve("modules-2").resolve("files-2.1"))
        }
    }
}

/**
 * The built-in public repositories. The guest never contacts a repository URL that a host sent:
 * [Artifact.repositoryHint] only reorders this list.
 */
class PublicRepositories(
    private val repositories: List<Repository> = DEFAULT,
    /** Downloads [url] to [target]; `false` if the repository doesn't have it. */
    private val downloader: (url: String, target: Path, maxSize: Long) -> Boolean = ::httpDownload,
) {
    class Repository(val id: String, val baseUrl: String, val hintIds: Set<String>)

    fun urls(coordinates: Coordinates, hint: String?): List<String> {
        // Snapshots are not in release repositories.
        if (coordinates.version.endsWith("-SNAPSHOT")) return emptyList()
        val ordered = repositories.sortedBy { if (hint != null && hint in it.hintIds) 0 else 1 }
        val path = "${coordinates.group.replace('.', '/')}/${coordinates.artifact}/${coordinates.version}/" +
            CoordinatesParser.canonicalFileName(coordinates)
        return ordered.map { it.baseUrl + path }
    }

    fun download(url: String, target: Path, maxSize: Long): Boolean = downloader(url, target, maxSize)

    companion object {
        val DEFAULT = listOf(
            Repository("central", "https://repo.maven.apache.org/maven2/", setOf("central", "maven-central", "mavenCentral", "MavenRepo")),
            Repository("google", "https://dl.google.com/dl/android/maven2/", setOf("google", "Google")),
            Repository("gradlePluginPortal", "https://plugins.gradle.org/m2/", setOf("gradlePluginPortal", "Gradle Central Plugin Repository")),
        )

        /** Uses the IDE's proxy settings. Stops after [maxSize] bytes, since the file can't match then. */
        fun httpDownload(url: String, target: Path, maxSize: Long): Boolean {
            return try {
                HttpRequests.request(url)
                    .productNameAsUserAgent()
                    .connectTimeout(10_000)
                    .readTimeout(30_000)
                    .connect { request ->
                        request.inputStream.use { input ->
                            Files.newOutputStream(target, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                var written = 0L
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    written += read
                                    if (written > maxSize) throw IOException("$url is larger than expected")
                                    output.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                true
            } catch (e: HttpRequests.HttpStatusException) {
                if (e.statusCode != HttpURLConnection.HTTP_NOT_FOUND) LOG.info("Could not download $url: ${e.message}")
                false
            }
        }
    }
}

/**
 * Fetches an artifact from the host with `jvm/readArtifact`, in chunks of [ARTIFACT_CHUNK_SIZE] with
 * at most [MAX_IN_FLIGHT] requests in flight. Chunks are appended in order to a `.part` file, so an
 * interrupted transfer continues from its length.
 */
class HostArtifactFetcher(
    private val readChunk: (ReadArtifactParams) -> CompletableFuture<ArtifactChunk>,
    private val chunkTimeoutSeconds: Long = 60,
) {

    fun fetch(artifact: Artifact, part: Path, indicator: ProgressIndicator?) {
        var written = if (Files.isRegularFile(part)) Files.size(part) else 0L
        if (written > artifact.size) {
            Files.delete(part)
            written = 0
        }
        val inFlight = ArrayDeque<Pair<Int, CompletableFuture<ArtifactChunk>>>()
        var nextOffset = written
        Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.APPEND).use { output ->
            try {
                while (written < artifact.size) {
                    while (inFlight.size < MAX_IN_FLIGHT && nextOffset < artifact.size) {
                        val length = minOf(ARTIFACT_CHUNK_SIZE.toLong(), artifact.size - nextOffset).toInt()
                        inFlight.addLast(length to readChunk(ReadArtifactParams(artifact.sha256, nextOffset, length)))
                        nextOffset += length
                    }
                    indicator?.checkCanceled()
                    val (length, future) = inFlight.removeFirst()
                    val chunk = future.get(chunkTimeoutSeconds, TimeUnit.SECONDS)
                    if (chunk.totalSize != artifact.size || chunk.data.size != length) {
                        throw IOException("The host sent an unexpected chunk of ${artifact.fileName}")
                    }
                    output.write(chunk.data)
                    written += length
                    if (artifact.size > 0) indicator?.fraction = written.toDouble() / artifact.size
                }
            } finally {
                inFlight.forEach { it.second.cancel(true) }
            }
        }
    }

    companion object {
        const val MAX_IN_FLIGHT = 2
    }
}
