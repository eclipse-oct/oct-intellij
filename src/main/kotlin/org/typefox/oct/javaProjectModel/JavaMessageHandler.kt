package org.typefox.oct.javaProjectModel

import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.typefox.oct.messageHandlers.BaseMessageHandler
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment
import org.typefox.oct.CollaborationInstance
import org.typefox.oct.util.EventEmitter
import java.util.concurrent.CompletableFuture

/**
 * The `java/` custom messages that share the Java project model with guests. The service process
 * forwards them between peers: outgoing messages carry the target peer id (or `"broadcast"`) as last
 * parameter, incoming ones the origin peer id. See docs/exec-plans/active/java-library-sharing.md.
 *
 * Delegates to [ProjectModelHost] and [ProjectModelGuest] of the session's [JavaProjectModelSession];
 * without them (guest side, sharing turned off) requests are answered with `null`. The jars are
 * transferred by [org.typefox.oct.artifacts.ArtifactMessageHandler]. Peers
 * without the Java plugin don't have this handler at all, see [JavaProjectModelExtension].
 */
@JsonSegment("java")
class JavaMessageHandler(serverUrl: String, onSessionCreated: EventEmitter<CollaborationInstance>) :
    BaseMessageHandler(serverUrl, onSessionCreated) {

    @JsonSegment("java")
    interface JavaService : BaseRemoteInterface {
        // A parameter object (instead of none) also keeps lsp4j from sending the target alone as
        // unstructured `params`.
        @JsonRequest
        fun getProjectModel(params: GetProjectModelParams, target: String): CompletableFuture<JavaProjectModel?>
        @JsonNotification
        fun projectModelChanged(model: JavaProjectModel, broadcast: String)
    }

    override val remoteInterface = JavaService::class.java

    @JsonRequest
    fun getProjectModel(params: GetProjectModelParams, origin: String): CompletableFuture<JavaProjectModel?> =
        session()?.host?.getProjectModel(params, origin)
            ?: CompletableFuture.completedFuture(null)

    @JsonNotification
    fun projectModelChanged(model: JavaProjectModel, origin: String) {
        session()?.guest?.projectModelChanged(model, origin)
    }

    private fun session(): JavaProjectModelSession? =
        collaborationInstance?.extensionSession(JavaProjectModelSession::class.java)
}
