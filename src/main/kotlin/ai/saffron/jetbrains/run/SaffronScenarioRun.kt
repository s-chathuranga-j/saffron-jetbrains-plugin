package ai.saffron.jetbrains.run

import ai.saffron.jetbrains.ui.SaffronProjectScan
import ai.saffron.jetbrains.ui.runnerAtLeast
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.execution.ExecutionException
import java.nio.file.Files
import java.nio.file.Path

/**
 * One scenario run alone: `saffron run <file>:<scenario name>`, by name so
 * an edit that moves the scenario does not change what runs (by line only
 * for a scenario with no usable name, or one whose name the file has
 * twice). A Run lens starts it; the context menu makes it for the scenario
 * at the caret.
 */
object SaffronScenarioRun {

    /**
     * "run" (the agent may record and heal), "replay" (`--no-agent`) or "headed". A run on one [platform] says so, so a
     * lens's run on iOS and its run on Android keep configurations of their own, and each Run tab reruns its own.
     */
    fun name(scenario: String, mode: String, file: String? = null, platform: String = ""): String {
        val on = platform.takeIf { it.isNotBlank() }?.let { " on ${PLATFORM_LABELS[it] ?: it}" }.orEmpty()
        val run = "Run '$scenario'$on" + (file?.let { " in $it" } ?: "")
        return when (mode) {
            "replay" -> "$run (replay only)"
            "headed" -> "$run (headed)"
            else -> run
        }
    }

    /** The file of a `file:name` target, as the runner splits it: a name may hold ":". */
    internal fun fileOf(target: String): String = Regex("""^(.+?\.(?:saffron|feature)):""").find(target)?.groupValues?.get(1) ?: target

    /**
     * The lens's configuration, through [SaffronRunner.prepare]: a temporary
     * one of that name is reused and reset, a saved one is the user's and is
     * left alone, and no field of the Saffron template carries in. A scenario
     * of the same name in another file, or in another nested project, gets a
     * name of its own: rewriting that one's configuration would change what
     * its Run tab reruns, and so does a run on another [platform]. The name
     * says [named], the platform a device scenario runs on (lensNamedPlatform), and the [environment] chosen for [root].
     */
    fun configuration(project: Project, root: String, target: String, scenario: String, mode: String, index: Int = 0, platform: String = "", named: String = platform, environment: String = ai.saffron.jetbrains.ui.SaffronStatusService.getInstance(project).environmentFor(java.nio.file.Path.of(root))): RunnerAndConfigurationSettings {
        val dir = FileUtil.toSystemIndependentName(root)
        val paths = SaffronCommand.joinPaths(listOf(target))
        val file = fileOf(target)
        // The file's path from the IDE project tells nested projects' files apart.
        val inProject = project.basePath?.let { FileUtil.getRelativePath(FileUtil.toSystemIndependentName(it), "$dir/$file", '/') } ?: "$dir/$file"
        // The first name whose configuration (the one prepare would reuse, past a saved
        // one: "Saffron: <name>") is free or already this scenario's.
        val label = listOf(null, file, inProject, "$dir/$file").map { SaffronRunner.onEnvironment(name(scenario, mode, it, named), environment) }.firstOrNull {
            val taken = SaffronRunner.slot(project, it).second?.configuration as? SaffronRunConfiguration
            taken == null || (taken.paths == paths && taken.workingDirectory == dir && taken.platform == platform && taken.environment == environment)
        } ?: SaffronRunner.onEnvironment(name(scenario, mode, "$dir/$file", named), environment)
        return SaffronRunner.prepare(project, label) {
            it.workingDirectory = dir
            it.paths = paths
            it.replayOnly = mode == "replay"
            it.headed = mode == "headed"
            it.platform = platform
            it.environment = environment
            // A by-line target is found again from its scenario's name and place at launch (refreshByLine).
            if (lineOf(target) != null) {
                it.scenario = scenario
                it.scenarioIndex = index
            }
        }
    }

    /**
     * `file:name`, or `file:line` when the name is blank, the runner would read it as lines
     * (`42`, `10:30`), or the file has [twice] a scenario of that name: the runner's name
     * selector takes the first.
     */
    fun target(file: String, name: String, line: Int, twice: Boolean = false): String =
        if (!byLine(name, twice)) "$file:$name" else "$file:$line"

