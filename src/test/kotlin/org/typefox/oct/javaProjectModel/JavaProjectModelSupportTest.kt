package org.typefox.oct.javaProjectModel

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.module.JavaModuleType
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.module.ModuleType
import com.intellij.openapi.roots.DependencyScope
import com.intellij.openapi.roots.LanguageLevelModuleExtensionImpl
import com.intellij.openapi.roots.LibraryOrderEntry
import com.intellij.openapi.roots.ModuleOrderEntry
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.OrderRootType
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.java.LanguageLevel
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import org.jetbrains.jps.model.java.JavaResourceRootType
import org.jetbrains.jps.model.java.JavaSourceRootType
import org.typefox.oct.SessionExtension
import org.typefox.oct.artifacts.ArtifactHashes
import org.typefox.oct.artifacts.Coordinates
import org.typefox.oct.artifacts.LocalArtifactDescriber
import org.typefox.oct.fileSystem.SharedRootsPathMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Host side: collecting the model. Guest side: [JavaProjectModelApplyTest]. */
class JavaProjectModelSupportTest : LightJavaCodeInsightFixtureTestCase() {

    private lateinit var jarDir: Path
    private lateinit var jar: Path

    override fun setUp() {
        super.setUp()
        jarDir = Files.createTempDirectory("oct-jars")
        jar = jarDir.resolve("lib-1.0.jar")
        ZipOutputStream(Files.newOutputStream(jar)).use { zip ->
            zip.putNextEntry(ZipEntry("org/example/Lib.class"))
            zip.write(byteArrayOf(0xCA.toByte(), 0xFE.toByte()))
            zip.closeEntry()
        }
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(jar)
    }

    override fun tearDown() {
        try {
            jarDir.toFile().deleteRecursively()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testRegisteredThroughOptionalDescriptor() {
        assertTrue(SessionExtension.all().any { it is JavaProjectModelExtension })
        assertNotNull(JavaProjectModelSettings.getInstance())
    }

    fun testCollectDescribesModuleAndLibraryWithoutHostPaths() {
        val src = myFixture.tempDirFixture.findOrCreateDir("shared/src")
        val root = src.parent
        PsiTestUtil.addLibrary(module, "Maven: org.example:lib:1.0", jarDir.toString(), "lib-1.0.jar")
        val library = ModuleRootManager.getInstance(module).orderEntries.filterIsInstance<LibraryOrderEntry>()
            .first { it.libraryName == "Maven: org.example:lib:1.0" }.library!!
        try {
            val collected = JavaProjectModelSupport().collect(project, SharedRootsPathMapper(mapOf("root" to root.parent)),
                LocalArtifactDescriber(ArtifactHashes()), null)!!
            val model = collected.model
            val module = model.modules.single { it.name == module.name }
            assertTrue(module.contentRoots.all { it.startsWith("root") })
            val dependency = module.dependencies.single { model.libraries[it.library]?.name == "Maven: org.example:lib:1.0" }
            assertEquals(DependencyScopes.COMPILE, dependency.scope)
            val artifact = model.libraries.getValue(dependency.library!!).classes.single()
            assertEquals(Coordinates("org.example", "lib", "1.0", null, "jar"), artifact.coordinates)
            assertEquals(ArtifactHashes.computeHashes(jar).sha256, artifact.sha256)
            assertEquals(jar, collected.artifactFiles[artifact.sha256])
            assertFalse("no absolute host paths", com.google.gson.Gson().toJson(model).contains(jarDir.toString()))
        } finally {
            PsiTestUtil.removeLibrary(module, library)
        }
    }
}
