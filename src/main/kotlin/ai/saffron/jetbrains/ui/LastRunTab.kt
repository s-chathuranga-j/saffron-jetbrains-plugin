package ai.saffron.jetbrains.ui

import ai.saffron.jetbrains.run.PLATFORM_LABELS
import ai.saffron.jetbrains.run.SaffronRunner
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ide.util.treeView.TreeState
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.Alarm
import com.intellij.util.ui.tree.TreeUtil
import java.awt.BorderLayout
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** What opening a row's screenshot, video or crash report comes to: the file to show, or why there is none. */
internal class Shown<T>(val file: T? = null, val problem: String? = null)

/** What the tab says when it lists no scenario. An interrupted run never reads as everything passed. */
internal fun lastRunEmptyText(status: ProjectStatus?, teardownFailed: Boolean = false, thisRun: ThisRun? = status?.lastRun?.let(::thisRun)): String {
    val run = status?.lastRun
    // This run's own, where its report keeps rows of earlier runs too: they are not what this run is said to have passed.
    val unmet = run?.combined?.checksNotMet ?: run?.accessibility?.notMet ?: 0
    val earlier = thisRun?.let { " in this run, ${it.earlierRows} more in the report from earlier runs" }.orEmpty()
    return when {
        status == null -> "Loading…"
        run == null -> "No run yet"
        // Saying "everything passed" would be a claim this data cannot support.
        run.attention == null -> "Update saffron-ai to 0.7.2 or later, which lists failure screenshots"
        run.interrupted -> "Run interrupted: ${run.notRun ?: "some"} scenario(s) did not run, and count as neither passed nor failed"
        // The runner exits 2 for it (VS Code's words).
        teardownFailed -> "Teardown failed: the scenarios passed; check for processes or containers left running"
        // A run of named scenarios folded into the earlier report: its own counts, the kept rows apart.
        unmet > 0 -> "Every scenario passed, ${notMetText(unmet)}: ${thisRun?.counts ?: "${run.totals.green} green"}$earlier"
        thisRun != null -> "Everything passed: ${thisRun.counts}$earlier"
        else -> "Everything passed: ${run.totals.green} green in the last run"
    }
}

/** Where the run was, and that a run started here goes to another environment ([now]), where it does. */
internal fun ranOnText(environment: String, now: String?): String =
    "Ran on $environment" + if (now != null && now != environment) ". Runs you start here use $now (Environment, in the Files tab)" else ""

/** The row heading a run folded into an earlier report: its own counts, and never a check of its own that did not hold left out (VS Code's words). */
internal fun thisRunLabel(own: ThisRun, unmet: Int): String = "This run: ${own.counts}" + if (unmet > 0) ", ${notMetText(unmet)}" else ""

/** A run of named scenarios folded into the earlier report: its own [counts], and how many rows came from earlier runs. */
internal class ThisRun(val counts: String, val earlierRows: Int)

/** From saffron-ai's `lastRun.counts` and `combined`; null from a runner without them (the report says it then) or with no earlier rows. */
internal fun thisRun(run: StatusLastRun): ThisRun? = run.combined?.takeIf { it.earlierRows > 0 && run.counts != null }?.let { ThisRun(run.counts!!, it.earlierRows) }

/** The device a row ran on, "ios" or "android": saffron-ai 1.6.3's `platform`, else `browser`, which holds it before then. Null for a browser or API row. */
internal fun attentionPlatform(a: StatusAttention): String? = a.platform ?: a.browser?.takeIf { it == "ios" || it == "android" }

/**
 * A device row always says its platform, and the device it ran on where the run's report names one (a cloud device or
 * an iPhone, saffron-ai 1.6.4); a browser matrix lists a scenario once per browser, and the label says which.
 */
internal fun attentionLabel(a: StatusAttention, matrix: Boolean, device: String? = null): String {
    val platform = attentionPlatform(a)
    return when {
        platform != null -> "${a.scenario} · ${PLATFORM_LABELS[platform] ?: platform}" + (device?.let { ", $it" } ?: "")
        matrix && a.browser != null -> "${a.scenario} · ${a.browser}"
        else -> a.scenario
    }
}

/** A red the app did not cause (`blocked`, saffron-ai 1.4.0) is not run, with the runner's reason, as its status counts it. */
internal fun attentionNotRun(a: StatusAttention): Boolean = a.status == "red" && a.blocked != null

/** A row's grey text: the failed step or the feature, after "not run · <reason>" for a red that did not run. */
internal fun attentionDetail(a: StatusAttention): String =
    (if (attentionNotRun(a)) listOfNotNull("not run", BLOCKED_LABEL[a.blocked]) else emptyList()).plus(a.failedStep ?: a.feature).joinToString(" · ")

/**
 * `feature:scenario` for `saffron trace`, so two features with a scenario of the same name
 * are told apart, and `@browser` when the row names one (saffron-ai 0.9.9 and later), so a
 * browser matrix opens that browser's execution alone.
 */
internal fun attentionTraceSelector(a: StatusAttention): String =
    "${a.feature}:${a.scenario}" + (a.browser?.let { "@$it" } ?: "")

/**
 * The picture a row opens, as the runner picks it: the failure, then the page before a heal.
 * Only those two are pictures: an API scenario's "requests" transcript is JSON.
 */
