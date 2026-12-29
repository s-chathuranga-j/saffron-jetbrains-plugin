package ai.saffron.jetbrains.run

import ai.saffron.jetbrains.ui.SaffronStatusService
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogBuilder
import com.intellij.openapi.ui.Messages
import ai.saffron.jetbrains.ui.FLAGGABLE_NOTES
import ai.saffron.jetbrains.ui.includeFlaggedArgs
import ai.saffron.jetbrains.ui.LiveNote
import ai.saffron.jetbrains.ui.liveRuns
import ai.saffron.jetbrains.ui.runText
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBCheckBox
import java.awt.GridLayout
import java.nio.file.Path
import javax.swing.JLabel
import javax.swing.JPanel

/** Runs a Saffron configuration from anywhere in the plugin (tool window buttons). */
object SaffronRunner {

    /**
     * Whether [c] may start while another run goes in its project, wherever that was started: asked, as the runner's
     * own UI and the VS Code extension ask.
     * Known limit: a run says it goes once Node has started, so a second click in that half second is not asked about.
     */
    fun mayRunBeside(c: SaffronRunConfiguration): Boolean {
        // A plan runs nothing.
        if (Regex("(^|\\s)--plan(\\s|$)").containsMatchIn(c.extraArgs)) return true
        val root = Path.of(c.resolvedWorkingDirectory ?: return true)
        val app = ApplicationManager.getApplication()
        // Launches come on the UI thread: the notes and this machine's name are read off it.
        val runs = if (app.isDispatchThread) ProgressManager.getInstance().runProcessWithProgressSynchronously(ThrowableComputable<List<LiveNote>, RuntimeException> { liveRuns(root) }, "Looking for Saffron Runs", false, c.project) else liveRuns(root)
        if (runs.isEmpty()) return true
        var answer = Messages.CANCEL
        app.invokeAndWait {
            // The dialog draws HTML: an Outline run by its name has <words> in its command.
            answer = Messages.showOkCancelDialog(
                c.project,
                runs.joinToString("") { "Going now: ${StringUtil.escapeXmlEntities(runText(it))}.\n" } + "Runs at once share the app, its data, the recordings and the report, so each can fail on what the other changes.",
                "A Run Is Going in This Project",
                "Run Anyway",
                "Cancel",
                Messages.getWarningIcon(),
            )
        }
        return answer == Messages.OK
    }

    /**
     * The name [prepare] gives [name], past any saved configuration of it
     * ("Saffron: <name>"), and the temporary configuration there it would reuse.
     */
    fun slot(project: Project, name: String): Pair<String, RunnerAndConfigurationSettings?> {
        val runManager = RunManager.getInstance(project)
        var label = name
        var found = runManager.findConfigurationByTypeAndName(SaffronConfigurationType.INSTANCE, label)
        while (found != null && !found.isTemporary) {
            label = "Saffron: $label"
            found = runManager.findConfigurationByTypeAndName(SaffronConfigurationType.INSTANCE, label)
        }
        return label to found
    }

    /**
     * Asked before `saffron accept --all`, as the VS Code extension asks: it accepts what is pending when it runs, unread.
     * The extra arguments to run it with ("" for plain --all, or --include-flagged past the notes ticked), or null for nothing.
     */
    fun confirmAcceptAll(project: Project): String? {
        val choice = Messages.showDialog(
            project,
            "Accept every pending proposal that saffron accept --all takes? It accepts what is pending when it runs, including proposals you have not reviewed.",
            "Accept All Proposals",
            arrayOf("Accept All", "Accept All, Past Notes I Name…", "Cancel"),
            0,
            Messages.getWarningIcon(),
        )
        if (choice == 0) return ""
        if (choice != 1) return null
        // Each note named, never all at once, never a database check repaired (saffron-ai 1.6.0 --include-flagged).
        val boxes = FLAGGABLE_NOTES.map { JBCheckBox(it.removeSuffix(":")) }
        val panel = JPanel(GridLayout(0, 1)).apply {
            add(JLabel("Also accept proposals held only by the notes ticked. Tick only notes you have read in each proposal's diff."))
            boxes.forEach { add(it) }
            add(JLabel("A healed database check is accepted by file."))
        }
        val builder = DialogBuilder(project).title("Accept All, Also Past These Notes").centerPanel(panel)
        builder.addOkAction().setText("Accept All")
        builder.addCancelAction()
        if (!builder.showAndGet()) return null
        return includeFlaggedArgs(FLAGGABLE_NOTES.filterIndexed { i, _ -> boxes[i].isSelected })
    }

