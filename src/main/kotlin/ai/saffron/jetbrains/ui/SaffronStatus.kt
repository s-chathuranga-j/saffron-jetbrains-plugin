package ai.saffron.jetbrains.ui

import ai.saffron.jetbrains.run.SaffronCommand
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.util.Alarm
import com.intellij.util.messages.Topic
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The runner's `saffron status --json`, as data classes. One implementation
 * in the runner feeds every tab here and the VS Code extension alike.
 */
class StatusScenario(
    val name: String = "",
    val line: Int? = null,
    val tags: List<String> = emptyList(),
    val outline: Boolean = false,
    val rows: Int = 1,
    val cached: Boolean = false,
    val proposal: Boolean = false,
    val lastStatus: String? = null,
    /** "missing", "valid", "stale" or "invalid" (the recording cannot be read: the next run fails it). */
    val cacheState: String? = null,
    /** For "invalid": the first thing wrong with the recording, in the runner's words. */
    val cacheProblem: String? = null,
)

class StatusFeature(
    val path: String = "",
    val name: String = "",
    val scenarios: List<StatusScenario> = emptyList(),
    val stepSets: Int = 0,
    val error: String? = null,
)

class StatusTag(val tag: String = "", val scenarios: Int = 0)

/**
 * One feature edit as the runner's `status --json`
 * lists it: the step now and proposed, the
 * file and line accept rewrites (a StepSet's definition for its steps), and
 * why accept would skip it.
 */
class StatusFeatureEdit(
    val index: Int = 0,
    val from: String = "",
    val to: String = "",
    val fromStepSet: String? = null,
    val file: String? = null,
    /** A number, read leniently: an odd value must not fail the whole status parse. */
    val line: Double? = null,
    val skipped: String? = null,
)

/** A proposal's feature edits as the details pane shows them; empty when it has none. */
internal fun featureEditText(edits: List<StatusFeatureEdit>?): String {
    if (edits.isNullOrEmpty()) return ""
    val b = StringBuilder("\nFeature file edits [protected], applied only by saffron accept --with-feature-edit:\n")
    for (e in edits) {
        // The file only while the feature still parses; the step set's reach whether or not.
        val file = e.file?.let { f -> f + (e.line?.takeIf { it >= 1 && it % 1.0 == 0.0 }?.let { ":${it.toInt()}" } ?: "") }
        val shared = e.fromStepSet?.let { "(step set \"$it\", every scenario that uses it)" }
        val where = listOfNotNull(file, shared).joinToString(" ")
        b.append("  ")
        if (where.isNotEmpty()) b.append(where).append(": ")
        b.append('"').append(e.from).append("\" becomes \"").append(e.to).append('"')
        e.skipped?.let { b.append(" (accept skips this edit: ").append(it).append(')') }
        b.append('\n')
    }
    return b.toString()
}

class StatusProposal(
    val file: String = "",
    val feature: String = "",
    val scenario: String = "",
    val mode: String = "record",
    val createdAt: String = "",
    val verified: Boolean? = null,
    val proofError: String? = null,
    /** The Examples rows an Outline's proposal failed on, its proof having passed where it was recorded. */
    val failedRows: List<String>? = null,
    /** The StepSets whose steps the proposal recorded: `saffron accept <file> --step-set <name>` files one for reuse. */
    val stepSets: List<String>? = null,
    /** Why the proposal can no longer be accepted as reviewed; null while it is still bound to what it was made against. */
    val stale: String? = null,
    val unbound: Boolean? = null,
    val adaptations: List<String> = emptyList(),
    /** Whether a note keeps it out of `accept --all`, the file's own or one worked out again against the committed recording; absent before saffron-ai 1.6.0. */
    val held: Boolean? = null,
    val narrative: String = "",
    val suggestedFeatureEdit: String? = null,
    /** The step rewrites `accept --with-feature-edit` would apply, with where each lands; absent from older runners. */
    val featureEdits: List<StatusFeatureEdit>? = null,
    val recordedFor: String? = null,
    val aiCalls: Int = 0,
    val costUsd: Double? = null,
    /** sha256 of the file as listed; absent from runners before 0.9.0. */
    val revision: String? = null,
    /** The CI run `saffron import` brought this very proposal from; absent for one filed here. */
    val importedFrom: ImportedFrom? = null,
) {
    /**
     * What accept and reject are given: the file bound to the revision shown,
     * so a proposal a later run filed under the same name is refused, not
     * decided unseen. A plain file for an older runner.
     */
    val target: String get() = if (revision != null) "$file#$revision" else file

    /**
     * Whether `saffron accept --all` leaves this proposal to be accepted by file, as the runner
     * decides: unverified or not checked, imported from CI, failing a row, or a note of [HELD_NOTES].
     * The notes as the runner weighs them ([held]); an older runner's status has the file's alone.
     */
    val heldFromAcceptAll: Boolean
        get() = verified != true || importedFrom != null || !failedRows.isNullOrEmpty() || (held ?: adaptations.any { a -> HELD_NOTES.any { a.startsWith(it) } })
}