internal fun screenshotOf(evidence: List<StatusEvidence>): StatusEvidence? =
    evidence.firstOrNull { it.kind == "failure" } ?: evidence.firstOrNull { it.kind == "before-heal" }

/** What Open Replay steps through: the execution trace, or an API scenario's request transcript (saffron trace opens either). */
internal fun hasReplay(evidence: List<StatusEvidence>): Boolean =
    evidence.any { it.kind == "trace" || it.kind == "requests" }

/**
 * The video a row opens. A page's first (video.webm, its main page). A [device]'s last: it writes one per hold of the
 * device (video.mp4, video-2.mp4, ...), in order, and the run failed in the last.
 * Known limit: one video only; a scenario with several tabs, sessions or holds has the others in the HTML report.
 */
internal fun videoOf(evidence: List<StatusEvidence>, device: Boolean = false): StatusEvidence? =
    evidence.filter { it.kind == "video" }.let { if (device) it.lastOrNull() else it.firstOrNull() }

/** An app's crash report (crash.txt, masked), kept on a red where the app crashed, from saffron-ai 1.6.3. */
internal fun crashOf(evidence: List<StatusEvidence>): StatusEvidence? = evidence.firstOrNull { it.kind == "crash" }

/**
 * What to write to keep [what], trace or video. After saffron-ai 1.8.4 its place is the "results" block. An older one
 * passes over that block, so it is told the top of the file, and so is a project of an unknown version: that place always works.
 */
private fun keepSetting(what: String, version: String): String {
    val setting = "\"$what\": \"retain-on-failure\""
    return (if (runnerAtLeast(version, 1, 8, 5)) "\"results\": { $setting }" else setting) + " in saffron.config.json"
}

/** Why a row has no replay. A device run (browser "ios" or "android") writes one from saffron-ai 1.6.2. [version] is the project's saffron-ai. */
internal fun noReplayNote(a: StatusAttention, version: String): String =
    if (a.browser == "ios" || a.browser == "android") "No execution trace for \"${a.scenario}\". On a device Open Replay needs saffron-ai 1.6.2 or later, with ${keepSetting("trace", version)}; then run again."
    else "No execution trace for \"${a.scenario}\". Open Replay needs saffron-ai 0.9.0 or later, with ${keepSetting("trace", version)}; then run again."

/** Why a row has no video. [version] is the project's saffron-ai. */
internal fun noVideoNote(a: StatusAttention, version: String): String =
    "No video of \"${a.scenario}\". Set ${keepSetting("video", version)}, then run again."

/**
 * Reads, checks and copies a row's picture, then finds the copy in the VFS.
 * Disk work that takes long enough on a WSL path or a network share, with a
 * full-page picture, to freeze the IDE, so it is never run on the UI thread.
 */
internal fun screenshotToShow(base: String, shot: StatusEvidence, scenario: String): Shown<VirtualFile> {
    val file = evidenceFile(base, shot, "screenshot", scenario).let { (f, problem) -> f ?: return Shown(problem = problem) }
    val bytes = currentEvidence(file, shot.sha256) ?: return Shown(problem = replaced("screenshot", scenario))
    // The checked bytes, not the path: a run writing the file between the
    // check and the editor's own read would otherwise still be shown. A
    // runner before digests has nothing to check against, so the path opens
    // as it is.
    val shown = shot.sha256?.let { sha ->
        try {
            checkedCopy(bytes, sha, file)
        } catch (e: java.io.IOException) {
            return Shown(problem = "Could not prepare the screenshot of \"$scenario\" for viewing: ${e.message}")
        }
    } ?: file
    val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(shown) ?: return Shown()
    // The editor reads the IDE's copy of the file, which can still hold
    // an earlier picture at this path. Bring it up to date.
    VfsUtil.markDirtyAndRefresh(false, false, false, vf)
    return Shown(file = vf)
}

/**
 * A row's video, for the system to play: the checked copy (buy-shoes-ios-video.mp4), streamed and hashed, never read
 * into memory, as a device's video runs to tens of MB. A page's video has no digest from the runner and opens as it
 * is. Only a .mp4 or .webm is handed on: the path comes from a report, which may be an imported CI run's. Reads the disk.
 */
internal fun videoToShow(base: String, video: StatusEvidence, scenario: String, root: java.io.File = evidenceCopies()): Shown<java.io.File> {
    if (!video.file.endsWith(".mp4") && !video.file.endsWith(".webm")) return Shown(problem = "Not opened: ${video.file} is not a video.")
    val file = evidenceFile(base, video, "video", scenario).let { (f, problem) -> f ?: return Shown(problem = problem) }
    val sha = video.sha256 ?: return Shown(file)
    return try {
        checkedStreamCopy(file, sha, root)?.let { Shown(it) } ?: Shown(problem = replaced("video", scenario))
    } catch (e: java.io.IOException) {
        Shown(problem = "Could not prepare the video of \"$scenario\" for viewing: ${e.message}")
    }
}

/**
 * A row's crash report as a read-only file in the editor, holding the checked text itself: a run writing crash.txt
 * meanwhile cannot change what is shown, and the report is never edited. Named as a copy is (buy-shoes-ios-crash.txt).
 * One file per report and digest in [opened], so opening it again shows the editor tab already open. Reads the disk.
 */
