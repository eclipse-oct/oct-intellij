package org.typefox.oct

import com.intellij.ide.RecentProjectsManager
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.impl.status.widget.StatusBarWidgetsManager
import org.typefox.oct.actions.CopyRoomTokenAction
import org.typefox.oct.actions.CopyRoomUrlAction
import org.typefox.oct.messageHandlers.BaseMessageHandler
import org.typefox.oct.messageHandlers.FileSystemMessageHandler
import org.typefox.oct.messageHandlers.OCTMessageHandler
import org.typefox.oct.sessionView.OCTSessionStatusBarWidgetFactory
import org.typefox.oct.settings.OCTSettings
import org.typefox.oct.util.EventEmitter
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.io.path.pathString
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.io.systemIndependentPath
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture

/** The built-in handlers. Optional features add theirs through [SessionExtension.createMessageHandler]. */
val messageHandlers: Array<Class<out BaseMessageHandler>> = arrayOf(
    FileSystemMessageHandler::class.java,
    OCTMessageHandler::class.java,
)

@Service
class OCTSessionService() {

    private var currentProcesses: MutableMap<Project, OCTServiceProcess> = mutableMapOf()

    private var tempProjectsToDelete = mutableListOf<Project>()

    var currentCollaborationInstances: MutableMap<Project, CollaborationInstance> = mutableMapOf()

    var onSessionCreated: EventEmitter<CollaborationInstance> = EventEmitter()
    var onSessionClosed: EventEmitter<Project> = EventEmitter()

    /** A room is being created or joined, but the session isn't set up yet. */
    @Volatile
    private var sessionStarting = false

    fun hasOpenSession(project: Project): Boolean {
        return currentCollaborationInstances.containsKey(project)
    }

    fun createRoom(workspace: Workspace, project: Project) {

        if (currentCollaborationInstances.contains(project)) {
            return
        }
        if (!beginSession()) {
            return
        }

        val serverUrl = service<OCTSettings>().state.defaultServerURL

        if (!currentProcesses.contains(project)) {
            currentProcesses[project] = createServiceProcess(serverUrl)
        }
        val currentProcess = currentProcesses[project]!!

        val roomFuture = currentProcess.getOctService<OCTMessageHandler.OCTService>().createRoom(workspace)
        roomFuture.whenComplete { _, error ->
            if (error != null) {
                sessionStarting = false
                if (error !is CancellationException) createErrorNotification(error, "Error Creating Room")
            }
        }
        SessionCreationTask(project, "Creating room...", roomFuture) { sessionData ->
                    val roomCreatedNotification =
                        Notification("Oct-Notifications", "Hosted session", NotificationType.INFORMATION)
                    roomCreatedNotification.addAction(CopyRoomTokenAction(sessionData.roomId) {
                        roomCreatedNotification.expire()
                    })
                    roomCreatedNotification.addAction(CopyRoomUrlAction(sessionData.roomId) {
                        roomCreatedNotification.expire()
                    })
                    Notifications.Bus.notify(roomCreatedNotification)

                    sessionCreated(sessionData, serverUrl, project, true)
                }.queue()
    }

    fun joinRoom(roomToken: String, project: Project?) {

        if (!beginSession()) {
            return
        }

        // TODO add parsing for serverUrl#id
        val serverUrl = service<OCTSettings>().state.defaultServerURL

        val currentProcess = createServiceProcess(serverUrl)

        val joinFuture = currentProcess.getOctService<OCTMessageHandler.OCTService>().joinRoom(roomToken)
        joinFuture.whenComplete { _, error ->
            if (error != null) {
                sessionStarting = false
                Disposer.dispose(currentProcess)
                if (error !is CancellationException) createErrorNotification(error, "Error Joining Room")
            }
        }
        SessionCreationTask(project, "Joining room...", joinFuture) { sessionData ->
                ApplicationManager.getApplication().invokeLater {
                    val projectDir = createTempDirectory(sessionData.workspace.name)
                    val newProject = ProjectManager.getInstance().loadAndOpenProject(projectDir.pathString)

                    if (newProject != null) {
                        currentProcesses[newProject] = currentProcess
                        sessionCreated(sessionData, serverUrl, newProject, false)
                        RecentProjectsManager.getInstance().removePath(projectDir.systemIndependentPath)
                    } else {
                        sessionStarting = false
                        Disposer.dispose(currentProcess)
                        createErrorNotification(Throwable(), "Could not create project for session")
                    }
                }
            }.queue()
    }

