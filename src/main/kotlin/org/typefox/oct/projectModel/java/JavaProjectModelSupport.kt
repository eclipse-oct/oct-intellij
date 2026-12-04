package org.typefox.oct.projectModel.java

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.module.JavaModuleType
import com.intellij.openapi.module.LanguageLevelUtil
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.module.ModuleType
import com.intellij.openapi.module.EmptyModuleType
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.JavaSdk
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.roots.*
import com.intellij.openapi.roots.ex.ProjectRootManagerEx
import com.intellij.openapi.roots.libraries.Library
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.JarFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.platform.backend.workspace.WorkspaceModelChangeListener
import com.intellij.platform.backend.workspace.WorkspaceModelTopics
import com.intellij.platform.workspace.storage.VersionedStorageChange
import com.intellij.pom.java.LanguageLevel
import org.jetbrains.jps.model.java.JavaResourceRootType
import org.jetbrains.jps.model.java.JavaSourceRootProperties
import org.jetbrains.jps.model.java.JavaSourceRootType
import org.jetbrains.jps.model.java.JdkVersionDetector
import org.jetbrains.jps.model.java.JpsJavaExtensionService
import org.typefox.oct.fileSystem.SessionPathMapper
import org.typefox.oct.projectModel.*
import java.nio.file.Path

private val LOG = logger<JavaProjectModelSupport>()

/** Registered in oct-jvm.xml, only if the Java plugin is present. */
class JavaProjectModelSupport : ProjectModelSupport {

    // ---------------------------------------------------------------- host

    private class RawLibrary(val id: String, val name: String?, val classes: List<Path>, val sources: List<Path>)

    override fun collect(project: Project, pathMapper: SessionPathMapper, hashes: ArtifactHashes,
                         indicator: ProgressIndicator?): CollectedProjectModel? {
        val libraries = LinkedHashMap<Library, RawLibrary>()
        val usedIds = HashSet<String>()
        var jdk: Sdk? = null

        val rawModules = runReadAction {
            if (project.isDisposed) return@runReadAction emptyList()
            jdk = ProjectRootManager.getInstance(project).projectSdk
            val modules = ModuleManager.getInstance(project).modules
            val collected = modules.mapNotNull { module ->
                collectModule(module, pathMapper) { library, moduleName ->
                    libraries.getOrPut(library) { rawLibrary(library, moduleName, usedIds) }.id
                }
            }
            if (jdk == null) {
                jdk = modules.firstNotNullOfOrNull { ModuleRootManager.getInstance(it).sdk?.takeIf { sdk -> sdk.sdkType is JavaSdk } }
            }
            collected
        }
        if (rawModules.isEmpty()) return null

        // Hashing reads every jar, so it runs outside the read action.
        val artifactFiles = HashMap<String, Path>()
        val artifactsByPath = HashMap<Path, Artifact?>()
        fun artifact(path: Path, libraryName: String?): Artifact? = artifactsByPath.getOrPut(path) {
            indicator?.checkCanceled()
            indicator?.text2 = path.fileName.toString()
            val fileHashes = hashes.hash(path) ?: return@getOrPut null
            val fileName = path.fileName.toString()
            val coordinates = CoordinatesParser.fromLibraryName(libraryName, fileName)
                ?: CoordinatesParser.fromPath(path)
                ?: CoordinatesParser.fromPomProperties(path)
            artifactFiles[fileHashes.sha256] = path
            Artifact(fileHashes.sha256, fileHashes.sha1, fileHashes.size, fileName, coordinates,
                CoordinatesParser.repositoryHint(path))
        }

        val jvmLibraries = LinkedHashMap<String, JvmLibrary>()
        for (library in libraries.values) {
            val classes = library.classes.mapNotNull { artifact(it, library.name) }
            if (classes.isEmpty()) continue
            jvmLibraries[library.id] = JvmLibrary(
                name = library.name ?: classes.first().fileName,
                classes = classes,
                sources = library.sources.mapNotNull { artifact(it, library.name) },
            )
        }

        val moduleNames = rawModules.map { it.name }.toSet()
        val modules = rawModules.map { module ->
            // Dependencies on modules outside the shared folders are left out: they have no sources
            // there. Libraries without jars are left out as well.
            module.copy(dependencies = module.dependencies.filter {
                if (it.module != null) it.module in moduleNames else it.library in jvmLibraries
            })
        }

        val model = JvmProjectModel(JVM_PROJECT_MODEL_SCHEMA_VERSION, jdk?.let(::jdkInfo), modules, jvmLibraries)
        return CollectedProjectModel(model, artifactFiles)
    }