/** How each note begins that keeps a proposal out of `saffron accept --all`, in the runner's words. */
internal val HELD_NOTES = listOf(
    "behavior change:", "volatile locator:", "check weakened:", "insensitive check:", "mock differs:", "requirement not kept:", "unstable recording:", "page not finished:", "row not proved:",
    "write not finished:", "check changed the page:", "date not following the clock:", "data not followed:",
    "database check repaired after a schema change:", "database write added by the heal:", "old answer:",
)

/** The notes `saffron accept --all --include-flagged` may name (saffron-ai 1.6.0): every held one but a database check repaired, a Then whose query changed. */
internal val FLAGGABLE_NOTES = HELD_NOTES.filterNot { it.startsWith("database check repaired") }

/** A note's --include-flagged category, as the runner names it: its words up to the colon, dashed ("database write added by the heal:" is "database-write-added"). */
internal fun flaggedCategory(note: String): String =
    note.replace(Regex(" (after a schema change|by the heal):$"), "").removeSuffix(":").replace(' ', '-')

/** The extra arguments for Accept All past the notes ticked; none ticked accepts nothing. */
internal fun includeFlaggedArgs(ticked: List<String>): String? =
    ticked.takeIf { it.isNotEmpty() }?.joinToString(",", prefix = "--include-flagged ") { flaggedCategory(it) }

/** In words, the proposals `saffron accept --all` skips: the three kinds above, then every case in [HELD_NOTES] (not in its order; two phrases cover two notes each). */
internal const val ACCEPT_ALL_SKIPS =
    "unverified, not checked, imported from CI, " +
        "change what a step enters or drop a request or check it made (a requirement not kept), have a check that passes either way, mock an answer with other fields than the server gives or hide that the server failed, a locator a later day will not find, failed a stability proof or another Examples row, a page that may not have finished loading, a date that does not follow the clock, a data value kept as written, a check recorded again looser than the one it replaced, a write cut off by the page moving on, a check that changed the page, a database check whose query was healed after a schema change, a database write that a heal or a new recording added, or a check that what an earlier run left in another system can pass"

/** The Accept All tooltip in the Proposals tab and in the Files tab: the same list in both. */
internal const val PROPOSALS_ACCEPT_ALL_TIP = "saffron accept --all (skips proposals that are $ACCEPT_ALL_SKIPS)"
internal const val FILES_ACCEPT_ALL_TIP = "saffron accept --all: promote pending proposals to committed caches, except those that are $ACCEPT_ALL_SKIPS"

/** Where an imported proposal came from: the run ("github:901") and its link, the branch and commit, the shard. */
class ImportedFrom(
    val repository: String? = null,
    val branch: String? = null,
    val commit: String? = null,
    /** The branch head when CI tested a merge commit (a pull request build). */
    val headCommit: String? = null,
    val run: String? = null,
    val attempt: String? = null,
    val url: String? = null,
    val shard: ImportedShard? = null,
) {
    /** "from run 901", for a row. */
    val label: String
        get() = run?.substringAfter(':')?.takeIf { it.isNotBlank() }?.let { "from run $it" } ?: "imported"

    /** "imported from run github:901 (https://...) on main @ 1a2b3c4 · shard 2 of 4", for the details. */
    val description: String
        get() = listOfNotNull(
            "imported from run ${run ?: "(no CI run recorded)"}" + (url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let { " ($it)" } ?: ""),
            if (branch != null || commit != null) "on ${branch ?: "a detached HEAD"}" + ((headCommit ?: commit)?.let { " @ ${it.take(7)}" } ?: "") else null,
            shard?.let { "shard ${it.index} of ${it.total}" },
        ).joinToString(" · ")
}

class ImportedShard(val index: Int = 0, val total: Int = 0)

class StatusTotals(
    val scenarios: Int = 0,
    val green: Int = 0,
    val yellow: Int = 0,
    val red: Int = 0,
    val aiCalls: Int = 0,
    /** Null when the provider reports no price: not reported, never a measured $0. */
    val costUsd: Double? = null,
    val plan: StatusPlan? = null,
    val models: List<String>? = null,
)

class StatusPlan(val subscriptionType: String = "", val fiveHourBefore: Double? = null, val fiveHourAfter: Double? = null)

