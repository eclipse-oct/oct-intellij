package org.typefox.oct.javaProjectModel

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.options.Configurable
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Settings of the Java project model sharing, see docs/exec-plans/active/java-library-sharing.md.
 * Registered in oct-java.xml, as a child page of the OCT settings. How the jars are transferred is
 * configured in [org.typefox.oct.artifacts.ArtifactSettings].
 */
@State(name = "org.typefox.oct.JavaProjectModelSettings", storages = [Storage("OCTJavaProjectModel.xml")])
class JavaProjectModelSettings : PersistentStateComponent<JavaProjectModelSettings.State> {

    class State {
        /** Host: answer `java/getProjectModel` and broadcast model changes. */
        var shareJavaProjectModel: Boolean = false
        /** Guest: ask the host for its project model when joining. */
        var useHostProjectModel: Boolean = false
    }

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    companion object {
        fun getInstance(): JavaProjectModelSettings =
            ApplicationManager.getApplication().getService(JavaProjectModelSettings::class.java)
    }
}

class JavaProjectModelConfigurable : Configurable {

    private var component: Component? = null

    private class Component {
        val shareJavaProjectModel = JBCheckBox("Share Java project model with guests (experimental)")
        val useHostProjectModel = JBCheckBox("Use host project model when joining (experimental)")

        val panel: JPanel = FormBuilder.createFormBuilder()
            .addComponent(shareJavaProjectModel)
            .addComponent(useHostProjectModel)
            .addComponentFillVertically(JPanel(), 0)
            .panel
    }

    override fun getDisplayName(): String = "Java Project Model"

    override fun createComponent(): JComponent = Component().also { component = it }.panel

    override fun isModified(): Boolean {
        val state = JavaProjectModelSettings.getInstance().state
        val component = component ?: return false
        return component.shareJavaProjectModel.isSelected != state.shareJavaProjectModel ||
            component.useHostProjectModel.isSelected != state.useHostProjectModel
    }

    override fun apply() {
        val state = JavaProjectModelSettings.getInstance().state
        val component = component ?: return
        state.shareJavaProjectModel = component.shareJavaProjectModel.isSelected
        state.useHostProjectModel = component.useHostProjectModel.isSelected
    }

    override fun reset() {
        val state = JavaProjectModelSettings.getInstance().state
        val component = component ?: return
        component.shareJavaProjectModel.isSelected = state.shareJavaProjectModel
        component.useHostProjectModel.isSelected = state.useHostProjectModel
    }

    override fun disposeUIResources() {
        component = null
    }
}
