package org.typefox.oct

import com.intellij.ide.projectView.ProjectView
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.EmptyModuleType
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFileManager
import org.typefox.oct.editor.DocumentSyncManager
import org.typefox.oct.editor.EditorManager
import org.typefox.oct.fileSystem.GuestPathMapper
import org.typefox.oct.fileSystem.OCTSessionFileSystem
import org.typefox.oct.fileSystem.SessionPathMapper
import org.typefox.oct.fileSystem.WorkspaceFileSystemService
import org.typefox.oct.messageHandlers.BaseMessageHandler
import org.typefox.oct.messageHandlers.OCTMessageHandler
import org.typefox.oct.util.EventEmitter


class CollaborationInstance(val remoteInterface: BaseMessageHandler.BaseRemoteInterface,
                            val project: Project,
                            val sessionData: SessionData,
                            val isHost: Boolean) : Disposable {

    val workspaceFileSystem: WorkspaceFileSystemService = project.getService(WorkspaceFileSystemService::class.java)

    val pathMapper: SessionPathMapper = if (isHost) {
        workspaceFileSystem
    } else {
        val fileSystem = VirtualFileManager.getInstance().getFileSystem("oct") as OCTSessionFileSystem
        val rootSegment = fileSystem.registerRoots(sessionData.workspace.name, sessionData.workspace.folders, this)
        GuestPathMapper(fileSystem, rootSegment)
    }

    val documentSync: DocumentSyncManager = DocumentSyncManager(
        remoteInterface as OCTMessageHandler.OCTService,
        project
    ).also { Disposer.register(this, it) }

    private val editorManager: EditorManager = EditorManager(
        documentSync,
        project,
        pathMapper
    )

    val guests: ArrayList<Peer> = ArrayList()
    var host: Peer? = null

    var identity: Peer? = null

    val peerColors = PeerColors()

    val onPeersChanged = EventEmitter<Unit?>()

    /** Guest: the module whose content roots are the shared folders. */
    private var sharedFoldersModule: Module? = null

    /** The sessions of the registered [SessionExtension]s. Created last: they may use everything above. */
    private val extensionSessions: List<ExtensionSession> = SessionExtension.all().mapNotNull { extension ->
        extension.sessionStarted(this)?.also { Disposer.register(this, it) }
    }

    init {
        extensionSessions.forEach { it.allSessionsStarted() }
        EditorFactory.getInstance().addEditorFactoryListener(editorManager, this)
        println("initialized collaboration instance")
    }

    /** The session of the extension whose [ExtensionSession] has the given type, if it takes part in this session. */
    fun <T : ExtensionSession> extensionSession(type: Class<T>): T? = extensionSessions.firstOrNull { type.isInstance(it) }?.let(type::cast)

    /** Display name of a peer, or `null` if it isn't (or no longer) in the session. */
    fun peerName(peerId: String): String? =
        (guests + listOfNotNull(host)).find { it.id == peerId }?.name

    fun updateTextSelection(url: String, selections: Array<ClientTextSelection>) {
        editorManager.updateTextSelection(url, selections)
    }

    fun initPeers(initData: InitData) {
        guests.addAll(initData.guests)
        host = initData.host
        if(!isHost) {
            mountSharedFolders()
            sharedFoldersModule?.let { module ->
                extensionSessions.forEach { it.sharedFoldersMounted(initData.host.id, module) }
            }
        }
        onPeersChanged.fire(null)
    }


    fun peerJoined(peer: Peer) {
        this.guests.add(peer)
        this.onPeersChanged.fire(Unit)
    }

    fun peerLeft(peer: Peer) {
        this.guests.remove(guests.find {
            it.id == peer.id
        } ?: return)
        this.onPeersChanged.fire(Unit)
    }

    /**
     * Adds the shared folders (already registered with the oct VFS in [pathMapper]'s init) as content
     * roots of a synthetic module. Extensions may take it over (see [ExtensionSession.sharedFoldersMounted]):
     * the Java project model adds the host's modules, and this module keeps the folders no module covers.
     */
    private fun mountSharedFolders() {
        val rootSegment = (pathMapper as GuestPathMapper).rootSegment
        try {
            val module: Module = WriteAction.computeAndWait<Module, Throwable> {
                ModuleManager.getInstance(project)
                    .newNonPersistentModule(sessionData.workspace.name, EmptyModuleType.EMPTY_MODULE)
            }
            ModuleRootModificationUtil.updateModel(module) {
                for (entry in sessionData.workspace.folders) {
                    val root = VirtualFileManager.getInstance().findFileByUrl("oct://$rootSegment/${entry}")
                        ?: throw IllegalStateException("Could not find shared root for entry $entry")
                    it.addContentEntry(root)
                }
            }
            sharedFoldersModule = module
        } catch (e: Throwable) {
            createErrorNotification(e)
            this.dispose()
        }
    }

    private fun createErrorNotification(e: Throwable) {
        Notifications.Bus.notify(
            Notification(
                "Oct-Notifications",
                "Failed to initialize shared folders",
                e.message ?: e.toString(),
                NotificationType.ERROR
            )
        )
    }

    fun followPeer(peerId: String) {
        editorManager.followPeer(peerId)
    }

    fun stopFollowingPeer() {
        editorManager.stopFollowing()
    }

    fun isFollowingPeer(peerId: String): Boolean {
        return editorManager.followingPeerId == peerId
    }

    fun editorOpened(documentPath: String, peerId: String) {
        if (isHost) {
            editorManager.guestOpenedEditor(documentPath)
        }
    }

    fun handleVirtualFilesystemChange(event: FileChangeEvent) {
        ApplicationManager.getApplication().executeOnPooledThread {
            for (change in event.changes) {
                if (change.type == FileChangeEventType.Update) {
                    // Content of loaded documents is synced via OCT document updates. Refreshing would
                    // report a non-save disk change for an (always unsaved) document and trigger
                    // IntelliJ's memory/disk conflict dialog. The parent isn't refreshed either, since a
                    // directory refresh also re-checks its children's timestamps.
                    val file = pathMapper.toVirtualFile(change.path)
                    if (file != null && FileDocumentManager.getInstance().getCachedDocument(file) != null) continue
                    pathMapper.refreshAndFind(change.path)
                    continue
                }
                val slashIndex = change.path.lastIndexOf('/')
                val parentPath = if (slashIndex < 0) "" else change.path.substring(0, slashIndex)
                if (parentPath.isNotEmpty()) {
                    pathMapper.toVirtualFile(parentPath)?.refresh(false, false)
                }
                pathMapper.refreshAndFind(change.path)
            }

            ProjectView.getInstance(project).refresh()
        }
    }

    override fun dispose() {
        System.out.println("disposed")
    }
}