/** sha256: the digest of the file that run wrote; absent from runners before digests. */
class StatusEvidence(val kind: String = "failure", val file: String = "", val step: String? = null, val sha256: String? = null)

/**
 * The evidence file's bytes if they are still the ones that run wrote. The
 * artifact paths are fixed, so a later run (in a terminal, in CI) replaces
 * the file behind a row still on screen. Null when the file is gone or replaced.
 */
fun currentEvidence(file: java.io.File, sha256: String?): ByteArray? {
    val bytes = try { file.readBytes() } catch (e: java.io.IOException) { return null }
    if (sha256 == null) return bytes
    return if (hex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)) == sha256) bytes else null
}

/**
 * Whether [sha256] is a digest as the runner writes it: 64 lowercase hex characters. The copies' folder is named from
 * it, and it comes from a report, which may be an imported CI run's: anything else ("../../x") is refused.
 */
fun isSha256(sha256: String): Boolean = SHA256.matches(sha256)

private val SHA256 = Regex("[0-9a-f]{64}")

private fun hex(digest: ByteArray) = digest.joinToString("") { "%02x".format(it) }

/** [file]'s SHA-256, streamed: never read into memory. */
private fun sha256Of(file: java.io.File): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    java.security.DigestInputStream(file.inputStream(), digest).use { it.copyTo(java.io.OutputStream.nullOutputStream()) }
    return hex(digest.digest())
}

/**
 * Where the checked copies go: this IDE's own per-user system folder. A temp
 * folder is shared by every user of a Linux machine, and nothing cleans it.
 */
fun evidenceCopies(): java.io.File = PathManager.getSystemDir().resolve("saffron-evidence").toFile()

private const val COPY_LIFETIME_MS = 24 * 60 * 60 * 1000L

/**
 * The checked bytes in a file of their own: what the editor opens, so a run
 * writing the original between the check and the editor's read cannot put
 * its picture in this row. One folder per digest. Every picture is named
 * failure.jpg or before-heal.jpg, so the copy takes its scenario folder's
 * name too (buy-shoes-failure.jpg), for the editor tab to say whose it is.
 * Copies untouched for a day are removed.
 */
fun checkedCopy(bytes: ByteArray, sha256: String, original: java.io.File, root: java.io.File = evidenceCopies()): java.io.File =
    copySlot(sha256, original, root).also { it.writeBytes(bytes) }

/**
 * [checkedCopy] for a file too big to hold in memory (a device's video, tens of MB): the copy, or null when
 * [original]'s bytes are no longer the ones that run wrote. A copy that already holds them is reused, never
 * rewritten under a player that has it open; else the original is streamed, hashed, into a temporary file beside it,
 * moved into place only on a match. A mismatch leaves an earlier copy as it was.
 */
