package org.typefox.oct.projectModel

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.module.Module
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ui.configuration.ProjectSettingsService
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import org.typefox.oct.fileSystem.SessionPathMapper
import org.typefox.oct.messageHandlers.JvmMessageHandler
import org.typefox.oct.settings.OCTSettings
import java.util.concurrent.TimeUnit

private val LOG = logger<ProjectModelGuest>()

/**
 * Guest side of the JVM project model sharing: asks the host for its model once the shared folders
 * are mounted, resolves the jars and rebuilds the modules. Applies every `jvm/projectModelChanged`
 * of the host the same way.
 */
class ProjectModelGuest(
    private val project: Project,
    private val support: ProjectModelSupport,
    private val pathMapper: SessionPathMapper,
    private val service: JvmMessageHandler.JvmService,
    private val hostId: String,
    private val sharedFolders: List<String>,
    private val fallbackModule: Module,
) : Disposable {

    private val applyLock = Any()

    /** The newest model; a model that was superseded while waiting for [applyLock] is skipped. */
    @Volatile
    private var latestModel: JvmProjectModel? = null

    private var applied: AppliedProjectModel? = null
    private var missingNotification: Notification? = null
    private var jdkNotified = false

    @Volatile
    private var disposed = false

    fun requestModel() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val model = try {
                service.getProjectModel(GetProjectModelParams(JVM_PROJECT_MODEL_SCHEMA_VERSION), hostId)
                    .get(MODEL_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (e: Exception) {
                // Hosts without JVM model support (VS Code, older plugin versions) answer with an
                // error or not at all.
                LOG.info("The host sent no JVM project model: ${e.message}")
                return@executeOnPooledThread
            }
            val sanitized = JvmProjectModels.sanitize(model)
            if (sanitized == null) {
                LOG.info(if (model == null) "The host doesn't share a JVM project model"
                         else "Ignoring JVM project model with schema version ${model.schemaVersion}")
                return@executeOnPooledThread
            }
            schedule(sanitized, fetchAllFromHost = false)
        }
    }

    fun projectModelChanged(model: JvmProjectModel, origin: String) {
        // Only the host may change the model: other guests can broadcast as well.
        if (origin != hostId) {
            LOG.warn("Ignoring JVM project model from peer $origin, which isn't the host")
            return
        }
        JvmProjectModels.sanitize(model)?.let { schedule(it, fetchAllFromHost = false) }
    }

    private fun schedule(model: JvmProjectModel, fetchAllFromHost: Boolean) {
        if (disposed) return
        latestModel = model
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Fetching libraries", true) {
            override fun run(indicator: ProgressIndicator) {
                synchronized(applyLock) {
                    if (disposed || latestModel !== model) return
                    applyModel(model, fetchAllFromHost, indicator)
                }
            }
        })
    }

    private fun applyModel(model: JvmProjectModel, fetchAllFromHost: Boolean, indicator: ProgressIndicator) {
        val settings = OCTSettings.getInstance().state
        val resolver = ArtifactResolver(
            cacheDir = ArtifactResolver.defaultCacheDir(),
            hashes = ArtifactHashes.getInstance(),
            localSources = listOf(MavenLocalRepositorySource.default(), GradleCacheSource.default()),
            repositories = if (settings.downloadLibrariesFromPublicRepositories) PublicRepositories() else null,
            host = HostArtifactFetcher({ params -> service.readArtifact(params, hostId) }),
        )
        val result = try {
            resolver.resolve(
                JvmProjectModels.classArtifacts(model),
                JvmProjectModels.sourceArtifacts(model),
                indicator,
                hostFetchLimit = if (fetchAllFromHost) Long.MAX_VALUE else settings.hostFetchPromptThresholdMb * 1024L * 1024L,
                confirmHostFetch = ::confirmHostFetch,
            )
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("Could not resolve the libraries of the JVM project model", e)
            return
        }

        indicator.text = "Applying the host's project model"
        indicator.text2 = ""
        // Downloaded jars are new to the VFS; library roots only resolve once it knows them.
        result.resolved.values.forEach { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it) }

        val context = GuestModelContext(pathMapper, sharedFolders, fallbackModule, result.resolved, ::jdkMissing)
        try {
            val current = applied
            if (current == null) {
                val created = support.apply(project, model, context)
                // The session may have closed while the model was applied.
                if (!Disposer.tryRegister(this, created)) {
                    Disposer.dispose(created)
                    return
                }
                applied = created
            } else {
                current.update(model, context)
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("Could not apply the JVM project model", e)
            notify("Could not apply the host's project model", e.message ?: e.toString(), NotificationType.ERROR)
            return
        }
        showMissing(model, result.missing)
    }

    private fun confirmHostFetch(count: Int, bytes: Long): Boolean {
        var answer = false
        ApplicationManager.getApplication().invokeAndWait {
            answer = Messages.showYesNoDialog(
                project,
                "$count ${StringUtil.pluralize("library", count)} (${StringUtil.formatFileSize(bytes)}) " +
                    "are only available from the host. Fetch them?",
                "Fetch Libraries from Host",
                Messages.getQuestionIcon(),
            ) == Messages.YES
        }
        return answer
    }

    private fun showMissing(model: JvmProjectModel, missing: List<Artifact>) {
        missingNotification?.expire()
        missingNotification = null
        if (missing.isEmpty()) return
        val names = missing.take(5).joinToString(", ") { it.fileName } + if (missing.size > 5) ", …" else ""
        val notification = Notification(
            NOTIFICATION_GROUP,
            "${missing.size} ${StringUtil.pluralize("library", missing.size)} could not be fetched",
            "Code that uses them won't resolve: $names",
            NotificationType.WARNING,
        )
        notification.addAction(NotificationAction.createSimpleExpiring("Retry") { schedule(model, fetchAllFromHost = false) })
        notification.addAction(NotificationAction.createSimpleExpiring("Fetch from host") { schedule(model, fetchAllFromHost = true) })
        missingNotification = notification
        Notifications.Bus.notify(notification, project)
    }

    private fun jdkMissing(jdk: JdkInfo) {
        if (jdkNotified) return
        jdkNotified = true
        val notification = Notification(
            NOTIFICATION_GROUP,
            "No JDK ${jdk.version} installed",
            "The host uses JDK ${jdk.version}${jdk.vendor?.let { " ($it)" } ?: ""}. " +
                "Add or download a JDK ${jdk.version} or newer in the project structure.",
            NotificationType.WARNING,
        )
        notification.addAction(NotificationAction.createSimpleExpiring("Configure JDK…") {
            ProjectSettingsService.getInstance(project).openProjectSettings()
        })
        Notifications.Bus.notify(notification, project)
    }

    private fun notify(title: String, content: String, type: NotificationType) {
        Notifications.Bus.notify(Notification(NOTIFICATION_GROUP, title, content, type), project)
    }

    override fun dispose() {
        disposed = true
        missingNotification?.expire()
    }

    companion object {
        const val MODEL_REQUEST_TIMEOUT_SECONDS = 15L
    }
}
