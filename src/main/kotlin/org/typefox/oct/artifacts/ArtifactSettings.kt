package org.typefox.oct.artifacts

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.JBIntSpinner
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Settings of the artifact (library jar) transfer, see docs/exec-plans/active/java-library-sharing.md.
 * Registered in plugin.xml, as the child page *Libraries* of the OCT settings.
 */
@State(name = "org.typefox.oct.ArtifactSettings", storages = [Storage("OCTArtifacts.xml")])
class ArtifactSettings : PersistentStateComponent<ArtifactSettings.State> {

    class State {
        /** Host: a [ServeLibrariesMode] name. */
        var serveLibrariesToGuests: String = ServeLibrariesMode.ASK.name
        /** Guest: download libraries from the built-in public repositories. */
        var downloadLibrariesFromPublicRepositories: Boolean = true
        /** Guest: ask before fetching more than this from the host. */
        var hostFetchPromptThresholdMb: Int = 50

        fun serveLibrariesMode(): ServeLibrariesMode =
            ServeLibrariesMode.entries.firstOrNull { it.name == serveLibrariesToGuests } ?: ServeLibrariesMode.ASK
    }

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    companion object {
        fun getInstance(): ArtifactSettings =
            ApplicationManager.getApplication().getService(ArtifactSettings::class.java)
    }
}

enum class ServeLibrariesMode(private val label: String) {
    ASK("Ask once per session"),
    ALWAYS("Always"),
    NEVER("Never");

    override fun toString(): String = label
}

class ArtifactConfigurable : Configurable {

    private var component: Component? = null

    private class Component {
        val serveLibraries = ComboBox(ServeLibrariesMode.entries.toTypedArray())
        val downloadFromPublicRepositories = JBCheckBox("Download libraries from public repositories")
        val hostFetchLimit = JBIntSpinner(50, 0, 100_000, 10)

        val panel: JPanel = FormBuilder.createFormBuilder()
            .addLabeledComponent("Serve libraries to guests", serveLibraries)
            .addComponent(downloadFromPublicRepositories)
            .addLabeledComponent("Ask before fetching more than (MB) from the host", hostFetchLimit)
            .addComponentFillVertically(JPanel(), 0)
            .panel
    }

    override fun getDisplayName(): String = "Libraries"

    override fun createComponent(): JComponent = Component().also { component = it }.panel

    override fun isModified(): Boolean {
        val state = ArtifactSettings.getInstance().state
        val component = component ?: return false
        return component.serveLibraries.selectedItem != state.serveLibrariesMode() ||
            component.downloadFromPublicRepositories.isSelected != state.downloadLibrariesFromPublicRepositories ||
            component.hostFetchLimit.number != state.hostFetchPromptThresholdMb
    }

    override fun apply() {
        val state = ArtifactSettings.getInstance().state
        val component = component ?: return
        state.serveLibrariesToGuests = (component.serveLibraries.selectedItem as ServeLibrariesMode).name
        state.downloadLibrariesFromPublicRepositories = component.downloadFromPublicRepositories.isSelected
        state.hostFetchPromptThresholdMb = component.hostFetchLimit.number
    }

    override fun reset() {
        val state = ArtifactSettings.getInstance().state
        val component = component ?: return
        component.serveLibraries.selectedItem = state.serveLibrariesMode()
        component.downloadFromPublicRepositories.isSelected = state.downloadLibrariesFromPublicRepositories
        component.hostFetchLimit.number = state.hostFetchPromptThresholdMb
    }

    override fun disposeUIResources() {
        component = null
    }
}
