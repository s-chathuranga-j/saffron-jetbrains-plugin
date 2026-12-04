package ai.saffron.jetbrains.ui

import ai.saffron.jetbrains.run.SaffronRunner
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import java.awt.BorderLayout
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/** One row: label, grey detail, icon, and the file it stands for. */
private class OrphanRow(
    val label: String,
    val detail: String = "",
    val icon: Icon? = null,
    val tooltip: String? = null,
    val file: String? = null,
) {
    override fun toString(): String = label
}

/**
 * Why Remove All refuses: a runner before 1.6.0 lists the @mobile recordings and proposals 1.6.0 writes
 * (<scenario>.ios.json, .android.json) as orphans, and its prune deletes them; one before 1.6.2 does the same to a
 * device's StepSet (step-sets/<set>.ios.json, filed from 1.6.2). Null when pruning is safe.
 */
internal fun olderRunnerPrunes(version: String, orphans: List<StatusOrphan>): String? {
    val device = orphans.filter { devicePlatform(it.file) != null }
    return when {
        !runnerAtLeast(version, 1, 6, 0) && device.isNotEmpty() -> "update saffron-ai to 1.6.0 before pruning: it keeps these @mobile recordings"
        !runnerAtLeast(version, 1, 6, 2) && device.any { it.file.replace('\\', '/').contains("/step-sets/") } -> "update saffron-ai to 1.6.2 before pruning: it keeps a device's StepSet steps"
        else -> null
    }
}

/**
 * Recordings no scenario owns any more.
 *
 * Deleting a scenario, or its whole feature file, leaves the recording
 * behind: nothing replays it, but it stays in the repository, and a
 * reviewer cannot tell it from a live one. The list comes from
 * `saffron status --json`; removing them is `saffron prune --yes`.
 */
class OrphansTab(project: Project, parent: Disposable) : StatusTab(project, parent) {

    private val root = DefaultMutableTreeNode(OrphanRow("Saffron"))
    private val model = DefaultTreeModel(root)
    private var count = 0
    private var unknown: String? = null
    private var olderRunner: String? = null
    private val tree = Tree(model).apply {
        accessibleContext.accessibleName = "Orphaned recordings"
        isRootVisible = false
        showsRootHandles = true
        cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                val r = (value as? DefaultMutableTreeNode)?.userObject as? OrphanRow ?: return
                icon = r.icon
                append(r.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                if (r.detail.isNotEmpty()) append("  ${r.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                toolTipText = r.tooltip
            }
        }
    }

