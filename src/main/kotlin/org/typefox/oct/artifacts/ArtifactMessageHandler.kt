package org.typefox.oct.artifacts

import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment
import org.typefox.oct.CollaborationInstance
import org.typefox.oct.messageHandlers.BaseMessageHandler
import org.typefox.oct.util.EventEmitter
import java.util.concurrent.CompletableFuture

/**
 * The `artifact/` custom messages that transfer artifacts from the host to guests. The service
 * process forwards them between peers: outgoing messages carry the target peer id as last parameter,
 * incoming ones the origin peer id. See docs/exec-plans/active/java-library-sharing.md.
 *
 * Delegates to the session's [ArtifactSession]. Without one, requests fail.
 */
@JsonSegment("artifact")
class ArtifactMessageHandler(serverUrl: String, onSessionCreated: EventEmitter<CollaborationInstance>) :
    BaseMessageHandler(serverUrl, onSessionCreated) {

    @JsonSegment("artifact")
    interface ArtifactService : BaseRemoteInterface {
        @JsonRequest
        fun read(params: ReadArtifactParams, target: String): CompletableFuture<ArtifactChunk>
    }

    override val remoteInterface = ArtifactService::class.java

    @JsonRequest
    fun read(params: ReadArtifactParams, origin: String): CompletableFuture<ArtifactChunk> =
        collaborationInstance?.extensionSession(ArtifactSession::class.java)?.read(params, origin)
            ?: CompletableFuture.failedFuture(IllegalStateException("This peer doesn't serve artifacts"))
}
