package com.ashotn.opencode.relay.settings

import com.ashotn.opencode.relay.OpenCodeChecker
import com.ashotn.opencode.relay.OpenCodeExecutableResolutionState
import com.ashotn.opencode.relay.OpenCodeInfo
import com.ashotn.opencode.relay.OpenCodePlugin
import com.ashotn.opencode.relay.OpenCodeProcessEnvironment
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.*
import com.intellij.ui.table.TableView
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import java.util.concurrent.atomic.AtomicReference
import javax.swing.text.JTextComponent

class OpenCodeSettingsConfigurable(private val project: Project) : BoundConfigurable("OpenCode Relay") {
    private var executablePath = ""
    private var inlineDiffEnabled = true
    private var relayCompanionEnabled = true
    private var relayPromptEnabled = true
    private var autoConnectJetBrainsMcp = true
    private var inlineTerminalEnabled = true
    private var terminalEngine = OpenCodeSettings.TerminalEngine.CLASSIC
    internal lateinit var executablePathField: TextFieldWithBrowseButton
    internal lateinit var environmentModel: ListTableModel<OpenCodeSettings.EnvironmentVariable>
    internal lateinit var environmentTable: TableView<OpenCodeSettings.EnvironmentVariable>
    internal var executableResolver: (String?, Map<String, String>) -> OpenCodeInfo? = OpenCodeChecker::findExecutable

    override fun createPanel(): DialogPanel {
        environmentModel = ListTableModel(
            environmentColumn("Name", { it.name }) { row, value -> row.name = value },
            environmentColumn("Value", { it.value }) { row, value -> row.value = value },
        )
        environmentTable = TableView(environmentModel).apply { preferredScrollableViewportSize = JBUI.size(0, 120) }
        val environmentEditor = ToolbarDecorator.createDecorator(environmentTable)
            .disableUpDownActions()
            .setAddAction { environmentModel.addRow(OpenCodeSettings.EnvironmentVariable()) }
            .setRemoveAction {
                val row = environmentTable.selectedRow
                if (row >= 0) environmentModel.removeRow(row)
            }
            .createPanel()
        loadSettings()
        val settings = OpenCodeSettings.getInstance(project)
        val developmentLauncher = OpenCodeProcessEnvironment.developmentLauncherPath()
        executablePathField = TextFieldWithBrowseButton().apply {
            addBrowseFolderListener(
                project,
                FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                    .withTitle("Select OpenCode V2 Executable"),
            )
        }
        return panel {
            group("OpenCode V2 Client") {
                row("OpenCode path:") {
                    cell(executablePathField).bindText(::executablePath).align(AlignX.FILL)
                        .enabled(developmentLauncher == null)
                }
                row {
                    comment(
                        if (developmentLauncher != null) "Development launcher: $developmentLauncher"
                        else "Leave blank to find OpenCode V2 on PATH. OpenCode manages its shared background server.",
                    )
                }
            }
            group("Environment") {
                row("Variables:") {
                    cell(environmentEditor).align(AlignX.FILL).resizableColumn()
                        .comment("Passed to the client and executable checks. Existing shared servers retain their startup environment.")
                }
                row {
                    comment(
                        if (developmentLauncher != null) "The development launcher enforces its private storage roots."
                        else "Separate work/personal services need distinct state/config roots and native service ports as well as XDG_DATA_HOME.",
                    )
                }
            }
            group("Editor") {
                row {
                    checkBox("Show latest-turn inline diffs")
                        .bindSelected(::inlineDiffEnabled)
                        .comment("Last turn with changes, regardless of Files scope.")
                }
            }
            // Unported settings are read-only: Apply must not overwrite their saved values.
            group("Relay Companion") {
                lateinit var companion: Cell<JBCheckBox>
                row {
                    companion = checkBox("Enable Relay companion")
                        .bindSelected(::relayCompanionEnabled)
                        .comment("Session synchronization and optional prompt guidance, including terminal/SSH continuation. Applied on embedded client start.")
                }
                row {
                    checkBox("Inject JetBrains prompt guidance")
                        .bindSelected(::relayPromptEnabled)
                        .enabledIf(companion.selected)
                        .comment("Adds IDE/version and clickable file-link instructions. Requires the Relay companion; applied on embedded client start.")
                }
            }
            group("JetBrains MCP") {
                row {
                    checkBox("Automatically connect JetBrains MCP")
                        .bindSelected(::autoConnectJetBrainsMcp)
                        .comment("Connects this IDE to the local OpenCode service without editing OpenCode configuration. Requires JetBrains MCP Server with Streamable HTTP enabled.")
                }
            }
            group("Terminal") {
                row { checkBox("Show embedded terminal").bindSelected(::inlineTerminalEnabled) }
                buttonsGroup("Terminal engine:") {
                    row { radioButton("Classic", OpenCodeSettings.TerminalEngine.CLASSIC) }
                    row {
                        radioButton("Reworked", OpenCodeSettings.TerminalEngine.REWORKED)
                            .enabled(isReworkedTerminalSupported())
                            .comment("Requires IntelliJ Platform 2026.2 or newer.")
                    }
                }.bind(::terminalEngine)
            }
            group("Diagnostics") {
                row {
                    checkBox("Enable diff trace logging")
                        .bindSelected({ settings.diffTraceEnabled }, {})
                        .enabled(false)
                        .comment("Awaiting V2 support. Saved value retained.")
                }
                row {
                    checkBox("Include historical diffs in trace")
                        .bindSelected({ settings.diffTraceHistoryEnabled }, {})
                        .enabled(false)
                        .comment("Awaiting V2 support. Saved value retained.")
                }
            }
            group("Links") {
                row("GitHub:") {
                    cell(HyperlinkLabel("https://github.com/AshotN/OpenCode-Relay").apply {
                        addHyperlinkListener { BrowserUtil.browse("https://github.com/AshotN/OpenCode-Relay") }
                    })
                }
            }
        }
    }

