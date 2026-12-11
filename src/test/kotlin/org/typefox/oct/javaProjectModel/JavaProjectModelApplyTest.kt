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
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.java.LanguageLevel
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.VfsTestUtil
import org.jetbrains.jps.model.java.JavaResourceRootType
import org.jetbrains.jps.model.java.JavaSourceRootType
import org.typefox.oct.artifacts.Artifact
import org.typefox.oct.artifacts.ArtifactHashes
import org.typefox.oct.fileSystem.SharedRootsPathMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Guest side: rebuilding modules from a model. Heavy, since light tests can't add modules. */
class JavaProjectModelApplyTest : HeavyPlatformTestCase() {

    private lateinit var jarDir: Path
    private lateinit var jar: Path
    private lateinit var shared: VirtualFile
    private var fallback: Module? = null
    private val disposables = mutableListOf<AppliedProjectModel>()
    private val missingJdks = mutableListOf<JdkInfo>()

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
        shared = tempDir.createVirtualDir()
    }

    override fun tearDown() {
        try {
            disposables.forEach { it.dispose() }
            fallback?.takeIf { !it.isDisposed }?.let { module ->
                WriteAction.run<Throwable> { ModuleManager.getInstance(project).disposeModule(module) }
            }
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            jarDir.toFile().deleteRecursively()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun createFallback(name: String = "workspace"): Module {
        val module = WriteAction.computeAndWait<Module, Throwable> {
            ModuleManager.getInstance(project).newNonPersistentModule(name, ModuleType.EMPTY.id)
        }
        ModuleRootModificationUtil.updateModel(module) { it.addContentEntry(shared) }
        fallback = module
        return module
    }

    private fun artifact(): Artifact {
        val hashes = ArtifactHashes.computeHashes(jar)
        return Artifact(hashes.sha256, hashes.sha1, hashes.size, "lib-1.0.jar", null, null)
    }

    private fun model(modules: List<JavaModule>) = JavaProjectModel(
        JAVA_PROJECT_MODEL_SCHEMA_VERSION, JdkInfo("999", null), modules,
        mapOf("lib" to JavaLibrary("Maven: org.example:lib:1.0", listOf(artifact()), emptyList())),
    )

    private fun context(fallback: Module) = GuestModelContext(
        SharedRootsPathMapper(mapOf("root" to shared)), listOf("root"), fallback,
        mapOf(artifact().sha256 to jar), { missingJdks.add(it) },
    )

    private val appModule = JavaModule("app", "JDK_17",
        contentRoots = listOf("root/app"),
        sourceRoots = listOf(
            SourceRoot("root/app/src/main/java", SourceRootKind.SOURCE, false, "org.example"),
            SourceRoot("root/app/src/test/java", SourceRootKind.TEST, false, null),
            SourceRoot("root/app/src/main/resources", SourceRootKind.RESOURCE, false, null),
        ),
        excludedRoots = listOf("root/app/target"),
        dependencies = listOf(
            JavaDependency(null, "lib", DependencyScopes.COMPILE, false),
            JavaDependency("core", null, DependencyScopes.TEST, true),
        ))

    private val coreModule = JavaModule("core", null, listOf("root/core"), emptyList(), emptyList(), emptyList())

    private fun createDirs() {
        listOf("app/src/main/java", "app/src/test/java", "app/src/main/resources", "app/target", "core")
            .forEach { VfsTestUtil.createDir(shared, it) }
    }

    private fun apply(model: JavaProjectModel, fallback: Module): AppliedProjectModel =
        JavaProjectModelSupport().apply(project, model, context(fallback)).also { disposables.add(it) }

    fun testApplyBuildsModulesRootsLibrariesAndScopes() {
        createDirs()
        val fallback = createFallback()
        apply(model(listOf(appModule, coreModule)), fallback)

        val app = ModuleManager.getInstance(project).findModuleByName("app")!!
        assertEquals(JavaModuleType.getModuleType().id, app.moduleTypeName)
        val rootManager = ModuleRootManager.getInstance(app)
        val entry = rootManager.contentEntries.single()
        assertEquals(shared.findFileByRelativePath("app"), entry.file)
        assertEquals("org.example", entry.sourceFolders.single { it.rootType == JavaSourceRootType.SOURCE }.packagePrefix)
        assertEquals(1, entry.sourceFolders.count { it.rootType == JavaSourceRootType.TEST_SOURCE })
        assertEquals(1, entry.sourceFolders.count { it.rootType == JavaResourceRootType.RESOURCE })
        assertEquals(listOf("target"), entry.excludeFolderFiles.map { it.name })

        val libraryEntry = rootManager.orderEntries.filterIsInstance<LibraryOrderEntry>().single()
        assertEquals(DependencyScope.COMPILE, libraryEntry.scope)
        assertEquals(listOf("jar://${FileUtil.toSystemIndependentName(jar.toString())}!/"), libraryEntry.library!!.getUrls(OrderRootType.CLASSES).toList())
        val moduleEntry = rootManager.orderEntries.filterIsInstance<ModuleOrderEntry>().single()
        assertEquals("core", moduleEntry.moduleName)
        assertEquals(DependencyScope.TEST, moduleEntry.scope)
        assertTrue(moduleEntry.isExported)
        assertEquals(LanguageLevel.JDK_17, rootManager.getModuleExtension(LanguageLevelModuleExtensionImpl::class.java).languageLevel)

        // The shared folder isn't a module root, so it stays in the fallback module.
        assertEquals(listOf(shared), ModuleRootManager.getInstance(fallback).contentRoots.toList())
        assertEquals(listOf("999"), missingJdks.map { it.version })
    }

    fun testUpdateChangesModulesInPlace() {
        createDirs()
        val fallback = createFallback()
        val applied = apply(model(listOf(appModule, coreModule)), fallback)
        val app = ModuleManager.getInstance(project).findModuleByName("app")!!

        applied.update(model(listOf(appModule.copy(dependencies = emptyList()))), context(fallback))

        assertSame(app, ModuleManager.getInstance(project).findModuleByName("app"))
        assertNull(ModuleManager.getInstance(project).findModuleByName("core"))
        assertTrue(ModuleRootManager.getInstance(app).orderEntries.none { it is LibraryOrderEntry || it is ModuleOrderEntry })
    }

    fun testModuleCoveringAllSharedFoldersReplacesFallback() {
        val fallback = createFallback("app")
        val rootModule = appModule.copy(contentRoots = listOf("root"), sourceRoots = emptyList(), excludedRoots = emptyList(),
            dependencies = emptyList())
        val applied = apply(model(listOf(rootModule)), fallback)

        // The fallback module is empty and removed, so the host's module keeps its name.
        assertTrue(fallback.isDisposed)
        val app = ModuleManager.getInstance(project).findModuleByName("app")!!
        assertEquals(listOf(shared), ModuleRootManager.getInstance(app).contentRoots.toList())

        // A model that no longer covers the shared folder brings the fallback module back.
        VfsTestUtil.createDir(shared, "core")
        applied.update(model(listOf(coreModule)), context(fallback))
        val newFallback = ModuleManager.getInstance(project).findModuleByName("app")!!
        assertEquals(ModuleType.EMPTY.id, newFallback.moduleTypeName)
        assertEquals(listOf(shared), ModuleRootManager.getInstance(newFallback).contentRoots.toList())
    }

    fun testNameCollisionWithOtherModuleGetsSuffixOnGuest() {
        createDirs()
        val fallback = createFallback()
        apply(model(listOf(coreModule.copy(name = module.name))), fallback)
        val renamed = ModuleManager.getInstance(project).findModuleByName("${module.name} (2)")!!
        assertEquals(JavaModuleType.getModuleType().id, renamed.moduleTypeName)
    }

    fun testDisposeRemovesModules() {
        createDirs()
        val applied = apply(model(listOf(coreModule)), createFallback())
        assertNotNull(ModuleManager.getInstance(project).findModuleByName("core"))
        applied.dispose()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertNull(ModuleManager.getInstance(project).findModuleByName("core"))
    }
}
