package ai.saffron.jetbrains.ui

import ai.saffron.jetbrains.run.SaffronCommand
import ai.saffron.jetbrains.run.SaffronRunConfiguration
import ai.saffron.jetbrains.run.SaffronRunner
import com.intellij.execution.ExecutionListener
import com.intellij.execution.ExecutionManager
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.ui.CheckBoxList
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.Alarm
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Duration
import java.time.Instant
import javax.swing.BoxLayout
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/**
 * Feature files with checkboxes, a search field, replay-only / headed
 * switches, and the latest run's totals. Every button runs a Saffron run
 * configuration, so output lands in the Run tool window and the
 * configuration stays in the run widget for re-runs.
 */
class SaffronPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true) {

    private val list = CheckBoxList<SaffronFile>().apply { accessibleContext.accessibleName = "Feature files" }
    private val search = SearchTextField(false).apply {
        textEditor.emptyText.text = "Search feature files"
        textEditor.accessibleContext.accessibleName = "Search feature files"
    }
    private val replayOnly = JBCheckBox("Replay only (no AI)")
    private val headed = JBCheckBox("Headed browser")
    /** The project's Platform choice ("" All, "ios", "android"), shown with a mobile block; every Saffron run started here passes it. */
    internal val platform = object : com.intellij.openapi.ui.ComboBox<String>() {
        // Its own width in the options row, not the rest of the row.
        override fun getMaximumSize() = preferredSize
    }.apply {
        renderer = com.intellij.ui.SimpleListCellRenderer.create("") { ai.saffron.jetbrains.run.PLATFORM_LABELS[it] ?: it }
        accessibleContext.accessibleName = "Platform"
        toolTipText = "The platform @mobile scenarios run on: saffron run --platform, with the browser and API scenarios beside them. A scenario tagged for the other platform only still runs on its own platform when run alone or by file. All passes nothing."
        isVisible = false
    }
    private val platformLabel = JBLabel("Platform:").apply { isVisible = false }
    /** Set while [showPlatforms] refills [platform]: its events are not the user's choice. */
    private var fillingPlatforms = false
    /** The shown project's Environment choice ("" the default), shown where saffron.config.json has `environments`. */
    internal val environment = object : com.intellij.openapi.ui.ComboBox<String>() {
        override fun getMaximumSize() = preferredSize
    }.apply {
        renderer = com.intellij.ui.SimpleListCellRenderer.create("") { environments?.label(it, service.latest.status?.environment) ?: it }
        accessibleContext.accessibleName = "Environment"
        toolTipText = "The environment for the runs you start in this window, above a scenario or with a right-click (saffron run --env): its address, its .env file, its test data and its setup commands. A saved run configuration uses its own. One of them records and heals, the others replay with no AI. Export, eject and the runner UI do not follow this choice."
    }
    private val environmentRow = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        border = JBUI.Borders.empty(0, 6, 4, 6)
        isVisible = false
    }
    private var environments: SaffronEnvironments? = null
    private var fillingEnvironments = false
    private val status = JBLabel()
    private val pending = JBLabel()
    private val hint = JBLabel()
    private val refreshAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, parent)
    /** Disposed with the panel: work it started off the UI thread then touches it no more. */
    private val alive = com.intellij.openapi.util.Disposer.newCheckedDisposable(parent)
    private var all: List<SaffronFile> = emptyList()
    /** The ticked files' paths, kept while the search hides them. */
    private val checked = mutableSetOf<String>()
    private var state: SaffronProjectState? = null
    /** Pending review from the status: listed proposals plus unreadable ones; null until it loads. */
    private var pendingFromStatus: Int? = null
    /** Of those, the ones Accept All leaves for review by file (unreadable ones too); 0 until the status loads. */
    private var heldFromStatus = 0
    /** Files the runner's status says do not parse (an Examples table with no rows, ...): it runs none of their scenarios. */
    private var brokenFromStatus: Set<String> = emptySet()
    /** Per file, the scenarios whose recording the runner's status says cannot be read: the next run fails them. */
    private var unreadableFromStatus: Map<String, List<StatusScenario>> = emptyMap()
    private var scannedRoot: java.nio.file.Path? = null
    /** The root the files on screen were scanned for. */
    private var shownRoot: java.nio.file.Path? = null
    /** Why the latest scan failed; null while one is running or after one landed. */
    private var scanError: String? = null
    /** Bumped by every scan: only the latest one, for the current root, may publish. */
    private val scanGeneration = java.util.concurrent.atomic.AtomicInteger()
    private val service = SaffronStatusService.getInstance(project)

    init {
        toolbar = buildToolbar()
        setContent(buildContent())
        list.setEmptyText("No .saffron or .feature files found under the project")
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val index = list.locationToIndex(e.point)
                if (index >= 0) list.getItemAt(index)?.let(::open)
            }
        })
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = applyFilter()
        })
        val connection = project.messageBus.connect(parent)
        connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val root = FileUtil.toSystemIndependentName(service.root.toString()).trimEnd('/') + "/"
                // The test folder too, which may sit outside the project ("features": "../e2e"): a file added there
                // is listed without Refresh.
                val features = state?.featuresDir?.let { FileUtil.toSystemIndependentName(it.toString()).trimEnd('/') + "/" }
                if (events.any { e ->
                        (e.path.startsWith(root) || (features != null && e.path.startsWith(features))) &&
                            // The config's `features` decides which folder is listed.
                            // A nested project's config too, and a folder deleted, moved or renamed that may hold one.
                            // A folder created or copied in too: the VFS reports a new folder alone, never the feature files in it.
                            (e.path.endsWith("/saffron.config.json") || ((e is VFileDeleteEvent || e is VFileMoveEvent || e is VFilePropertyChangeEvent || e is VFileCopyEvent) && e.file?.isDirectory == true) || (e is VFileCreateEvent && e.isDirectory) || e.path.endsWith(".saffron") || e.path.endsWith(".feature") || e.path.contains("/.saffron/")) &&
                            !runOutput(e.path)
                    }
                ) scheduleRefresh()
            }
        })
        connection.subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
            override fun processTerminated(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler, exitCode: Int) {
                if (env.runProfile is SaffronRunConfiguration) scheduleRefresh()
            }
        })
        connection.subscribe(SaffronStatusService.TOPIC, StatusListener { load ->
            pendingFromStatus = load.status?.let { it.proposals.size + it.unreadableProposals.size }
            heldFromStatus = load.status?.let { st -> st.proposals.count { it.heldFromAcceptAll } + st.unreadableProposals.size } ?: 0
            brokenFromStatus = load.status?.features?.filter { it.error != null }?.map { it.path }?.toSet() ?: emptySet()
            unreadableFromStatus = load.status?.features?.associate { f -> f.path to f.scenarios.filter { it.cacheState == "invalid" } }?.filterValues { it.isNotEmpty() } ?: emptyMap()
            // Another project chosen, or another test folder: its files, not the last one's.
            if (service.root != scannedRoot ||
                SaffronProjectScan.testFolderMoved(service.root, state?.featuresDir, load.status?.featuresDir)
            ) scan() else state?.let(::show)
        })
        refresh()
    }

    private fun buildToolbar(): JPanel {
        val group = DefaultActionGroup(
            action("Run All", "saffron run over every feature file", AllIcons.Actions.RunAll) { runAll() },
            action("Run Selected", "saffron run over the checked files", AllIcons.Actions.Execute) { runSelected() },
            action("Open Report", "Open the latest HTML report in the browser", AllIcons.Actions.Preview) { openReport() },
            action("Accept All Proposals", FILES_ACCEPT_ALL_TIP, AllIcons.Actions.Commit) { acceptAll() },
            action("Refresh", "Rescan feature files and the latest report", AllIcons.Actions.Refresh) { refresh() },
        )
        val toolbar = ActionManager.getInstance().createActionToolbar("SaffronToolWindow", group, true)
        toolbar.targetComponent = this
        return JPanel(BorderLayout()).apply { add(toolbar.component, BorderLayout.CENTER) }
    }

    private fun action(text: String, description: String, icon: javax.swing.Icon, run: () -> Unit): AnAction =
        object : DumbAwareAction(text, description, icon) {
            override fun actionPerformed(e: AnActionEvent) = run()
        }

    private fun buildContent(): JPanel {
        val options = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            border = JBUI.Borders.empty(4, 6)
            add(replayOnly)
            add(javax.swing.Box.createHorizontalStrut(12))
            add(headed)
            add(javax.swing.Box.createHorizontalStrut(12))
            add(platformLabel)
            add(javax.swing.Box.createHorizontalStrut(4))
            add(platform)
        }
        platform.addActionListener { if (!fillingPlatforms) service.platform = (platform.selectedItem as? String).orEmpty() }
        environment.addActionListener { if (!fillingEnvironments) service.chooseEnvironment(shownRoot ?: service.root, (environment.selectedItem as? String).orEmpty()) }
        environmentRow.apply {
            add(JBLabel("Environment:").apply { labelFor = environment })
            add(javax.swing.Box.createHorizontalStrut(4))
            add(environment)
            add(javax.swing.Box.createHorizontalGlue())
        }
        val top = JPanel(BorderLayout()).apply {
            add(options, BorderLayout.NORTH)
            add(environmentRow, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply { border = JBUI.Borders.empty(0, 6, 4, 6); add(search, BorderLayout.CENTER) }, BorderLayout.SOUTH)
        }
        val bottom = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(6)
            add(status)
            add(pending)
            add(hint)
        }
        for (label in listOf(status, pending, hint)) label.foreground = UIUtil.getContextHelpForeground()
        return JPanel(BorderLayout()).apply {
            add(top, BorderLayout.NORTH)
            add(JBScrollPane(list), BorderLayout.CENTER)
            add(bottom, BorderLayout.SOUTH)
        }
    }

    // ---------------------------------------------------------------- actions

    private fun runAll() = SaffronRunner.executeRun(project, "Saffron: run all") {
        it.command = "run"; it.paths = ""; it.tags = ""; it.replayOnly = replayOnly.isSelected; it.headed = headed.isSelected
    }

    private fun runSelected() {
        // Files scanned for another project would resolve against this one's root.
        if (shownRoot != service.root) {
            hint.text = scanError ?: "Still loading this project's files: try again in a moment."
            return
        }
        syncTicks()
        val selected = all.filter { it.relativePath in checked }
        if (selected.isEmpty()) {
            hint.text = "Tick one or more files first, or use Run All."
            return
        }
        val paths = SaffronCommand.joinPaths(selected.map { it.relativePath })
        // Named by its path: login.saffron in two folders would share one temporary configuration, and Rerun in
        // the first one's Run tab would run the second.
        val name = if (selected.size == 1) "Run ${selected[0].relativePath}" else "Saffron: run ${selected.size} files"
        SaffronRunner.executeRun(project, name) {
            it.command = "run"; it.paths = paths; it.tags = ""; it.replayOnly = replayOnly.isSelected; it.headed = headed.isSelected
        }
    }

    private fun openReport() {
        val html = service.root.resolve(".saffron/reports/latest.html")
        // Looked for off the UI thread: a slow disk (a WSL path, a network share) would freeze the IDE.
        offUiThread(project, alive, { java.nio.file.Files.exists(html) }) { if (it) BrowserUtil.browse(html.toUri()) else hint.text = "No report yet: run something first." }
    }

    private fun acceptAll() {
        val extra = SaffronRunner.confirmAcceptAll(project) ?: return
        SaffronRunner.execute(project, "Saffron: accept all") {
            it.command = "accept"
            it.extraArgs = extra
        }
    }

    private fun open(file: SaffronFile) {
        val path = service.root.resolve(file.relativePath)
        // The refresh reads the disk: off the UI thread.
        offUiThread(project, alive, { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) }) { vf -> vf?.let { OpenFileDescriptor(project, it).navigate(true) } }
    }

    // ---------------------------------------------------------------- state

    private fun scheduleRefresh() {
        refreshAlarm.cancelAllRequests()
        refreshAlarm.addRequest({ refresh() }, 400)
    }

    private fun refresh() {
        service.refresh()
        scan()
    }

    private fun scan() {
        val root = service.root
        if (root != scannedRoot) {
            // Another project chosen: drop the last one's files and ticks until its scan lands.
            state = null
            all = emptyList()
            checked.clear()
            shownRoot = null
            list.clear()
            showEnvironments(null)
        }
        scannedRoot = root
        scanError = null
        val generation = scanGeneration.incrementAndGet()
        ApplicationManager.getApplication().executeOnPooledThread {
            val scanned = runCatching { SaffronProjectScan.scan(root.toString()) }
            // A slower scan of the project chosen before must not replace the
            // current one's files: runs resolve them against the current root.
            ApplicationManager.getApplication().invokeLater({
                if (generation == scanGeneration.get() && root == service.root) {
                    scanned.onSuccess {
                        shownRoot = root
                        show(it)
                    }.onFailure {
                        scanError = "Could not list this project's files: ${it.message ?: it.javaClass.simpleName}. Refresh to try again."
                        hint.text = scanError
                    }
                }
            }, project.disposed)
        }
    }

    private fun show(s: SaffronProjectState) {
        state = s
        syncTicks()
        // The old rows' ticks are in [checked] now: applyFilter must not read a gone file's back.
        list.clear()
        all = s.files
        // A file gone from the project takes its tick with it.
        checked.retainAll(all.map { it.relativePath }.toSet())
        applyFilter()
        status.text = s.lastRun?.let { it.summary(ago(it.finishedAt)) } ?: "No runs yet."
        // The status knows unreadable proposals too; the file count is the fallback until it loads.
        val pendingCount = pendingFromStatus ?: s.pendingProposals
        val held = if (pendingFromStatus != null && heldFromStatus > 0) ", $heldFromStatus held from Accept All" else ""
        pending.text = when (pendingCount) {
            0 -> "No proposals pending review."
            1 -> "1 proposal pending review$held (Accept All Proposals, or saffron accept)."
            else -> "$pendingCount proposals pending review$held (Accept All Proposals, or saffron accept)."
        }
        hint.text = filesHint(s)
        showPlatforms(s.mobilePlatforms)
        showEnvironments(service.cachedEnvironments(shownRoot ?: service.root))
    }

    /** The Environment choice: hidden without named environments, or with a saffron-ai that does not read them ([filesHint] says so) unless one was chosen before, to go back from. */
    internal fun showEnvironments(named: SaffronEnvironments?) {
        fillingEnvironments = true
        try {
            val chosen = service.environmentFor(shownRoot ?: service.root)
            environments = named?.takeUnless { it.old && chosen.isBlank() }
            environment.model = javax.swing.DefaultComboBoxModel((listOf("") + environments?.takeUnless { it.old }?.names.orEmpty() + chosen).distinct().toTypedArray())
            environment.selectedItem = chosen
            environmentRow.isVisible = environments != null
        } finally {
            fillingEnvironments = false
        }
    }

    /** The Platform choice: hidden without a mobile block, else All and the platforms the config sets up. */
    internal fun showPlatforms(configured: List<String>?) {
        fillingPlatforms = true
        try {
            val offered = listOf("") + configured.orEmpty()
            platform.model = javax.swing.DefaultComboBoxModel(offered.toTypedArray())
            // A kept choice the config no longer sets up shows, and runs, as All.
            platform.selectedItem = service.platform.takeIf { it in offered } ?: ""
            platform.isVisible = configured != null
            platformLabel.isVisible = configured != null
        } finally {
            fillingPlatforms = false
        }
    }

    /** The shown files' ticks into [checked]; files the search hides keep theirs. */
    private fun syncTicks() {
        for (i in 0 until list.itemsCount) {
            val f = list.getItemAt(i) ?: continue
            if (list.isItemSelected(f)) checked += f.relativePath else checked -= f.relativePath
        }
    }

    private fun applyFilter() {
        syncTicks()
        val q = search.text.trim().lowercase()
        list.clear()
        for (f in all) {
            if (q.isNotEmpty() && !f.relativePath.lowercase().contains(q)) continue
            list.addItem(f, fileLabel(f, f.relativePath in brokenFromStatus, unreadableFromStatus[f.relativePath].orEmpty()), f.relativePath in checked)
        }
    }

    private fun ago(at: Instant?): String {
        at ?: return ""
        val d = Duration.between(at, Instant.now())
        val text = when {
            d.toMinutes() < 1 -> "just now"
            d.toMinutes() < 60 -> "${d.toMinutes()} min ago"
            d.toHours() < 24 -> "${d.toHours()} h ago"
            else -> "${d.toDays()} d ago"
        }
        return " · $text"
    }
}

