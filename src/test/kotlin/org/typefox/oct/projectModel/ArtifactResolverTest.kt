package org.typefox.oct.projectModel

import junit.framework.TestCase
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.random.Random

class ArtifactResolverTest : TestCase() {

    private lateinit var dir: Path
    private lateinit var cacheDir: Path
    private lateinit var m2: Path
    private val hashes = ArtifactHashes()

    override fun setUp() {
        super.setUp()
        dir = Files.createTempDirectory("oct-resolver-test")
        cacheDir = dir.resolve("cache")
        m2 = dir.resolve("m2")
    }

    override fun tearDown() {
        dir.toFile().deleteRecursively()
        super.tearDown()
    }

    private fun artifactFor(bytes: ByteArray, coordinates: Coordinates? = Coordinates("org.example", "lib", "1.0", null, "jar")): Artifact {
        val file = Files.createTempFile(dir, "content", ".jar")
        Files.write(file, bytes)
        val fileHashes = ArtifactHashes.computeHashes(file)
        Files.delete(file)
        return Artifact(fileHashes.sha256, fileHashes.sha1, bytes.size.toLong(),
            coordinates?.let { CoordinatesParser.canonicalFileName(it) } ?: "lib.jar", coordinates, null)
    }

    private fun resolver(
        repositories: PublicRepositories? = null,
        host: HostArtifactFetcher? = null,
    ) = ArtifactResolver(cacheDir, hashes, listOf(MavenLocalRepositorySource(m2)), repositories, host)

    private fun resolve(resolver: ArtifactResolver, artifact: Artifact, limit: Long = Long.MAX_VALUE,
                        confirm: (Int, Long) -> Boolean = { _, _ -> true }) =
        resolver.resolve(listOf(artifact), emptyList(), null, limit, confirm)

    fun testFindsMatchingJarInLocalMavenRepository() {
        val bytes = Random.nextBytes(1000)
        val artifact = artifactFor(bytes)
        val local = m2.resolve("org/example/lib/1.0/lib-1.0.jar")
        Files.createDirectories(local.parent)
        Files.write(local, bytes)

        val result = resolve(resolver(), artifact)
        assertEquals("referenced where it is, not copied", local, result.resolved[artifact.sha256])
        assertTrue(result.missing.isEmpty())
    }

    fun testRejectsLocalJarWithOtherContent() {
        val artifact = artifactFor(Random.nextBytes(1000))
        val local = m2.resolve("org/example/lib/1.0/lib-1.0.jar")
        Files.createDirectories(local.parent)
        Files.write(local, Random.nextBytes(1000))

        val result = resolve(resolver(), artifact)
        assertTrue(result.resolved.isEmpty())
        assertEquals(listOf(artifact), result.missing)
    }

    fun testDownloadsFromPublicRepositoryAndChecksHash() {
        val bytes = Random.nextBytes(5000)
        val artifact = artifactFor(bytes)
        val requested = mutableListOf<String>()
        val repositories = PublicRepositories(PublicRepositories.DEFAULT) { url, target, _ ->
            requested.add(url)
            if (url.startsWith("https://dl.google.com/")) {
                Files.write(target, bytes)
                true
            } else {
                false
            }
        }

        val result = resolve(resolver(repositories), artifact)
        val path = result.resolved.getValue(artifact.sha256)
        assertEquals(cacheDir.resolve(artifact.sha256).resolve(artifact.fileName), path)
        assertTrue(bytes.contentEquals(Files.readAllBytes(path)))
        assertEquals("https://repo.maven.apache.org/maven2/org/example/lib/1.0/lib-1.0.jar", requested.first())

        // Found in the guest cache the next time.
        requested.clear()
        assertEquals(path, resolve(resolver(repositories), artifact).resolved[artifact.sha256])
        assertTrue(requested.isEmpty())
    }

    fun testRepositoryHintOrdersRepositories() {
        val repositories = PublicRepositories()
        val urls = repositories.urls(Coordinates("g", "a", "1", null, "aar"), "google")
        assertTrue(urls.first().startsWith("https://dl.google.com/"))
        assertEquals(3, urls.size)
        assertTrue(repositories.urls(Coordinates("g", "a", "1-SNAPSHOT", null, "jar"), null).isEmpty())
    }

    fun testDownloadWithWrongContentIsRejected() {
        val artifact = artifactFor(Random.nextBytes(100))
        val repositories = PublicRepositories(PublicRepositories.DEFAULT) { _, target, _ ->
            Files.write(target, Random.nextBytes(100))
            true
        }
        val result = resolve(resolver(repositories), artifact)
        assertEquals(listOf(artifact), result.missing)
        assertFalse(Files.exists(cacheDir.resolve(artifact.sha256)))
    }

