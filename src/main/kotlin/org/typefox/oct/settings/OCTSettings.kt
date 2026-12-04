package org.typefox.oct.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.JBIntSpinner
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent
import javax.swing.JPanel


class OCTSettingsConfigurable : Configurable {
  private var octSettingsComponent: OCTSettingsComponent? = null

  override fun createComponent(): JComponent {
    octSettingsComponent = OCTSettingsComponent()
    return octSettingsComponent!!.getPanel()!!
  }

  override fun isModified(): Boolean {
    val state = OCTSettings.getInstance().state
    val component = octSettingsComponent ?: return false
    return component.serverAddressField.text != state.defaultServerURL ||
      component.shareJvmProjectModel.isSelected != state.shareJvmProjectModel ||
      component.serveLibraries.selectedItem != state.serveLibrariesMode() ||
      component.useHostProjectModel.isSelected != state.useHostProjectModel ||
      component.downloadFromPublicRepositories.isSelected != state.downloadLibrariesFromPublicRepositories ||
      component.hostFetchLimit.number != state.hostFetchPromptThresholdMb
  }

  override fun apply() {
    val state = OCTSettings.getInstance().state
    val component = octSettingsComponent ?: return
    state.defaultServerURL = component.serverAddressField.text
    state.shareJvmProjectModel = component.shareJvmProjectModel.isSelected
    state.serveLibrariesToGuests = (component.serveLibraries.selectedItem as ServeLibrariesMode).name
    state.useHostProjectModel = component.useHostProjectModel.isSelected
    state.downloadLibrariesFromPublicRepositories = component.downloadFromPublicRepositories.isSelected
    state.hostFetchPromptThresholdMb = component.hostFetchLimit.number
  }

  override fun getDisplayName(): String {
    return "Open Collaboration Tools"
  }

  override fun disposeUIResources() {
    octSettingsComponent = null
  }

  override fun reset() {
    val state: OCTSettings.State = OCTSettings.getInstance().state
    val component = octSettingsComponent ?: return
    component.serverAddressField.text = state.defaultServerURL
    component.shareJvmProjectModel.isSelected = state.shareJvmProjectModel
    component.serveLibraries.selectedItem = state.serveLibrariesMode()
    component.useHostProjectModel.isSelected = state.useHostProjectModel
    component.downloadFromPublicRepositories.isSelected = state.downloadLibrariesFromPublicRepositories
    component.hostFetchLimit.number = state.hostFetchPromptThresholdMb
  }

}

class OCTSettingsComponent {
  val serverAddressField = JBTextField()
  val shareJvmProjectModel = JBCheckBox("Share JVM project model with guests")
  val serveLibraries = ComboBox(ServeLibrariesMode.entries.toTypedArray())
  val useHostProjectModel = JBCheckBox("Use host project model when joining")
  val downloadFromPublicRepositories = JBCheckBox("Download libraries from public repositories")
  val hostFetchLimit = JBIntSpinner(50, 0, 100_000, 10)

  private var myMainPanel: JPanel? = FormBuilder.createFormBuilder()
    .addLabeledComponent("Default server address", serverAddressField, 1)
    .addComponent(TitledSeparator("JVM Project Model and Libraries"))
    .addComponent(shareJvmProjectModel)
    .addLabeledComponent("Serve libraries to guests", serveLibraries)
    .addComponent(useHostProjectModel)
    .addComponent(downloadFromPublicRepositories)
    .addLabeledComponent("Ask before fetching more than (MB) from the host", hostFetchLimit)
    .addComponentFillVertically(JPanel(), 0)
    .getPanel()

  fun getPanel(): JPanel? {
    return myMainPanel
  }
}

@State(name = "org.intellij.sdk.settings.AppSettings",
  storages = [Storage("SdkSettingsPlugin.xml")]
)
class OCTSettings : PersistentStateComponent<OCTSettings.State>  {
  class State {
    var defaultServerURL: String = "https://api.open-collab.tools/"
    var storedUserTokens: Array<String> = arrayOf()

    // JVM project model, see docs/exec-plans/active/jvm-library-sharing.md
    /** Host: answer `jvm/getProjectModel` and broadcast model changes. */
    var shareJvmProjectModel: Boolean = true
    /** Host: a [ServeLibrariesMode] name. */
    var serveLibrariesToGuests: String = ServeLibrariesMode.ASK.name
    /** Guest: ask the host for its project model when joining. */
    var useHostProjectModel: Boolean = true
    /** Guest: download libraries from the built-in public repositories. */
    var downloadLibrariesFromPublicRepositories: Boolean = true
    /** Guest: ask before fetching more than this from the host. */
    var hostFetchPromptThresholdMb: Int = 50

    fun serveLibrariesMode(): ServeLibrariesMode =
      ServeLibrariesMode.entries.firstOrNull { it.name == serveLibrariesToGuests } ?: ServeLibrariesMode.ASK
  }

  private var myState = State()

  companion object  {
    fun getInstance(): OCTSettings {
      return ApplicationManager.getApplication()
        .getService(OCTSettings::class.java)
    }
  }

  override fun getState(): State {
    return myState
  }

  override fun loadState(state: State) {
    myState = state
  }

  fun didStoreUserToken(url: String) {
    var tokenIndex = myState.storedUserTokens.indexOf(url)
    if(tokenIndex == -1) {
      myState.storedUserTokens += url
    }
  }

}




enum class ServeLibrariesMode(private val label: String) {
  ASK("Ask once per session"),
  ALWAYS("Always"),
  NEVER("Never");

  override fun toString(): String = label
}
