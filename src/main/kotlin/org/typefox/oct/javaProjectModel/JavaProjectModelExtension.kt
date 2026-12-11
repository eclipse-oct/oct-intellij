package org.typefox.oct.javaProjectModel

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.module.Module
import com.intellij.openapi.util.Disposer
import org.typefox.oct.CollaborationInstance
import org.typefox.oct.ExtensionSession
import org.typefox.oct.SessionExtension
import org.typefox.oct.artifacts.ArtifactSession
import org.typefox.oct.messageHandlers.BaseMessageHandler
import org.typefox.oct.util.EventEmitter

private val LOG = logger<JavaProjectModelExtension>()

/**
 * Shares the Java project model (modules, libraries, JDK) with guests. Registered in oct-java.xml,
 * so this whole package is only loaded if the Java plugin is present. Code outside the package must
 * not reference it. The jars are transferred by the [ArtifactSession] of the core plugin.
 * See docs/exec-plans/active/java-library-sharing.md.
 */
class JavaProjectModelExtension : SessionExtension {

    override fun createMessageHandler(serverUrl: String, onSessionCreated: EventEmitter<CollaborationInstance>): BaseMessageHandler =
        JavaMessageHandler(serverUrl, onSessionCreated)

    override fun sessionStarted(instance: CollaborationInstance): ExtensionSession = JavaProjectModelSession(instance)
}

/** The host or guest side of the Java project model in one session. */
class JavaProjectModelSession(private val instance: CollaborationInstance) : ExtensionSession {

    private val support: ProjectModelSupport = JavaProjectModelSupport()

    private val service = instance.remoteInterface as JavaMessageHandler.JavaService

    /** Set in [allSessionsStarted]; `null` before, or if the artifact extension is missing. */
    @Volatile
    private var artifacts: ArtifactSession? = null

    /** Host: shares the Java project model, if sharing is turned on. */
    @Volatile
    var host: ProjectModelHost? = null
        private set

    /** Guest: applies the host's Java project model. Created once the shared folders are mounted. */
    @Volatile
    var guest: ProjectModelGuest? = null
        private set

    override fun allSessionsStarted() {
        val artifacts = instance.extensionSession(ArtifactSession::class.java)
        if (artifacts == null) {
            LOG.warn("No artifact session, the Java project model isn't shared")
            return
        }
        this.artifacts = artifacts
        if (instance.isHost && JavaProjectModelSettings.getInstance().state.shareJavaProjectModel) {
            host = ProjectModelHost(instance.project, support, instance.pathMapper, service, artifacts)
                .also { Disposer.register(this, it) }
        }
    }

    override fun sharedFoldersMounted(hostId: String, sharedFoldersModule: Module) {
        val artifacts = artifacts ?: return
        if (!JavaProjectModelSettings.getInstance().state.useHostProjectModel) return
        val guest = ProjectModelGuest(instance.project, support, instance.pathMapper, service, artifacts, hostId,
            instance.sessionData.workspace.folders.toList(), sharedFoldersModule)
        Disposer.register(this, guest)
        this.guest = guest
        guest.requestModel()
    }
}