    fun closeCurrentSession(project: Project) {
        try {
            // Close the session with a timeout to prevent indefinite blocking
            currentProcesses[project]?.getOctService<OCTMessageHandler.OCTService>()
                ?.closeSession()?.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) {
            // Log the error but continue with cleanup
            println("Error closing session: ${e.message}")
        }

        currentProcesses[project]?.let {
            Disposer.dispose(it)
        }
        currentProcesses.remove(project)
        currentCollaborationInstances[project]?.let {
            Disposer.dispose(it)
            if(!it.isHost) {
                tempProjectsToDelete.add(project)
            }
        }
        currentCollaborationInstances.remove(project)

        onSessionClosed.fire(project)

        // update status bar
        project.service<StatusBarWidgetsManager>().updateWidget(OCTSessionStatusBarWidgetFactory::class.java)
    }

    fun projectClosed(project: Project) {
        // delete temporary oct project
        if (tempProjectsToDelete.contains(project)) {
            project.basePath?.let {
                File(it).deleteRecursively()
            }
        }
    }

    /**
     * Only one session at a time is supported: the message handlers of every service process share
     * [onSessionCreated], so a second session would take over the first one's handlers.
     */
    private fun beginSession(): Boolean {
        if (currentCollaborationInstances.isNotEmpty() || sessionStarting) {
            Notifications.Bus.notify(Notification(
                "Oct-Notifications",
                "Another OCT session is already open",
                if (sessionStarting) "Wait until the session that is being started is open, or cancel it."
                else "Only one session at a time is supported. Close the current session before you create or join another one.",
                NotificationType.ERROR
            ))
            return false
        }
        sessionStarting = true
        return true
    }

    private fun sessionCreated(sessionData: SessionData, serverUrl: String, project: Project, isHost: Boolean) {
        sessionStarting = false
        if (sessionData.authToken != null) {
            service<AuthenticationService>().onAuthenticated(sessionData.authToken, serverUrl)
        }

        val currentProcess = currentProcesses[project] ?: throw IllegalStateException("No current process found for project")
        val collaborationInstance = CollaborationInstance(currentProcess.getOctService(), project, sessionData, isHost)
        Disposer.register(currentProcesses[project]!!, collaborationInstance)
        this.currentCollaborationInstances[project] = collaborationInstance

        onSessionCreated.fire(collaborationInstance)

        // update status bar
        project.service<StatusBarWidgetsManager>().updateWidget(OCTSessionStatusBarWidgetFactory::class.java)
    }

    private fun createServiceProcess(serverUrl: String): OCTServiceProcess {
        val builtIn = messageHandlers.map {
            it.getConstructor(String::class.java, EventEmitter::class.java).newInstance(serverUrl, onSessionCreated)
        }
        val fromExtensions = SessionExtension.all().map { it.createMessageHandler(serverUrl, onSessionCreated) }
        return OCTServiceProcess(serverUrl, builtIn + fromExtensions)
    }

    private fun createErrorNotification(e: Throwable, title: String) {
        val errorNotification = Notification(
            "Oct-Notifications",
            title,
            e.message ?: title,
            NotificationType.ERROR
        )
        Notifications.Bus.notify(errorNotification)
    }
}

class SessionCreationTask(project: Project?, title: String,
                          private val future: CompletableFuture<SessionData>,
                          private val onComplete: ((SessionData) -> Unit)
    ): Task.Backgroundable(project, title, true) {

    override fun run(indicator: ProgressIndicator) {
        indicator.isIndeterminate = true

        future.thenAccept(onComplete)

        while (!future.isDone) {
            if (indicator.isCanceled) {
                future.cancel(true)
                return
            }
            Thread.sleep(100)
        }


    }

}


class ProjectListener: ProjectCloseListener {

    override fun projectClosing(project: Project) {
        service<OCTSessionService>().closeCurrentSession(project)
    }

    override fun projectClosed(project: Project) {
        service<OCTSessionService>().projectClosed(project)
    }
}