    /** Whether [target] runs a scenario of this name by its line. */
    fun byLine(name: String, twice: Boolean): Boolean = name.isBlank() || LINES.matches(name) || twice

    /** The place (0-based) of the scenario named [name] at 1-based [line] among the scenarios of [text] with that name. */
    fun indexAt(text: CharSequence, name: String, line: Int): Int =
        text.lines().let { lines -> headings(lines, lines.size - 1).count { it.second == name && it.first + 1 < line } }

    /** The line of a `file:LINE` target; null for a file, or a scenario by name (one ending `10:30` included). */
    private fun lineOf(target: String): Int? = fileOf(target).takeIf { it != target }?.let { target.removePrefix("$it:").toIntOrNull() }

    /**
     * What a Run lens offers from the platforms it names (saffron-ai 1.6.3: an @mobile scenario's platforms this project
     * sets up) under the project's Platform [choice]. With All picked: for two, the choices to ask between ("ios",
     * "android", and blank for both, which passes no `--platform` and the runner runs each); for one, that one alone.
     * Null to run as before: an older runner names none, nor does a browser or API scenario, and a choice of iOS or
     * Android is the project's own (platformOnDisk).
     */
    fun lensPlatforms(choice: String, platforms: List<String>?): List<String>? {
        if (choice.isNotBlank()) return null
        val named = platforms.orEmpty().filter { it in SaffronProjectScan.PLATFORMS }.distinct()
        return when (named.size) {
            0 -> null
            1 -> named
            else -> named + ""
        }
    }

    /**
     * The platform a lens's run is named for: the [platform] it runs on for an @mobile scenario, which the lens names
     * [platforms] for (saffron-ai 1.6.3). Blank for a browser or API scenario, which `--platform` does not move to a
     * device, and for an older runner's lens, which names none.
     */
    fun lensNamedPlatform(platforms: List<String>?, platform: String): String = if (platforms.isNullOrEmpty()) "" else platform

    /** A [lensPlatforms] choice as the lens's popup offers it. */
    fun lensPlatformLabel(platform: String): String = if (platform.isBlank()) "Run on both" else "Run on ${PLATFORM_LABELS[platform] ?: platform}"

    /**
     * The `--platform` a lens's scenario runs with: the project's [choice] where [root]'s saffron.config.json sets it
     * up, unless the scenario is an @mobile one tagged for the other platform only (platformFor). Reads the disk.
     */
    fun platformOnDisk(choice: String, root: String, target: String, name: String): String {
        if (choice.isBlank() || choice !in SaffronProjectScan.mobilePlatforms(Path.of(root)).orEmpty()) return ""
        val text = runCatching { String(Files.readAllBytes(Path.of(root).resolve(fileOf(target))), Charsets.UTF_8) }.getOrNull() ?: return choice
        val line = lineOf(target) ?: text.lines().let { lines -> headings(lines, lines.size - 1).firstOrNull { it.second == name }?.first?.plus(1) } ?: return choice
        return platformFor(choice, scenarioTags(text, line))
    }

    /**
     * The `--platform` a run of these [targets] under [root] launches with: blank when every scenario they hold
     * (each file's, or the one a `file:name` target names) is an @mobile one tagged for the other platform only
     * (platformFor), as a lens's scenario runs; else [choice]. [choice] for no target (Run all, Run tagged), a folder,
     * an unreadable file or one with no scenario: the runner's exit 2 says why. Reads the disk.
     */
    fun platformForTargets(choice: String, root: String?, targets: List<String>): String {
        if (choice.isBlank() || root == null || targets.isEmpty()) return choice
        val tags = targets.flatMap { target ->
            val file = fileOf(target)
            val text = runCatching { String(Files.readAllBytes(Path.of(root).resolve(file)), Charsets.UTF_8) }.getOrNull() ?: return choice
            val lines = text.lines()
            val heads = headings(lines, lines.size - 1).filter { it.second != null }
            val at = if (file == target) heads.map { it.first + 1 }
            else listOf(lineOf(target) ?: heads.firstOrNull { it.second == target.removePrefix("$file:") }?.first?.plus(1) ?: return choice)
            at.map { scenarioTags(text, it) }
        }
        return if (tags.isNotEmpty() && tags.all { platformFor(choice, it).isBlank() }) "" else choice
    }

