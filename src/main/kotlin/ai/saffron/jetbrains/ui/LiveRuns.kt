package ai.saffron.jetbrains.ui

import ai.saffron.jetbrains.run.PLATFORM_LABELS
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A run going in a project, as the note the runner keeps there says (.saffron/reports/running/<pid>.json):
 * wherever it was started, with where it is now in [live].
 */
internal data class LiveNote(val pid: Long = 0, val host: String = "", val at: String = "", val command: String = "", val live: LiveRun? = null)

internal data class LiveRun(
    val phase: String = "",
    val total: Int = 0,
    val passed: Int = 0,
    val pending: Int = 0,
    val failed: Int = 0,
    val notRun: Int = 0,
    /** Written accessibility checks that did not hold and fail no test: their scenarios count as passed. */
    val checksNotMet: Int = 0,
    val waiting: Int = 0,
    val aiCalls: Int = 0,
    val costUsd: Double = 0.0,
    val browsers: List<String> = emptyList(),
    val now: List<LiveRow> = emptyList(),
    val attention: List<LiveRow> = emptyList(),
    /** `{ done, total }`: with several workers, each feature's Fixture runs before any scenario (an older runner writes none). Read as written: not numbers, and none is shown. */
    val fixtures: JsonElement? = null,
)

/** A scenario a run is on ([step] of [steps], or what the [agent] does), or one that finished other than passed ([status]). */
internal data class LiveRow(
    val feature: String = "",
    val scenario: String = "",
    /** The scenario as its file names it: an Outline row's is the Outline's. */
    val name: String? = null,
    val browser: String? = null,
    val platform: String? = null,
    val step: Int = 0,
    val steps: Int = 0,
    val agent: String? = null,
    val status: String? = null,
    val blocked: String? = null,
    val error: String? = null,
)

private val NOTE = Regex("\\d+\\.json")

/** The runs going in the project at [root], oldest first. A dead run's note is the next run's to take away, never the plugin's. Reads the disk. */
internal fun liveRuns(root: Path): List<LiveNote> =
    runCatching { Files.newDirectoryStream(root.resolve(".saffron/reports/running")).use { it.toList() } }.getOrDefault(emptyList())
        .filter { NOTE.matches(it.fileName.toString()) }
        .mapNotNull { f -> runCatching { Gson().fromJson(Files.readString(f), LiveNote::class.java) }.getOrNull() }
        .filter { runCatching { going(it) }.getOrDefault(false) }
        .sortedBy { it.at }

/**
 * Whether the run that wrote [note] goes on: its process lives here, and is no later one that took its number.
 * Known limit: a project in WSL opened from Windows shows none, as its processes are not Windows' own.
 */
private fun going(note: LiveNote): Boolean {
    val at = Instant.parse(note.at)
    val process = ProcessHandle.of(note.pid).orElse(null)?.takeIf { it.isAlive } ?: return false
    val started = process.info().startInstant().orElse(null)
    return (started == null || started.isBefore(at.plusSeconds(60))) && note.host.equals(hostName, ignoreCase = true)
}

/**
 * This machine's name as Node's os.hostname() gives it: a container sharing the project's folder has processes of its own.
 * Read each time: a Mac takes another name as its network changes, and no run would show from then on.
 */
internal val hostName: String
    get() = try {
        InetAddress.getLocalHost().hostName
    } catch (e: UnknownHostException) {
        // "<name>: nodename nor servname provided"
        e.message.orEmpty().substringBefore(":")
    }

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
private val DAY_CLOCK = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.UK)

/** "pid 4321, started 10:32: saffron run checkout.saffron", with the day when that is not today, as the runner names a run. */
internal fun runText(run: LiveNote): String {
    val at = Instant.parse(run.at).atZone(ZoneId.systemDefault())
    return "pid ${run.pid}, started ${(if (at.toLocalDate() == LocalDate.now()) CLOCK else DAY_CLOCK).format(at)}: ${run.command.lineSequence().first()}"
}

/** A run's counts so far, in the words VS Code's Last Run uses. */
internal fun liveCounts(l: LiveRun?): String = if (l == null) "getting ready" else listOfNotNull(
    "stopping".takeIf { l.phase == "stopping" },
    if (l.phase == "setup") fixturesText(l) ?: "getting ready, ${l.total} to run" else "${l.passed + l.pending + l.failed + l.notRun} of ${l.total} done",
    fixturesText(l).takeIf { l.phase != "setup" },
    "${l.failed} failed".takeIf { l.failed > 0 },
    "${l.pending} pending review".takeIf { l.pending > 0 },
    "${l.notRun} not run".takeIf { l.notRun > 0 },
    notMetText(l.checksNotMet).takeIf { l.checksNotMet > 0 },
    "${l.waiting} waiting for the agent".takeIf { l.waiting > 0 },
    "${l.aiCalls} AI call${if (l.aiCalls == 1) "" else "s"}, $${String.format(Locale.ROOT, "%.2f", l.costUsd)}".takeIf { l.aiCalls > 0 },
).joinToString(" · ")

/** "fixtures first, 12 of 40": in place of "getting ready" before the first scenario, beside the count before a later browser's. */
private fun fixturesText(l: LiveRun): String? {
    val (done, total) = listOf("done", "total").map { ((l.fixtures as? JsonObject)?.get(it) as? JsonPrimitive)?.takeIf { p -> p.isNumber } ?: return null }
    return "fixtures first, ${done.asNumber} of ${total.asNumber}"
}

/** A row's scenario, with its lane: an app row's platform always, a browser only where the run has several lanes. */
internal fun liveLabel(r: LiveRow, l: LiveRun): String =
    (r.platform?.let { PLATFORM_LABELS[it] ?: it } ?: r.browser?.takeIf { l.browsers.size > 1 })?.let { "${r.scenario} · $it" } ?: r.scenario

/** What became of a row that finished ("failed · <error>"), or where one that runs is. */
internal fun liveDetail(r: LiveRow): String = when {
    r.status != null -> listOfNotNull(if (r.status != "red") "pending review" else if (r.blocked != null) "not run" else "failed", firstLine(r.error)).joinToString(" · ")
    r.agent != null -> listOfNotNull("with the agent", firstLine(r.agent)).joinToString(" · ")
    else -> "step ${minOf(r.step + 1, r.steps)} of ${r.steps}"
}

private fun firstLine(text: String?): String? = text?.lineSequence()?.first()?.trim()?.takeIf { it.isNotEmpty() }