    private fun collectModule(module: Module, pathMapper: SessionPathMapper,
                              libraryId: (Library, String) -> String): JvmModule? {
        // Only Java modules (which Maven and Gradle imports create, also for Kotlin) are rebuilt as
        // Java modules on the guest; the folders of other modules stay in the guest's fallback module.
        if (ModuleType.get(module).id != JavaModuleType.getModuleType().id) return null
        val rootManager = ModuleRootManager.getInstance(module)
        val contentRoots = mutableListOf<String>()
        val sourceRoots = mutableListOf<SourceRoot>()
        val excludedRoots = mutableListOf<String>()
        for (entry in rootManager.contentEntries) {
            val root = entry.file ?: continue
            // Roots outside the shared folders are left out.
            contentRoots.add(pathMapper.toProtocolPath(root) ?: continue)
            for (folder in entry.sourceFolders) {
                val path = folder.file?.let(pathMapper::toProtocolPath) ?: continue
                sourceRoots.add(sourceRoot(folder, path) ?: continue)
            }
            entry.excludeFolderFiles.mapNotNullTo(excludedRoots) { pathMapper.toProtocolPath(it) }
        }
        // A module without shared content is left out entirely.
        if (contentRoots.isEmpty()) return null

        val dependencies = mutableListOf<JvmDependency>()
        for (entry in rootManager.orderEntries) {
            when (entry) {
                is ModuleOrderEntry -> dependencies.add(
                    JvmDependency(entry.moduleName, null, scope(entry.scope), entry.isExported))
                is LibraryOrderEntry -> {
                    val library = entry.library ?: continue
                    dependencies.add(JvmDependency(null, libraryId(library, module.name), scope(entry.scope), entry.isExported))
                }
                else -> {}
            }
        }

        val languageLevel = try {
            LanguageLevelUtil.getEffectiveLanguageLevel(module).name
        } catch (_: Exception) {
            null
        }
        return JvmModule(module.name, languageLevel, contentRoots, sourceRoots, excludedRoots, dependencies)
    }

    private fun sourceRoot(folder: SourceFolder, path: String): SourceRoot? {
        val type = folder.rootType
        // Kotlin has source root types of its own; they are mapped to the Java ones on the guest.
        val isKotlin = type.javaClass.name.contains("kotlin", ignoreCase = true)
        val isResource = type is JavaResourceRootType || (isKotlin && type.javaClass.simpleName.contains("Resource"))
        if (type !is JavaSourceRootType && type !is JavaResourceRootType && !isKotlin) return null
        val kind = when {
            isResource && type.isForTests -> SourceRootKind.TEST_RESOURCE
            isResource -> SourceRootKind.RESOURCE
            type.isForTests -> SourceRootKind.TEST
            else -> SourceRootKind.SOURCE
        }
        val generated = (folder.jpsElement.properties as? JavaSourceRootProperties)?.isForGeneratedSources ?: false
        return SourceRoot(path, kind, generated, folder.packagePrefix.takeIf { it.isNotEmpty() })
    }

    private fun rawLibrary(library: Library, moduleName: String, usedIds: MutableSet<String>): RawLibrary {
        val name = library.name
        val base = when {
            name == null -> "$moduleName/<unnamed>"
            library.table == null -> "$moduleName/$name"
            else -> "${library.table.tableLevel}/$name"
        }
        var id = base
        var suffix = 2
        while (!usedIds.add(id)) id = "$base#${suffix++}"
        return RawLibrary(id, name, localJars(library, OrderRootType.CLASSES), localJars(library, OrderRootType.SOURCES))
    }

