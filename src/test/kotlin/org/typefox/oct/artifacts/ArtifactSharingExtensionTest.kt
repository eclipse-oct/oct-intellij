package org.typefox.oct.artifacts

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.typefox.oct.SessionExtension
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

class ArtifactSharingExtensionTest : BasePlatformTestCase() {

    private lateinit var file: Path
    private val bytes = Random(42).nextBytes(ARTIFACT_CHUNK_SIZE + 1000)

    override fun setUp() {
        super.setUp()
        file = Files.createTempFile("oct-artifact", ".jar")
        Files.write(file, bytes)
    }

    override fun tearDown() {
        try {
            Files.deleteIfExists(file)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testRegisteredInTheCorePlugin() {
        assertTrue(SessionExtension.all().any { it is ArtifactSharingExtension })
        assertNotNull(ArtifactSettings.getInstance())
        assertEquals(ServeLibrariesMode.ASK, ArtifactSettings.State().serveLibrariesMode())
    }

    fun testReadChunkIsLimitedToChunkSizeAndFileEnd() {
        val first = ArtifactSession.readChunk(file, ReadArtifactParams("x", 0, Int.MAX_VALUE))
        assertEquals(ARTIFACT_CHUNK_SIZE, first.data.size)
        assertEquals(bytes.size.toLong(), first.totalSize)
        assertTrue(first.data.contentEquals(bytes.copyOfRange(0, ARTIFACT_CHUNK_SIZE)))

        val last = ArtifactSession.readChunk(file, ReadArtifactParams("x", ARTIFACT_CHUNK_SIZE.toLong(), ARTIFACT_CHUNK_SIZE))
        assertTrue(last.data.contentEquals(bytes.copyOfRange(ARTIFACT_CHUNK_SIZE, bytes.size)))

        assertEquals(0, ArtifactSession.readChunk(file, ReadArtifactParams("x", bytes.size.toLong(), 10)).data.size)
    }

    fun testReadChunkRejectsOffsetsOutsideTheFile() {
        assertThrows(IllegalArgumentException::class.java) {
            ArtifactSession.readChunk(file, ReadArtifactParams("x", -1, 10))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ArtifactSession.readChunk(file, ReadArtifactParams("x", bytes.size + 1L, 10))
        }
    }
}