internal fun crashToShow(
    base: String,
    crash: StatusEvidence,
    scenario: String,
    opened: java.util.concurrent.ConcurrentMap<Pair<String, String>, VirtualFile> = java.util.concurrent.ConcurrentHashMap(),
): Shown<VirtualFile> {
    val file = evidenceFile(base, crash, "crash report", scenario).let { (f, problem) -> f ?: return Shown(problem = problem) }
    val bytes = currentEvidence(file, crash.sha256) ?: return Shown(problem = replaced("crash report", scenario))
    fun make(): VirtualFile = LightVirtualFile(copyName(file), PlainTextFileType.INSTANCE, String(bytes, Charsets.UTF_8)).apply { isWritable = false }
    return Shown(crash.sha256?.let { opened.getOrPut(crash.file to it, ::make) } ?: make())
}

/** [ev]'s file under [base], or why it cannot be opened, naming [what] ("screenshot") of [scenario]. Reads the disk. */
private fun evidenceFile(base: String, ev: StatusEvidence, what: String, scenario: String): Pair<java.io.File?, String?> {
    val file = projectFile(java.nio.file.Path.of(base), ev.file)?.toFile() ?: return null to "Not opened: ${ev.file} is outside the project."
    if (ev.sha256 != null && !isSha256(ev.sha256)) return null to "Not opened: the digest the run gave for ${ev.file} is not a SHA-256."
    if (!file.isFile) return null to "The $what of \"$scenario\" is gone. ${what.replaceFirstChar { it.uppercase() }}s are kept for the latest run only."
    return file to null
}

private fun replaced(what: String, scenario: String) = "A later run replaced the $what of \"$scenario\". Refresh to see its results."

/** A Last Run row's tooltip: after an import the report's text comes from CI, so it is escaped. [report]: lines from the run's report. */
internal fun attentionTooltip(a: StatusAttention, screenshot: Boolean, report: List<String> = emptyList()): String? {
    // A device row's picture is the device's screen, not a page.
    val device = attentionPlatform(a)?.let { PLATFORM_LABELS[it] ?: it }
    return tooltipHtml(
        "${a.feature} › ${a.scenario}",
        a.failedStep?.let { "Failed step: $it" },
        a.error,
        when {
            device != null && screenshot -> "Double-click to open the screen of the $device device at that moment."
            device != null -> "No picture of the $device device's screen for this one; double-click opens the scenario."
            screenshot -> "Double-click to open the screenshot."
            else -> "No screenshot for this one; double-click opens the scenario."
        },
        *report.toTypedArray(),
    )
}

/** The project's .saffron/reports/latest.json while it is the report of the run that started at [startedAt]; else null. Reads the disk. */
internal fun runReport(base: java.nio.file.Path, startedAt: String): JsonObject? = runCatching {
    JsonParser.parseString(java.nio.file.Files.readString(base.resolve(".saffron/reports/latest.json"))).asJsonObject
        .takeIf { it.get("startedAt")?.takeIf { s -> s.isJsonPrimitive }?.asString == startedAt }
}.getOrNull()

/** The most rows of one check the runner's report keeps. */
private const val REPORT_ROWS = 5

private fun text(e: JsonElement?): String? = e?.takeIf { it.isJsonPrimitive }?.asString
private fun objects(e: JsonElement?): List<JsonObject> = e?.takeIf { it.isJsonArray }?.asJsonArray?.filter { it.isJsonObject }?.map { it.asJsonObject } ?: emptyList()
private fun texts(e: JsonElement?): List<String> = e?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull(::text) ?: emptyList()

/** The key a report scenario and a Last Run row share: feature (forward slashes), display name, browser. */
private fun scenarioKey(feature: String?, scenario: String?, browser: String?) = "${feature.orEmpty().replace('\\', '/')}\n${scenario.orEmpty()}\n${browser.orEmpty()}"
private fun keyOf(a: StatusAttention) = scenarioKey(a.feature, a.scenario, a.browser)
private fun keyOf(s: JsonObject) = scenarioKey(text(s.get("feature")), text(s.get("scenario")), text(s.get("browser")))

/** The report's scenarios by key, indexed once, the first of a key winning. */
private fun scenariosByKey(report: JsonObject): Map<String, JsonObject> =
    LinkedHashMap<String, JsonObject>().also { m -> for (s in objects(report.get("scenarios"))) m.putIfAbsent(keyOf(s), s) }

private fun instant(e: JsonElement?): java.time.Instant? = text(e)?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }

/**
 * A scenario a run of named scenarios kept from the last report: run before this run
 * started, as the runner's report tells it apart ("from the run of ..."). Its rows are not this run's.
 */
internal fun keptFromEarlier(report: JsonObject, s: JsonObject): Boolean {
    val ran = instant(s.get("ranAt")) ?: return false
    val started = instant(report.get("startedAt")) ?: return false
    return ran.isBefore(started)
}