fun checkedStreamCopy(original: java.io.File, sha256: String, root: java.io.File = evidenceCopies()): java.io.File? {
    val copy = copySlot(sha256, original, root)
    if (copy.isFile && sha256Of(copy) == sha256) return copy.takeIf { sha256Of(original) == sha256 }
    val part = java.nio.file.Files.createTempFile(copy.parentFile.toPath(), copy.name, ".part")
    try {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        java.security.DigestInputStream(original.inputStream(), digest).use { input -> java.nio.file.Files.newOutputStream(part).use { input.copyTo(it) } }
        if (hex(digest.digest()) != sha256) return null
        java.nio.file.Files.move(part, copy.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        return copy
    } finally {
        java.nio.file.Files.deleteIfExists(part)
    }
}

/** Where [checkedCopy] puts the copy of [original]: one folder per digest, copies untouched for a day removed. */
private fun copySlot(sha256: String, original: java.io.File, root: java.io.File): java.io.File {
    if (!isSha256(sha256)) throw java.io.IOException("the run's digest of ${original.name} is not a SHA-256")
    val dir = java.io.File(root, sha256.take(16))
    // Throws with the reason, where File.mkdirs() would only say false.
    java.nio.file.Files.createDirectories(dir.toPath())
    // Touched first, so another open pruning at the same moment keeps it.
    val now = System.currentTimeMillis()
    dir.setLastModified(now)
    root.listFiles()?.filter { it != dir && it.lastModified() < now - COPY_LIFETIME_MS }?.forEach { it.deleteRecursively() }
    return java.io.File(dir, copyName(original))
}

/**
 * The name a copy of [original] takes: its scenario folder's and its own (buy-shoes-failure.jpg), with the platform
 * for a device run's file, which sits one folder deeper (<scenario>/ios/video.mp4 is buy-shoes-ios-video.mp4).
 */
internal fun copyName(original: java.io.File): String {
    val parent = original.parentFile
    val owner = if (parent?.name == "ios" || parent?.name == "android") listOfNotNull(parent.parentFile?.name, parent.name) else listOfNotNull(parent?.name)
    return (owner + original.name).joinToString("-")
}

/** A scenario of the last run that was not green, with the screenshots taken. */
class StatusAttention(
    val feature: String = "",
    val scenario: String = "",
    val baseScenario: String = "",
    val status: String = "red",
    val error: String? = null,
    val failedStep: String? = null,
    val evidence: List<StatusEvidence> = emptyList(),
    /** The browser it ran in, from saffron-ai 0.9.9. */
    val browser: String? = null,
    /** Set on a red the app did not cause, from saffron-ai 1.4.0: why it did not run. */
    val blocked: String? = null,
    /** An app scenario's platform, "ios" or "android", from saffron-ai 1.6.3; [browser] holds it too, before that alone. */
    val platform: String? = null,
)

class StatusLastRun(
    val startedAt: String = "",
    val finishedAt: String = "",
    val totals: StatusTotals = StatusTotals(),
    val reportHtml: String? = null,
    /** Null when the runner predates failure screenshots: absent, not empty. */
    val attention: List<StatusAttention>? = null,
    /** Set when the run's rows span several browsers (a browser matrix): rows are labelled by browser then. */
    val browsers: List<String>? = null,
    /** Set when Ctrl-C (or the Stop button) cut the run short: [notRun] of its scenarios did not run, and count as neither passed nor failed. */
    val interrupted: Boolean = false,
    val notRun: Int? = null,
    /** This run's own counts in the runner's words, never rows kept from earlier runs; absent from older runners. */
    val counts: String? = null,
    /** The named environment the run was on (saffron-ai 1.8.8); null without one. */
    val environment: String? = null,
    /** Set when a run of named scenarios was folded into the earlier report: its earlier rows, and the counts of every row. */
    val combined: StatusCombined? = null,
    /** What the run's accessibility checks found, in counts; null where it checked none, and from a runner before 1.7.0. */
    val accessibility: StatusAccessibility? = null,
)

/** [new] and [known] issues, those that need a [person], the written checks that did [notMet] and those that did [notRun], over [scanned] states of a page, with the states and parts nothing could look at [notChecked] and the scenarios that ran without the scan [unchecked]. */
class StatusAccessibility(val new: Int = 0, val known: Int = 0, val person: Int = 0, val notMet: Int = 0, val notRun: Int = 0, val scanned: Int = 0, val notChecked: Int = 0, val unchecked: Int = 0) {
    /** In the runner's words, as VS Code's Last Run says it. */
    fun text(): String = listOfNotNull(
        if (scanned == 0) "no page could be checked" else "$new new issue${if (new == 1) "" else "s"}",
        "$known known".takeIf { scanned > 0 && known > 0 },
        "$person need${if (person == 1) "s" else ""} a person's review".takeIf { scanned > 0 && person > 0 },
        "$notChecked page state${if (notChecked == 1) "" else "s"} or part${if (notChecked == 1) "" else "s"} not checked".takeIf { scanned > 0 && notChecked > 0 },
        "$notMet written check${if (notMet == 1) "" else "s"} did not hold".takeIf { notMet > 0 },
        "$notRun written check${if (notRun == 1) "" else "s"} did not run".takeIf { notRun > 0 },
        "$unchecked scenario${if (unchecked == 1) "" else "s"} ran without the scan or with other settings".takeIf { unchecked > 0 },
    ).joinToString(" · ")
}

/** A written accessibility check that did not hold where accessibility.failTests is "never": its scenario passes, and no view calls that a plain pass. */
internal fun notMetText(n: Int): String = "$n accessibility check${if (n == 1) "" else "s"} not met"

/** [checksNotMet]: the written accessibility checks this run's own rows did not meet, where [StatusAccessibility.notMet] counts every row's; null where it checked none. */
class StatusCombined(val earlierRows: Int = 0, val counts: String = "", val checksNotMet: Int? = null)

/** [passRate]: the runner's, where a heal whose proof failed does not pass; null from a runner before 0.9.8. */
class StatusHistoryRun(val startedAt: String = "", val green: Int = 0, val yellow: Int = 0, val red: Int = 0, val passRate: Int? = null, val aiCalls: Int = 0, val costUsd: Double? = null)

class DuplicateWording(val steps: List<String> = emptyList(), val actions: String = "")

class StatusVocabulary(
    val steps: Int = 0,
    val recorded: Int = 0,
    val unrecorded: Int = 0,
    val stepSets: Int = 0,
    val divergent: List<String> = emptyList(),
    val duplicateWordings: List<DuplicateWording> = emptyList(),
)

/** A cache or proposal no scenario owns any more; `saffron prune` removes it. */
class StatusOrphan(
    val file: String = "",
    val kind: String = "cache",
    val feature: String? = null,
    val scenario: String? = null,
    val reason: String = "unknown",
    /** The device platform a "platform-dropped" orphan records (saffron-ai 1.6.0). */
    val platform: String? = null,
)

/** A proposal file the runner could not read, and what is wrong with it. */
class UnreadableProposal(val file: String = "", val problem: String = "")

class StatusConfig(val file: String? = null, val effective: JsonObject = JsonObject())

class ProjectStatus(
    val version: String = "",
    val packageInstalled: Boolean = false,
    /** The named environment a command uses that names none (saffron-ai 1.8.7); null without one. */
    val environment: String? = null,
    val config: StatusConfig = StatusConfig(),
    /** The effective test folder, relative to the project root; absent from older runners. */
    val featuresDir: String? = null,
    val features: List<StatusFeature> = emptyList(),
    val tags: List<StatusTag> = emptyList(),
    val proposals: List<StatusProposal> = emptyList(),
    /** Absent from runners before 0.9.2. */
    val unreadableProposals: List<UnreadableProposal> = emptyList(),
    val lastRun: StatusLastRun? = null,
    val history: List<StatusHistoryRun> = emptyList(),
    val vocabulary: StatusVocabulary = StatusVocabulary(),
    /** Null when the runner predates `saffron prune`: absent, not empty. */
    val orphans: List<StatusOrphan>? = null,
    /**
     * Absent from older runners. Incomplete while a file fails to parse: [orphans] still lists
     * other files' orphans, and the recordings the broken file may own are in [OrphanScan.ownershipUnknown].
     */
    val orphanScan: OrphanScan? = null,
)

/** Whether the orphan scan could judge every owner, what stopped it, and the recordings it could not judge. */
class OrphanScan(
    val complete: Boolean = true,
    val errors: List<String> = emptyList(),
    /** Absent from older runners: recordings a file that fails to parse may own; prune deletes nothing until it parses. */
    val ownershipUnknown: List<StatusOrphan> = emptyList(),
)

/** Result of one load: the status, or why it is unavailable, and the project root it is for. */
class StatusLoad(val status: ProjectStatus?, val error: String?, val root: Path? = null)

fun interface StatusListener {
    fun statusChanged(load: StatusLoad)
}

/** Told on the EDT, after a saffron.config.json appeared, moved or went, the Saffron projects found then (SaffronStatusService.ROOTS). */
fun interface RootsListener {
    fun rootsChanged(roots: List<Path>)
}

/**
 * Project-level cache of the status. Tabs subscribe; anything that changes
 * the project (a run finishing, files or proposals changing) calls
 * [refresh], and the load runs once off the EDT for all subscribers.
 */
@Service(Service.Level.PROJECT)
class SaffronStatusService(private val project: Project) : Disposable {

    @Volatile
    var latest: StatusLoad = StatusLoad(null, null)
        private set

    /** Saffron projects under the IDE root, as last discovered; empty until [discoverRoots] first runs. */
    @Volatile
    var roots: List<Path> = emptyList()
        private set

    /** Each of [roots]' test folder, from its saffron.config.json when it was discovered: no disk read where it is used. */
    @Volatile
    var featuresDirs: Map<Path, Path> = emptyMap()
        private set

    /** Each of [roots]' platforms for `--platform` (null without a mobile block), read when it was discovered. */
    @Volatile
    var mobilePlatforms: Map<Path, List<String>?> = emptyMap()
        private set

    /**
     * The project's Platform choice for every run the plugin starts: "ios", "android", or blank for all. Kept per IDE
     * project, as the chosen root is.
     */
    var platform: String
        get() = PropertiesComponent.getInstance(project).getValue(PLATFORM_KEY, "").takeIf { it in SaffronProjectScan.PLATFORMS } ?: ""
        set(value) = PropertiesComponent.getInstance(project).setValue(PLATFORM_KEY, value, "")

    /** [platform] where [root] sets it up, else blank: the runner refuses `--platform` for a platform it does not (exit 2). No disk read. */
    fun platformFor(root: Path): String = platform.takeIf { it in cachedPlatforms(root)?.value.orEmpty() } ?: ""

    /** [root]'s entry in [mobilePlatforms], or null for a folder not discovered as a Saffron project. */
    private fun cachedPlatforms(root: Path): Map.Entry<Path, List<String>?>? {
        val at = root.toAbsolutePath().normalize()
        return mobilePlatforms.entries.firstOrNull { it.key.toAbsolutePath().normalize() == at }
    }

    /** The platforms [dir] sets up (null without a mobile block): from what discovery read, the disk only for a folder it did not find. */
    fun platformsOf(dir: Path): List<String>? = cachedPlatforms(dir).let { if (it != null) it.value else SaffronProjectScan.mobilePlatforms(dir) }

    /** Each of [roots]' named environments (null without any), read when it was discovered. */
    @Volatile
    var environments: Map<Path, SaffronEnvironments?> = emptyMap()
        private set

    private fun environmentKey(root: Path) = "$ENVIRONMENT_KEY:${root.toAbsolutePath().normalize()}"

    /**
     * The environment chosen for the runs the plugin starts in [root], blank for the default; none where the project
     * names no environments. A chosen name that is gone from the config, or that this saffron-ai cannot run on, is given
     * too: the run is refused, where the default would have run another environment's setup commands. No disk read.
     */
    fun environmentFor(root: Path): String {
        cachedEnvironments(root) ?: return ""
        return PropertiesComponent.getInstance(project).getValue(environmentKey(root), "")
    }

    /** What discovery read of [root]'s environments, the same that [environmentFor] goes by. No disk read. */
    fun cachedEnvironments(root: Path): SaffronEnvironments? {
        val at = root.toAbsolutePath().normalize()
        return environments.entries.firstOrNull { it.key.toAbsolutePath().normalize() == at }?.value
    }

    /** Keeps the choice for [root], and tells the tabs: Last Run says when it is another environment than the run's. */
    fun chooseEnvironment(root: Path, environment: String) {
        PropertiesComponent.getInstance(project).setValue(environmentKey(root), environment, "")
        project.messageBus.syncPublisher(TOPIC).statusChanged(latest)
    }

    /** The named environments of [dir]: from what discovery read, the disk only for a folder it did not find. */
    fun environmentsOf(dir: Path): SaffronEnvironments? {
        val at = dir.toAbsolutePath().normalize()
        val found = environments.entries.firstOrNull { it.key.toAbsolutePath().normalize() == at }
        return if (found != null) found.value else SaffronProjectScan.environments(dir)
    }

    /** The environment runs in the shown project use now: the chosen one, else the default the status names. */
    val environmentNow: String?
        get() = environmentFor(root).ifBlank { latest.status?.environment ?: environmentsOf(root)?.default }

    /** Walks the file system: call off the EDT. */
    fun discoverRoots(): List<Path> =
        (project.basePath?.let { SaffronRoots.discover(Path.of(it)) } ?: emptyList()).also { found ->
            featuresDirs = found.associateWith { SaffronProjectScan.featuresDir(it) }
            mobilePlatforms = found.associateWith { SaffronProjectScan.mobilePlatforms(it) }
            val named = found.associateWith { SaffronProjectScan.environments(it) }
            val changed = named.filterValues { it != null } != environments.filterValues { it != null }
            environments = named
            // The panel shows what runs pass now, not once the next status is there (up to minutes through npx).
            if (changed) ApplicationManager.getApplication().invokeLater({ project.messageBus.syncPublisher(TOPIC).statusChanged(latest) }, project.disposed)
            roots = found
        }

    /** The project the tool window shows: the one chosen when there are several, else the only one, else the IDE root. */
    val root: Path
        get() {
            val chosen = PropertiesComponent.getInstance(project).getValue(ROOT_KEY)?.let(Path::of)
            return chosen?.takeIf { it in roots } ?: roots.firstOrNull() ?: Path.of(project.basePath ?: "")
        }

    fun choose(root: Path) {
        PropertiesComponent.getInstance(project).setValue(ROOT_KEY, root.toString())
        // The tabs drop the last project's rows now, not when this one's status arrives: nothing
        // shown, selected or imported belongs to a project no longer chosen.
        latest = StatusLoad(null, null, this.root)
        project.messageBus.syncPublisher(TOPIC).statusChanged(latest)
        refresh()
    }

    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val loading = AtomicBoolean(false)

    /** Debounced reload, then every listener on the EDT. */
    fun refresh() {
        alarm.cancelAllRequests()
        alarm.addRequest({ load() }, 300)
    }

    private fun load() {
        if (!loading.compareAndSet(false, true)) {
            refresh()
            return
        }
        try {
            discoverRoots()
            val shown = root
            val trusted = SaffronCommand.trusted(project)
            val loaded = if (trusted) runStatus(shown.toString()) { handler, ms -> processes.tracked { it.runProcess(ms, true) }(handler) } else StatusLoad(null, UNTRUSTED)
            // Load once the project is trusted, not only at the next refresh. The platform's
            // trust listener is experimental API, so the check (no process) repeats instead.
            if (!trusted) awaitTrust()
            // Another project chosen meanwhile: this answer is not its status, and choose() asked for that one.
            if (shown != root) return
            val result = StatusLoad(loaded.status, loaded.error, shown)
            latest = result
            ApplicationManager.getApplication().invokeLater(
                { project.messageBus.syncPublisher(TOPIC).statusChanged(result) },
                project.disposed,
            )
        } finally {
            loading.set(false)
        }
    }

    private val rootsAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    /**
     * A saffron.config.json added, moved or removed while the project is open (`saffron init`, a checkout): the
     * projects are found again, then, with one found, the tool window is registered when the project opened without
     * it, the status loads and [ROOTS] tells the language server. Debounced; the walk runs off the EDT.
     */
    fun rootsMayHaveChanged() {
        rootsAlarm.cancelAllRequests()
        rootsAlarm.addRequest({
            val before = roots
            val found = discoverRoots()
            if (project.isDisposed) return@addRequest
            // The last Saffron project gone: the tabs and the run menu stop showing its status.
            if (found.isEmpty()) {
                if (before.isNotEmpty()) refresh()
                return@addRequest
            }
            // What opening the project would have said (LSP4IJ missing, the runner not installed), once per project.
            if (found != before) ai.saffron.jetbrains.SaffronStartupActivity.hints(project, found)
            // Once the tool window manager has registered the declared tool windows: never a second "Saffron" beside it.
            val manager = com.intellij.openapi.wm.ToolWindowManager.getInstance(project)
            val follow = Runnable {
                // Nothing new: no status process, no server start, for a project that already had both.
                if (project.isDisposed || (found == before && manager.getToolWindow(TOOL_WINDOW_ID) != null)) return@Runnable
                ensureToolWindow(project)
                project.messageBus.syncPublisher(ROOTS).rootsChanged(found)
                refresh()
            }
            // The headless manager of the tests drops what it is handed to run later.
            val app = ApplicationManager.getApplication()
            if (app.isUnitTestMode) app.invokeLater(follow, project.disposed) else manager.invokeLater(follow)
        }, 300)
    }

    /** Only the trust check repeats, not the project scan: the status loads once it passes. */
    private fun awaitTrust() {
        alarm.addRequest({ if (SaffronCommand.trusted(project)) refresh() else awaitTrust() }, UNTRUSTED_RECHECK_MS)
    }

    /** `saffron status` in flight: destroyed with the project. */
    private val processes = ProcessTracker(this)

    override fun dispose() {}

    companion object {
        private const val ROOT_KEY = "ai.saffron.jetbrains.root"
        private const val PLATFORM_KEY = "ai.saffron.jetbrains.platform"
        private const val ENVIRONMENT_KEY = "ai.saffron.jetbrains.environment"
        private const val UNTRUSTED_RECHECK_MS = 2_000

        /** Shown instead of running anything in a project the user has not trusted. */
        const val UNTRUSTED = "Trust the project to load Saffron status"

        val TOPIC: Topic<StatusListener> = Topic.create("Saffron status", StatusListener::class.java)

        val ROOTS: Topic<RootsListener> = Topic.create("Saffron projects", RootsListener::class.java)

        fun getInstance(project: Project): SaffronStatusService = project.getService(SaffronStatusService::class.java)

        private const val STATUS_TIMEOUT_MS = 60_000
        /** Without an install, npx downloads saffron-ai before the status can answer (VS Code's NPX_STATUS_TIMEOUT_MS). */
        private const val NPX_STATUS_TIMEOUT_MS = 300_000

        /** How long a first status may take: through npx (no local runner binary) it may download saffron-ai first. */
        internal fun statusTimeoutMs(local: Path?): Int = if (local == null) NPX_STATUS_TIMEOUT_MS else STATUS_TIMEOUT_MS

        /**
         * `saffron status --json` for a project directory; never throws. [run] starts the process and waits for it,
         * up to the milliseconds it is given. [local] is the runner binary, null to go through npx.
         */
        fun runStatus(
            basePath: String?,
            local: Path? = SaffronCommand.localBinary(basePath),
            run: (CapturingProcessHandler, Int) -> ProcessOutput = { handler, ms -> handler.runProcess(ms, true) },
        ): StatusLoad {
            basePath ?: return StatusLoad(null, "no project directory")
            val timeout = statusTimeoutMs(local)
            return try {
                val command: GeneralCommandLine = SaffronCommand.base(basePath, local).withParameters("status", "--json")
                statusOf(run(CapturingProcessHandler(command).apply { setShouldDestroyProcessRecursively(true) }, timeout), timeout)
            } catch (e: com.intellij.execution.process.ProcessNotCreatedException) {
                StatusLoad(null, NODE_MISSING)
            } catch (e: Exception) {
                StatusLoad(null, e.message ?: e.toString())
            }
        }
    }
}

/** No node or npx to start the runner with. */
internal const val NODE_MISSING = "Node.js was not found: install Node 22.12 or later, then npm i -D saffron-ai in the project."

/** An installed runner's `env node` with no node on the PATH, or cmd.exe with no node or npx. */
private val NO_NODE = Regex("""\bnode: No such file or directory|'(node|npx)' is not recognized as an internal or external command""")

/**
 * A finished `saffron status --json` read: the status, or why there is none in one sentence with the next step. A
 * runner too old for `--json`, output that is not the status (empty, or something else first: its first line), else
 * [commandProblem].
 */
internal fun statusOf(output: ProcessOutput, timeoutMs: Int): StatusLoad {
    fun problem(text: String) = StatusLoad(null, text)
    if (output.isTimeout) return problem(commandProblem(output, "status", timeoutMs / 1000))
    if (output.exitCode != 0) {
        return problem(
            when {
                NO_NODE.containsMatchIn(output.stderr) -> NODE_MISSING
                output.stderr.contains("unknown option", ignoreCase = true) -> "This saffron-ai is too old for the plugin: update it with npm i -D saffron-ai@latest."
                else -> commandProblem(output, "status", timeoutMs / 1000)
            },
        )
    }
    val first = output.stdout.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }
        ?: return problem("saffron status printed nothing: run npx saffron status in a terminal to see why.")
    val notStatus = problem("saffron status printed something other than its JSON, starting \"${if (first.length > 120) first.take(120) + "..." else first}\": run npx saffron status in a terminal to see it.")
    return try {
        Gson().fromJson(output.stdout, ProjectStatus::class.java)?.let { StatusLoad(it, null) } ?: notStatus
    } catch (e: com.google.gson.JsonParseException) {
        notStatus
    }
}

