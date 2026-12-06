package ai.saffron.jetbrains.ui

import ai.saffron.jetbrains.run.SaffronCommand
import ai.saffron.jetbrains.run.SaffronRunner
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.ui.MessageDialogBuilder
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import com.google.gson.Gson
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.execution.util.ExecUtil
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import java.awt.BorderLayout
import java.nio.file.Path
import java.time.Duration
import com.intellij.ui.JBSplitter
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.network.CefRequest
import java.time.Instant
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** One run of `saffron runs --json`: the same fields whichever service ran it. */
class CiRun(
    val id: String = "",
    val name: String = "",
    val number: String = "",
    val title: String? = null,
    val status: String = "queued",
    val conclusion: String? = null,
    val event: String? = null,
    val branch: String? = null,
    val commit: String? = null,
    val createdAt: String? = null,
    val url: String? = null,
    val attempt: Int? = null,
    /** Proposals pending here that came from this run. */
    val pending: Int = 0,
    /** What the run left to view, from saffron-ai 1.0.0 (GitHub): its results, a summary only, expired or none. */
    val results: CiResults? = null,
)

class CiResults(val kind: String = "", val sizeBytes: Long? = null, val label: String? = null)

/** What a run left to view, in the runner's own words (`results.label`); a running run says so already. */
internal fun resultsWords(results: CiResults?): String? = results?.takeIf { it.kind != "running" }?.label

/** What the results page's own script does, run as the plugin's: the buttons shown, and a click on one handed to saffronAct. */
private const val PANEL_SCRIPT = "document.addEventListener(\"DOMContentLoaded\", function () { document.body.classList.add(\"linked\"); }); " +
    "document.addEventListener(\"click\", function (e) { var el = e.target.closest && e.target.closest(\"[data-act]\"); " +
    "if (el) window.saffronAct(el.getAttribute(\"data-act\"), el.getAttribute(\"data-f\") || undefined, el.getAttribute(\"data-s\") || undefined, el.getAttribute(\"data-b\") || undefined); });"

/**
 * The runner's results page under a CSP, first in its head (inline styles, embedded
 * screenshots, the report's fonts; nothing else loads), with
 * `saffronAct(action, feature, scenario, browser)` and the page's click handling run as
 * the plugin's own script when [actJs] wires one. The page is a downloaded bundle's
 * text, so none of its own scripts run: a script a bundle carried in could otherwise
 * start an import, a trace or a report without a click (found in review).
 */
internal fun withActions(html: String, actJs: String): String =
    withPolicy(html, if (actJs.isEmpty()) "" else "window.saffronAct = function (a, f, s, b) { $actJs }; $PANEL_SCRIPT", pageScripts = false)

/**
 * A runner page under a nonce Content-Security-Policy: [js] (defined first) runs, and the
 * page's own scripts only with [pageScripts] (a page this checkout's runner wrote).
 */
internal fun withPolicy(html: String, js: String, pageScripts: Boolean = true): String {
    val nonce = java.util.UUID.randomUUID().toString().replace("-", "")
    val csp = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'nonce-$nonce'; " +
        "style-src 'unsafe-inline' https://fonts.googleapis.com; font-src https://fonts.gstatic.com; img-src data:;\">"
    val script = if (js.isEmpty()) "" else "<script nonce=\"$nonce\">$js</script>"
    val page = if (pageScripts) html.replace("<script>", "<script nonce=\"$nonce\">") else html
    val head = page.indexOf("<head>")
    return if (head < 0) csp + script + page else page.substring(0, head + 6) + csp + script + page.substring(head + 6)
}

/** What the results page asked for, from its query payload (a JSON array): action, feature, scenario, browser. */
internal fun parseAction(payload: String): List<String> {
    val parts = runCatching { Gson().fromJson(payload, Array<String?>::class.java)?.toList() }.getOrNull() ?: emptyList()
    return List(4) { parts.getOrNull(it) ?: "" }
}

class CiProblem(val kind: String = "failed", val message: String = "")

/** `saffron runs --json`; [error] is the runner's reply when it failed some other way. */
class CiRuns(
    val provider: String? = null,
    val branch: String? = null,
    val runs: List<CiRun> = emptyList(),
    val problem: CiProblem? = null,
    val error: String? = null,
)

/**
 * What the runs list shows for a `saffron runs --json` answer: a structured {problem} (gh or az
 * missing, signed out, not a repository) as it came, with its provider and branch; a bare {error},
 * or no answer, as a failure. Never "No CI runs" for either.
 */
internal fun listedRuns(runs: CiRuns?, problem: String?): CiRuns =
    runs?.takeIf { it.problem != null || it.error == null }
        ?: CiRuns(problem = CiProblem("failed", runs?.error ?: problem ?: "saffron runs gave no answer"))

class CiArtifact(val name: String = "", val sizeBytes: Long = 0)
class CiBundle(val folder: String = "", val cached: Boolean = false, val artifacts: List<CiArtifact> = emptyList(), val summaryOnly: Boolean? = null)
class CiTotals(val green: Int = 0, val yellow: Int = 0, val red: Int = 0, val aiCalls: Int? = null, val costUsd: Double? = null, val unpricedSessions: Int? = null)
class CiScenario(
    val feature: String = "",
    val scenario: String = "",
    val displayName: String? = null,
    val status: String = "",
    val verified: Boolean? = null,
    /** The Examples rows an Outline's proposal failed on, its proof having passed where it was recorded. */
    val failedRows: List<String>? = null,
    val failingStep: String? = null,
    val error: String? = null,
    val narrative: String? = null,
    val trace: String? = null,
    /** The browser it ran in, from saffron-ai 0.9.9. */
    val browser: String? = null,
    /** Why a red is not the app's ("recorder", "environment", ...): the run did not get to test it. */
    val blocked: String? = null,
    /** The device it ran on, where the runner names one (a cloud device or an iPhone, saffron-ai 1.6.4): another run's text. */
    val device: String? = null,
)
/** [platform]: "ios" or "android" for a device proposal, from saffron-ai 1.6.0. */
class CiViewProposal(val feature: String = "", val scenario: String = "", val verified: Boolean? = null, val importable: Boolean = false, val reason: String? = null, val platform: String? = null)

