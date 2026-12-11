package org.typefox.oct.javaProjectModel

import com.intellij.openapi.Disposable
import com.intellij.openapi.module.Module
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import org.typefox.oct.artifacts.ArtifactDescriber
import org.typefox.oct.fileSystem.SessionPathMapper
import java.nio.file.Path

/**
 * Reads and rebuilds the Java project model in the IDE. Implemented by [JavaProjectModelSupport];
 * [ProjectModelHost] and [ProjectModelGuest] only use this interface, so that tests can replace it.
 */
interface ProjectModelSupport {

    /**
     * Host: collects the project model. Runs in the background; jars are described (hashed) through
     * [artifacts]. Returns `null` if the project has no Java modules in the shared folders.
     */
    fun collect(project: Project, pathMapper: SessionPathMapper, artifacts: ArtifactDescriber,
                indicator: ProgressIndicator?): CollectedProjectModel?

    /**
     * Guest: rebuilds [model] as non-persistent modules. Must be called on a background thread; it
     * resolves roots through [GuestModelContext.pathMapper] and then changes the project in one
     * write action.
     */
    fun apply(project: Project, model: JavaProjectModel, context: GuestModelContext): AppliedProjectModel

    /** Host: calls [listener] whenever the project model may have changed. */
    fun onModelChanged(project: Project, listener: () -> Unit): Disposable
}

/** A model, and the local files of all artifacts it references (key: SHA-256). */
class CollectedProjectModel(val model: JavaProjectModel, val artifactFiles: Map<String, Path>)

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
    fun update(model: JavaProjectModel, context: GuestModelContext)
}