    /** Jar roots as local files. Directory roots (e.g. `classes/` of other builds) are skipped in version 1. */
    private fun localJars(library: Library, type: OrderRootType): List<Path> =
        library.getFiles(type).mapNotNull { file ->
            if (file.fileSystem !is JarFileSystem) return@mapNotNull null
            val jar = JarFileSystem.getInstance().getVirtualFileForJar(file) ?: return@mapNotNull null
            try { jar.toNioPath() } catch (_: UnsupportedOperationException) { null }
        }.distinct()

    private fun jdkInfo(sdk: Sdk): JdkInfo? {
        if (sdk.sdkType !is JavaSdk) return null
        val feature = JavaSdk.getInstance().getVersion(sdk)?.maxLanguageLevel?.feature() ?: return null
        val vendor = try {
            sdk.homePath?.let { JdkVersionDetector.getInstance().detectJdkVersionInfo(it)?.variant?.displayName }
        } catch (_: Exception) {
            null
        }
        return JdkInfo(feature.toString(), vendor)
    }

    private fun scope(scope: DependencyScope): String = when (scope) {
        DependencyScope.COMPILE -> DependencyScopes.COMPILE
        DependencyScope.TEST -> DependencyScopes.TEST
        DependencyScope.RUNTIME -> DependencyScopes.RUNTIME
        DependencyScope.PROVIDED -> DependencyScopes.PROVIDED
    }

    override fun onModelChanged(project: Project, listener: () -> Unit): Disposable {
        val connection = project.messageBus.connect()
        // Fired after Maven/Gradle syncs, manual changes and changes of the project SDK.
        connection.subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) = listener()
        })
        connection.subscribe(WorkspaceModelTopics.CHANGED, object : WorkspaceModelChangeListener {
            override fun changed(event: VersionedStorageChange) = listener()
        })
        return Disposable { connection.disconnect() }
    }

    // ---------------------------------------------------------------- guest

    override fun apply(project: Project, model: JvmProjectModel, context: GuestModelContext): AppliedProjectModel =
        JavaAppliedProjectModel(project).also { it.update(model, context) }
}

/**
 * The modules created for a model on the guest, matched by their host name across updates.
 *
 * Also takes over the fallback module that holds the shared folders before the first model: it is
 * removed while the model's modules cover every shared folder (which also frees its name, usually
 * the name of the host's root module), and created again when a later model leaves folders uncovered.
 * Non-persistent modules can't be renamed, so a remaining name collision is solved by a suffix on
 * the guest's module.
 */
class JavaAppliedProjectModel(private val project: Project) : AppliedProjectModel {

    /** Key: module name on the host. */
    private val modules = LinkedHashMap<String, Module>()

    private var fallback: Module? = null
    private var fallbackName: String? = null
    private var fallbackOwned = false

    override fun update(model: JvmProjectModel, context: GuestModelContext) {
        // Resolving oct:// paths asks the host, so it happens before the write action.
        val paths = model.modules.flatMap { module ->
            module.contentRoots + module.sourceRoots.map { it.path } + module.excludedRoots
        } + context.sharedFolders
        val files = paths.distinct().mapNotNull { path -> context.pathMapper.toVirtualFile(path)?.let { path to it } }.toMap()
        val jdk = chooseJdk(model.jdk)
        if (jdk == null && model.jdk != null) context.onJdkMissing(model.jdk)

        // Modules whose content roots don't exist on the guest are left out.
        val jvmModules = model.modules.filter { module -> module.contentRoots.any { it in files } }

        WriteAction.runAndWait<Throwable> {
            if (project.isDisposed) return@runAndWait
            ProjectRootManagerEx.getInstanceEx(project).mergeRootsChangesDuring {
                applyInWriteAction(model, jvmModules, files, jdk, context)
            }
        }
    }

