package org.typefox.oct.messageHandlers

import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment
import org.typefox.oct.CollaborationInstance
import org.typefox.oct.projectModel.ArtifactChunk
import org.typefox.oct.projectModel.GetProjectModelParams
import org.typefox.oct.projectModel.JvmProjectModel
import org.typefox.oct.projectModel.ReadArtifactParams
import org.typefox.oct.util.EventEmitter
import java.util.concurrent.CompletableFuture

/**
 * The `jvm/` custom messages that share the JVM project model with guests. The service process
 * forwards them between peers: outgoing messages carry the target peer id (or `"broadcast"`) as last
 * parameter, incoming ones the origin peer id. See docs/exec-plans/active/jvm-library-sharing.md.
 *
 * Delegates to [org.typefox.oct.projectModel.ProjectModelHost] and
 * [org.typefox.oct.projectModel.ProjectModelGuest]; without them (guest side, sharing turned off, no
 * Java plugin) requests are answered with `null` or an error.
 */
@JsonSegment("jvm")
class JvmMessageHandler(serverUrl: String, onSessionCreated: EventEmitter<CollaborationInstance>) :
    BaseMessageHandler(serverUrl, onSessionCreated) {

    @JsonSegment("jvm")
    interface JvmService : BaseRemoteInterface {
        // A parameter object (instead of none) also keeps lsp4j from sending the target alone as
        // unstructured `params`.
        @JsonRequest
        fun getProjectModel(params: GetProjectModelParams, target: String): CompletableFuture<JvmProjectModel?>
        @JsonRequest
        fun readArtifact(params: ReadArtifactParams, target: String): CompletableFuture<ArtifactChunk>
        @JsonNotification
        fun projectModelChanged(model: JvmProjectModel, broadcast: String)
    }

    override val remoteInterface = JvmService::class.java

    @JsonRequest
    fun getProjectModel(params: GetProjectModelParams, origin: String): CompletableFuture<JvmProjectModel?> =
        collaborationInstance?.projectModelHost?.getProjectModel(params, origin)
            ?: CompletableFuture.completedFuture(null)

    @JsonRequest
    fun readArtifact(params: ReadArtifactParams, origin: String): CompletableFuture<ArtifactChunk> =
        collaborationInstance?.projectModelHost?.readArtifact(params, origin)
            ?: CompletableFuture.failedFuture(IllegalStateException("This peer doesn't serve libraries"))

    @JsonNotification
    fun projectModelChanged(model: JvmProjectModel, origin: String) {
        collaborationInstance?.projectModelGuest?.projectModelChanged(model, origin)
    }
}