/**
 * `saffron report --run <id> --json`: a CI run's results, viewed without importing.
 * [bundle] null with no [error]: the run has none, [reason] says why. [kind] "too-large"
 * with [sizeBytes]: above `--max-download`, ask and run again with a higher limit.
 */
class RunView(
    val error: String? = null,
    val kind: String? = null,
    val sizeBytes: Long? = null,
    val bundle: CiBundle? = null,
    val reasonKind: String? = null,
    val reason: String? = null,
    val totals: CiTotals? = null,
    /** Set when the run was cut short: [notRun] of its scenarios did not run, and count as neither passed nor failed. */
    val interrupted: Boolean = false,
    val notRun: Int? = null,
    /** Set when the run's rows span several browsers (a browser matrix): rows are labelled by browser then. */
    val browsers: List<String>? = null,
    val scenarios: List<CiScenario> = emptyList(),
    val proposals: List<CiViewProposal> = emptyList(),
    val warnings: List<String> = emptyList(),
    /** The run as one page, written beside its report (saffron-ai 1.0.0): what the results panel shows. */
    val panelHtml: String? = null,
)

class ImportedOutcome(val file: String = "", val feature: String = "", val scenario: String = "", val outcome: String = "", val reason: String? = null)

/** An import result's row title; a device proposal (<scenario>.ios.json) names its platform. */
internal fun importedTitle(p: ImportedOutcome): String =
    if (p.feature.isEmpty()) p.file
    else "${p.feature.replace('\\', '/').substringAfterLast('/')} › ${p.scenario}" + (devicePlatform(p.file)?.let { " · $it" } ?: "")

/** `saffron import --run <id> --json`: what happened to each proposal, or why nothing was imported. */
class RunImport(
    val error: String? = null,
    val warnings: List<String> = emptyList(),
    val proposals: List<ImportedOutcome> = emptyList(),
    val report: String? = null,
    /** Screenshots and traces the import wrote, and those already here. */
    val evidence: ImportedEvidence? = null,
)

class ImportedEvidence(val written: Int = 0, val unchanged: Int = 0)

/**
 * `saffron <args>` in a project, its output read as JSON whatever the exit
 * code: the runner prints its JSON for a refusal or a problem too. Without
 * JSON, the reason: a runner that predates the command says so, naming
 * [version] (the project's saffron-ai) when known. [run] starts the process
 * and waits for it.
 */
internal fun <T> saffronJson(
    base: String,
    type: Class<T>,
    vararg args: String,
    version: String? = null,
    run: (CapturingProcessHandler) -> ProcessOutput,
): Pair<T?, String?> {
    return try {
        val output = run(CapturingProcessHandler(SaffronCommand.base(base).withParameters(*args)).apply { setShouldDestroyProcessRecursively(true) })
        val parsed = output.stdout.takeIf { it.isNotBlank() }?.let { runCatching { Gson().fromJson(it, type) }.getOrNull() }
        if (parsed != null) return parsed to null
        val command = args.firstOrNull().orEmpty()
        val said = output.stderr.trim()
        null to when {
            output.isTimeout -> "saffron $command was stopped after 30 minutes. Run it in a terminal to see where it waits."
            Regex("unknown command '?$command").containsMatchIn(said) ->
                "CI runs need saffron-ai 0.9.3 or later" + (version?.takeIf { it.isNotBlank() }?.let { "; this project has $it." } ?: ".") +
                    " Update it: npm i -D saffron-ai@latest."
            said.isNotEmpty() -> runnerError(said)
            else -> "saffron $command exited with ${output.exitCode}"
        }
    } catch (e: Exception) {
        null to (e.message ?: e.toString())
    }
}

private val PROVIDERS = mapOf("github" to "GitHub Actions", "azure" to "Azure Pipelines")
private val PROBLEMS = mapOf("missing-tool" to "CI tools not set up", "signed-out" to "Not signed in", "not-a-repository" to "Repository not recognized")

internal class RunNode(
    val label: String,
    val detail: String = "",
    val icon: Icon? = null,
    val tooltip: String? = null,
    val run: CiRun? = null,
    /** A viewed run's scenario: Open Trace replays it when it has a trace. */
    val scenario: CiScenario? = null,
    /** A viewed run's results above the download limit, in bytes: double-click asks to download. */
    val tooLarge: Long? = null,
) {
    override fun toString(): String = label
}

/** Whole megabytes as the runner counts them (MiB), rounded up: a limit of this many lets [bytes] through. */
internal fun megabytes(bytes: Long): Long = ((bytes + MIB - 1) / MIB).coerceAtLeast(1)

private const val MIB = 1024L * 1024

/** The download limit in MB from the settings; 0 is none. */
internal fun ciMaxDownloadMb(): Int = PropertiesComponent.getInstance().getInt(CI_MAX_DOWNLOAD_KEY, CI_MAX_DOWNLOAD_DEFAULT)

internal const val CI_MAX_DOWNLOAD_KEY = "ai.saffron.jetbrains.ciMaxDownloadMB"
internal const val CI_MAX_DOWNLOAD_DEFAULT = 100

private val NO_BUNDLE = mapOf("running" to "No results yet", "expired" to "Results expired", "none" to "No results uploaded")

/**
 * The rows under a viewed run: what `saffron report --run <id> --json` answered ([view]),
 * or why it did not ([problem]). [version] is the project's saffron-ai, [limitMb] the
 * download limit the answer was asked with. CI text is plain text; tooltips escape it.
 */