    private fun applyInWriteAction(model: JvmProjectModel, jvmModules: List<JvmModule>, files: Map<String, VirtualFile>,
                                   jdk: Sdk?, context: GuestModelContext) {
        val moduleManager = ModuleManager.getInstance(project)
        if (fallbackName == null) {
            fallback = context.fallbackModule.takeIf { !it.isDisposed }
            fallbackName = context.fallbackModule.name
        }

        // Shared folders that no module has as content root stay visible through the fallback module.
        // Folders that contain module roots are fine: nested content roots belong to the inner module.
        val moduleRoots = jvmModules.flatMap { it.contentRoots }.toSet()
        val fallbackFolders = context.sharedFolders.filter { it !in moduleRoots }.mapNotNull { files[it] }

        // Removals first, so that their names are free.
        if (fallbackFolders.isEmpty()) {
            fallback?.takeIf { !it.isDisposed }?.let(moduleManager::disposeModule)
            fallback = null
        }
        val names = jvmModules.map { it.name }.toSet()
        for ((name, module) in modules.entries.toList()) {
            if (name !in names) {
                modules.remove(name)
                if (!module.isDisposed) moduleManager.disposeModule(module)
            }
        }

        for (jvmModule in jvmModules) {
            if (jvmModule.name !in modules) {
                modules[jvmModule.name] = moduleManager.newNonPersistentModule(
                    freeName(jvmModule.name), JavaModuleType.getModuleType().id)
            }
        }
        for (jvmModule in jvmModules) {
            val module = modules.getValue(jvmModule.name)
            val rootModel = ModuleRootManager.getInstance(module).modifiableModel
            try {
                configure(rootModel, jvmModule, model, files, context.artifacts)
                rootModel.commit()
            } catch (e: Throwable) {
                rootModel.dispose()
                throw e
            }
        }

        if (fallbackFolders.isNotEmpty()) {
            val module = fallback ?: moduleManager.newNonPersistentModule(freeName(fallbackName!!), EmptyModuleType.EMPTY_MODULE)
                .also {
                    fallback = it
                    fallbackOwned = true
                }
            ModuleRootModificationUtil.updateModel(module) { rootModel ->
                rootModel.contentEntries.forEach(rootModel::removeContentEntry)
                fallbackFolders.forEach(rootModel::addContentEntry)
            }
        }

        if (jdk != null) {
            ProjectRootManager.getInstance(project).projectSdk = jdk
        }
    }

    private fun freeName(name: String): String {
        val taken = ModuleManager.getInstance(project).modules.map { it.name }.toSet()
        var candidate = name
        var suffix = 2
        while (candidate in taken) candidate = "$name (${suffix++})"
        return candidate
    }