    init {
        toolbar = toolbar(
            action("Remove All", "saffron prune --yes: delete every recording no scenario owns", AllIcons.Actions.GC) { prune() },
            action("Refresh", "Reload the status", AllIcons.Actions.Refresh) { refreshStatus() },
        )
        tree.emptyText.text = "Loading…"
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean = openSelected()
        }.installOn(tree)
        setContent(JPanel(BorderLayout()).apply {
            add(note, BorderLayout.NORTH)
            add(JBScrollPane(tree), BorderLayout.CENTER)
        })
        start()
    }

    override fun render(status: ProjectStatus?) {
        root.removeAllChildren()
        count = 0
        unknown = null
        olderRunner = null
        if (status == null) {
            // Loading, or unavailable: nothing is known, so nothing is claimed and Remove All refuses. It said every
            // recording belongs to a scenario while the status could not load (found in review).
            unknown = "Orphaned recordings are unknown until the status loads"
            tree.emptyText.text = "Loading…"
            model.reload()
            return
        }
        val orphans = status.orphans
        if (orphans == null) {
            // An older runner's status has no orphan list. Saying "none" would
            // be a claim this plugin cannot make from the data it has, and
            // Remove All refuses with the same message.
            unknown = "Update saffron-ai to 0.7.0 or later, which lists orphaned recordings"
            tree.emptyText.text = unknown!!
            model.reload()
            return
        }
        count = orphans.size
        olderRunner = olderRunnerPrunes(status.version, orphans)
        val scan = status.orphanScan
        if (scan == null) {
            // An older runner's scan stops on a file it cannot read: an empty list then says nothing.
            unknown = status.features.firstOrNull { it.error != null }?.let { "Unknown until ${it.path} parses" }
            if (unknown != null) {
                tree.emptyText.text = unknown!!
                model.reload()
                return
            }
        } else if (!scan.complete) {
            // The runner still lists other files' orphans; the broken file's recordings are
            // ownership unknown, and prune deletes nothing until it parses (Remove All refuses too).
            unknown = "Orphaned recordings not checked: ${scan.errors.firstOrNull() ?: "the scan could not finish"}"
            root.add(DefaultMutableTreeNode(OrphanRow(unknown!!, icon = AllIcons.General.Warning, tooltip = unknown)))
        }
        tree.emptyText.text = unknown ?: "Every recording belongs to a scenario"
        // A StepSet's own recording (saffron-ai's "step-set"), and any kind this plugin does not know: Remove All deletes
        // what the runner lists, so every one is shown.
        val kinds = listOf("cache" to "Caches", "proposal" to "Pending proposals", "artifact" to "Screenshot folders", "step-set" to "StepSet recordings")
        for ((kind, label) in kinds + (null to "Other recordings")) {
            val group = orphans.filter { o -> if (kind != null) o.kind == kind else kinds.none { it.first == o.kind } }
            if (group.isEmpty()) continue
            val parent = DefaultMutableTreeNode(OrphanRow(label, "${group.size}", AllIcons.Nodes.Folder))
            for (o in group) parent.add(DefaultMutableTreeNode(row(o, orphanReason(o))))
            root.add(parent)
        }
        val unowned = scan?.takeIf { !it.complete }?.ownershipUnknown.orEmpty()
        if (unowned.isNotEmpty()) {
            val parent = DefaultMutableTreeNode(OrphanRow("Ownership unknown until it parses", "${unowned.size}", AllIcons.Nodes.Folder))
            for (o in unowned) parent.add(DefaultMutableTreeNode(row(o, "its feature file does not parse, so its scenarios are unknown")))
            root.add(parent)
        }
        model.reload()
        TreeUtil.expandAll(tree)
    }

    private fun row(o: StatusOrphan, why: String): OrphanRow =
        if (o.kind == "artifact") {
            // A folder of pictures: nothing to open as a file.
            OrphanRow(o.file.split('/').takeLast(2).joinToString("/"), "failure screenshots of a scenario that is gone", AllIcons.FileTypes.Image, o.file)
        } else if (o.kind == "step-set") {
            // The runner's describeOrphan words.
            val gone = "no StepSet of that name is defined any more"
            OrphanRow(o.scenario?.removePrefix("StepSet: ") ?: o.file.substringAfterLast('/'), gone, AllIcons.General.Warning, tooltipHtml(o.file, gone, "Double-click to open the recording."), o.file)
        } else {
            OrphanRow(
                o.scenario ?: o.file.substringAfterLast('/'),
                "${o.feature ?: ""} · $why".trim(' ', '·'),
                AllIcons.General.Warning,
                tooltipHtml(o.file, why, "Double-click to open the recording."),
                o.file,
            )
        }


    private fun openSelected(): Boolean {
        val row = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? OrphanRow ?: return false
        val file = row.file ?: return false
        openProjectFile(projectRoot, file) { OpenFileDescriptor(project, it).navigate(true) }
        return true
    }

    /** Deleting recordings cannot be undone from here, so it is always asked. */
    private fun prune() {
        if (unknown != null) {
            note.text = unknown
            return
        }
        olderRunner?.let {
            note.text = it
            return
        }
        if (count == 0) {
            note.text = "Every recording belongs to a scenario. Nothing to prune."
            return
        }
        val answer = Messages.showYesNoDialog(
            project,
            "Delete $count item${if (count == 1) "" else "s"} that no scenario owns (recordings, proposals and screenshot folders)?\n\n" +
                "A recording has to be re-recorded if you delete it by mistake.",
            "Remove Orphaned Recordings",
            "Delete",
            "Cancel",
            Messages.getWarningIcon(),
        )
        if (answer != Messages.YES) return
        SaffronRunner.execute(project, "Saffron: prune") {
            it.command = "prune"
            it.paths = ""
            it.extraArgs = "--yes"
        }
    }
}

/** Why [o] is orphaned, in the runner's describeOrphan words (src/cache/prune.ts). */
internal fun orphanReason(o: StatusOrphan): String = when (o.reason) {
    "feature-gone" -> "the feature file is gone"
    "scenario-gone" -> "the scenario is gone from that file"
    // saffron-ai 1.6.0: a platform file of a scenario that now runs on one platform only (tagged @ios).
    "platform-dropped" -> "the scenario no longer runs on ${o.platform ?: "that platform"}"
    else -> "it names no scenario"
}
