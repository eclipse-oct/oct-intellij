package org.typefox.oct.projectModel

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import org.typefox.oct.fileSystem.SessionPathMapper
import org.typefox.oct.messageHandlers.JvmMessageHandler
import org.typefox.oct.settings.OCTSettings
import org.typefox.oct.settings.ServeLibrariesMode
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

private val LOG = logger<ProjectModelHost>()

/**
 * Host side of the JVM project model sharing: answers `jvm/getProjectModel` and `jvm/readArtifact`
 * and broadcasts `jvm/projectModelChanged`.
 */
class ProjectModelHost(
    private val project: Project,
    private val support: ProjectModelSupport,
    private val pathMapper: SessionPathMapper,
    private val service: JvmMessageHandler.JvmService,
    /** Display name of a peer, for the prompt to serve libraries. */
    private val peerName: (String) -> String?,
) : Disposable {

    private val changeAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    @Volatile
    private var current: CompletableFuture<CollectedProjectModel?> = collect()

    /** Hash of the model last sent or answered, to broadcast only real changes. */
    @Volatile
    private var lastSentHash: String? = null

    /** `null`: not decided yet in this session (setting "Ask once per session"). */
    @Volatile
    private var serveDecision: CompletableFuture<Boolean>? = null

    init {
        Disposer.register(this, support.onModelChanged(project) {
            changeAlarm.cancelAllRequests()
            changeAlarm.addRequest(::modelMayHaveChanged, CHANGE_DEBOUNCE_MS)
        })
    }

    fun getProjectModel(params: GetProjectModelParams, origin: String): CompletableFuture<JvmProjectModel?> {
        if (!OCTSettings.getInstance().state.shareJvmProjectModel) return CompletableFuture.completedFuture(null)
        if (params.schemaVersion < JVM_PROJECT_MODEL_SCHEMA_VERSION) return CompletableFuture.completedFuture(null)
        return current.thenApply { collected ->
            collected?.model?.also { lastSentHash = JvmProjectModels.hash(it) }
        }
    }

    /** Serves only artifacts of the model last collected, by SHA-256. */
    fun readArtifact(params: ReadArtifactParams, origin: String): CompletableFuture<ArtifactChunk> {
        return mayServe(origin).thenCompose { allowed ->
            if (!allowed) {
                return@thenCompose CompletableFuture.failedFuture(IllegalStateException("The host doesn't serve libraries"))
            }
            current.thenApplyAsync({ collected ->
                val file = collected?.artifactFiles?.get(params.sha256)
                    ?: throw IllegalArgumentException("Unknown artifact ${params.sha256}")
                readChunk(file, params)
            }, AppExecutorUtil.getAppExecutorService())
        }
    }

    private fun readChunk(file: Path, params: ReadArtifactParams): ArtifactChunk {
        val totalSize = Files.size(file)
        require(params.offset in 0..totalSize) { "Invalid offset ${params.offset}" }
        val length = minOf(params.length.coerceIn(0, ARTIFACT_CHUNK_SIZE).toLong(), totalSize - params.offset).toInt()
        val data = ByteArray(length)
        RandomAccessFile(file.toFile(), "r").use {
            it.seek(params.offset)
            it.readFully(data)
        }
        return ArtifactChunk(data, totalSize)
    }

    private fun mayServe(origin: String): CompletableFuture<Boolean> {
        return when (OCTSettings.getInstance().state.serveLibrariesMode()) {
            ServeLibrariesMode.ALWAYS -> CompletableFuture.completedFuture(true)
            ServeLibrariesMode.NEVER -> CompletableFuture.completedFuture(false)
            ServeLibrariesMode.ASK -> synchronized(this) {
                serveDecision ?: askToServe(origin).also { serveDecision = it }
            }
        }
    }

    private fun askToServe(origin: String): CompletableFuture<Boolean> {
        val decision = CompletableFuture<Boolean>()
        val name = peerName(origin) ?: "A guest"
        val notification = Notification(
            NOTIFICATION_GROUP,
            "Serve libraries to guests?",
            "$name needs libraries that are only available from your machine. " +
                "Allow guests to fetch the libraries of this project for this session?",
            NotificationType.INFORMATION,
        )
        notification.addAction(NotificationAction.createSimpleExpiring("Allow") { decision.complete(true) })
        notification.addAction(NotificationAction.createSimpleExpiring("Deny") { decision.complete(false) })
        notification.whenExpired { decision.complete(false) }
        Notifications.Bus.notify(notification, project)
        return decision
    }

    private fun modelMayHaveChanged() {
        val next = collect()
        next.thenAccept { collected ->
            current = next
            val model = collected?.model ?: return@thenAccept
            val hash = JvmProjectModels.hash(model)
            if (hash == lastSentHash || !OCTSettings.getInstance().state.shareJvmProjectModel) return@thenAccept
            lastSentHash = hash
            LOG.info("JVM project model changed, sending it to guests")
            service.projectModelChanged(model, "broadcast")
        }
    }

    private fun collect(): CompletableFuture<CollectedProjectModel?> {
        val future = CompletableFuture<CollectedProjectModel?>()
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (project.isDisposed) {
                    future.complete(null)
                    return@executeOnPooledThread
                }
                val start = System.currentTimeMillis()
                val collected = support.collect(project, pathMapper, ArtifactHashes.getInstance(), null)
                LOG.info("Collected JVM project model in ${System.currentTimeMillis() - start} ms: " +
                    "${collected?.model?.modules?.size ?: 0} modules, ${collected?.artifactFiles?.size ?: 0} artifacts")
                future.complete(collected)
            } catch (e: Throwable) {
                LOG.warn("Could not collect the JVM project model", e)
                future.complete(null)
            }
        }
        return future
    }

    override fun dispose() {
        serveDecision?.complete(false)
    }

    companion object {
        const val CHANGE_DEBOUNCE_MS = 2000
    }
}

const val NOTIFICATION_GROUP = "Oct-Notifications"
