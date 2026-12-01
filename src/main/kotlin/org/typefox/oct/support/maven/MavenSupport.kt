package org.typefox.oct.support.maven

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

class MavenSupport {
    companion object {
        var instance: MavenSupport? = null

        init {
            if (PluginManagerCore.isPluginInstalled(PluginId.getId("org.jetbrains.idea.maven"))) {
                instance = MavenSupport();
            }
        }
    }

    private constructor()

    fun enableMavenForProject(project: Project, pomFile: VirtualFile) {
        val mavenManager = org.jetbrains.idea.maven.project.MavenProjectsManager.getInstance(project)
        mavenManager.addManagedFiles(listOf(pomFile))
    }
}