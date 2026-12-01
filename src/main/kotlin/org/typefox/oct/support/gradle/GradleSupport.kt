package org.typefox.oct.support.gradle

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.externalSystem.importing.ImportSpecBuilder
import com.intellij.openapi.externalSystem.service.execution.ProgressExecutionMode
import com.intellij.openapi.externalSystem.util.ExternalSystemUtil
import com.intellij.openapi.project.Project
import java.nio.file.Path

class GradleSupport {
    companion object {
        var instance: GradleSupport? = null

        init {
            if (PluginManagerCore.isPluginInstalled(PluginId.getId("com.intellij.gradle"))) {
                instance = GradleSupport();
            }
        }
    }

    private constructor()

    fun enableGradleForProject(project: Project, projectRootPath: Path) {
        val externalProjectPath = projectRootPath.toAbsolutePath().toString()
        val gradleSettings = org.jetbrains.plugins.gradle.settings.GradleSettings.getInstance(project)

        // 1. Register the Gradle project settings if not already linked
        if (gradleSettings.getLinkedProjectSettings(externalProjectPath) == null) {
            val projectSettings = org.jetbrains.plugins.gradle.settings.GradleProjectSettings().apply {
                this.externalProjectPath = externalProjectPath
            }
            gradleSettings.linkProject(projectSettings)
        }

        // 2. Trigger the Gradle import / sync
        ExternalSystemUtil.refreshProject(
            externalProjectPath,
            ImportSpecBuilder(project, org.jetbrains.plugins.gradle.util.GradleConstants.SYSTEM_ID)
                .use(ProgressExecutionMode.IN_BACKGROUND_ASYNC)
        )
    }
}