/** Rows database cleanup could not undo, named to remove by hand, as the runner's report lists them. */
private fun cleanupLines(rows: List<String>): List<String> =
    if (rows.isEmpty()) emptyList()
    else listOf("database cleanup", "Cleanup could not undo ${rows.size} row${if (rows.size == 1) "" else "s"} this scenario wrote: remove ${if (rows.size == 1) "it" else "them"} by hand. The verdict stands.") + rows

/**
 * What a run report keeps about one of its scenarios beyond status, as plain lines, in the words of the
 * runner's report: the rows each database check found (`dbRows` on a step result: the database it ran on, the
 * count, the statement, the first rows, masked as the runner kept them), then the rows cleanup could not undo
 * (`dbCleanup`), under "from the run of ..." for one kept from an earlier run. The report may be an imported CI
 * run's: read as untrusted, every value as text.
 */
private fun scenarioLines(report: JsonObject, scenario: JsonObject): List<String> {
    val checks = objects(scenario.get("steps")).flatMap { step ->
        objects(step.get("dbRows")).flatMap { c ->
            val count = c.get("count")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0
            val rows = c.get("rows")?.takeIf { it.isJsonArray }?.asJsonArray?.take(REPORT_ROWS) ?: emptyList()
            val gherkin = text(step.get("gherkin"))?.lineSequence()?.first()?.trim().orEmpty()
            val sql = text(c.get("sql")).orEmpty().replace(Regex("\\s+"), " ").trim()
            val db = text(c.get("database"))?.let { "the $it database" } ?: "database"
            listOf("In \"$gherkin\", $db: $count row${if (count == 1) "" else "s"} · $sql") +
                rows.map { it.toString() } +
                (if (count > rows.size) listOf("... ${count - rows.size} more") else emptyList())
        }
    }
    val lines = checks + cleanupLines(texts(scenario.get("dbCleanup")))
    // Said whether or not it has database lines: the row itself is not this run's.
    if (!keptFromEarlier(report, scenario)) return lines
    val ran = instant(scenario.get("ranAt"))!!.toString().replace("T", " ").take(16)
    return listOf("From the run of $ran UTC: kept from an earlier run, this run did not run this scenario.") + lines
}

/** [scenarioLines] for the report's scenario a Last Run row lists; none when the report has no such scenario. */
internal fun reportStepLines(report: JsonObject?, a: StatusAttention): List<String> {
    report ?: return emptyList()
    return scenariosByKey(report)[keyOf(a)]?.let { scenarioLines(report, it) } ?: emptyList()
}

/**
 * The rows cleanup could not undo that no listed row shows, this run's only, as one row's count and tooltip lines:
 * the run's own (a Fixture's, kept for its feature's scenarios until the run ended, the report's top-level
 * `dbCleanup`), and those of scenarios this run ran that status does not list (a green one's). Null when none.
 */
internal fun cleanupSummary(report: JsonObject?, attention: List<StatusAttention>): Pair<Int, List<String>>? =
    report?.let { cleanupSummary(it, scenariosByKey(it), attention.mapTo(HashSet(), ::keyOf)) }

private fun cleanupSummary(report: JsonObject, byKey: Map<String, JsonObject>, listed: Set<String>): Pair<Int, List<String>>? {
    class Group(val fixture: Boolean, val feature: String, val scenario: String, val rows: List<String>)
    val groups = objects(report.get("dbCleanup")).map { c -> Group(c.get("fixture")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true, text(c.get("feature")).orEmpty(), text(c.get("scenario")).orEmpty(), texts(c.get("rows"))) } +
        byKey.values.filter { s -> s.get("dbCleanup")?.isJsonArray == true && keyOf(s) !in listed && !keptFromEarlier(report, s) }
            .map { s -> Group(false, text(s.get("feature")).orEmpty(), text(s.get("scenario")).orEmpty(), texts(s.get("dbCleanup"))) }
    val kept = groups.filter { it.rows.isNotEmpty() }
    val count = kept.sumOf { it.rows.size }
    if (count == 0) return null
    return count to (listOf("database cleanup", "Cleanup could not undo these rows: remove them by hand. The verdicts stand.") + kept.flatMap { g ->
        listOf("${if (g.fixture) "fixture" else "scenario"} \"${g.scenario}\" · ${g.feature}") +
            (if (g.fixture) listOf("Its rows were the feature's, kept for its scenarios until the run ended.") else emptyList()) + g.rows
    })
}

/**
 * What Last Run takes from the run's report, worked out off the UI thread: each listed row's lines by key, the listed
 * rows kept from an earlier run, the cleanup row, the teardown, and this run's own counts when the report holds earlier rows.
 */
internal class ReportLines(
    val byRow: Map<String, List<String>>,
    val cleanup: Pair<Int, List<String>>?,
    val teardownFailed: Boolean,
    private val kept: Set<String> = emptySet(),
    val thisRun: ThisRun? = null,
    /** The device each listed row ran on, where the report names one: status leaves it out. */
    private val devices: Map<String, String> = emptyMap(),
) {
    fun linesFor(a: StatusAttention): List<String> = listOfNotNull(deviceFor(a)?.let { "Ran on $it." }) + byRow[keyOf(a)].orEmpty()
    fun deviceFor(a: StatusAttention): String? = devices[keyOf(a)]?.takeIf { attentionPlatform(a) != null }
    val anyRows: Boolean get() = byRow.isNotEmpty() || devices.isNotEmpty()
    fun keptFromEarlier(a: StatusAttention): Boolean = keyOf(a) in kept
}

