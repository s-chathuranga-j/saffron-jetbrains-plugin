package ai.saffron.jetbrains

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.NewVirtualFile
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiFile
import com.jetbrains.jsonSchema.extension.ContentAwareJsonSchemaFileProvider
import com.jetbrains.jsonSchema.ide.JsonSchemaService

/**
 * Completion, hover and checks in saffron.extensions.json and saffron.config.json, from the schema that the installed
 * saffron-ai ships. Asked for each file, so every project gets its own install's schema: the nearest one, in the file's
 * folder or above it, as Node finds it (npm workspaces install in a parent folder, pnpm links). An install without the
 * schema, or none, is no schema: no help and no marks. Registered in saffron-json.xml, so it loads only with JSON.
 */
class SaffronSchemaProvider : ContentAwareJsonSchemaFileProvider {
    override fun getSchemaFile(psiFile: PsiFile): VirtualFile? {
        val file = psiFile.originalFile.virtualFile ?: return null
        val schema = SCHEMAS[file.name] ?: return null
        return generateSequence(file.parent) { it.parent }
            .firstNotNullOfOrNull { dir -> dir.findFileByRelativePath("node_modules/saffron-ai")?.takeIf { it.isDirectory } }
            ?.findChild(schema)
    }
}

/** Each file that gets help, and the schema for it in the installed package. */
private val SCHEMAS = mapOf(
    "saffron.extensions.json" to "saffron.extensions.schema.json",
    "saffron.config.json" to "saffron.schema.json",
)

/**
 * Asks again for the files already open once saffron-ai is installed, updated or removed: the IDE keeps the answer and
 * the marks until a file is edited. An install into a new node_modules is one event, for that folder.
 */
class SaffronSchemaListener(private val project: Project) : BulkFileListener, FileEditorManagerListener {
    override fun after(events: List<VFileEvent>) {
        if (events.none { it.path.endsWith("/node_modules") || "/node_modules/saffron-ai" in it.path }) return
        // Not created yet: no file has asked for a schema, so there is nothing to ask again.
        project.getServiceIfCreated(JsonSchemaService::class.java)?.reset()
    }

    /**
     * The IDE watches the opened project, not the folders above it, where a workspace installs saffron-ai: opening the
     * file looks there again, in the background. Only what the IDE has already read can be out of date, and it compares
     * only what is named here: the folders for a new install, the schema for an update.
     */
    override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
        val schema = SCHEMAS[file.name] ?: return
        val read = generateSequence((file as? NewVirtualFile)?.parent) { it.parent }.flatMap { dir ->
            listOf("node_modules", "saffron-ai", schema).runningFold<_, NewVirtualFile?>(dir) { at, name -> at?.findChildIfCached(name) }
        }
        VfsUtil.markDirtyAndRefresh(true, false, false, *read.filterNotNull().toList().toTypedArray())
    }
}
