package org.typefox.oct.messageHandlers

import com.intellij.ide.actions.CloseProjectAction
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.jetbrains.rd.util.printlnError
import org.eclipse.lsp4j.jsonrpc.Endpoint
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.typefox.oct.*
import org.typefox.oct.actions.JoinRequestAction
import org.typefox.oct.util.EventEmitter
import java.util.concurrent.CompletableFuture


class OCTMessageHandler(serverUrl: String, onSessionCreated: EventEmitter<CollaborationInstance>) :
    BaseMessageHandler(serverUrl, onSessionCreated) {

    interface OCTService: BaseRemoteInterface {
        @JsonRequest
        fun login(): CompletableFuture<String>
        @JsonRequest(value = "room/joinRoom")
        fun joinRoom(roomId: String): CompletableFuture<SessionData>
        @JsonRequest(value = "room/createRoom")
        fun createRoom(workspace: Workspace): CompletableFuture<SessionData>
        @JsonRequest(value = "room/closeSession")
        fun closeSession(): CompletableFuture<Unit>
        // The document/* messages are requests, so that the service process can answer an error.
        // They are handled in the order they were sent, so never wait for an answer before sending the next.
        @JsonRequest(value = "document/open")
        fun openTextDocument(params: OpenTextDocumentParams): CompletableFuture<Void>
        @JsonRequest(value = "document/close")
        fun closeTextDocument(params: CloseTextDocumentParams): CompletableFuture<Void>
        @JsonRequest(value = "document/didChange")
        fun didChangeTextDocument(params: DidChangeTextDocumentParams): CompletableFuture<Void>
        @JsonRequest(value = "document/didChangeSelection")
        fun didChangeTextSelection(params: DidChangeTextSelectionParams): CompletableFuture<Void>
        @JsonRequest(value = "awareness/getDocumentContent")
        fun getDocumentContent(path: String): CompletableFuture<FileContent?>
    }
    override val remoteInterface = OCTService::class.java

    @JsonNotification
    fun authentication(token: String, metadata: AuthMetadata) {
        service<AuthenticationService>().authenticate(serverUrl, token, metadata)
    }

    @JsonNotification
    fun error(error: ServiceProcessError) {
        printlnError(error.message)
        error.stack?.let { printlnError(it) }
    }

    @JsonRequest(value = "room/joinSessionRequest")
    fun joinRoomRequest(user: User): CompletableFuture<Boolean> {
        val joinRequestNotification = Notification(
            "Oct-Notifications",
            "User ${
                if (user.email != "") "${user.name} (${user.email})" else user.name
            } via ${user.authProvider} wants to join the collaboration session",
            NotificationType.INFORMATION
        )
        val result = CompletableFuture<Boolean>()
        result.thenRun {
            joinRequestNotification.expire()
        }
        joinRequestNotification.addAction(JoinRequestAction("Accept", true, result))
        joinRequestNotification.addAction(JoinRequestAction("Decline", false, result))
        Notifications.Bus.notify(joinRequestNotification)

        return result
    }

    //peer init
    @JsonNotification
    fun init(initData: InitData) {
        collaborationInstance?.initPeers(initData)
        if(collaborationInstance == null) {
            executeOnSetInstance.add {
                collaborationInstance?.initPeers(initData)
            }
        }
    }

    @JsonNotification
    fun peerInfo(peer: Peer) {
        if(collaborationInstance == null) {
            executeOnSetInstance.add {
                collaborationInstance!!.identity = peer
            }
        } else {
            collaborationInstance!!.identity = peer
        }
    }

    @JsonNotification
    fun peerJoined(peer: Peer) {
        collaborationInstance?.peerJoined(peer)
    }

    @JsonNotification
    fun peerLeft(peer: Peer) {
        collaborationInstance?.peerLeft(peer)
    }

    @JsonNotification(value = "awareness/updateTextSelection")
    fun updateTextSelection(url: String, selections: Array<ClientTextSelection>) {
        collaborationInstance?.updateTextSelection(url, selections)
    }

    @JsonRequest(value = "document/applyEdit")
    fun applyEdit(params: ApplyEditParams): CompletableFuture<ApplyEditResult> =
        collaborationInstance?.documentSync?.applyEdit(params)
            ?: CompletableFuture.completedFuture(ApplyEditResult(ApplyEditResult.NOT_OPEN))

    @JsonRequest(value = "document/getBuffer")
    fun getBuffer(params: GetBufferParams): CompletableFuture<DocumentBuffer?> =
        collaborationInstance?.documentSync?.getBuffer(params)
            ?: CompletableFuture.completedFuture(null)

    @JsonNotification
    fun editorOpened(documentPath: String, peerId: String) {
        collaborationInstance?.editorOpened(documentPath, peerId)
    }

    @JsonNotification
    fun sessionClosed() {
        ApplicationManager.getApplication().invokeLater {
            if(collaborationInstance?.isHost != true) {
                collaborationInstance?.project?.let {
                    if(it.isOpen) {
                        ActionManager.getInstance().getAction("CloseProject")?.let { action ->
                            val event = AnActionEvent.createEvent(action,
                                SimpleDataContext.getProjectContext(it),
                                null,
                                ActionPlaces.UNKNOWN,
                                ActionUiKind.NONE,
                                null)
                            ActionUtil.performAction(action, event)
                        }
                    }
                }
            }
        }
    }
}

private val LOG = logger<BaseMessageHandler>()

abstract class BaseMessageHandler(val serverUrl: String, onSessionCreated: EventEmitter<CollaborationInstance>): Endpoint {

    protected var collaborationInstance: CollaborationInstance? = null
    protected var executeOnSetInstance: MutableList<() -> Unit> = mutableListOf()

    interface BaseRemoteInterface {}

    abstract val remoteInterface: Class<out BaseRemoteInterface>

    init {
        onSessionCreated.onEvent { instance ->
            this.collaborationInstance = instance
            executeOnSetInstance.forEach { it() }
            executeOnSetInstance.clear()
        }
    }

    override fun request(method: String?, parameter: Any?): CompletableFuture<*> {
        throw RuntimeException("unhandled request $method")
    }

    /**
     * Notifications without a handler are ignored: peers broadcast the messages of optional features
     * (see [org.typefox.oct.SessionExtension]) also to peers that don't have them. lsp4j calls this
     * on every handler, so it must not throw.
     */
    override fun notify(method: String?, parameter: Any?) {
        LOG.debug("Ignoring notification without a handler: $method")
    }
}
