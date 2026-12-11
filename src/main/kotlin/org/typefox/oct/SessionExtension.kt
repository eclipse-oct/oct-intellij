package org.typefox.oct

import com.intellij.openapi.Disposable
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.module.Module
import org.typefox.oct.messageHandlers.BaseMessageHandler
import org.typefox.oct.util.EventEmitter

/**
 * An optional session feature with custom messages of its own, registered by an optional plugin
 * descriptor (e.g. `oct-java.xml`). The core plugin code never references an implementation, so
 * that an extension may depend on plugins that aren't installed in every IDE.
 *
 * Peers without the extension don't register its message handler: requests to them fail, and
 * notifications from others are ignored (see [BaseMessageHandler.notify]).
 */
interface SessionExtension {

    /** Handles the extension's custom messages. Created once per service process, like the built-in handlers. */
    fun createMessageHandler(serverUrl: String, onSessionCreated: EventEmitter<CollaborationInstance>): BaseMessageHandler

    /** Message parameter or result types that the service process sends as binary data. */
    val binaryDataTypes: List<Class<*>> get() = emptyList()

    /**
     * Called once a session is set up. The result is disposed with the session and can be looked up
     * through [CollaborationInstance.extensionSession]. Returns `null` if the extension does nothing
     * in this session.
     */
    fun sessionStarted(instance: CollaborationInstance): ExtensionSession?

    companion object {
        val EP_NAME: ExtensionPointName<SessionExtension> = ExtensionPointName.create("org.typefox.oct.sessionExtension")

        fun all(): List<SessionExtension> = EP_NAME.extensionList
    }
}

/** The state of a [SessionExtension] in one session. */
interface ExtensionSession : Disposable {

    /**
     * Called once the sessions of all extensions exist. From here on, a session may look up the
     * others through [CollaborationInstance.extensionSession]; not in its constructor, since the
     * order in which they are created is not defined.
     */
    fun allSessionsStarted() {}

    /**
     * Guest: the shared folders are mounted as the content roots of [sharedFoldersModule].
     * Not called if mounting failed.
     */
    fun sharedFoldersMounted(hostId: String, sharedFoldersModule: Module) {}

    override fun dispose() {}
}
