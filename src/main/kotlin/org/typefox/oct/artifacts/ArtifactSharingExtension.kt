package org.typefox.oct.artifacts

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.concurrency.AppExecutorUtil
import org.typefox.oct.CollaborationInstance
import org.typefox.oct.ExtensionSession
import org.typefox.oct.SessionExtension
import org.typefox.oct.messageHandlers.BaseMessageHandler
import org.typefox.oct.util.EventEmitter
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

/**
 * Transfers artifacts (library jars) from the host to guests, for other session features such as
 * the Java project model. Uses only platform APIs, so it is registered in plugin.xml and available
 * in every IDE. See "Plugin structure" in docs/exec-plans/active/java-library-sharing.md.
 */
class ArtifactSharingExtension : SessionExtension {

    override fun createMessageHandler(serverUrl: String, onSessionCreated: EventEmitter<CollaborationInstance>): BaseMessageHandler =
        ArtifactMessageHandler(serverUrl, onSessionCreated)

    override val binaryDataTypes: List<Class<*>> = listOf(ArtifactChunk::class.java)

    override fun sessionStarted(instance: CollaborationInstance): ExtensionSession = ArtifactSession(instance)
}

/**
 * The artifacts of one session. Other features look it up with
 * `instance.extensionSession(ArtifactSession::class.java)`, from [ExtensionSession.allSessionsStarted] on.
 *
 * - Host: serves the files that were [publish]ed last, by SHA-256, if the "Serve libraries to guests"
 *   setting allows it.
 * - Guest: [resolve]s artifacts from local caches, public repositories and the host.
 */
class ArtifactSession(private val instance: CollaborationInstance) : ExtensionSession {

    private val service = instance.remoteInterface as ArtifactMessageHandler.ArtifactService

    private val describer = LocalArtifactDescriber(ArtifactHashes.getInstance())

    /** Host: the files guests may fetch, key: SHA-256. */
    @Volatile
    private var published: Map<String, Path> = emptyMap()

    /** `null`: not decided yet in this session (setting "Ask once per session"). */
    @Volatile
    private var serveDecision: CompletableFuture<Boolean>? = null

    // ---------------------------------------------------------------- host

    /** Host: the files guests may fetch (key: SHA-256), replacing the previously published ones. */
    fun publish(files: Map<String, Path>) {
        published = HashMap(files)
    }

    /** Host: hashes, coordinates and repository hint of a local jar; `null` if it isn't readable. */
    fun describe(path: Path, libraryName: String?): Artifact? = describer.describe(path, libraryName)

    /** Host: answers `artifact/read`. Serves only published files. */
    fun read(params: ReadArtifactParams, origin: String): CompletableFuture<ArtifactChunk> {
        if (!instance.isHost) {
            return CompletableFuture.failedFuture(IllegalStateException("Only the host serves artifacts"))
        }
        return mayServe(origin).thenCompose { allowed ->
            if (!allowed) {
                return@thenCompose CompletableFuture.failedFuture(IllegalStateException("The host doesn't serve libraries"))
            }
            CompletableFuture.supplyAsync({
                val file = published[params.sha256] ?: throw IllegalArgumentException("Unknown artifact ${params.sha256}")
                readChunk(file, params)
            }, AppExecutorUtil.getAppExecutorService())
        }
    }

    private fun mayServe(origin: String): CompletableFuture<Boolean> {
        return when (ArtifactSettings.getInstance().state.serveLibrariesMode()) {
            ServeLibrariesMode.ALWAYS -> CompletableFuture.completedFuture(true)
            ServeLibrariesMode.NEVER -> CompletableFuture.completedFuture(false)
            ServeLibrariesMode.ASK -> synchronized(this) {
                serveDecision ?: askToServe(origin).also { serveDecision = it }
            }
        }
    }

    private fun askToServe(origin: String): CompletableFuture<Boolean> {
        val decision = CompletableFuture<Boolean>()
        val name = instance.peerName(origin) ?: "A guest"
        val notification = Notification(
            NOTIFICATION_GROUP,
            "Serve libraries to guests?",
            "$name needs libraries that are only available from your machine. " +
                "Allow guests to fetch the libraries of this project for this session?",
            NotificationType.INFORMATION,
        )
        // Not createSimpleExpiring: it expires the notification before running the action, so the
        // whenExpired fallback below would deny first and "Allow" would have no effect.
        fun decide(allowed: Boolean) {
            decision.complete(allowed)
            notification.expire()
        }
        notification.addAction(NotificationAction.createSimple("Allow") { decide(true) })
        notification.addAction(NotificationAction.createSimple("Deny") { decide(false) })
        // Dismissed or expired otherwise (e.g. the session ended) without an answer.
        notification.whenExpired { decision.complete(false) }
        Notifications.Bus.notify(notification, instance.project)
        return decision
    }

    // ---------------------------------------------------------------- guest

    /**
     * Guest: resolves [classes] from the guest cache, local Maven/Gradle caches, public repositories
     * and the session's host, and [sources] only from local ones. Asks before fetching more than the
     * configured limit from the host, unless [fetchAllFromHost]. Runs in the background.
     */
    fun resolve(classes: List<Artifact>, sources: List<Artifact>, indicator: ProgressIndicator,
                fetchAllFromHost: Boolean): ArtifactResolver.Result {
        val settings = ArtifactSettings.getInstance().state
        val hostId = instance.host?.id?.takeIf { !instance.isHost }
        val resolver = ArtifactResolver(
            cacheDir = ArtifactResolver.defaultCacheDir(),
            hashes = ArtifactHashes.getInstance(),
            localSources = listOf(MavenLocalRepositorySource.default(), GradleCacheSource.default()),
            repositories = if (settings.downloadLibrariesFromPublicRepositories) PublicRepositories() else null,
            host = hostId?.let { id -> HostArtifactFetcher({ params -> service.read(params, id) }) },
        )
        return resolver.resolve(
            classes,
            sources,
            indicator,
            hostFetchLimit = if (fetchAllFromHost) Long.MAX_VALUE else settings.hostFetchPromptThresholdMb * 1024L * 1024L,
            confirmHostFetch = ::confirmHostFetch,
        )
    }

    private fun confirmHostFetch(count: Int, bytes: Long): Boolean {
        var answer = false
        ApplicationManager.getApplication().invokeAndWait {
            answer = Messages.showYesNoDialog(
                instance.project,
                "$count ${StringUtil.pluralize("library", count)} (${StringUtil.formatFileSize(bytes)}) " +
                    "are only available from the host. Fetch them?",
                "Fetch Libraries from Host",
                Messages.getQuestionIcon(),
            ) == Messages.YES
        }
        return answer
    }

    override fun dispose() {
        serveDecision?.complete(false)
    }

    companion object {
        private const val NOTIFICATION_GROUP = "Oct-Notifications"

        fun readChunk(file: Path, params: ReadArtifactParams): ArtifactChunk {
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
    }
}