/** The Files tab's last line: a `db` config the runner refuses first (it refuses to load the config), then a missing package. */
internal fun filesHint(s: SaffronProjectState): String = when {
    s.configProblem != null -> s.configProblem
    s.environments?.old == true -> ENVIRONMENTS_NEED.replaceFirstChar(Char::uppercase) + "."
    !s.packageInstalled -> "saffron-ai is not installed here: runs fall back to npx. Run npm i -D saffron-ai."
    else -> ""
}

/**
 * A Files row: a file the runner cannot parse runs no scenario, whatever its Scenario lines count. A scenario whose
 * recording the runner cannot read ([unreadable], from the status) is named with the reason: the next run fails it.
 */
internal fun fileLabel(f: SaffronFile, broken: Boolean, unreadable: List<StatusScenario> = emptyList()): String {
    val label = when {
        broken -> return "${f.relativePath}   does not parse, runs nothing"
        f.isLibrary -> "${f.relativePath}   (step sets only)"
        f.scenarios == 1 -> "${f.relativePath}   1 scenario"
        else -> "${f.relativePath}   ${f.scenarios} scenarios"
    }
    if (unreadable.isEmpty()) return label
    val one = unreadable.size == 1
    val which = unreadable.joinToString("; ") { sc -> "\"${sc.name}\"" + (sc.cacheProblem?.let { ": $it" } ?: "") }
    return "$label, ${if (one) "a recording cannot be read" else "${unreadable.size} recordings cannot be read"} ($which). " +
        "The next run fails ${if (one) "it" else "them"}: " +
        // A newer saffron-ai wrote them: recording them again with this one would lose what that one keeps.
        // Said apart where only some are, and after a platform's name ("on ios: is schema version 30").
        run {
            val newer = unreadable.count { it.cacheProblem?.contains("is schema version") == true }
            val update = "update saffron-ai (npm i -D saffron-ai@latest)"
            when (newer) {
                unreadable.size -> "$update, as a newer release wrote ${if (one) "it" else "them"}."
                0 -> "fix the file, or re-record with saffron run --rerecord."
                else -> "fix the file, or re-record with saffron run --rerecord, and $update for the $newer a newer release wrote."
            }
        }
}

/**
 * What a run or an import writes under `.saffron/` that no status reads: screenshots and traces (`artifacts/`), the
 * run history (`history.jsonl`), coverage, and report files other than the JSON beside `latest.json` (the HTML
 * report, an import's download). A run's end reloads the status anyway; each of these reloading it too would
 * run `saffron status` over and over during a run.
 */
internal fun runOutput(path: String): Boolean {
    val inside = path.substringAfterLast("/.saffron/", "").takeIf { path.contains("/.saffron/") } ?: return false
    return inside.startsWith("artifacts") || inside.startsWith("coverage") || inside.startsWith("history") ||
        (inside.startsWith("reports/") && (inside.removePrefix("reports/").contains('/') || !inside.endsWith(".json") || inside.startsWith("reports/run-download-")))
}