    /**
     * [choice] for a scenario with these [tags], or blank when it is an @mobile scenario tagged @ios or @android
     * without that platform: `--platform` would leave the runner nothing to run (exit 2), so it runs on its own one.
     */
    fun platformFor(choice: String, tags: Set<String>): String {
        if (choice.isBlank() || "@mobile" !in tags) return choice
        val only = SaffronProjectScan.PLATFORMS.filter { "@$it" in tags }
        return if (only.isEmpty() || choice in only) choice else ""
    }

    /**
     * The tags of the scenario whose keyword is on 1-based [line], as the runner gathers them: the feature's, its
     * Rule's, its own and its Examples blocks'. Empty for a line with no scenario.
     * Known limit: an Outline takes every Examples block's tags at once, as the VS Code extension does; rows that disagree are refused by the runner.
     */
    fun scenarioTags(text: CharSequence, line: Int): Set<String> {
        val lines = text.lines()
        val literal = SaffronProjectScan.docstringMask(lines)
        val scenario = SaffronProjectScan.scenarioKeywords(lines)
        val examples = SaffronProjectScan.keywords(lines, 2)
        val feature = SaffronProjectScan.keywords(lines, 4)
        val rule = SaffronProjectScan.keywords(lines, 6)
        val other = SaffronProjectScan.blockKeywords(lines) + listOf("StepSet", "Fixture")
        fun starts(t: String, keywords: List<String>) = keywords.any { t.startsWith("$it:") }
        var pending = mutableListOf<String>()
        var featureTags = emptyList<String>()
        var ruleTags = emptyList<String>()
        var found: MutableSet<String>? = null
        for ((i, raw) in lines.withIndex()) {
            val t = raw.trim()
            if (literal.getOrElse(i) { false } || t.isEmpty() || t.startsWith("#")) continue
            if (t.startsWith("@")) {
                pending += t.split(Regex("\\s#"))[0].split("@").drop(1).map { "@" + it.trim() }
                continue
            }
            when {
                starts(t, scenario) -> if (found != null) return found else if (i + 1 == line) found = (featureTags + ruleTags + pending).toMutableSet()
                starts(t, examples) -> found?.addAll(pending)
                starts(t, feature) -> { featureTags = pending.toList(); ruleTags = emptyList() }
                starts(t, rule) -> if (found != null) return found else ruleTags = pending.toList()
                starts(t, other) -> if (found != null) return found
            }
            pending = mutableListOf()
        }
        return found ?: emptySet()
    }

    /** [indexAt] for a `file:LINE` [target] under [root], from the file on disk; 0 for any other target. Reads the disk. */
    fun indexOnDisk(root: String, target: String, name: String): Int {
        val line = lineOf(target) ?: return 0
        val text = runCatching { String(Files.readAllBytes(Path.of(root).resolve(fileOf(target))), Charsets.UTF_8) }.getOrNull() ?: return 0
        return indexAt(text, name, line)
    }

    /**
     * A by-line target rebuilt where its scenario is now, from the file on disk the runner reads: the [c]'s stored
     * scenario name and place among that name's. Its stored line went stale with any edit above it, and would run
     * another block under this one's name. Unchanged for a configuration that stores no scenario (a by-name target,
     * or one saved before 0.8.6), or a file that cannot be read (the runner says why). Reads the disk.
     */
    fun refreshByLine(c: SaffronRunConfiguration) {
        if (c.scenarioIndex < 0) return
        val name = c.scenario.orEmpty()
        val target = SaffronCommand.splitPaths(c.paths).singleOrNull() ?: return
        val file = fileOf(target).takeIf { it != target } ?: return
        val dir = c.resolvedWorkingDirectory ?: return
        val text = runCatching { String(Files.readAllBytes(Path.of(dir).resolve(file)), Charsets.UTF_8) }.getOrNull() ?: return
        val line = text.lines().let { lines -> headings(lines, lines.size - 1).filter { it.second == name }.getOrNull(c.scenarioIndex)?.first }
            ?: throw ExecutionException("Scenario '$name' is no longer in $file: run it again from the editor.")
        c.paths = SaffronCommand.joinPaths(listOf("$file:${line + 1}"))
    }

