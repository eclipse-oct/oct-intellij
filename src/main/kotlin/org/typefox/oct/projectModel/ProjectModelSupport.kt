package org.typefox.oct.projectModel

import com.intellij.openapi.Disposable
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.module.Module
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import org.typefox.oct.fileSystem.SessionPathMapper
import java.nio.file.Path

/**
 * Reads and rebuilds the JVM project model. Implemented by
 * [org.typefox.oct.projectModel.java.JavaProjectModelSupport], which is only registered if the Java
 * plugin is present: this interface must not reference Java plugin classes.
 */
interface ProjectModelSupport {

    /**
     * Host: collects the project model. Runs in the background; jars are hashed through [hashes].
     * Returns `null` if the project has no JVM modules in the shared folders.
     */
    fun collect(project: Project, pathMapper: SessionPathMapper, hashes: ArtifactHashes,
                indicator: ProgressIndicator?): CollectedProjectModel?

    /**
     * Guest: rebuilds [model] as non-persistent modules. Must be called on a background thread; it
     * resolves roots through [GuestModelContext.pathMapper] and then changes the project in one
     * write action.
     */
    fun apply(project: Project, model: JvmProjectModel, context: GuestModelContext): AppliedProjectModel

    /** Host: calls [listener] whenever the project model may have changed. */
    fun onModelChanged(project: Project, listener: () -> Unit): Disposable

    companion object {
        val EP_NAME: ExtensionPointName<ProjectModelSupport> =
            ExtensionPointName.create("org.typefox.oct.projectModelSupport")

        fun find(): ProjectModelSupport? = EP_NAME.extensionList.firstOrNull()
    }
}

/** A model, and the local files of all artifacts it references (key: SHA-256). */
class CollectedProjectModel(val model: JvmProjectModel, val artifactFiles: Map<String, Path>)

class GuestModelContext(
    val pathMapper: SessionPathMapper,
    /** The shared folders (protocol paths). Those that no model module covers stay in [fallbackModule]. */
    val sharedFolders: List<String>,
    /**
     * The module that holds the shared folders before the first model is applied. The applied model
     * takes it over: it may remove it and create a new one later.
     */
    val fallbackModule: Module,
    /** Resolved artifacts, key: SHA-256. Artifacts that are missing here are left out. */
    val artifacts: Map<String, Path>,
    /** Called if no JDK fits the model. */
    val onJdkMissing: (JdkInfo) -> Unit,
)

/** The modules created for a model. Disposing them removes the modules. */
interface AppliedProjectModel : Disposable {
    /** Applies a newer model: modules are matched by name, updated in place, created or removed. */
    fun update(model: JvmProjectModel, context: GuestModelContext)
}