/**
 * The line of a runner's stderr that says what went wrong: an `Error:` line
 * or one of saffron's own, else one that mentions an error (`npm error ...`,
 * commander's `error: ...`). Never Node's crash trailer (`Node.js v22`), a
 * stack frame, or an npm or Node warning.
 */
internal fun runnerError(stderr: String): String {
    val lines = stderr.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val noise = Regex("""^(Node\.js v|at |npm warn|\(node:\d+\)|Warning:)""", RegexOption.IGNORE_CASE)
    val rest = lines.filterNot { noise.containsMatchIn(it) }
    return lines.firstOrNull { it.contains("Error:") || it.startsWith("saffron") }
        ?: rest.firstOrNull { it.contains("error", ignoreCase = true) }
        ?: rest.firstOrNull()
        ?: lines.lastOrNull().orEmpty()
}

/**
 * Why `saffron <command>` gave no answer: stopped at its [timeoutSeconds] limit, the
 * runner's own error line, or else its exit code.
 */
internal fun commandProblem(output: ProcessOutput, command: String, timeoutSeconds: Int): String =
    if (output.isTimeout) "saffron $command was stopped after $timeoutSeconds seconds. Run it in a terminal to see where it waits."
    else runnerError(output.stderr).ifBlank { "saffron $command exited with ${output.exitCode}" }

