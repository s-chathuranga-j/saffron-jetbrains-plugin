package ai.saffron.jetbrains.run

import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.options.SettingsEditor
import ai.saffron.jetbrains.ui.SaffronProjectScan
import ai.saffron.jetbrains.ui.SaffronStatusService
import com.intellij.openapi.project.Project
import java.io.File
import java.nio.file.Path

/**
 * A Saffron run configuration: `saffron run` over files, folders and tags
 * (with replay-only, headed and re-record switches), `saffron report`,
 * `saffron trace` for a scenario, `saffron accept` or `reject`, or
 * `saffron prune`. Output goes to the Run tool window.
 */
class SaffronRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    LocatableConfigurationBase<SaffronRunOptions>(project, factory, name) {

    public override fun getOptions(): SaffronRunOptions = super.getOptions() as SaffronRunOptions

    var command: String
        get() = options.command?.takeIf { it.isNotBlank() } ?: "run"
        set(value) { options.command = value }

    var paths: String
        get() = options.paths ?: ""
        set(value) { options.paths = value }

    var tags: String
        get() = options.tags ?: ""
        set(value) { options.tags = value }

    var replayOnly: Boolean
        get() = options.replayOnly
        set(value) { options.replayOnly = value }

    var headed: Boolean
        get() = options.headed
        set(value) { options.headed = value }

    var rerecord: Boolean
        get() = options.rerecord
        set(value) { options.rerecord = value }

    /** `saffron run --platform`: "ios" or "android", or blank for every platform saffron.config.json sets up. */
    var platform: String
        get() = options.platform?.trim() ?: ""
        set(value) { options.platform = value }

    /** `saffron run --env`: one of the environments saffron.config.json names, or blank for its default. */
    var environment: String
        get() = options.environment?.trim() ?: ""
        set(value) { options.environment = value }

    var extraArgs: String
        get() = options.extraArgs ?: ""
        set(value) { options.extraArgs = value }

    /** The scenario a `file:LINE` target runs, by name, so its line is found again at launch (null when blank). */
    var scenario: String?
        get() = options.scenario
        set(value) { options.scenario = value }

    /** The [scenario]'s place among the file's scenarios of that name; -1 when the target is no by-line scenario. */
    var scenarioIndex: Int
        get() = options.scenarioIndex
        set(value) { options.scenarioIndex = value }

    /** A tool window action it asked about (an accept, reject, prune, export or eject): it launches once. Never saved. */
    @Transient var once = false
    @Transient internal var launched = false

    /** Null when blank: the IDE project directory. */
    var workingDirectory: String?
        get() = options.workingDirectory?.takeIf { it.isNotBlank() }
        set(value) { options.workingDirectory = value ?: "" }

    /** Where the command runs: a relative working directory is taken from the project directory. */
    val resolvedWorkingDirectory: String?
        get() {
            val dir = workingDirectory ?: return project.basePath
            val base = project.basePath ?: return dir
            return runCatching { Path.of(base).resolve(dir).normalize().toString() }.getOrDefault(dir)
        }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = SaffronSettingsEditor()

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        SaffronCommandLineState(this, environment)

    override fun checkConfiguration() {
        if (command !in SaffronCommand.COMMANDS) {
            // From the list itself, so a command added there is never left out here.
            val known = SaffronCommand.COMMANDS
            throw RuntimeConfigurationError("Unknown Saffron command \"$command\"; use ${known.dropLast(1).joinToString(", ")} or ${known.last()}")
        }
        val dir = resolvedWorkingDirectory ?: throw RuntimeConfigurationError("The project has no directory to run in")
        if (!File(dir).isDirectory) throw RuntimeConfigurationError("The working directory $dir does not exist")
        // The runner refuses a platform its config does not set up (exit 2): said here, before it starts.
        // From what the plugin loaded: the config is read again only to word a refusal.
        if (command == "run" && platform.isNotBlank() && platform !in SaffronStatusService.getInstance(project).platformsOf(Path.of(dir)).orEmpty()) {
            throw RuntimeConfigurationError(SaffronProjectScan.platformProblem(Path.of(dir), platform) ?: "--platform $platform: saffron.config.json does not set it up")
        }
        // Said here too: a name that is gone, and a runner that would take the name to the top address and its setup
        // commands. The launch checks both again, from the disk (SaffronCommand.forConfiguration).
        if (command == "run") SaffronStatusService.getInstance(project).environmentsOf(Path.of(dir))?.problem(environment)?.let { throw RuntimeConfigurationError(it) }
    }

    override fun suggestedName(): String = SaffronCommand.describe(this)
}
