package ai.saffron.jetbrains

import ai.saffron.jetbrains.run.SaffronCommand
import ai.saffron.jetbrains.ui.SaffronStatusService
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.redhat.devtools.lsp4ij.server.OSProcessStreamConnectionProvider

/**
 * Launches `saffron lsp` in the IDE root, which finds nested projects
 * itself: the binary of the first discovered project that has one, then
 * the IDE root's, otherwise `npx`.
 */
class SaffronLanguageServer(project: Project) : OSProcessStreamConnectionProvider() {
    init {
        commandLine = lspCommand(project)
        project.putUserData(LAUNCHED, commandLine.getCommandLineList(null))
    }

    // Run lenses are opt-in: their command is this plugin's saffron.runScenario action.
    override fun getInitializationOptions(rootUri: VirtualFile?): Any = mapOf("runLenses" to true)

    internal companion object {
        /** The command line the running server was started with: a change to it restarts the server. */
        val LAUNCHED = Key.create<List<String>>("ai.saffron.jetbrains.lspLaunched")

        /**
         * `saffron lsp` for [project] now. Without a binary, npx runs the saffron-ai the first project declares, as the
         * binary is looked up from it (the IDE root's package.json may declare none, or another); the server still runs
         * in the IDE root. Reads the disk.
         */
        fun lspCommand(project: Project): GeneralCommandLine {
            val roots = SaffronStatusService.getInstance(project).roots.map { it.toString() } + listOfNotNull(project.basePath)
            val binary = roots.firstNotNullOfOrNull(SaffronCommand::localBinary)
            return SaffronCommand.base(roots.firstOrNull(), binary).withParameters("lsp").also { line ->
                project.basePath?.let { line.withWorkDirectory(it) }
            }
        }

        /** Whether a server started as [launched] (null: not started) runs another command than [now]. */
        fun needsRestart(launched: List<String>?, now: List<String>): Boolean = launched != null && launched != now
    }
}