    override fun reset() {
        if (::environmentTable.isInitialized) environmentTable.cellEditor?.cancelCellEditing()
        loadSettings()
        super.reset()
    }

    override fun isModified(): Boolean =
        super.isModified() || environmentVariables() != OpenCodeSettings.getInstance(project).serverEnvironmentVariables

    override fun apply() {
        val settings = OpenCodeSettings.getInstance(project)
        val plugin = OpenCodePlugin.getInstance(project)
        val oldSettings = settings.snapshot()
        val newPath = executablePathField.text.trim()
        environmentTable.cellEditor?.stopCellEditing()
        val newEnvironment = environmentVariables()
        if (newEnvironment.any { '=' in it.name || '\u0000' in it.name || '\u0000' in it.value }) {
            throw ConfigurationException("Environment variable names cannot contain '=' or NUL; values cannot contain NUL.")
        }
        if (newEnvironment.map { it.name.uppercase() }.distinct().size != newEnvironment.size) {
            throw ConfigurationException("Environment variable names must be unique.")
        }

        var resolution: OpenCodeExecutableResolutionState? = null
        if (newPath != settings.executablePath || newEnvironment != settings.serverEnvironmentVariables) {
            val detected = detectExecutableInfo(
                newPath.takeIf(String::isNotBlank),
                newEnvironment.associate { it.name to it.value },
            )
            if (newPath.isNotBlank() && detected == null) {
                throw ConfigurationException("Could not validate OpenCode V2. Check the executable path.")
            }
            resolution = detected?.let(OpenCodeExecutableResolutionState::Resolved)
                ?: OpenCodeExecutableResolutionState.NotFound
        }
        super.apply()
        settings.executablePath = newPath
        settings.serverEnvironmentVariables = newEnvironment
        settings.inlineDiffEnabled = inlineDiffEnabled
        settings.relayCompanionEnabled = relayCompanionEnabled
        settings.relayPromptEnabled = relayPromptEnabled
        settings.autoConnectJetBrainsMcp = autoConnectJetBrainsMcp
        settings.inlineTerminalEnabled = inlineTerminalEnabled
        settings.terminalEngine = terminalEngine
        resolution?.let(plugin::setExecutableResolutionState)
        val newSettings = settings.snapshot()
        if (oldSettings != newSettings) {
            project.messageBus.syncPublisher(OpenCodeSettingsChangedListener.TOPIC)
                .onSettingsChanged(oldSettings, newSettings)
        }
    }

    private fun detectExecutableInfo(
        userProvidedPath: String?,
        environmentVariables: Map<String, String>,
    ): OpenCodeInfo? {
        val detected = AtomicReference<OpenCodeInfo?>()
        ProgressManager.getInstance().runProcessWithProgressSynchronously(
            { detected.set(executableResolver(userProvidedPath, environmentVariables)) },
            "Resolving OpenCode V2...", false, project,
        )
        return detected.get()
    }

    private fun loadSettings() {
        val settings = OpenCodeSettings.getInstance(project)
        executablePath = settings.executablePath
        inlineDiffEnabled = settings.inlineDiffEnabled
        relayCompanionEnabled = settings.relayCompanionEnabled
        relayPromptEnabled = settings.relayPromptEnabled
        autoConnectJetBrainsMcp = settings.autoConnectJetBrainsMcp
        inlineTerminalEnabled = settings.inlineTerminalEnabled
        terminalEngine = settings.terminalEngine
        if (::environmentModel.isInitialized) environmentModel.setItems(settings.serverEnvironmentVariables)
    }

    private fun environmentVariables(): List<OpenCodeSettings.EnvironmentVariable> {
        val rows = environmentModel.items.map { it.copy() }
        if (environmentTable.isEditing) {
            val value = (environmentTable.editorComponent as? JTextComponent)?.text
            val row = rows.getOrNull(environmentTable.editingRow)
            if (row != null && value != null) {
                if (environmentTable.editingColumn == 0) row.name = value else row.value = value
            }
        }
        return rows.map { it.copy(name = it.name.trim()) }.filter { it.name.isNotEmpty() }
    }

    private fun environmentColumn(
        title: String,
        read: (OpenCodeSettings.EnvironmentVariable) -> String,
        write: (OpenCodeSettings.EnvironmentVariable, String) -> Unit,
    ): ColumnInfo<OpenCodeSettings.EnvironmentVariable, String> =
        object : ColumnInfo<OpenCodeSettings.EnvironmentVariable, String>(title) {
            override fun valueOf(item: OpenCodeSettings.EnvironmentVariable): String = read(item)
            override fun isCellEditable(item: OpenCodeSettings.EnvironmentVariable): Boolean = true
            override fun setValue(item: OpenCodeSettings.EnvironmentVariable, value: String?) =
                write(item, value.orEmpty())
        }
}