    fun execute(project: Project, name: String, configure: (SaffronRunConfiguration) -> Unit) {
        ProgramRunnerUtil.executeConfiguration(prepare(project, name, configure), DefaultRunExecutor.getRunExecutorInstance())
    }

    /** [name] of a run on a chosen environment: one of its own for each, so that Rerun in a Run tab stays on the environment it ran on. */
    fun onEnvironment(name: String, environment: String): String = if (environment.isBlank()) name else "$name on $environment"

    /** A tool window run (all, ticked files, tags) on the shown project's chosen environment. */
    fun executeRun(project: Project, name: String, configure: (SaffronRunConfiguration) -> Unit) {
        val service = SaffronStatusService.getInstance(project)
        val environment = service.environmentFor(service.root)
        execute(project, onEnvironment(name, environment)) {
            it.environment = environment
            configure(it)
        }
    }

    /**
     * The named configuration, reset and then configured. It is reused by
     * name, so without the reset a switch set by an earlier button (rerecord,
     * extra arguments) would carry into this one unseen. Only a temporary one
     * is reused: a saved configuration of that name is the user's and is
     * never reset, so the button gets its own under "Saffron: <name>".
     */
    fun prepare(project: Project, name: String, configure: (SaffronRunConfiguration) -> Unit): RunnerAndConfigurationSettings {
        val runManager = RunManager.getInstance(project)
        val type = SaffronConfigurationType.INSTANCE
        val (label, found) = slot(project, name)
        val settings = found
            ?: runManager.createConfiguration(label, type.factory).also {
                it.isTemporary = true
                runManager.addConfiguration(it)
            }
        val c = settings.configuration as SaffronRunConfiguration
        c.command = "run"
        c.paths = ""
        c.tags = ""
        c.replayOnly = false
        c.headed = false
        c.rerecord = false
        c.environment = ""
        c.extraArgs = ""
        c.scenario = null
        c.scenarioIndex = -1
        val service = SaffronStatusService.getInstance(project)
        c.workingDirectory = service.root.toString()
        // The project's Platform choice, where the project sets it up: every tool window run passes it.
        c.platform = service.platformFor(service.root)
        configure(c)
        // An accept, reject, export or eject is never the selected configuration: the Run button would repeat it on
        // whatever is pending then, push a branch again, or write specs again.
        // A prune too: after its confirmation it carries --yes, and Run would delete what is orphaned then, unasked.
        val once = c.command in setOf("accept", "reject", "export", "eject", "prune")
        if (!once) runManager.selectedConfiguration = settings
        // Nor is it repeated by the Run tab's Rerun or from the configuration list: a prune --yes or accept --all
        // would act on whatever is orphaned or pending then, unasked. It launches once, and its
        // temporary configuration goes when the process ends.
        c.once = once
        c.launched = false
        return settings
    }

    /** Whether [c] may launch now: not a second launch of a one-time action (Rerun in its Run tab). */
    fun mayLaunch(c: SaffronRunConfiguration): Boolean = !(c.once && c.launched)

    /** [c] launched as [handler]: a one-time action's temporary configuration leaves the configuration list when it ends. */
    fun launched(c: SaffronRunConfiguration, handler: ProcessHandler) {
        if (!c.once) return
        c.launched = true
        val runManager = RunManager.getInstance(c.project)
        val settings = runManager.findSettings(c)?.takeIf { it.isTemporary } ?: return
        handler.addProcessListener(object : ProcessListener {
            override fun processTerminated(event: ProcessEvent) {
                ApplicationManager.getApplication().invokeLater({ if (runManager.findSettings(c) === settings) runManager.removeConfiguration(settings) }, c.project.disposed)
            }
        })
    }
}