internal fun viewRows(view: RunView?, problem: String?, version: String? = null, limitMb: Int = 0): List<DefaultMutableTreeNode> {
    fun row(label: String, detail: String = "", icon: Icon? = null, tip: String? = null, scenario: CiScenario? = null, tooLarge: Long? = null) =
        DefaultMutableTreeNode(RunNode(label, detail, icon, tip, scenario = scenario, tooLarge = tooLarge))
    val error = view?.error ?: problem ?: if (view == null) "saffron report gave no answer" else null
    if (error != null) {
        if (error.contains("unknown option")) {
            val has = version?.takeIf { it.isNotBlank() }?.let { "this project has $it. " } ?: ""
            return listOf(row("Viewing results needs saffron-ai 0.9.7 or later", "${has}Update it: npm i -D saffron-ai@latest.", AllIcons.General.Warning, tooltipHtml(error)))
        }
        val size = view?.sizeBytes
        if (view?.kind == "too-large" && size != null) {
            val limit = if (limitMb > 0) "above the $limitMb MB download limit" else "above the download limit"
            return listOf(row("This run's results are ${megabytes(size)} MB", "$limit: double-click to download", AllIcons.Actions.Download, tooltipHtml(error), tooLarge = size))
        }
        return listOf(row("Results unavailable", error, AllIcons.General.Error, tooltipHtml(error)))
    }
    view!!
    if (view.bundle == null) {
        return listOf(row(NO_BUNDLE[view.reasonKind] ?: "No results", view.reason.orEmpty(), AllIcons.General.Information, tooltipHtml(view.reason)))
    }
    val rows = view.warnings.map { row(it, "", AllIcons.General.Warning, tooltipHtml(it)) }.toMutableList()
    view.totals?.let { t ->
        val cost = listOfNotNull(t.aiCalls?.let { "$it AI call${if (it == 1) "" else "s"}" }, t.costUsd?.takeIf { it > 0 }?.let { "$" + "%.2f".format(it) + costNotes(true, t.unpricedSessions ?: 0) }).joinToString(" · ")
        // A run cut short never reads as a finished one.
        val stopped = if (view.interrupted) "Run interrupted (${view.notRun ?: "some"} not run): " else ""
        rows += row(
            "$stopped${failedCount(t.red, view.scenarios.count { it.status == "red" && it.blocked != null })} · ${t.yellow} pending review · ${t.green} passed",
            cost,
            if (view.interrupted) AllIcons.Actions.Suspend else AllIcons.General.Information,
            if (view.interrupted) tooltipHtml("The run was interrupted: the scenarios it did not run count as neither passed nor failed.") else null,
        )
    }
    for (status in listOf("red", "yellow")) {
        for (s in view.scenarios.filter { it.status == status }) {
            val firstError = s.error?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
            // Yellow is healed, a first recording or a proposal not yet verified: all pending review.
            val found = listOfNotNull(s.failingStep, firstError).ifEmpty { listOf(if (status == "yellow") "pending review" else "failed") }
            val proof = when (s.verified) { true -> if (s.failedRows.isNullOrEmpty()) "verified" else "FAILS A ROW"; false -> "unverified"; null -> null }
            // A red the app did not cause is not run, greyed as the runner's results page shows it.
            val notRun = if (status == "red" && s.blocked != null) listOfNotNull("not run", BLOCKED_LABEL[s.blocked]).joinToString(" · ") else null
            val detail = (listOfNotNull(notRun) + found.filter { notRun == null || it != "failed" } + listOfNotNull(proof)).joinToString(" · ")
            val device = s.device?.lineSequence()?.first()?.trim()?.ifEmpty { null }
            val where = listOfNotNull(s.browser, device).joinToString(", ")
            rows += row(
                listOfNotNull(s.displayName ?: s.scenario, s.browser?.takeIf { view.browsers != null }, device).joinToString(" · "),
                detail,
                if (notRun != null) AllIcons.RunConfigurations.TestIgnored else if (status == "red") AllIcons.RunConfigurations.TestFailed else AllIcons.General.Warning,
                tooltipHtml("${s.feature} › ${s.scenario}" + (if (where.isNotEmpty()) " ($where)" else ""), s.failingStep, firstError, s.narrative, if (s.trace != null) "Double-click or Open Trace replays it." else null),
                scenario = s,
            )
        }
    }
    if (view.proposals.isNotEmpty()) {
        val n = view.proposals.size
        val node = row("$n proposal${if (n == 1) "" else "s"}: ${view.proposals.count { it.importable }} importable", "Import Run files them here", AllIcons.Vcs.Patch)
        for (p in view.proposals) {
            val name = "${p.feature.replace('\\', '/').substringAfterLast('/')} › ${p.scenario}" + (p.platform?.let { " · $it" } ?: "")
            node.add(
                if (p.importable) row(name, "importable", AllIcons.Actions.Checked)
                else row(name, "not importable: ${p.reason ?: "no reason given"}", AllIcons.General.Error, tooltipHtml(p.reason)),
            )
        }
        rows += node
    }
    if (rows.isEmpty()) rows += row("No results in this run's bundle", "", AllIcons.General.Information)
    return rows
}

/** The runner's words for why a red was not run (its results page). */
internal val BLOCKED_LABEL = mapOf("recorder" to "needs recording", "environment" to "environment missing", "provider" to "agent unavailable", "budget" to "over the run's budget")

/**
 * `<command> --run <id>` with the provider, and `--max-download` for `report`, and for
 * `trace` from saffron-ai 0.9.8 ([version]), which downloads a run no longer on disk:
 * `saffron trace` in 0.9.7 rejects the option.
 */
internal fun ciRunArgs(command: String, runId: String, provider: String?, limitMb: Long, version: String? = null): List<String> =
    listOf(command, "--run", runId) +
        (provider?.let { listOf("--provider", it) } ?: emptyList()) +
        (if (limitMb > 0 && (command == "report" || (command == "trace" && runnerAtLeast(version ?: "", 0, 9, 8)))) listOf("--max-download", limitMb.toString()) else emptyList())

/**
 * `feature:name` for `saffron trace`: the display name keeps an Examples row's "(example 1)"
 * suffix, and `@browser` (saffron-ai 0.9.9 and later) picks one browser's execution of a matrix.
 */
internal fun ciTraceSelector(s: CiScenario): String =
    // A feature path the runner left out (one outside the project): the trace is found by the name alone.
    (if (s.feature.isEmpty()) "" else "${s.feature}:") + (s.displayName ?: s.scenario) + (s.browser?.let { "@$it" } ?: "")

/** CI-controlled text as a Swing tooltip: control characters out, markup escaped, one line each. */
internal fun tooltipHtml(vararg lines: String?): String? {
    val shown = lines.filterNotNull().map { StringUtil.escapeXmlEntities(it.replace(Regex("\\p{Cntrl}"), " ")) }
    return if (shown.isEmpty()) null else shown.joinToString("<br>", "<html>", "</html>")
}