/** The runner's report's own counts: `invocation.totals` when it holds rows kept from earlier runs. */
internal fun thisRunOf(report: JsonObject): ThisRun? {
    val totals = report.get("invocation")?.takeIf { it.isJsonObject }?.asJsonObject?.get("totals")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    val earlier = objects(report.get("scenarios")).count { keptFromEarlier(report, it) }
    if (earlier == 0) return null
    fun n(key: String) = totals.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0
    return ThisRun("${n("green")} passed, ${n("yellow")} pending review, ${n("red")} failed", earlier)
}

/** The run's report read and worked out for [attention], once: null when the report is not that run's. Reads the disk. */
internal fun reportLines(base: java.nio.file.Path, startedAt: String, attention: List<StatusAttention>): ReportLines? {
    val report = runReport(base, startedAt) ?: return null
    val byKey = scenariosByKey(report)
    val listed = attention.mapTo(HashSet(), ::keyOf)
    val byRow = listed.mapNotNull { key -> byKey[key]?.let { s -> scenarioLines(report, s).takeIf { it.isNotEmpty() }?.let { key to it } } }.toMap()
    val kept = listed.filterTo(HashSet()) { key -> byKey[key]?.let { keptFromEarlier(report, it) } == true }
    // An imported report's name is text, one line.
    val devices = listed.mapNotNull { key ->
        byKey[key]?.get("device")?.takeIf { it.isJsonObject }?.asJsonObject?.get("label")?.let(::text)?.lineSequence()?.first()?.trim()?.takeIf { it.isNotEmpty() }?.let { key to it }
    }.toMap()
    return ReportLines(byRow, cleanupSummary(report, byKey, listed), teardownFailed(report), kept, thisRunOf(report), devices)
}

private class RunRow(
    var label: String,
    var detail: String = "",
    val icon: Icon? = null,
    var tooltip: String? = null,
    val attention: StatusAttention? = null,
    /** The scenario of a run going now. */
    val live: LiveRow? = null,
) {
    override fun toString(): String = label
}

/** How often a run going is read again: it writes where it is three times a second. */
private const val LIVE_EVERY_MS = 1000

/**
 * What the last run left to look at: failed scenarios, then healed ones.
 * Double-click opens the screenshot of the page at the moment it went wrong,
 * in the IDE's image viewer, which usually answers "why" faster than the
 * error text. Without a screenshot, it opens the scenario.
 */
class LastRunTab(project: Project, parent: Disposable) : StatusTab(project, parent) {

    private val root = DefaultMutableTreeNode(RunRow("Saffron"))
    private val model = DefaultTreeModel(root)
    private var features: List<StatusFeature> = emptyList()
    /** When the listed run started: Open Replay names it, so a later run is not opened in its place. */
    private var shownRun: String? = null
    /** The status shown: a disk read started for an earlier one no longer applies. */
    private var rendered: ProjectStatus? = null
    /** The listed run's HTML report, project-relative. */
    private var reportHtml: String? = null
    /**
     * Each crash report opened, by file and digest: opened again, its editor tab comes forward rather than a second one.
     * Known limit: never emptied; a crash report is small and a session opens few.
     */
    private val crashReports = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, VirtualFile>()
    private val tree = rows(model, "Last run results")

