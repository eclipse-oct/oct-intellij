package org.typefox.oct.support.java

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.module.Module
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.ProjectRootManager
import java.util.*

class JavaSupport {
    companion object {
        var instance: JavaSupport? = null

        init {
            if (PluginManagerCore.isPluginInstalled(PluginId.getId("com.intellij.java"))) {
                instance = JavaSupport();
            }
        }
    }

    private constructor()

    fun getModuleType(): String {
        return com.intellij.openapi.module.JavaModuleType.JAVA_MODULE_ENTITY_TYPE_ID_NAME
    }

    fun setSdk(project: Project, module: Module) {
        val sdk = com.intellij.openapi.projectRoots.ProjectJdkTable.getInstance()
            .getSdksOfType(com.intellij.openapi.projectRoots.JavaSdk.getInstance())
            .firstOrNull {
                com.intellij.openapi.projectRoots.JavaSdk.getInstance().getVersion(it) ==
                        com.intellij.openapi.projectRoots.JavaSdkVersion.JDK_25
            }

        if (sdk != null) {
            ProjectRootManager.getInstance(project).projectSdk = sdk;
            ModuleRootModificationUtil.setModuleSdk(module, sdk)
        }
    }
}