/** "3 h ago" for a row. */
internal fun ago(iso: String?, now: Instant = Instant.now()): String? {
    val then = iso?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    val minutes = Duration.between(then, now).toMinutes()
    if (minutes < 0) return null
    if (minutes < 60) return "$minutes min ago"
    val hours = (minutes + 30) / 60
    return if (hours < 48) "$hours h ago" else "${(hours + 12) / 24} days ago"
}

/**
 * CI runs: a heal made in CI, reviewed here. The runner does the CI work
 * behind one contract shared with the VS Code extension: `saffron runs
 * --json` lists the branch's runs (GitHub Actions through gh, Azure
 * Pipelines through az) and `saffron import --run <id> --json` downloads one
 * run's bundle and imports it, checked against this checkout. gh and az hold
 * the credentials. After Accept, the new recordings are a change to commit
 * with the IDE's own version control.
 */
class CiRunsTab(
    project: Project,
    private val parent: Disposable,
    /** Whether the tab is on screen; tests stand in for it. Results load only for a tab someone looks at. */
    private val visible: (() -> Boolean)? = null,
    private val trusted: () -> Boolean = { SaffronCommand.trusted(project) },
) : StatusTab(project, parent) {

    private val root = DefaultMutableTreeNode(RunNode("CI runs"))
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model).apply {
        accessibleContext.accessibleName = "CI runs"
        isRootVisible = false
        showsRootHandles = true
        cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                val r = (value as? DefaultMutableTreeNode)?.userObject as? RunNode ?: return
                icon = r.icon
                append(r.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                if (r.detail.isNotEmpty()) append("  ${r.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                toolTipText = r.tooltip
            }
        }
    }

    /** The runs as last listed, and the project they belong to. Touched on the EDT only. */
    private var listed: CiRuns? = null
    private var listedFor: Path? = null
    private val imports = mutableMapOf<String, RunImport>()
    /** Imports in flight, as "root|run id": a project switch does not forget them, only their own end does. */
    private val importing = mutableSetOf<String>()
    /** Viewed results per run id (`saffron report --run`), for the shown project: a switch clears them. */
    private val views = mutableMapOf<String, Pair<RunView?, String?>>()
    /** Views in flight, as "root|run id". */
    private val viewing = mutableSetOf<String>()
    /** Per run id: the download limit (MB) the user agreed to for a run above the setting's. */
    private val allowed = mutableMapOf<String, Long>()
    private var latest: ProjectStatus? = null
    /** The root the rows and notes belong to. */
    private var shownFor: Path? = null
    /** Per root: the number of its latest `saffron runs`; an older answer is dropped. */
    private val loads = mutableMapOf<Path, Int>()
    private var loadCount = 0
    /** Roots with `saffron runs` in flight, and those whose Refresh waits for it. */
    private val loading = mutableSetOf<Path>()
    private val again = mutableSetOf<Path>()
    /** CLI processes in flight: destroyed when the tab goes with its project. */
    private val processes = ProcessTracker(parent)
    /** The tab's own message (an import's summary): it outlasts status reloads until the selection changes. */
    private var ownNote: String? = null
    /** Set while [rebuild] replaces the rows: that selection change is not the user's. */
    private var rebuilding = false
    /**
     * The shown root's git HEAD file, where git says it is (a worktree's lives in the main
     * repository): a checkout of another branch changes it, and the runs listed are the branch's.
     */
    @Volatile private var head: String? = null
    private var headFor: Path? = null
    /** The watch on [head]'s folder, released with the tab. */
    private var headWatch: Disposable? = null

    // The selected run's results as one page (saffron-ai 1.0.0): `saffron report --run <id> --panel`,
    // the page the VS Code extension shows too, below the runs. Its buttons call back through [actQuery].
    // An IDE whose JCEF classes this plugin cannot load keeps the runs alone.
    private val browser: JBCefBrowser? = try {
        if (JBCefApp.isSupported()) JBCefBrowser() else null
    } catch (e: LinkageError) {
        null
    } catch (e: Exception) {
        // JCEF that is there but cannot start: the runs alone.
        null
    }
    private val actQuery: JBCefJSQuery? = browser?.let { JBCefJSQuery.create(it as JBCefBrowserBase) }
    /** Bumped per page asked for: a page for a run selected before is dropped. */
    private var panelLoads = 0
    /** The run whose page is on screen. */
    private var panelFor: String? = null
    /** The run the panel speaks of, its page or a message about it ("Loading the results of ..."); null for a general message. */
    private var panelRun: String? = null
    /** Each run's page as rendered, with its results: cleared with them, the 10 latest kept (each holds its screenshots). */
    private val pages = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 10
    }
    /** Runs whose page could not be read and were loaded again: a second miss is reported, not retried. */
    private val reloaded = mutableSetOf<String>()

    init {
        toolbar = toolbar(
            action("Import Run", "saffron import --run: the selected run's proposals, checked against this checkout, and its report, screenshots and traces", AllIcons.Actions.Download) { importSelected() },
            action("Open Report", "saffron report --run: the selected run's HTML report in your browser, without importing", AllIcons.Actions.Preview) { openReport() },
            action("Open Trace", "saffron trace --run: replay the selected scenario of the run, without importing", AllIcons.Actions.Execute) { openTrace() },
            action("Open in Browser", "The selected run on GitHub or Azure DevOps", AllIcons.General.Web) { openSelected() },
            action("Refresh", "List the runs again (saffron runs) and load the selected run's results again", AllIcons.Actions.Refresh) {
                views.clear()
                pages.clear()
                loadRuns()
            },
        )
        tree.emptyText.text = "Loading…"
        tree.addTreeSelectionListener {
            if (!rebuilding) {
                ownNote = null
                clearNote()
                viewSelected()
                showPanel(selectedRun())
            }
        }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val r = (tree.getPathForLocation(e.x, e.y)?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? RunNode ?: return
                when {
                    r.tooLarge != null -> selectedRun()?.let { askDownload(it, r.tooLarge) }
                    r.scenario?.trace != null -> openTrace()
                }
            }
        })
        // Shown again: the selected run's results, if they were waiting for it.
        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && showing()) {
                // The runs, if they were waiting for it: listed only for a tab someone looks at.
                if (runsWaiting) loadRuns(refresh = false)
                viewSelected()
            }
        }
        browser?.let { b ->
            Disposer.register(parent, b)
            actQuery?.let { q ->
                Disposer.register(b, q)
                q.addHandler { payload ->
                    val (action, feature, scenario, browserName) = parseAction(payload)
                    ApplicationManager.getApplication().invokeLater({ onPageAction(action, feature, scenario, browserName) }, project.disposed)
                    null
                }
            }
            // The page links nowhere: anything that tries to load is stopped.
            b.jbCefClient.addRequestHandler(object : CefRequestHandlerAdapter() {
                override fun onBeforeBrowse(browser: CefBrowser?, frame: CefFrame?, request: CefRequest, userGesture: Boolean, isRedirect: Boolean): Boolean =
                    !(request.url.startsWith("file:///jbcefbrowser/") || request.url.startsWith("about:"))
            }, b.cefBrowser)
            b.loadHTML(panelMessage("Select a run to see its results here."))
        }
        // Run names and errors come from CI: never rendered as HTML.
        note.putClientProperty("html.disable", true)
        val runs = JBScrollPane(tree)
        setContent(JPanel(BorderLayout()).apply {
            add(note, BorderLayout.NORTH)
            add(browser?.let { b -> JBSplitter(true, 0.45f).apply { firstComponent = runs; secondComponent = b.component } } ?: runs, BorderLayout.CENTER)
        })
        // Another branch checked out: its runs, not the last branch's.
        project.messageBus.connect(parent).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val watched = head ?: return
                if (events.any { it.path == watched }) ApplicationManager.getApplication().invokeLater({ loadRuns() }, project.disposed)
            }
        })
        // Its first render lists the runs.
        start()
    }

    override fun render(status: ProjectStatus?) {
        latest = status
        ownNote?.let { note.text = it }
        // Not listed yet (trust granted since), or another project chosen: its runs, never the last project's.
        if (listedFor != projectRoot) loadRuns(refresh = false) else rebuild()
    }

    private fun say(text: String) {
        ownNote = text
        note.text = text
    }

    /** `saffron runs` for the shown root. [refresh]: the user asked, so a list already in flight is followed by one more. */
    private fun loadRuns(refresh: Boolean = true) {
        if (!trusted()) {
            tree.emptyText.text = SaffronStatusService.UNTRUSTED
            return
        }
        val base = projectRoot
        watchHead(base)
        if (shownFor != base) {
            // Another project, or trust granted: nothing of before stays, to be imported or read here.
            shownFor = base
            listed = null
            listedFor = null
            imports.clear()
            views.clear()
            pages.clear()
            allowed.clear()
            ownNote = null
            clearNote()
            root.removeAllChildren()
            model.reload()
        }
        // A hidden tab asks gh or az nothing: the runs are listed when it is shown, the branch's then (found in review).
        // Another project's rows are gone already, above.
        if (!showing()) {
            runsWaiting = true
            return
        }
        runsWaiting = false
        tree.emptyText.text = "Loading…"
        if (base in loading) {
            if (refresh) again.add(base)
            return
        }
        loading.add(base)
        val load = ++loadCount
        loads[base] = load
        val version = latest?.version
        ApplicationManager.getApplication().executeOnPooledThread {
            // The runner gives each gh or az call 10 minutes and may make several: 30 minutes stops only one that hangs.
            val (runs, problem) = saffronJson(base.toString(), CiRuns::class.java, "runs", "--json", version = version, run = processes.tracked { it.runProcess(30 * 60_000, true) })
            ApplicationManager.getApplication().invokeLater({
                loading.remove(base)
                // Not the latest list of this root, or listed for a project no longer shown: dropped.
                if (loads[base] != load) return@invokeLater
                if (base != projectRoot) {
                    again.remove(base)
                    return@invokeLater
                }
                // A Refresh came meanwhile: its answer, not this one.
                if (again.remove(base)) {
                    loadRuns()
                    return@invokeLater
                }
                listed = listedRuns(runs, problem)
                listedFor = base
                rebuild()
                viewSelected()
            }, project.disposed)
        }
    }

    /** Finds [base]'s HEAD file off the EDT and watches it; a root shown since makes its own. */
    private fun watchHead(base: Path) {
        if (headFor == base) return
        headFor = base
        head = null
        ApplicationManager.getApplication().executeOnPooledThread {
            val said = runCatching { ExecUtil.execAndGetOutput(GeneralCommandLine("git", "rev-parse", "--git-path", "HEAD").withWorkDirectory(base.toFile()), 10_000) }.getOrNull()
            val file = said?.takeIf { it.exitCode == 0 }?.stdout?.trim()?.takeIf { it.isNotEmpty() }?.let { base.resolve(it).normalize() } ?: return@executeOnPooledThread
            // Released with the tab even when the project closes before the UI thread takes it below.
            val watch = watchFolder(parent, file.parent) ?: return@executeOnPooledThread
            // Loaded into the VFS, or no change to it is ever reported.
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)
            ApplicationManager.getApplication().invokeLater({
                if (headFor != base) {
                    Disposer.dispose(watch)
                    return@invokeLater
                }
                headWatch?.let(Disposer::dispose)
                headWatch = watch
                head = FileUtil.toSystemIndependentName(file.toString())
            }, project.disposed)
        }
    }

    /** Pending proposals per run: from the status once it has reloaded after an import, else as listed. */
    private fun pending(provider: String?, run: CiRun): Int =
        latest?.proposals?.count { it.importedFrom?.run == "$provider:${run.id}" } ?: run.pending

    private fun rebuild() {
        val runs = listed ?: return
        val selected = selectedRun()?.id
        // The row selected under the run (a failed scenario, for Open Trace), by its labels: found again after the
        // reload. Every status reload moved the selection up to the run (found in review). With which of the rows so
        // labelled it is: two features' "Sign in" are told apart, where the first was selected again (found in review).
        val below = tree.selectionPath?.path?.drop(2)?.map { n ->
            val siblings = (n as DefaultMutableTreeNode).parent.let { p -> (0 until p.childCount).map(p::getChildAt) }
            n.toString() to siblings.filter { it.toString() == n.toString() }.indexOf(n)
        } ?: emptyList()
        // Plain JTree calls: which runs were open, so a reload keeps them open.
        val expanded = (0 until root.childCount).map { root.getChildAt(it) as DefaultMutableTreeNode }
            .filter { tree.isExpanded(TreePath(it.path)) }
            .mapNotNull { (it.userObject as? RunNode)?.run?.id }
            .toSet()
        root.removeAllChildren()
        val problem = runs.problem
        tree.emptyText.text = when {
            problem != null -> ""
            runs.branch != null -> "No ${PROVIDERS[runs.provider] ?: "CI"} runs on ${runs.branch}"
            else -> "No ${PROVIDERS[runs.provider] ?: "CI"} runs"
        }
        if (problem != null) {
            root.add(DefaultMutableTreeNode(RunNode(PROBLEMS[problem.kind] ?: "CI runs unavailable", problem.message, AllIcons.General.Warning, tooltipHtml(problem.message))))
        }
        for (run in runs.runs) {
            val outcome = if (run.status == "completed") run.conclusion ?: "completed" else run.status.replace('_', ' ')
            val waiting = pending(runs.provider, run)
            val icon = when (outcome) {
                "success" -> AllIcons.RunConfigurations.TestPassed
                "failure" -> AllIcons.RunConfigurations.TestFailed
                "cancelled" -> AllIcons.RunConfigurations.TestTerminated
                "partial" -> AllIcons.General.Warning
                "in progress", "queued" -> AllIcons.RunConfigurations.TestNotRan
                else -> AllIcons.RunConfigurations.TestIgnored
            }
            val node = DefaultMutableTreeNode(
                RunNode(
                    "${run.name} #${run.number}",
                    listOfNotNull(outcome, ago(run.createdAt), if (waiting > 0) "$waiting proposal${if (waiting == 1) "" else "s"} pending here" else null, resultsWords(run.results)).joinToString(" · "),
                    icon,
                    tooltipHtml(
                        run.title,
                        "${run.name} #${run.number}" + (run.attempt?.takeIf { it > 1 }?.let { ", attempt $it" } ?: "") + " · $outcome" + (run.event?.let { " · $it" } ?: ""),
                        if (run.branch != null || run.commit != null) "${run.branch ?: "detached"}" + (run.commit?.let { " @ ${it.take(7)}" } ?: "") else null,
                        "Import Run brings its Saffron bundle into this checkout: the proposals it filed, checked against your files, and its report, screenshots and traces.",
                    ),
                    run,
                ),
            )
            when {
                "$projectRoot|${run.id}" in viewing -> node.add(DefaultMutableTreeNode(RunNode("Loading results…", "saffron report --run ${run.id}", AllIcons.Process.Step_1)))
                else -> views[run.id]?.let { (view, problem) -> viewRows(view, problem, latest?.version, (allowed[run.id] ?: ciMaxDownloadMb().toLong()).toInt()).forEach(node::add) }
            }
            imports[run.id]?.let { result -> outcomeRows(result).forEach(node::add) }
            root.add(node)
        }
        // The reload drops the selection: put the run back, the note with it.
        rebuilding = true
        try {
            model.reload()
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i) as DefaultMutableTreeNode
                val id = (child.userObject as? RunNode)?.run?.id ?: continue
                if (id in expanded) tree.expandPath(TreePath(child.path))
                if (id == selected) {
                    var at = child
                    for ((label, nth) in below) {
                        at = (0 until at.childCount).map { at.getChildAt(it) as DefaultMutableTreeNode }.filter { it.toString() == label }.getOrNull(nth) ?: break
                    }
                    tree.selectionPath = TreePath(at.path)
                }
            }
        } finally {
            rebuilding = false
        }
        // The run on the panel is gone from the list (or no longer selected): not its page or "Loading" any more.
        if (panelRun != null && selectedRun()?.id != panelRun) showPanel(null)
    }

    /** What importing a run did: warnings first, then each proposal. */
    private fun outcomeRows(result: RunImport): List<DefaultMutableTreeNode> {
        result.error?.let { return listOf(DefaultMutableTreeNode(RunNode(it, "", AllIcons.General.Error, tooltipHtml(it)))) }
        val rows = result.warnings.map { DefaultMutableTreeNode(RunNode(it, "", AllIcons.General.Warning, tooltipHtml(it))) }.toMutableList()
        for (p in result.proposals) {
            val name = importedTitle(p)
            rows += when (p.outcome) {
                "imported" -> DefaultMutableTreeNode(RunNode(name, "imported: review it in Proposals", AllIcons.Actions.Checked))
                "unchanged" -> DefaultMutableTreeNode(RunNode(name, p.reason ?: "already pending here", AllIcons.General.Information))
                else -> DefaultMutableTreeNode(RunNode(name, "not imported: ${p.reason}", AllIcons.General.Error, tooltipHtml(p.reason)))
            }
        }
        if (result.proposals.isEmpty()) {
            rows += DefaultMutableTreeNode(RunNode("No proposals in this run", if (result.report != null) "its report, screenshots and traces are in Last Run" else "", AllIcons.General.Information))
        }
        return rows
    }

    private fun selectedRun(): CiRun? {
        var node = tree.lastSelectedPathComponent as? DefaultMutableTreeNode
        // A child row stands for its run.
        while (node != null && (node.userObject as? RunNode)?.run == null) node = node.parent as? DefaultMutableTreeNode
        return (node?.userObject as? RunNode)?.run
    }

    private fun showing(): Boolean = visible?.invoke() ?: isShowing

    /** The runs were asked for while the tab was hidden (its first render, a checkout): listed once it is shown. */
    private var runsWaiting = false

    /** `report --run <id>` with the provider and the download limit, as [run]'s view and actions use it. */
    private fun reportArgs(command: String, run: CiRun): List<String> =
        ciRunArgs(command, run.id, listed?.provider, allowed[run.id] ?: ciMaxDownloadMb().toLong(), latest?.version)

    /** The selected run's results, once per run and project, and only while the tab is on screen. */
    private fun viewSelected() {
        if (!showing() || !trusted()) return
        val run = selectedRun() ?: return
        val base = listedFor ?: return
        if (base != projectRoot || run.id in views) return
        view(base, run)
    }

    /** `saffron report --run <id> --json` as a background task Cancel stops, like Import Run. */
    private fun view(base: Path, run: CiRun) {
        val key = "$base|${run.id}"
        if (!viewing.add(key)) return
        val version = latest?.version
        val args = reportArgs("report", run) + "--json"
        rebuild()
        expand(run)
        object : Task.Backgroundable(project, "Loading the results of ${run.name} #${run.number}", true) {
            private var answer: Pair<RunView?, String?> = null to null

            override fun run(indicator: ProgressIndicator) {
                answer = saffronJson(base.toString(), RunView::class.java, *args.toTypedArray(), version = version, run = processes.tracked { it.runProcessWithProgressIndicator(indicator) })
            }

            override fun onCancel() {
                viewing -= key
                if (base == projectRoot) {
                    val cancelled = "Loading the results of ${run.name} #${run.number} was cancelled. Select the run again to load them."
                    say(cancelled)
                    rebuild()
                    // The panel no longer says it is loading them.
                    if (panelRun == run.id && run.id !in views) browser?.let {
                        panelLoads++
                        panelFor = null
                        it.loadHTML(panelMessage(cancelled))
                    }
                }
            }

            override fun onFinished() {
                if (viewing.remove(key) && base == projectRoot) rebuild()
            }

            override fun onSuccess() {
                viewing -= key
                // Loaded for a project no longer shown: dropped, the shown one has its own.
                if (base != projectRoot || listedFor != base) return
                views[run.id] = answer
                rebuild()
                expand(run)
                if (selectedRun()?.id == run.id) showPanel(run, again = true)
                val (view, _) = answer
                if (view?.kind == "too-large" && view.sizeBytes != null && showing() && selectedRun()?.id == run.id) askDownload(run, view.sizeBytes)
            }
        }.queue()
    }

    /** Above the download limit: asks, and loads again with a limit above the run's size. */
    private fun askDownload(run: CiRun, sizeBytes: Long) {
        val base = listedFor ?: return
        if (base != projectRoot) return
        val mb = megabytes(sizeBytes)
        if (!MessageDialogBuilder.yesNo("Download CI Results", "This run's results are $mb MB. Download?").yesText("Download").noText("Not Now").ask(project)) return
        allowed[run.id] = mb + 1
        views.remove(run.id)
        pages.remove(run.id)
        view(base, run)
    }

    private fun expand(run: CiRun) {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i) as DefaultMutableTreeNode
            if ((child.userObject as? RunNode)?.run?.id == run.id) tree.expandPath(TreePath(child.path))
        }
    }

    /** The selected run, when it is the shown project's; else says to select one. */
    private fun runHere(): CiRun? {
        val run = selectedRun()
        if (run == null || listedFor == null || listedFor != projectRoot) {
            say("Select a run first.")
            return null
        }
        return run
    }

    /** `saffron report --run <id>`: renders the run's report and opens it in the browser. Files nothing. */
    private fun openReport() {
        val run = runHere() ?: return
        SaffronRunner.execute(project, "Saffron: CI report") {
            it.command = "report"
            it.extraArgs = reportArgs("report", run).drop(1).joinToString(" ")
        }
    }

    /** `saffron trace --run <id> <feature:scenario>`: the selected scenario's replay, view-only. */
    private fun openTrace() {
        val run = runHere() ?: return
        val s = ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? RunNode)?.scenario
        if (s?.trace == null) {
            say(if (s == null) "Select a failed or pending review scenario under the run." else "No trace for \"${s.scenario}\" in this run.")
            return
        }
        SaffronRunner.execute(project, "Saffron: CI replay") {
            it.command = "trace"
            it.paths = ciTraceSelector(s)
            it.extraArgs = reportArgs("trace", run).drop(1).joinToString(" ")
        }
    }

    private fun openSelected() {
        val url = selectedRun()?.url?.takeIf { it.startsWith("https://") } ?: return
        BrowserUtil.browse(url)
    }

    private fun importSelected() {
        if (!trusted()) {
            say(SaffronStatusService.UNTRUSTED)
            return
        }
        val run = selectedRun()
        if (run == null) {
            say("Select a run to import.")
            return
        }
        // The run is the listed project's: never imported into one chosen since.
        val base = listedFor
        if (base == null || base != projectRoot) {
            say("Select a run to import.")
            return
        }
        val key = "$base|${run.id}"
        if (key in importing) return
        importing += key
        val version = latest?.version
        say("Importing ${run.name} #${run.number}…")
        // No time limit: a slow download that would finish is not killed. Cancel in the progress bar stops it.
        object : Task.Backgroundable(project, "Importing ${run.name} #${run.number}", true) {
            private var answer: Pair<RunImport?, String?> = null to null

            override fun run(indicator: ProgressIndicator) {
                answer = saffronJson(base.toString(), RunImport::class.java, "import", "--run", run.id, "--json", version = version, run = processes.tracked { it.runProcessWithProgressIndicator(indicator) })
            }

            override fun onCancel() {
                // The runner writes as it goes: stopped part way, some of the run may be here already.
                if (base == projectRoot) {
                    say("The import was cancelled part way: what it had written by then (the run's report, screenshots, traces or proposals) stays in this checkout. Import the run again to finish it.")
                    refreshStatus()
                }
            }

            override fun onFinished() {
                importing -= key
            }

            override fun onSuccess() {
                // Imported into a project no longer shown: its rows are not these.
                if (base != projectRoot) return
                val (result, problem) = answer
                val outcome = result ?: RunImport(error = problem)
                imports[run.id] = outcome
                say(summary(outcome, run))
                // What is importable changed: the results and their page load again.
                if (outcome.error == null) {
                    views.remove(run.id)
                    pages.remove(run.id)
                    viewSelected()
                }
                rebuild()
                expand(run)
                // The proposals, the report and the evidence changed on disk.
                refreshStatus()
            }
        }.queue()
    }

    /** The results page for [run], once its results are loaded; [again] reloads one already shown. */
    private fun showPanel(run: CiRun?, again: Boolean = false) {
        val b = browser ?: return
        // Selecting inside the run on screen changes nothing, and never drops its refresh.
        if (run != null && run.id == panelFor && !again) return
        val load = ++panelLoads
        panelRun = run?.id
        // A message is no run's page: selecting a run again loads its own.
        fun message(text: String) {
            panelFor = null
            b.loadHTML(panelMessage(text))
        }
        if (run == null) return message("Select a run to see its results here.")
        val base = listedFor ?: return message("Select a run to see its results here.")
        if (!trusted()) return message(SaffronStatusService.UNTRUSTED)
        if (base != projectRoot) return message("Select a run of this project to see its results here.")
        if (!again) pages[run.id]?.let { cached ->
            panelFor = run.id
            b.loadHTML(cached)
            return
        }
        val loaded = views[run.id]
        val view = loaded?.first
        when {
            loaded == null -> message(if (showing()) "Loading the results of ${run.name} #${run.number}…" else "The results load when this tab is on screen.")
            view?.bundle == null -> message(view?.reason ?: view?.error ?: loaded.second ?: "This run has no Saffron results.")
            else -> {
                val js = actQuery?.inject("JSON.stringify([a, f || '', s || '', b || ''])") ?: ""
                // The page the view wrote beside the run's report, read from the run's own folder only.
                val cache = base.resolve(".saffron").resolve("ci").normalize()
                val file = view.panelHtml?.let { base.resolve(it).normalize() }?.takeIf { it.startsWith(cache) }
                ApplicationManager.getApplication().executeOnPooledThread {
                    val page = file?.let { runCatching { java.nio.file.Files.readString(it) }.getOrNull() }?.let { withActions(it, js) }
                    ApplicationManager.getApplication().invokeLater({
                        if (load != panelLoads) return@invokeLater
                        if (page == null) {
                            // Only a runner that writes no page is too old.
                            if (view.panelHtml == null) {
                                message(panelNeedsRunner(latest?.version))
                                return@invokeLater
                            }
                            // The runner's cache eviction removed the page since these results were kept:
                            // forget them and load the run again, once.
                            if (reloaded.add(run.id)) {
                                views.remove(run.id)
                                pages.remove(run.id)
                                message("Loading the results of ${run.name} #${run.number}…")
                                if (base == projectRoot && listedFor == base) view(base, run)
                                return@invokeLater
                            }
                            reloaded.remove(run.id)
                            message("The results page ${view.panelHtml} could not be read.")
                            return@invokeLater
                        }
                        reloaded.remove(run.id)
                        // Only a real page is kept: a message is shown again, never cached.
                        pages[run.id] = page
                        panelFor = run.id
                        b.loadHTML(page)
                    }, project.disposed)
                }
            }
        }
    }

    /** A button on the results page: what the toolbar does, for the run on screen. */
    private fun onPageAction(action: String, feature: String, scenario: String, browserName: String) {
        val run = selectedRun() ?: return
        if (run.id != panelFor) return
        when (action) {
            "trace" -> if (scenario.isNotEmpty()) {
                SaffronRunner.execute(project, "Saffron: CI replay") {
                    it.command = "trace"
                    it.paths = ciTraceSelector(CiScenario(feature = feature, scenario = scenario, displayName = scenario, browser = browserName.ifEmpty { null }))
                    it.extraArgs = reportArgs("trace", run).drop(1).joinToString(" ")
                }
            }
            "open" -> if (feature.isNotEmpty()) openScenario(latest?.features ?: emptyList(), feature, scenario)
            "report" -> openReport()
            "import" -> importSelected()
            "run" -> openSelected()
        }
    }

    private fun summary(result: RunImport, run: CiRun): String {
        // A label starting with "<html>" renders as HTML, and a workflow's name is anyone's who opens a pull request: a
        // zero-width space before a name starting with "<" keeps it text (found in review).
        result.error?.let { return "${if (run.name.startsWith("<")) "\u200B" else ""}${run.name} #${run.number} was not imported: $it" }
        val imported = result.proposals.count { it.outcome == "imported" }
        val refused = result.proposals.count { it.outcome == "refused" }
        val warned = if (result.warnings.isNotEmpty()) "${result.warnings.size} warning${if (result.warnings.size == 1) "" else "s"}" else null
        // As the CLI decides "Nothing changed": no proposal, screenshot, trace or report written.
        val wrote = (result.evidence?.written ?: 0) > 0 || result.report == "written"
        // Only a report written becomes the last run; screenshots or traces alone do not.
        val last = if (result.report == "written") "; its report is now the last run" else ""
        if (imported == 0 && refused == 0 && wrote) return "No new proposals from ${run.name} #${run.number}$last${warned?.let { " ($it)" } ?: ""}."
        // The runner's words, with or without proposals in the run.
        if (imported == 0 && refused == 0) return "Nothing changed: this was already imported."
        return listOfNotNull(
            "$imported proposal${if (imported == 1) "" else "s"} from ${run.name} #${run.number} ready for review in Proposals",
            if (refused > 0) "$refused not imported" else null,
            warned,
        ).joinToString(", ") + "."
    }
}

/**
 * Why a runner shows no results page: it writes none before saffron-ai 1.0.0. Said from the
 * project's own version, never "update to latest", which may not have 1.0.0 yet.
 */
internal fun panelNeedsRunner(version: String?): String =
    "The results page arrives with saffron-ai 1.0.0" + (version?.takeIf { it.isNotBlank() }?.let { "; this project has $it" } ?: "") + "."

/** A page in the results' own colours, for the moments there is no page to show. */
private fun panelMessage(text: String) =
    "<html><body style=\"margin:0;padding:24px;background:#131416;color:#7E8388;font:13px system-ui,sans-serif\">" +
        StringUtil.escapeXmlEntities(text) + "</body></html>"

/**
 * A watch on [dir] for VFS changes, a child of [parent] so it goes with it, or null when [parent] is already gone
 * (the watch is then released at once). Safe off the UI thread.
 */
internal fun watchFolder(parent: Disposable, dir: Path): Disposable? {
    val fs = LocalFileSystem.getInstance()
    val request = fs.addRootToWatch(dir.toString(), false) ?: return null
    val watch = Disposable { fs.removeWatchedRoot(request) }
    if (Disposer.tryRegister(parent, watch)) return watch
    fs.removeWatchedRoot(request)
    return null
}
