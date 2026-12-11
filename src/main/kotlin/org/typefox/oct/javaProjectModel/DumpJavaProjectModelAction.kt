package org.typefox.oct.javaProjectModel

import com.google.gson.GsonBuilder
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.util.text.StringUtil
import org.typefox.oct.artifacts.ArtifactHashes
import org.typefox.oct.artifacts.LocalArtifactDescriber
import org.typefox.oct.artifacts.PublicRepositories
import org.typefox.oct.fileSystem.SharedRootsPathMapper
import org.typefox.oct.fileSystem.WorkspaceFileSystemService
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.GZIPOutputStream

/**
 * Internal action for step 0 of the plan: writes the model that would be sent to guests as JSON
 * and reports its size (raw and gzip), the share of jars with coordinates and of jars on Maven
 * Central, and the time to collect and hash.
 */
class DumpJavaProjectModelAction : AnAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val support: ProjectModelSupport = JavaProjectModelSupport()
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Dumping OCT Java project model", true) {
            override fun run(indicator: ProgressIndicator) {
                val pathMapper = SharedRootsPathMapper(project.service<WorkspaceFileSystemService>().selectRoots())
                val start = System.currentTimeMillis()
                // Hashes freshly, so that the time includes hashing.
                val collected = support.collect(project, pathMapper, LocalArtifactDescriber(ArtifactHashes()), indicator)
                val collectMillis = System.currentTimeMillis() - start
                if (collected == null) {
                    notify("No Java modules in the shared folders")
                    return
                }
                val model = collected.model
                val json = GsonBuilder().setPrettyPrinting().create().toJson(model)
                val compactJson = GsonBuilder().create().toJson(model).toByteArray()
                val gzipped = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(compactJson) } }.size()

                val artifacts = (JavaProjectModels.classArtifacts(model) + JavaProjectModels.sourceArtifacts(model)).distinctBy { it.sha256 }
                val classArtifacts = JavaProjectModels.classArtifacts(model)
                val withCoordinates = classArtifacts.count { it.coordinates != null }

                indicator.text = "Checking Maven Central"
                val repositories = PublicRepositories(listOf(PublicRepositories.DEFAULT.first()))
                var onCentral = 0
                for ((index, artifact) in classArtifacts.withIndex()) {
                    indicator.checkCanceled()
                    indicator.fraction = index.toDouble() / classArtifacts.size
                    val coordinates = artifact.coordinates ?: continue
                    val url = repositories.urls(coordinates, null).firstOrNull() ?: continue
                    // Central publishes a .sha1 next to every file; no need to download the jar.
                    val temp = Files.createTempFile("oct-dump", ".sha1")
                    try {
                        if (repositories.download("$url.sha1", temp, 1024) &&
                            Files.readString(temp).trim().substringBefore(' ').lowercase() == artifact.sha1) onCentral++
                    } catch (_: Exception) {
                    } finally {
                        Files.deleteIfExists(temp)
                    }
                }

                val file = Paths.get(PathManager.getLogPath(), "oct-java-project-model.json")
                Files.writeString(file, json)
                notify("""
                    Wrote $file<br>
                    ${model.modules.size} modules, ${model.libraries.size} libraries, ${artifacts.size} jars
                    (${classArtifacts.size} class jars, ${StringUtil.formatFileSize(classArtifacts.sumOf { it.size })})<br>
                    Model: ${StringUtil.formatFileSize(compactJson.size.toLong())} JSON, ${StringUtil.formatFileSize(gzipped.toLong())} gzip<br>
                    Class jars with coordinates: $withCoordinates/${classArtifacts.size}, on Maven Central: $onCentral/${classArtifacts.size}<br>
                    Collected and hashed in $collectMillis ms
                """.trimIndent())
            }

            private fun notify(content: String) {
                Notifications.Bus.notify(
                    Notification(NOTIFICATION_GROUP, "OCT Java project model", content, NotificationType.INFORMATION), project)
            }
        })
    }
}