    /** A host that serves [bytes] and records the requests. */
    private class FakeHost(val bytes: ByteArray, val sha256: String) {
        val offsets = mutableListOf<Long>()
        var maxInFlight = 0
        private val pending = mutableListOf<CompletableFuture<ArtifactChunk>>()

        fun read(params: ReadArtifactParams): CompletableFuture<ArtifactChunk> {
            assertEquals(sha256, params.sha256)
            offsets.add(params.offset)
            val end = minOf(bytes.size.toLong(), params.offset + params.length).toInt()
            val future = CompletableFuture<ArtifactChunk>()
            pending.add(future)
            maxInFlight = maxOf(maxInFlight, pending.count { !it.isDone })
            // Answer asynchronously, so that requests overlap.
            CompletableFuture.runAsync {
                Thread.sleep(5)
                future.complete(ArtifactChunk(bytes.copyOfRange(params.offset.toInt(), end), bytes.size.toLong()))
            }
            return future
        }
    }

    fun testFetchesFromHostInChunksWithAtMostTwoInFlight() {
        val bytes = Random.nextBytes(ARTIFACT_CHUNK_SIZE * 3 + 17)
        val artifact = artifactFor(bytes, coordinates = null)
        val host = FakeHost(bytes, artifact.sha256)

        val result = resolve(resolver(host = HostArtifactFetcher(host::read)), artifact)
        assertTrue(bytes.contentEquals(Files.readAllBytes(result.resolved.getValue(artifact.sha256))))
        assertEquals(listOf(0L, 1L, 2L, 3L).map { it * ARTIFACT_CHUNK_SIZE }, host.offsets)
        assertTrue("at most two requests in flight, was ${host.maxInFlight}", host.maxInFlight <= HostArtifactFetcher.MAX_IN_FLIGHT)
        assertFalse(Files.exists(cacheDir.resolve("${artifact.sha256}.part")))
    }

    fun testHostTransferContinuesFromPartFile() {
        val bytes = Random.nextBytes(ARTIFACT_CHUNK_SIZE * 2 + 5)
        val artifact = artifactFor(bytes, coordinates = null)
        Files.createDirectories(cacheDir)
        Files.write(cacheDir.resolve("${artifact.sha256}.part"), bytes.copyOfRange(0, ARTIFACT_CHUNK_SIZE))
        val host = FakeHost(bytes, artifact.sha256)

        val result = resolve(resolver(host = HostArtifactFetcher(host::read)), artifact)
        assertTrue(bytes.contentEquals(Files.readAllBytes(result.resolved.getValue(artifact.sha256))))
        assertEquals(listOf(1L, 2L).map { it * ARTIFACT_CHUNK_SIZE }, host.offsets)
    }

    fun testAsksBeforeFetchingMoreThanTheLimitFromTheHost() {
        val bytes = Random.nextBytes(1000)
        val artifact = artifactFor(bytes, coordinates = null)
        val host = FakeHost(bytes, artifact.sha256)
        var asked: Pair<Int, Long>? = null

        val result = resolve(resolver(host = HostArtifactFetcher(host::read)), artifact, limit = 500) { count, size ->
            asked = count to size
            false
        }
        assertEquals(1 to 1000L, asked)
        assertTrue(host.offsets.isEmpty())
        assertEquals(listOf(artifact), result.missing)
    }

    fun testHostContentWithWrongHashIsRejected() {
        val artifact = artifactFor(Random.nextBytes(1000), coordinates = null)
        val host = FakeHost(Random.nextBytes(1000), artifact.sha256)
        val result = resolve(resolver(host = HostArtifactFetcher(host::read)), artifact)
        assertEquals(listOf(artifact), result.missing)
        assertFalse(Files.exists(cacheDir.resolve(artifact.sha256)))
    }

    fun testFailingHostLeavesArtifactMissing() {
        val artifact = artifactFor(Random.nextBytes(1000), coordinates = null)
        val result = resolve(resolver(host = HostArtifactFetcher({ CompletableFuture.failedFuture(IllegalStateException("denied")) })), artifact)
        assertEquals(listOf(artifact), result.missing)
    }

    fun testGradleCacheSource() {
        val bytes = Random.nextBytes(300)
        val artifact = artifactFor(bytes)
        val files = dir.resolve("files-2.1")
        val jar = files.resolve("org.example/lib/1.0/${artifact.sha1.trimStart('0')}/lib-1.0.jar")
        Files.createDirectories(jar.parent)
        Files.write(jar, bytes)
        assertEquals(jar, GradleCacheSource(files).find(artifact))
    }

    fun testMavenSettingsLocalRepository() {
        val settings = dir.resolve("settings.xml")
        Files.writeString(settings, "<settings><localRepository>\${user.home}/custom-repo</localRepository></settings>")
        assertEquals(dir.resolve("home/custom-repo"), MavenLocalRepositorySource.readLocalRepository(settings, dir.resolve("home")))
    }
}