    /** The runs going now, above the last run's results while there is one. */
    private val liveRoot = DefaultMutableTreeNode(RunRow("Running"))
    private val liveModel = DefaultTreeModel(liveRoot)
    private val liveTree = rows(liveModel, "Runs going now")
    private var liveShown: List<LiveNote> = emptyList()
    private val liveAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, parent)
    private val split = JBSplitter(true, 0.5f)
    /** The named environment the run was on, and the one runs started here use where that is another; empty without one. */
    internal val ranOn = com.intellij.ui.components.JBLabel().apply { border = com.intellij.util.ui.JBUI.Borders.empty(4, 8, 0, 8); isVisible = false }

    private fun rows(model: DefaultTreeModel, name: String) = Tree(model).apply {
        accessibleContext.accessibleName = name
        isRootVisible = false
        showsRootHandles = true
        cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                val r = (value as? DefaultMutableTreeNode)?.userObject as? RunRow ?: return
                icon = r.icon
                append(r.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                if (r.detail.isNotEmpty()) append("  ${r.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                toolTipText = r.tooltip
            }
        }
    }

    init {
        toolbar = toolbar(
            action("Open Screenshot", "The page, or the device's screen, at the moment the selected scenario went wrong", AllIcons.FileTypes.Image) { openScreenshot() },
            action("Open Video", "Play the selected scenario's video: the page, or the device's screen, as it ran (the video setting in saffron.config.json)", AllIcons.Actions.Play_forward) { openVideo() },
            action("Open Crash Report", "The app's crash report, when the selected scenario's app crashed (saffron-ai 1.6.3 or later)", AllIcons.Debugger.Db_exception_breakpoint) { openCrashReport() },
            action("Open Replay", "Step through the selected scenario's run, or every traced scenario when none is selected: the page (or the device's screen) at every action, the network alongside (saffron trace)", AllIcons.Actions.Execute) { openReplay() },
            action("Open Scenario", "Jump to the selected scenario in its feature file", AllIcons.Actions.EditSource) { openScenario() },
            action("Open Report", "The last run's HTML report in the browser: every scenario and step", AllIcons.Nodes.PpWeb) { openReport() },
            action("Refresh", "Reload the status", AllIcons.Actions.Refresh) { refreshStatus() },
            action("Open Runner UI", "The runner's own window for this project, in the browser (saffron ui, beta): runs shown live, traces, proposals and settings. It stops with its Run tab", AllIcons.General.Web) {
                val version = rendered?.version.orEmpty()
                if (version.isNotEmpty() && !runnerAtLeast(version, 1, 5, 0)) note.text = "The runner UI needs saffron-ai 1.5.0 or later; this project has $version."
                else SaffronRunner.execute(project, "Saffron: runner UI") { it.command = "ui" }
            },
        )
        tree.emptyText.text = "Loading…"
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                selectedLive() ?: return false
                return openScenario()
            }
        }.installOn(liveTree)
        object : DoubleClickListener() {
            // The scenario only when there is no picture: a picture that is
            // gone or replaced says so on the note, and jumping away would hide it.
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val a = selected() ?: return false
                return if (screenshotOf(a.evidence) != null) openScreenshot() else openScenario()
            }
        }.installOn(tree)
        // A message about one row must not sit above another.
        tree.addTreeSelectionListener {
            clearNote()
            if (tree.selectionCount > 0) liveTree.clearSelection()
        }
        // One row of the two trees is selected: the buttons above act on it, never on the other tree's.
        liveTree.addTreeSelectionListener { if (liveTree.selectionCount > 0) tree.clearSelection() }
        setContent(JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(note, BorderLayout.CENTER)
                add(ranOn, BorderLayout.NORTH)
            }, BorderLayout.NORTH)
            add(split.apply { secondComponent = JBScrollPane(tree) }, BorderLayout.CENTER)
        })
        start()
        follow()
    }

    /** Reads the runs going now again and again, while the tab is shown: one started in a terminal tells the IDE nothing. */
    private fun follow() {
        liveAlarm.addRequest({
            if (isShowing) readLive()
            // The tab may have closed while this read the disk.
            if (!alive.isDisposed) follow()
        }, LIVE_EVERY_MS)
    }

    /** The project's runs going now, read here (it reads the disk) and shown on the UI thread. */
    internal fun readLive() {
        val base = projectRoot
        val runs = liveRuns(base)
        ApplicationManager.getApplication().invokeLater({ if (base == projectRoot) showLive(runs) }) { alive.isDisposed || project.isDisposed }
    }

    private fun showLive(runs: List<LiveNote>) {
        if (runs == liveShown) return
        // The last one ended: its results are the last run's now, and what the one before it left is not shown as them.
        if (runs.isEmpty()) {
            root.removeAllChildren()
            model.reload()
            tree.emptyText.text = "Loading the results…"
            refreshStatus()
        }
        liveShown = runs
        val was = TreeState.createOn(liveTree, liveRoot)
        val opened = liveRoot.childCount
        fun headers() = liveRoot.children().toList().map { it as DefaultMutableTreeNode }
        // Closed by hand: one read before its first scenario started has no rows, and was never open.
        val closed = headers().indices.filter { i -> headers()[i].let { it.childCount > 0 && liveTree.isCollapsed(TreePath(it.path)) } }
        liveRoot.removeAllChildren()
        for (run in runs) {
            val header = DefaultMutableTreeNode(RunRow("Running now", liveCounts(run.live), AnimatedIcon.Default.INSTANCE, tooltipHtml(runText(run), "Progress only: the results of record are the report the run writes at its end.")))
            liveRoot.add(header)
            val live = run.live ?: continue
            for (r in live.attention + live.now) {
                val icon = when {
                    r.status == null -> if (r.agent != null) AllIcons.Actions.Lightning else AllIcons.Actions.Execute
                    r.status != "red" -> AllIcons.General.Warning
                    r.blocked != null -> AllIcons.RunConfigurations.TestIgnored
                    else -> AllIcons.General.Error
                }
                header.add(DefaultMutableTreeNode(RunRow(liveLabel(r, live), liveDetail(r), icon, tooltipHtml("${r.feature} › ${r.scenario}", r.error, "Double-click opens the scenario."), live = r)))
            }
        }
        liveModel.reload()
        // One closed or selected stays so from one reading to the next.
        if (opened == runs.size) was.applyTo(liveTree, liveRoot)
        headers().forEachIndexed { i, header -> if (opened != runs.size || i !in closed) liveTree.expandPath(TreePath(header.path)) }
        split.firstComponent = if (runs.isEmpty()) null else split.firstComponent ?: JBScrollPane(liveTree)
    }

    override fun render(status: ProjectStatus?) {
        // The row selected, found again below by its scenario, never by a name another feature's row shares: without
        // it after a reload, Open Replay would replay every traced scenario.
        val was = selected()?.let(::attentionTraceSelector)
        root.removeAllChildren()
        rendered = status
        features = status?.features ?: emptyList()
        val run = status?.lastRun
        reportHtml = run?.reportHtml
        // Runners before 0.9.1 have no --run and would refuse the command itself.
        shownRun = run?.startedAt?.takeIf { it.isNotBlank() && runnerAtLeast(status?.version ?: "", 0, 9, 1) }
        val attention = run?.attention
        val environment = run?.environment?.takeIf { it.isNotBlank() }
        ranOn.text = environment?.let { ranOnText(it, SaffronStatusService.getInstance(project).environmentNow) }.orEmpty()
        ranOn.isVisible = environment != null
        tree.emptyText.text = lastRunEmptyText(status)
        val started = run?.startedAt
        // Cut short with scenarios listed: the tree says so above them.
        if (run != null && run.interrupted && !attention.isNullOrEmpty()) {
            root.add(DefaultMutableTreeNode(RunRow("Run interrupted", "${run.notRun ?: "some"} not run", AllIcons.Actions.Suspend)))
        }
        for ((label, icon, inGroup) in listOf<Triple<String, Icon, (StatusAttention) -> Boolean>>(
            Triple("Failed", AllIcons.General.Error) { it.status == "red" && !attentionNotRun(it) },
            Triple("Not run", AllIcons.RunConfigurations.TestIgnored, ::attentionNotRun),
            // Yellow is healed, a first recording or a proposal not yet verified: all pending review.
            Triple("Pending review", AllIcons.General.Warning) { it.status == "yellow" },
        )) {
            val group = attention.orEmpty().filter(inGroup)
            if (group.isEmpty()) continue
            val parent = DefaultMutableTreeNode(RunRow(label, "${group.size}", AllIcons.Nodes.Folder))
            for (a in group) {
                val shot = screenshotOf(a.evidence)
                parent.add(
                    DefaultMutableTreeNode(
                        RunRow(
                            attentionLabel(a, run?.browsers != null),
                            attentionDetail(a),
                            if (shot != null) AllIcons.FileTypes.Image else icon,
                            attentionTooltip(a, shot != null),
                            a,
                        ),
                    ),
                )
            }
            root.add(parent)
        }
        // A run of named scenarios folded into the earlier report: its own counts head the rows, which may be earlier runs'.
        val folded = run?.let(::thisRun)
        if (folded != null && !attention.isNullOrEmpty()) root.insert(headline(folded, run?.combined?.checksNotMet ?: 0), 0)
        // What the accessibility checks found. A run that lists no scenario says above it what the empty tree would have.
        var emptyRow: DefaultMutableTreeNode? = null
        run?.accessibility?.let { a ->
            if (root.childCount == 0) emptyRow = DefaultMutableTreeNode(RunRow(tree.emptyText.text, "", AllIcons.General.Information)).also { root.add(it) }
            val told = a.new > 0 || a.notMet > 0 || a.notRun > 0 || a.unchecked > 0 || a.scanned == 0
            root.add(DefaultMutableTreeNode(RunRow("Accessibility", a.text(), if (told) AllIcons.General.Warning else AllIcons.General.Information,
                "Open Report shows each problem in its Accessibility view: where it is and how to fix it.")))
        }
        model.reload()
        TreeUtil.expandAll(tree)
        // The rows each database check found are in the run's report, not in status: added to the tooltips once read.
        // What the status leaves out, from the run's own report (one read): an all-green run whose teardown failed (the
        // report keeps the hooks), the rows each database check found (in the rows' tooltips), and the rows cleanup could
        // not undo, in a row of their own when no listed row shows them.
        if (run != null && attention != null && !started.isNullOrBlank()) {
            val base = projectRoot
            offUiThread(project, alive, { reportLines(base, started, attention) }) { report ->
                if (report == null || rendered !== status) return@offUiThread
                // An older runner's status has no counts of this run's own: the report's.
                val own = folded ?: report.thisRun
                if (attention.isEmpty() && !run.interrupted) {
                    tree.emptyText.text = lastRunEmptyText(status, report.teardownFailed, own)
                    emptyRow?.let {
                        (it.userObject as RunRow).label = tree.emptyText.text
                        model.nodeChanged(it)
                    }
                }
                if (folded == null && report.thisRun != null && attention.isNotEmpty()) model.insertNodeInto(headline(report.thisRun, run?.combined?.checksNotMet ?: 0), root, 0)
                if (report.anyRows) {
                    for (node in root.depthFirstEnumeration().toList()) {
                        val r = (node as? DefaultMutableTreeNode)?.userObject as? RunRow ?: continue
                        val a = r.attention ?: continue
                        report.linesFor(a).takeIf { it.isNotEmpty() }?.let { r.tooltip = attentionTooltip(a, screenshotOf(a.evidence) != null, it) }
                        report.deviceFor(a)?.let {
                            r.label = attentionLabel(a, run.browsers != null, it)
                            model.nodeChanged(node)
                        }
                        // The runner's report marks it "from the run of ..." too: this run did not run it.
                        if (report.keptFromEarlier(a)) {
                            r.detail = listOf(r.detail, "from an earlier run").filter { it.isNotEmpty() }.joinToString(" · ")
                            model.nodeChanged(node)
                        }
                    }
                }
                report.cleanup?.let { (count, lines) ->
                    // A run that lists nothing (all green, interrupted, teardown failed): what the empty tree said stays said
                    // above the row. Inserted, not reloaded: the row selected stays selected.
                    if (root.childCount == 0) model.insertNodeInto(DefaultMutableTreeNode(RunRow(tree.emptyText.text, "", AllIcons.General.Warning)), root, 0)
                    model.insertNodeInto(DefaultMutableTreeNode(RunRow("Database cleanup", "$count row${if (count == 1) "" else "s"} left", AllIcons.General.Warning, tooltipHtml(*lines.toTypedArray()))), root, root.childCount)
                    tree.expandPath(TreePath(root.path))
                }
            }
        }
        was?.let { w -> TreeUtil.findNode(root) { (it.userObject as? RunRow)?.attention?.let(::attentionTraceSelector) == w } }?.let { tree.selectionPath = TreePath(it.path) }
    }

    private fun headline(own: ThisRun, unmet: Int) = DefaultMutableTreeNode(
        RunRow(thisRunLabel(own, unmet), "${own.earlierRows} more in the report from earlier runs", if (unmet > 0) AllIcons.General.Warning else AllIcons.General.Information,
            "A run of named scenarios keeps the earlier report's other rows; those marked \"from an earlier run\" are not this run's."),
    )

    /** The row selected of a run that goes on. */
    private fun selectedLive(): LiveRow? =
        ((liveTree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? RunRow)?.live

    private fun selected(): StatusAttention? =
        ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? RunRow)?.attention

    /**
     * `saffron trace <scenario>` in the Run tool window; it prints the replay's URL and opens it.
     * With no row selected (an all-green run lists none), `saffron trace` opens every traced
     * scenario of the run, or says how to keep traces when it kept none.
     */
    private fun openReplay(): Boolean {
        if (selectedLive() != null) {
            note.text = "This run is still going: its replays come with its results."
            return false
        }
        val a = selected()
        if (a != null && !hasReplay(a.evidence)) {
            // An older runner has no trace setting, so following the second
            // half alone would bring this same message back.
            note.text = noReplayNote(a, rendered?.version.orEmpty())
            return false
        }
        clearNote()
        SaffronRunner.execute(project, "Saffron: replay") {
            it.command = "trace"
            // feature:scenario, so two features with a scenario of the same
            // name are told apart. Written as it is: it starts with the
            // feature path, never a quote, so the field takes it whole,
            // quotes and spacing in the name included.
            it.paths = a?.let(::attentionTraceSelector) ?: ""
            // The run these rows list: the replay refuses a later one.
            it.extraArgs = shownRun?.let { run -> "--run $run" } ?: ""
        }
        return true
    }

    private fun openScreenshot(): Boolean {
        val a = selected() ?: return false
        // A trace is not a picture; the pictures come first, the replay has its own action.
        val shot = screenshotOf(a.evidence) ?: return false
        val base = projectRoot.toString()
        clearNote()
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val result = screenshotToShow(base, shot, a.scenario)
            app.invokeLater({
                // Names its scenario: the selection may have moved on meanwhile.
                result.problem?.let { note.text = it }
                result.file?.let { OpenFileDescriptor(project, it).navigate(true) }
            }, project.disposed)
        }
        return true
    }

    /** The row's video, checked off the UI thread, then handed to the system, which opens it with the file type's default app. */
    private fun openVideo(): Boolean {
        val a = selected() ?: return false
        val video = videoOf(a.evidence, device = attentionPlatform(a) != null)
        if (video == null) {
            note.text = noVideoNote(a, rendered?.version.orEmpty())
            return false
        }
        val base = projectRoot.toString()
        clearNote()
        offUiThread(project, alive, { videoToShow(base, video, a.scenario) }) { shown ->
            shown.problem?.let { note.text = it }
            // The path, not a file: URI, which goes to the browser the IDE is set to: the system opens it with the type's app.
            shown.file?.let { BrowserUtil.open(it.absolutePath) }
        }
        return true
    }

    private fun openCrashReport(): Boolean {
        val a = selected() ?: return false
        val crash = crashOf(a.evidence)
        if (crash == null) {
            note.text = "No crash report for \"${a.scenario}\": its app did not crash, or saffron-ai is older than 1.6.3, which keeps one."
            return false
        }
        val base = projectRoot.toString()
        clearNote()
        offUiThread(project, alive, { crashToShow(base, crash, a.scenario, crashReports) }) { shown ->
            shown.problem?.let { note.text = it }
            shown.file?.let { OpenFileDescriptor(project, it).navigate(true) }
        }
        return true
    }

    private fun openScenario(): Boolean {
        selectedLive()?.let { return openScenario(features, it.feature, it.name ?: it.scenario) }
        val a = selected() ?: return false
        clearNote()
        return openScenario(features, a.feature, a.baseScenario)
    }

    /** The run's HTML report, in the system browser: the full story, every scenario and step. */
    private fun openReport() {
        val html = reportHtml
        val root = projectRoot
        clearNote()
        // The path is checked and the file looked for off the UI thread: both read the disk.
        offUiThread(project, alive, { html?.let { projectFile(root, it) }?.takeIf { java.nio.file.Files.exists(it) } }) { report ->
            if (report == null) note.text = "No HTML report for the last run. Run something first." else BrowserUtil.browse(report.toUri())
        }
    }
}