    /**
     * [target] with no `%` for cmd.exe to expand: a `file:name` target whose name holds one becomes `file:LINE`, the
     * line of the first scenario of that name in the file on disk, which is the one the runner's name selector
     * takes. Any other target is returned as it is. Reads the disk.
     */
    fun percentFree(root: String, target: String): String {
        val file = fileOf(target).takeIf { it != target } ?: return target
        val name = target.removePrefix("$file:")
        if ('%' !in name) return target
        val text = runCatching { String(Files.readAllBytes(Path.of(root).resolve(file)), Charsets.UTF_8) }.getOrNull()
            ?: throw ExecutionException("Scenario '$name' cannot be run on Windows by its name, and $file cannot be read to find its line.")
        val line = text.lines().let { lines -> headings(lines, lines.size - 1).firstOrNull { it.second == name }?.first }
            ?: throw ExecutionException("Scenario '$name' is no longer in $file: run it again from the editor.")
        return "$file:${line + 1}"
    }

    /** The runner's own rule for the part after the file: digits, colon-separated, are lines. */
    private val LINES = Regex("\\d+(:\\d+)*")

    /**
     * Whether the runner [root] runs (its own install, else what npx runs: the lowest version
     * package.json allows, or the newest without one) takes `file:name` targets.
     */
    fun runnerRunsScenarios(root: String): Boolean {
        val version = SaffronCommand.installedVersion(root) ?: SaffronCommand.npxVersion(root) ?: return true
        return runnerAtLeast(version, 0, 9, 8)
    }


    /**
     * The scenario a 0-based [line] of [text] is in, as its name and 1-based
     * keyword line; null in the feature's header, a Background, a Rule's
     * header or a StepSet. A tag line, and a comment or blank line between
     * tags and their keyword, belong to the scenario tagged. Scenarios are
     * found in the file's Gherkin language (`# language: it`), as the Files
     * tab counts them.
     */
    fun scenarioAt(text: CharSequence, line: Int): Pair<String, Int>? {
        val lines = text.lines()
        val gap = { s: String -> s.isEmpty() || s.startsWith("#") }
        var at = line.coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        var up = at
        while (up > 0 && gap(lines[up].trim())) up--
        if (lines.getOrElse(up) { "" }.trim().startsWith("@")) {
            while (at < lines.size - 1 && lines[at].trim().let { gap(it) || it.startsWith("@") }) at++
        }
        val (i, name) = headings(lines, at).lastOrNull() ?: return null
        return name?.let { it to i + 1 }
    }

    /** How many scenarios of [text] are named [name]. */
    fun named(text: CharSequence, name: String): Int = text.lines().let { lines -> headings(lines, lines.size - 1).count { it.second == name } }

    /**
     * The block headings of [lines] up to index [last], outside doc strings: a scenario's
     * 0-based line and name, or another block's line and null.
     */
    private fun headings(lines: List<String>, last: Int): List<Pair<Int, String?>> {
        val found = mutableListOf<Pair<Int, String?>>()
        val keywords = SaffronProjectScan.scenarioKeywords(lines)
        // The file's own language too (Funktionalität, Grundlage, Regel): an English-only list ran the Rule before's last scenario.
        // A .saffron StepSet or Fixture is no scenario either: the runner refuses a line in one.
        val others = SaffronProjectScan.blockKeywords(lines) + listOf("StepSet", "Fixture")
        // Doc strings as the runner reads them: a fence in a description is text.
        val literal = SaffronProjectScan.docstringMask(lines)
        for (i in 0..last) {
            if (literal.getOrElse(i) { false }) continue
            val trimmed = lines.getOrElse(i) { "" }.trim()
            val keyword = keywords.firstOrNull { trimmed.startsWith("$it:") }
            if (keyword != null) found += i to trimmed.substring(keyword.length + 1).trim()
            else if (others.any { trimmed.startsWith("$it:") }) found += i to null
        }
        return found
    }
}
