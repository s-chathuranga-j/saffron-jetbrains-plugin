package ai.saffron.jetbrains

import ai.saffron.jetbrains.ui.RootsListener
import ai.saffron.jetbrains.ui.StatusListener
import ai.saffron.jetbrains.ui.StatusLoad
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.redhat.devtools.lsp4ij.LanguageServerManager
import java.nio.file.Path

/**
 * Starts the language server for the files already open once a Saffron project appears in the open project
 * (SAF-207): LSP4IJ asks [SaffronLanguageServerFactory.isEnabled] as files open, and it said no for the ones open
 * before. Registered in saffron-lsp4ij.xml, so it loads only with LSP4IJ. A server switched off, or an untrusted
 * project, stays off: LSP4IJ asks isEnabled again and refuses.
 *
 * A server already running restarts when the command it would start with changes: a project appearing with
 * saffron-ai installed, or saffron-ai installed in one (a status load then says so), where it ran npx.
 */
class SaffronLanguageServerStarter(private val project: Project) : RootsListener, StatusListener {
    override fun rootsChanged(roots: List<Path>) {
        if (roots.isNotEmpty()) follow(start = true)
    }

    /** Only a running server, and only when its command changed: a status load never starts one. */
    override fun statusChanged(load: StatusLoad) {
        if (load.status?.packageInstalled == true && project.getUserData(SaffronLanguageServer.LAUNCHED) != null) follow(start = false)
    }

    private fun follow(start: Boolean) {
        if (!SaffronLanguageServerFactory().isEnabled(project)) return
        val app = ApplicationManager.getApplication()
        // The command reads the disk (the binaries, package.json): off the UI thread.
        app.executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val now = SaffronLanguageServer.lspCommand(project).getCommandLineList(null)
            val restart = SaffronLanguageServer.needsRestart(project.getUserData(SaffronLanguageServer.LAUNCHED), now)
            if (!start && !restart) return@executeOnPooledThread
            app.invokeLater({ launch(restart) }, project.disposed)
        }
    }

    private fun launch(restart: Boolean) {
        try {
            val manager = LanguageServerManager.getInstance(project)
            if (!restart) {
                manager.start(SERVER_ID)
                return
            }
            try {
                manager.start(SERVER_ID, LanguageServerManager.StartOptions().setForceRestart(true))
            } catch (e: LinkageError) {
                // An LSP4IJ without restart options.
                manager.stop(SERVER_ID)
                manager.start(SERVER_ID)
            }
        } catch (e: Exception) {
            Logger.getInstance(SaffronLanguageServerStarter::class.java).info("Saffron language server not started: ${e.message}")
        }
    }

    internal companion object {
        /** The server's id in saffron-lsp4ij.xml. */
        const val SERVER_ID = "saffron"
    }
}