/** CLI processes in flight, destroyed when [parent] (a tab, or the project) is disposed. */
internal class ProcessTracker(parent: Disposable) {
    private val processes = ConcurrentHashMap.newKeySet<CapturingProcessHandler>()
    @Volatile var disposed = false
        private set

    init {
        Disposer.register(parent) {
            disposed = true
            processes.forEach { it.destroyProcess() }
        }
    }

    /** Runs [wait] on a process destroyed on disposal; forgets it once done. */
    fun tracked(wait: (CapturingProcessHandler) -> ProcessOutput): (CapturingProcessHandler) -> ProcessOutput = { handler ->
        processes += handler
        try {
            if (disposed) handler.destroyProcess()
            wait(handler)
        } finally {
            processes -= handler
        }
    }
}

/** The platform of a saffron-ai 1.6.0 device recording or proposal (<scenario>.ios.json); the runner's file names hold no other dot. */
internal fun devicePlatform(file: String): String? = Regex("\\.(ios|android)\\.json$").find(file)?.groupValues?.get(1)

/** Whether a runner version ("0.9.1", "0.10.0-beta.1") is at least major.minor.patch. */
fun runnerAtLeast(version: String, major: Int, minor: Int, patch: Int): Boolean {
    val parts = version.split('.', '-').take(3).map { it.toIntOrNull() ?: 0 }
    val have = listOf(parts.getOrElse(0) { 0 }, parts.getOrElse(1) { 0 }, parts.getOrElse(2) { 0 })
    val want = listOf(major, minor, patch)
    for (i in 0..2) if (have[i] != want[i]) return have[i] > want[i]
    return true
}
