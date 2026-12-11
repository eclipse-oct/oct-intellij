package org.typefox.oct.javaProjectModel

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.util.Alarm
import org.typefox.oct.artifacts.ArtifactSession
import org.typefox.oct.fileSystem.SessionPathMapper
import java.util.concurrent.CompletableFuture

private val LOG = logger<ProjectModelHost>()

/**
 * Host side of the Java project model sharing: answers `java/getProjectModel` and broadcasts
 * `java/projectModelChanged`. The jars of every collected model are published to the
 * [ArtifactSession], which serves them to guests.
 */
class ProjectModelHost(
    private val project: Project,
    private val support: ProjectModelSupport,
    private val pathMapper: SessionPathMapper,
    private val service: JavaMessageHandler.JavaService,
    private val artifacts: ArtifactSession,
) : Disposable {

    private val changeAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    @Volatile
    private var current: CompletableFuture<CollectedProjectModel?> = collect()

    /** Hash of the model last sent or answered, to broadcast only real changes. */
    @Volatile
    private var lastSentHash: String? = null

    init {
        Disposer.register(this, support.onModelChanged(project) {
            changeAlarm.cancelAllRequests()
            changeAlarm.addRequest(::modelMayHaveChanged, CHANGE_DEBOUNCE_MS)
        })
    }

    fun getProjectModel(params: GetProjectModelParams, origin: String): CompletableFuture<JavaProjectModel?> {
        if (!JavaProjectModelSettings.getInstance().state.shareJavaProjectModel) return CompletableFuture.completedFuture(null)
        if (params.schemaVersion < JAVA_PROJECT_MODEL_SCHEMA_VERSION) return CompletableFuture.completedFuture(null)
        return current.thenApply { collected ->
            collected?.model?.also { lastSentHash = JavaProjectModels.hash(it) }
        }
    }

    private fun modelMayHaveChanged() {
        val next = collect()
        next.thenAccept { collected ->
            current = next
            val model = collected?.model ?: return@thenAccept
            val hash = JavaProjectModels.hash(model)
            if (hash == lastSentHash || !JavaProjectModelSettings.getInstance().state.shareJavaProjectModel) return@thenAccept
            lastSentHash = hash
            LOG.info("Java project model changed, sending it to guests")
            service.projectModelChanged(model, "broadcast")
        }
    }

    /** Publishes the model's jars before the future completes, so guests can fetch them once they have the model. */
    private fun collect(): CompletableFuture<CollectedProjectModel?> {
        val future = CompletableFuture<CollectedProjectModel?>()
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (project.isDisposed) {
                    future.complete(null)
                    return@executeOnPooledThread
                }
                val start = System.currentTimeMillis()
                val collected = support.collect(project, pathMapper, artifacts::describe, null)
                LOG.info("Collected Java project model in ${System.currentTimeMillis() - start} ms: " +
                    "${collected?.model?.modules?.size ?: 0} modules, ${collected?.artifactFiles?.size ?: 0} artifacts")
                artifacts.publish(collected?.artifactFiles ?: emptyMap())
                future.complete(collected)
            } catch (e: Throwable) {
                LOG.warn("Could not collect the Java project model", e)
                future.complete(null)
            }
        }
        return future
    }

    override fun dispose() {}

    companion object {
        const val CHANGE_DEBOUNCE_MS = 2000
    }
}

const val NOTIFICATION_GROUP = "Oct-Notifications"