    private fun configure(rootModel: ModifiableRootModel, jvmModule: JvmModule, model: JvmProjectModel,
                          files: Map<String, VirtualFile>, artifacts: Map<String, Path>) {
        // Updated in place: everything from the previous model is removed first.
        rootModel.contentEntries.forEach(rootModel::removeContentEntry)
        rootModel.orderEntries.filter { it is ModuleOrderEntry || it is LibraryOrderEntry }.forEach(rootModel::removeOrderEntry)
        rootModel.inheritSdk()

        val entries = jvmModule.contentRoots.mapNotNull { path -> files[path]?.let { path to rootModel.addContentEntry(it) } }
        fun entryFor(path: String): ContentEntry? = entries
            .filter { (root, _) -> path == root || path.startsWith("$root/") }
            .maxByOrNull { (root, _) -> root.length }?.second

        val javaExtension = JpsJavaExtensionService.getInstance()
        for (sourceRoot in jvmModule.sourceRoots) {
            val file = files[sourceRoot.path] ?: continue
            val entry = entryFor(sourceRoot.path) ?: continue
            when (sourceRoot.kind) {
                SourceRootKind.SOURCE, SourceRootKind.TEST -> entry.addSourceFolder(
                    file,
                    if (sourceRoot.kind == SourceRootKind.TEST) JavaSourceRootType.TEST_SOURCE else JavaSourceRootType.SOURCE,
                    javaExtension.createSourceRootProperties(sourceRoot.packagePrefix ?: "", sourceRoot.generated),
                )
                SourceRootKind.RESOURCE -> entry.addSourceFolder(file, JavaResourceRootType.RESOURCE)
                SourceRootKind.TEST_RESOURCE -> entry.addSourceFolder(file, JavaResourceRootType.TEST_RESOURCE)
            }
        }
        for (excluded in jvmModule.excludedRoots) {
            val file = files[excluded] ?: continue
            entryFor(excluded)?.addExcludeFolder(file)
        }

        val libraryNames = HashSet<String>()
        for (dependency in jvmModule.dependencies) {
            val scope = dependencyScope(dependency.scope)
            if (dependency.module != null) {
                val target = modules[dependency.module] ?: continue
                rootModel.addModuleOrderEntry(target).also {
                    it.scope = scope
                    it.isExported = dependency.exported
                }
                continue
            }
            val jvmLibrary = model.libraries[dependency.library] ?: continue
            var name = jvmLibrary.name
            var suffix = 2
            while (!libraryNames.add(name)) name = "${jvmLibrary.name} (${suffix++})"
            val library = rootModel.moduleLibraryTable.createLibrary(name)
            val libraryModel = library.modifiableModel
            // Artifacts that couldn't be resolved are left out; the library keeps its other jars.
            jvmLibrary.classes.mapNotNull { artifacts[it.sha256] }.forEach { libraryModel.addRoot(jarUrl(it), OrderRootType.CLASSES) }
            jvmLibrary.sources.mapNotNull { artifacts[it.sha256] }.forEach { libraryModel.addRoot(jarUrl(it), OrderRootType.SOURCES) }
            libraryModel.commit()
            rootModel.findLibraryOrderEntry(library)?.let {
                it.scope = scope
                it.isExported = dependency.exported
            }
        }

        val languageLevel = jvmModule.languageLevel?.let { level -> LanguageLevel.entries.firstOrNull { it.name == level } }
        if (languageLevel != null) {
            rootModel.getModuleExtension(LanguageLevelModuleExtensionImpl::class.java)?.languageLevel = languageLevel
        }
    }

    private fun jarUrl(path: Path): String =
        VirtualFileManager.constructUrl(JarFileSystem.PROTOCOL,
            FileUtil.toSystemIndependentName(path.toString()) + JarFileSystem.JAR_SEPARATOR)

    private fun dependencyScope(scope: String): DependencyScope = when (scope) {
        DependencyScopes.TEST -> DependencyScope.TEST
        DependencyScopes.RUNTIME -> DependencyScope.RUNTIME
        DependencyScopes.PROVIDED -> DependencyScope.PROVIDED
        else -> DependencyScope.COMPILE
    }

    override fun dispose() {
        val toDispose = modules.values.toList() + listOfNotNull(fallback.takeIf { fallbackOwned })
        modules.clear()
        if (toDispose.isEmpty() || project.isDisposed) return
        ApplicationManager.getApplication().invokeLater({
            WriteAction.run<Throwable> {
                val moduleManager = ModuleManager.getInstance(project)
                toDispose.filter { !it.isDisposed }.forEach(moduleManager::disposeModule)
            }
        }, project.disposed)
    }

    companion object {
        /**
         * An installed JDK with the same feature version, or else the lowest newer one. Without a JDK
         * in the model, the newest installed JDK.
         */
        fun chooseJdk(jdk: JdkInfo?): Sdk? {
            val javaSdk = JavaSdk.getInstance()
            val installed = ProjectJdkTable.getInstance().getSdksOfType(javaSdk)
                .mapNotNull { sdk -> javaSdk.getVersion(sdk)?.maxLanguageLevel?.feature()?.let { sdk to it } }
            if (jdk == null) return installed.maxByOrNull { it.second }?.first
            val wanted = jdk.version.toIntOrNull() ?: return installed.maxByOrNull { it.second }?.first
            return installed.filter { it.second >= wanted }.minByOrNull { it.second }?.first
        }
    }
}
