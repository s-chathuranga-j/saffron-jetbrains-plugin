package ai.saffron.jetbrains.run

import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.RawCommandLineEditor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent
import javax.swing.JPanel

/** The form shown for a Saffron configuration in Run/Debug Configurations. */
class SaffronSettingsEditor : SettingsEditor<SaffronRunConfiguration>() {

    private val command = ComboBox(SaffronCommand.COMMANDS.toTypedArray())
    private val paths = JBTextField()
    private val tags = JBTextField()
    private val replayOnly = JBCheckBox("Replay only, no AI (cache misses and failures go red)")
    private val headed = JBCheckBox("Headed browser")
    private val rerecord = JBCheckBox("Re-record the selected scenarios (discards their committed caches)")
    /** "" (All), "ios" or "android": only what the working directory's saffron.config.json sets up is offered. */
    private val platform = ComboBox<String>().apply {
        renderer = com.intellij.ui.SimpleListCellRenderer.create("") { PLATFORM_LABELS[it] ?: it }
    }
    private val platformLabel = JBLabel("Platform:")
    /** "" (the default) or one of the working directory's named environments. */
    private val environment = ComboBox<String>().apply {
        renderer = com.intellij.ui.SimpleListCellRenderer.create("") { it.ifBlank { "Default" } }
    }
    private val environmentLabel = JBLabel("Environment:")
    private val extraArgs = RawCommandLineEditor()
    private val workingDirectory = JBTextField()

    private val pathsLabel = JBLabel()

    private val panel: JPanel = FormBuilder.createFormBuilder()
        .addLabeledComponent("Command:", command)
        .addLabeledComponent(pathsLabel, paths)
        .addTooltip("Relative to the project root, separated by spaces; put a path that contains a space in double quotes. run: feature files or folders, blank runs the configured test folder (features in saffron.config.json). accept / reject: proposal files, blank means --all. trace: one scenario name, or feature:scenario, quotes optional; blank opens every traced scenario. login: the provider (claude, codex, antigravity or cursor), blank checks the configured one. eject: feature files, blank ejects every one. export and ui read none.")
        .addLabeledComponent("Tags:", tags)
        .addTooltip("A list of tags, any of which runs a scenario (for example @smoke,@checkout), or an expression (for example \"@e2e and not @wip\").")
        .addComponent(replayOnly)
        .addComponent(headed)
        .addComponent(rerecord)
        .addLabeledComponent(platformLabel, platform)
        .addTooltip("The platform @mobile scenarios run on (saffron run --platform), with the browser and API scenarios beside them. Files or a scenario whose scenarios are all tagged for the other platform only run on their own platform. All passes nothing. Shown when saffron.config.json has a mobile block.")
        .addLabeledComponent(environmentLabel, environment)
        .addTooltip("The environment to run on (saffron run --env): its address, its .env file, its test data and its setup commands. Default passes nothing. Shown when saffron.config.json has environments.")
        .addLabeledComponent("Extra arguments:", extraArgs)
        .addTooltip("Anything else saffron accepts, for example --strict or --workers 4.")
        .addLabeledComponent("Working directory:", workingDirectory)
        .addTooltip("The Saffron project to run in, the folder holding saffron.config.json. Blank means the project directory.")
        .panel

    init {
        command.addActionListener { updateEnabled() }
        updateEnabled()
    }

    private fun updateEnabled() {
        val selected = command.selectedItem
        // One field, named for what the chosen command reads from it.
        pathsLabel.text = when (selected) {
            "trace" -> "Scenario:"
            "accept", "reject" -> "Proposal files:"
            "login" -> "Provider:"
            "eject" -> "Feature files:"
            else -> "Files or folders:"
        }
        // export reads no paths: its extra arguments (--branch) say where the bundle goes.
        paths.isEnabled = selected !in setOf("report", "prune", "export", "ui")
        for (c in listOf(tags, replayOnly, headed, rerecord, platform, environment)) c.isEnabled = selected == "run"
    }

    override fun resetEditorFrom(c: SaffronRunConfiguration) {
        command.selectedItem = c.command
        paths.text = c.paths
        tags.text = c.tags
        replayOnly.isSelected = c.replayOnly
        headed.isSelected = c.headed
        rerecord.isSelected = c.rerecord
        // The configured platforms, and a value the config no longer sets up so checkConfiguration can say so.
        val configured = c.resolvedWorkingDirectory?.let { ai.saffron.jetbrains.ui.SaffronStatusService.getInstance(c.project).platformsOf(java.nio.file.Path.of(it)) }
        platform.model = javax.swing.DefaultComboBoxModel((listOf("") + configured.orEmpty() + listOf(c.platform)).distinct().toTypedArray())
        platform.selectedItem = c.platform
        val shown = configured != null || c.platform.isNotBlank()
        platformLabel.isVisible = shown
        platform.isVisible = shown
        val named = c.resolvedWorkingDirectory?.let { ai.saffron.jetbrains.ui.SaffronStatusService.getInstance(c.project).environmentsOf(java.nio.file.Path.of(it)) }
        environment.model = javax.swing.DefaultComboBoxModel((listOf("") + named?.names.orEmpty() + listOf(c.environment)).distinct().toTypedArray())
        environment.selectedItem = c.environment
        environmentLabel.isVisible = named != null || c.environment.isNotBlank()
        environment.isVisible = environmentLabel.isVisible
        extraArgs.text = c.extraArgs
        workingDirectory.text = c.workingDirectory ?: ""
        updateEnabled()
    }

    override fun applyEditorTo(c: SaffronRunConfiguration) {
        c.command = command.selectedItem as String
        // Paths typed by hand target what they say: a stored scenario would move a typed line to it at launch.
        if (paths.text.trim() != c.paths) c.scenarioIndex = -1
        c.paths = paths.text.trim()
        c.tags = tags.text.trim()
        c.replayOnly = replayOnly.isSelected
        c.headed = headed.isSelected
        c.rerecord = rerecord.isSelected
        c.platform = (platform.selectedItem as? String).orEmpty()
        c.environment = (environment.selectedItem as? String).orEmpty()
        c.extraArgs = extraArgs.text.trim()
        c.workingDirectory = workingDirectory.text.trim()
    }

    override fun createEditor(): JComponent = panel
}

/** How a platform reads in a choice: blank is every platform. */
internal val PLATFORM_LABELS = mapOf("" to "All", "ios" to "iOS", "android" to "Android")
