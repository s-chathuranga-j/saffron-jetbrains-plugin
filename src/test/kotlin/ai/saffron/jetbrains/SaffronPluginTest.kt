package ai.saffron.jetbrains

import ai.saffron.jetbrains.ui.OrphansTab
import ai.saffron.jetbrains.ui.offUiThread
import ai.saffron.jetbrains.ui.CiRunsTab
import ai.saffron.jetbrains.ui.LastRunTab
import ai.saffron.jetbrains.ui.RunNode
import ai.saffron.jetbrains.ui.ProposalsTab
import ai.saffron.jetbrains.ui.SaffronStatusService
import ai.saffron.jetbrains.ui.StatusAttention
import ai.saffron.jetbrains.ui.ProjectStatus
import ai.saffron.jetbrains.ui.StatusLastRun
import ai.saffron.jetbrains.ui.StatusProposal
import ai.saffron.jetbrains.ui.staleDetails
import ai.saffron.jetbrains.ui.staleRefusal
import ai.saffron.jetbrains.ui.attentionTooltip
import ai.saffron.jetbrains.ui.checkedCopy
import ai.saffron.jetbrains.ui.currentEvidence
import ai.saffron.jetbrains.ui.evidenceCopies
import ai.saffron.jetbrains.ui.ago
import ai.saffron.jetbrains.ui.runnerError
import ai.saffron.jetbrains.ui.tooltipHtml
import ai.saffron.jetbrains.ui.RunView
import ai.saffron.jetbrains.ui.viewRows
import ai.saffron.jetbrains.ui.CiRuns
import ai.saffron.jetbrains.ui.listedRuns
import ai.saffron.jetbrains.ui.megabytes
import ai.saffron.jetbrains.ui.SaffronProjectScan
import ai.saffron.jetbrains.ui.projectFile
import ai.saffron.jetbrains.ui.CI_MAX_DOWNLOAD_KEY
import com.google.gson.Gson
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.lang.annotation.Annotation
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.markup.EffectType
import com.intellij.psi.PsiFile
import com.intellij.testFramework.fixtures.CodeInsightTestUtil
import com.redhat.devtools.lsp4ij.features.diagnostics.LSPDiagnosticsCollector
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.awt.Color
import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.ActionToolbarImpl
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.CheckBoxList
import com.intellij.ui.components.JBLabel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import org.jetbrains.plugins.textmate.TextMateBackedFileType
import org.jetbrains.plugins.textmate.TextMateFileType
import org.jetbrains.plugins.textmate.TextMateService
import com.redhat.devtools.lsp4ij.LanguageServersRegistry
import org.jetbrains.plugins.textmate.api.TextMateBundleProvider
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import javax.swing.JComponent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class SaffronPluginTest : BasePlatformTestCase() {

    fun `test saffron extension is registered and highlighted by the TextMate grammar`() {
        // The TextMate plugin intentionally serves TextMateBackedFileType files
        // itself (highlighting), while the registered type supplies icon/name.
        val registered = FileTypeManager.getInstance().getFileTypeByExtension("saffron")
        assertEquals(SaffronFileType.INSTANCE, registered)
        assertTrue(registered is TextMateBackedFileType)

        val file = myFixture.configureByText(
            "checkout.saffron",
            "Feature: Checkout\n\nStepSet: Log in\n    Given I am on the login page\n\nScenario: Buy\n    StepSet Log in\n    Then I am on the cart page\n",
        )
        assertTrue(
            "expected TextMate-backed highlighting, got ${file.fileType.name}",
            file.fileType == SaffronFileType.INSTANCE || file.fileType is TextMateFileType,
        )
        val descriptor = TextMateService.getInstance().getLanguageDescriptorByFileName("checkout.saffron")
        assertNotNull("no TextMate grammar resolved for .saffron", descriptor)
        assertEquals("source.saffron", descriptor!!.scopeName)
    }

    fun `test the TextMate bundle is provided and unpacked with the grammar`() {
        val bundles = TextMateBundleProvider.EP_NAME.extensionList.flatMap { it.getBundles() }
        val saffron = bundles.single { it.name == "saffron" }
        assertTrue(Files.exists(saffron.path.resolve("package.json")))
        val grammar = saffron.path.resolve("syntaxes/saffron.tmLanguage.json")
        assertTrue(Files.exists(grammar))
        val text = Files.readString(grammar)
        assertTrue(text.contains("\"scopeName\": \"source.saffron\""))
        assertTrue(text.contains("StepSet"))
    }

    fun `test the language server is registered with LSP4IJ`() {
        val definition = LanguageServersRegistry.getInstance().getServerDefinition("saffron")
        assertNotNull("saffron server definition missing", definition)
        assertEquals("Saffron Language Server", definition!!.displayName)
    }

    fun `test an accessibility mark is a dotted line, never a problem of the file, and any other hint is LSP4IJ's`() {
        val feature = LanguageServersRegistry.getInstance().getServerDefinition("saffron")!!.createClientFeatures().diagnosticFeature
        myFixture.configureByText("orders.saffron", "Feature: Orders\n  Scenario: Sees\n    When I open my orders\n")
        fun draw(code: String?): HighlightInfo {
            val at = Range(Position(2, 4), Position(2, 25))
            val diagnostic = Diagnostic(at, "1 new issue\n- Button has no name: “<b>Pay</b>”", DiagnosticSeverity.Hint, "saffron").apply { code?.let { setCode(it) } }
            // As LSP4IJ draws a file's diagnostics: the annotation, then the highlight it makes of it.
            val annotation = CodeInsightTestUtil.testAnnotator(Annotator { element, holder -> if (element is PsiFile) feature.createAnnotation(diagnostic, myFixture.editor.document, emptyList(), holder) }, myFixture.file).single()
            val convert = LSPDiagnosticsCollector::class.java.getDeclaredMethod("convertAnnotationToHighlightInfo", Annotation::class.java).apply { isAccessible = true }
            return convert.invoke(null, annotation) as HighlightInfo
        }
        val mark = draw("accessibility")
        assertEquals("When I open my orders", myFixture.file.text.substring(mark.startOffset, mark.endOffset))
        assertEquals(HighlightSeverity.INFORMATION, mark.severity)
        assertEquals("<html>1 new issue<br>- Button has no name: “&lt;b&gt;Pay&lt;/b&gt;”</html>", mark.toolTip)
        for ((scheme, color) in listOf("Default" to 0x6A5CD6, "Darcula" to 0x8B7CF0)) {
            val drawn = mark.getTextAttributes(null, EditorColorsManager.getInstance().getScheme(scheme))!!
            assertEquals(scheme, EffectType.BOLD_DOTTED_LINE, drawn.effectType)
            assertEquals(scheme, Color(color), drawn.effectColor)
        }
        assertEquals(HighlightSeverity.WEAK_WARNING, draw(null).severity)
    }

    fun `test the server launches saffron lsp in the project directory`() {
        val server = SaffronLanguageServer(project)
        val command = server.commandLine
        assertNotNull(command)
        assertEquals(listOf("saffron", "lsp"), command!!.parametersList.parameters.takeLast(2).let {
            // either "<node_modules/.bin/saffron> lsp" or "npx saffron lsp"
            if (it.first().endsWith("saffron")) listOf("saffron", "lsp") else it
        })
        assertEquals(project.basePath, command.workDirectory?.path)
    }

    private fun sha256(text: String) =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    fun `test a path from a report or CI run opens only inside the project`() {
        val root = java.nio.file.Path.of("/work/shop")
        assertEquals(root.resolve("features/login.saffron"), projectFile(root, "features/login.saffron"))
        // A report written on Windows names the file with backslashes: read with forward slashes, as the runner reads it.
        if (java.io.File.separatorChar == '/') {
            val real = java.nio.file.Files.createTempDirectory("saffron-windows-report").toRealPath()
            try {
                java.nio.file.Files.createDirectories(real.resolve("features"))
                java.nio.file.Files.writeString(real.resolve("features/login.saffron"), "Feature: F\n")
                assertEquals(real.resolve("features/login.saffron"), projectFile(real, "features\\login.saffron"))
            } finally {
                real.toFile().deleteRecursively()
            }
        }
        assertEquals(root.resolve("features/login.saffron"), projectFile(root, "features/../features/./login.saffron"))
        assertEquals(root.resolve("..x/a.saffron"), projectFile(root, "..x/a.saffron"))
        for (outside in listOf("../shop-other/a.saffron", "features/../../a.saffron", "..", "/etc/passwd", "", ".", "a\u0000b")) {
            assertNull(outside, projectFile(root, outside))
        }
        // A sibling whose name starts with the root's is not inside it.
        assertNull(projectFile(root, "../shopping/a.saffron"))
    }

    fun `test the test folder is matched as the file system matches names`() {
        val base = java.nio.file.Path.of("/work/shop")
        val insensitive = !SystemInfo.isFileSystemCaseSensitive
        assertTrue(SaffronProjectScan.inFeaturesDir(base, base.resolve("features/a.saffron")))
        // macOS and Windows open "features" as "Features"; Linux does not.
        assertEquals(insensitive, SaffronProjectScan.inFeaturesDir(base, base.resolve("Features/a.saffron")))
        assertEquals(insensitive, SaffronProjectScan.inFeaturesDir(base, base.resolve("FEATURES")))
        assertFalse(SaffronProjectScan.inFeaturesDir(base, base.resolve("Features/node_modules/x/a.feature")))
        assertFalse(SaffronProjectScan.inFeaturesDir(base, base.resolve("features-old/a.saffron")))
        assertEquals(insensitive, projectFile(base, "/WORK/Shop/features/a.saffron") != null)
    }

    // The runner follows links only inside the test folder: a link elsewhere in the
    // project that leads out of it is outside.
    fun `test a report path through a link outside the test folder that leads out of the project is refused`() {
        val outside = Files.createTempDirectory("saffron-outside")
        val root = Files.createTempDirectory("saffron-linked")
        try {
            Files.writeString(outside.resolve("secret.txt"), "x")
            Files.createDirectories(root.resolve("features"))
            Files.writeString(root.resolve("features/a.saffron"), "Feature: A\n")
            Files.createSymbolicLink(root.resolve("linked.txt"), outside.resolve("secret.txt"))
            Files.createSymbolicLink(root.resolve("linkdir"), outside)
            assertNull(projectFile(root, "linked.txt"))
            assertNull(projectFile(root, "linkdir/secret.txt"))
            assertNull(projectFile(root, "linkdir/new.txt"))
            assertEquals(root.resolve("notes/new.txt"), projectFile(root, "notes/new.txt"))
            // Out of the project as written stays refused, whatever the links.
            assertNull(projectFile(root, "linkdir/../../x.saffron"))
            assertNull(projectFile(root, outside.resolve("secret.txt").toString()))
            assertEquals(root.resolve("features/a.saffron"), projectFile(root, "features/a.saffron"))
            // Not written yet: checked by its path alone.
            assertEquals(root.resolve("features/new.saffron"), projectFile(root, "features/new.saffron"))
        } finally {
            root.toFile().deleteRecursively()
            outside.toFile().deleteRecursively()
        }
    }

    // Was "...and a link in them to elsewhere does not": a linked folder inside the
    // test folder now opens wherever it leads, as the runner runs it.
    fun `test a symlinked test or saffron folder, a test folder outside the project, and a link in them to elsewhere all open`() {
        val ws = Files.createTempDirectory("saffron-mono").toRealPath()
        try {
            for (dir in listOf("shared", "state/reports", "e2e", "secret", "mono", "app", "abs")) Files.createDirectories(ws.resolve(dir))
            Files.writeString(ws.resolve("shared/a.feature"), "Feature: A\n")
            Files.writeString(ws.resolve("state/reports/latest.html"), "<html></html>")
            Files.writeString(ws.resolve("e2e/x.feature"), "Feature: X\n")
            Files.writeString(ws.resolve("secret/s.txt"), "x")
            Files.writeString(ws.resolve("mono/saffron.config.json"), "{}")
            Files.writeString(ws.resolve("app/saffron.config.json"), """{"features":"../e2e"}""")
            Files.writeString(ws.resolve("abs/saffron.config.json"), """{"features":${com.google.gson.Gson().toJson(ws.resolve("e2e").toString())}}""")
            val mono = ws.resolve("mono")
            Files.createSymbolicLink(mono.resolve("features"), ws.resolve("shared"))
            Files.createSymbolicLink(mono.resolve(".saffron"), ws.resolve("state"))
            Files.createSymbolicLink(ws.resolve("shared/evil"), ws.resolve("secret"))
            assertEquals(mono.resolve("features/a.feature"), projectFile(mono, "features/a.feature"))
            // Open Report with a linked .saffron: its report is found.
            assertEquals(mono.resolve(".saffron/reports/latest.html"), projectFile(mono, ".saffron/reports/latest.html"))
            assertEquals(ws.resolve("e2e/x.feature"), projectFile(ws.resolve("app"), "../e2e/x.feature"))
            assertEquals(ws.resolve("e2e/x.feature"), projectFile(ws.resolve("abs"), "../e2e/x.feature"))
            assertEquals(mono.resolve("features/evil/s.txt"), projectFile(mono, "features/evil/s.txt"))
            // Another project's test folder is not this one's.
            assertNull(projectFile(mono, "../e2e/x.feature"))
            // The scan lists the linked test folder's files under their own path.
            assertEquals(listOf("features/a.feature"), SaffronProjectScan.scan(mono.toString()).files.map { it.relativePath })
        } finally {
            ws.toFile().deleteRecursively()
        }
    }

    fun `test the panel's last run line says a run was interrupted, never as a finished one`() {
        val root = Files.createTempDirectory("saffron-stopped").toRealPath()
        try {
            Files.createDirectories(root.resolve(".saffron/reports"))
            Files.writeString(root.resolve("saffron.config.json"), "{}")
            Files.writeString(
                root.resolve(".saffron/reports/latest.json"),
                """{"interrupted":true,"notRun":4,"totals":{"green":2,"yellow":0,"red":0,"costUsd":0,"aiCalls":0}}""",
            )
            assertEquals("Run interrupted (4 not run): 2 passed · 0 pending review · 0 failed · $0.00", SaffronProjectScan.scan(root.toString()).lastRun?.summary(""))
            Files.writeString(root.resolve(".saffron/reports/latest.json"), """{"totals":{"green":2,"yellow":0,"red":1,"costUsd":0,"aiCalls":0}}""")
            assertEquals("Last run: 2 passed · 0 pending review · 1 failed · $0.00", SaffronProjectScan.scan(root.toString()).lastRun?.summary(""))
            // A red the app did not cause is not run, as the runner's status says.
            Files.writeString(root.resolve(".saffron/reports/latest.json"), """{"totals":{"green":2,"yellow":0,"red":2,"costUsd":0,"aiCalls":0},"scenarios":[{"status":"red","blocked":"recorder"},{"status":"red"}]}""")
            assertEquals("Last run: 2 passed · 0 pending review · 1 failed (1 more not run) · $0.00", SaffronProjectScan.scan(root.toString()).lastRun?.summary(""))
            // Every scenario passed and the teardown failed: the runner exits 2, so the line says so.
            Files.writeString(root.resolve(".saffron/reports/latest.json"), """{"startedAt":"s1","totals":{"green":2,"yellow":0,"red":0,"costUsd":0,"aiCalls":0},"hooks":[{"phase":"setup","exitCode":0},{"phase":"teardown","exitCode":1}]}""")
            assertEquals("Last run: 2 passed · 0 pending review · 0 failed · $0.00 · teardown failed", SaffronProjectScan.scan(root.toString()).lastRun?.summary(""))
            assertTrue(ai.saffron.jetbrains.ui.teardownFailedFor(root, "s1"))
            // Another run's report says nothing about the status's run.
            assertFalse(ai.saffron.jetbrains.ui.teardownFailedFor(root, "s2"))
            // A teardown cut off with no exit code failed too, as the runner counts it.
            Files.writeString(root.resolve(".saffron/reports/latest.json"), """{"startedAt":"s1","totals":{"green":2,"yellow":0,"red":0},"hooks":[{"phase":"teardown","exitCode":null}]}""")
            assertTrue(ai.saffron.jetbrains.ui.teardownFailedFor(root, "s1"))
            Files.writeString(root.resolve(".saffron/reports/latest.json"), """{"startedAt":"s1","totals":{"green":2,"yellow":0,"red":0},"hooks":[{"phase":"teardown","exitCode":0}]}""")
            assertFalse(ai.saffron.jetbrains.ui.teardownFailedFor(root, "s1"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    fun `test the Files list is scanned again when the status reports another test folder`() {
        val root = Files.createTempDirectory("saffron-moved").toRealPath()
        try {
            Files.createDirectories(root.resolve("features"))
            Files.createDirectories(root.resolve("specs"))
            Files.writeString(root.resolve("features/old.feature"), "Feature: Old\n")
            Files.writeString(root.resolve("specs/new.feature"), "Feature: New\n")
            Files.writeString(root.resolve("saffron.config.json"), """{"features":"features"}""")
            val shown = SaffronProjectScan.scan(root.toString())
            assertEquals(listOf("features/old.feature"), shown.files.map { it.relativePath })
            assertFalse(SaffronProjectScan.testFolderMoved(root, shown.featuresDir, "features"))
            assertFalse(SaffronProjectScan.testFolderMoved(root, shown.featuresDir, "./features/"))
            // A runner before featuresDir, or nothing shown yet: no rescan from the status.
            assertFalse(SaffronProjectScan.testFolderMoved(root, shown.featuresDir, null))
            assertFalse(SaffronProjectScan.testFolderMoved(root, null, "specs"))
            Files.writeString(root.resolve("saffron.config.json"), """{"features":"specs"}""")
            assertTrue(SaffronProjectScan.testFolderMoved(root, shown.featuresDir, "specs"))
            val rescanned = SaffronProjectScan.scan(root.toString())
            assertEquals(listOf("specs/new.feature"), rescanned.files.map { it.relativePath })
            assertFalse(SaffronProjectScan.testFolderMoved(root, rescanned.featuresDir, "specs"))
            assertTrue(SaffronProjectScan.testFolderMoved(root, rescanned.featuresDir, "."))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    fun `test the scan lists feature files as the runner walks them, links followed once`() {
        val root = Files.createTempDirectory("saffron-links").toRealPath()
        try {
            Files.createDirectories(root.resolve("features/folder"))
            Files.writeString(root.resolve("features/a.saffron"), "Feature: A\n\nScenario: A\n  Given x\n")
            Files.createSymbolicLink(root.resolve("features/linked.saffron"), root.resolve("features/a.saffron"))
            Files.createSymbolicLink(root.resolve("features/dangling.feature"), root.resolve("features/nowhere.feature"))
            Files.createSymbolicLink(root.resolve("features/dir.feature"), root.resolve("features/folder"))
            // A link back up leads to a folder already walked: no loop, no repeats.
            Files.createSymbolicLink(root.resolve("features/folder/up"), root.resolve("features"))
            assertEquals(listOf("features/a.saffron", "features/linked.saffron"), SaffronProjectScan.scan(root.toString()).files.map { it.relativePath })
            // A linked folder is followed, as the runner follows it, and a folder reachable both
            // ways keeps its own path whatever the link is named.
            Files.writeString(root.resolve("features/folder/b.saffron"), "Feature: B\n")
            Files.createSymbolicLink(root.resolve("features/aaa"), root.resolve("features/folder"))
            assertEquals(listOf("features/a.saffron", "features/folder/b.saffron", "features/linked.saffron"), SaffronProjectScan.scan(root.toString()).files.map { it.relativePath })
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    fun `test the scan fails on a folder it cannot read, as the runner does, and skips a broken link`() {
        val root = Files.createTempDirectory("saffron-locked").toRealPath()
        val locked = root.resolve("features/locked")
        try {
            Files.createDirectories(locked)
            Files.writeString(root.resolve("features/a.saffron"), "Feature: A\n")
            Files.createSymbolicLink(root.resolve("features/gone"), root.resolve("nowhere"))
            assertEquals(listOf("features/a.saffron"), SaffronProjectScan.scan(root.toString()).files.map { it.relativePath })
            assertTrue(locked.toFile().setReadable(false))
            val failed = runCatching { SaffronProjectScan.scan(root.toString()) }.exceptionOrNull()
            assertTrue("$failed", failed is java.nio.file.AccessDeniedException)
        } finally {
            locked.toFile().setReadable(true)
            root.toFile().deleteRecursively()
        }
    }

    fun `test a Windows junction is a link to the walk, as Node reads it, not a folder of its own`() {
        fun attrs(directory: Boolean, other: Boolean, symlink: Boolean = false) = object : java.nio.file.attribute.BasicFileAttributes {
            override fun lastModifiedTime() = java.nio.file.attribute.FileTime.fromMillis(0)
            override fun lastAccessTime() = lastModifiedTime()
            override fun creationTime() = lastModifiedTime()
            override fun isRegularFile() = false
            override fun isDirectory() = directory
            override fun isSymbolicLink() = symlink
            override fun isOther() = other
            override fun size() = 0L
            override fun fileKey(): Any? = null
        }
        // What Java reports for a junction: a directory that is also a reparse point.
        assertTrue(SaffronProjectScan.isLink(attrs(directory = true, other = true)))
        assertTrue(SaffronProjectScan.isLink(attrs(directory = false, other = false, symlink = true)))
        assertFalse(SaffronProjectScan.isLink(attrs(directory = true, other = false)))
        assertFalse(SaffronProjectScan.isLink(attrs(directory = false, other = true)))
    }

    fun `test a feature file with no path relative to the project is listed by its own path`() {
        val base = java.nio.file.Paths.get("/project")
        assertEquals("features/a.feature", SaffronProjectScan.relativeName(base, base.resolve("features/a.feature")))
        // Windows paths on two drives have no relative path, and relativize throws, as it does here for a path
        // that is not absolute like the project: the file keeps its own path, as the runner's path.relative gives it.
        assertEquals("e2e/b.feature", SaffronProjectScan.relativeName(base, java.nio.file.Paths.get("e2e", "b.feature")))
    }

    fun `test a Last Run screenshot opens only while it is the picture that run took`() {
        val shots = Files.createTempDirectory("saffron-shots").toFile()
        val root = Files.createTempDirectory("saffron-copies").toFile()
        val file = File(shots, "buy-shoes/failure.jpg").apply { parentFile.mkdirs() }
        try {
            file.writeText("run 1")
            val digest = sha256("run 1")
            assertNotNull(currentEvidence(file, digest))
            // A runner before digests: trusted as before.
            assertNotNull(currentEvidence(file, null))
            // Copies from two days ago go when a new one is made; this morning's stay.
            val now = System.currentTimeMillis()
            val old = File(root, "0123456789abcdef").apply { mkdirs(); File(this, "log-in-failure.jpg").writeText("old") }
            old.setLastModified(now - 2 * 24 * 60 * 60 * 1000L)
            val recent = File(root, "fedcba9876543210").apply { mkdirs() }
            recent.setLastModified(now - 60 * 60 * 1000L)
            // What the editor opens is a copy of the checked bytes, so a later
            // write to the original does not reach it.
            val copy = checkedCopy(currentEvidence(file, digest)!!, digest, file, root)
            file.writeText("run 2")
            // Every picture is failure.jpg: the copy says whose it is.
            assertEquals("buy-shoes-failure.jpg", copy.name)
            // A device run's picture is one folder deeper: named by the scenario and the platform, not "ios-failure.jpg".
            val device = File(shots, "buy-shoes/ios/failure.jpg").apply { parentFile.mkdirs(); writeText("ios run") }
            assertEquals("buy-shoes-ios-failure.jpg", checkedCopy(device.readBytes(), sha256("ios run"), device, root).name)
            val android = File(shots, "buy-shoes/android/before-heal.jpg").apply { parentFile.mkdirs(); writeText("android run") }
            assertEquals("buy-shoes-android-before-heal.jpg", checkedCopy(android.readBytes(), sha256("android run"), android, root).name)
            assertEquals("run 1", copy.readText())
            assertFalse(old.exists())
            assertTrue(recent.exists())
            assertNull(currentEvidence(file, digest))
            file.delete()
            assertNull(currentEvidence(file, null))
            // Per user: the IDE's own system folder, not a temp folder every user of the machine shares.
            assertEquals(PathManager.getSystemDir().resolve("saffron-evidence").toFile(), evidenceCopies())
        } finally {
            shots.deleteRecursively()
            root.deleteRecursively()
        }
    }

    /**
     * The Last Run tab against a stand-in `saffron` that prints a status:
     * one row whose picture a later run replaced, one whose picture is its own.
     */
    fun `test Last Run names a refused screenshot, drops the message on another row, and opens a checked copy`() {
        // The stand-in below is a shell script.
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val made = listOf(base.resolve("node_modules"), base.resolve(".saffron"))
        val copies = mutableListOf<File>()
        // The test editor manager opens text only; the IDE's image viewer is not there.
        val types = FileTypeManager.getInstance()
        val imageType = types.getFileTypeByExtension("jpg")
        ApplicationManager.getApplication().runWriteAction { types.associateExtension(PlainTextFileType.INSTANCE, "jpg") }
        try {
            val artifacts = base.resolve(".saffron/artifacts/checkout-saffron")
            Files.createDirectories(artifacts.resolve("buy-shoes"))
            Files.createDirectories(artifacts.resolve("log-in"))
            Files.writeString(artifacts.resolve("buy-shoes/failure.jpg"), "a later run")
            Files.writeString(artifacts.resolve("log-in/failure.jpg"), "log in")
            fun row(scenario: String, slug: String, picture: String) =
                """{"feature":"features/checkout.saffron","scenario":"$scenario","baseScenario":"$scenario","status":"red",""" +
                    """"evidence":[{"kind":"failure","file":".saffron/artifacts/checkout-saffron/$slug/failure.jpg","sha256":"${sha256(picture)}"}]}"""
            val status = base.resolve(".saffron/status.json")
            Files.writeString(
                status,
                """{"packageInstalled":false,"lastRun":{"totals":{"scenarios":2,"red":2},"attention":[""" +
                    row("Buy shoes", "buy-shoes", "this run") + "," + row("Log in", "log-in", "log in") + "]}}",
            )
            val bin = base.resolve("node_modules/.bin/saffron")
            Files.createDirectories(bin.parent)
            Files.writeString(bin, "#!/bin/sh\ncat '$status'\n")
            bin.toFile().setExecutable(true)

            val tab = LastRunTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            fun rows() = (tree.model.root as DefaultMutableTreeNode).depthFirstEnumeration().toList()
                .map { it as DefaultMutableTreeNode }.filter { it.level == 2 }
            PlatformTestUtil.waitWithEventsDispatching("the status never loaded", { rows().size == 2 }, 60)
            val installHint = "saffron-ai is not installed here (npm i -D saffron-ai); status came from npx."
            val note = UIUtil.findComponentsOfType(tab, JBLabel::class.java).single { it.text == installHint }
            val toolbar = UIUtil.findComponentOfType(tab.toolbar as JComponent, ActionToolbarImpl::class.java)!!
            val openScreenshot = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == "Open Screenshot" }
            fun select(scenario: String) {
                tree.selectionPath = TreePath(rows().single { it.toString() == scenario }.path)
            }
            fun open(scenario: String) {
                select(scenario)
                openScreenshot.actionPerformed(TestActionEvent.createTestEvent(openScreenshot))
            }

            open("Buy shoes")
            // The picture is read and checked off the UI thread: nothing is decided yet.
            assertEquals(installHint, note.text)
            PlatformTestUtil.waitWithEventsDispatching("no refusal", { note.text != installHint }, 30)
            assertEquals("A later run replaced the screenshot of \"Buy shoes\". Refresh to see its results.", note.text)
            assertEmpty(FileEditorManager.getInstance(project).openFiles)

            // Another row: the refusal was about Buy shoes, so it goes, and the status's own note comes back.
            select("Log in")
            assertEquals(installHint, note.text)
            open("Log in")
            val editors = FileEditorManager.getInstance(project)
            PlatformTestUtil.waitWithEventsDispatching("the screenshot never opened", { editors.openFiles.isNotEmpty() }, 30)
            val shown = editors.openFiles.single()
            copies += File(shown.path).parentFile
            // The checked copy, named after its scenario, in the IDE's own folder.
            assertEquals("log-in-failure.jpg", shown.name)
            assertTrue(shown.path, shown.path.startsWith(evidenceCopies().path))
            assertEquals("log in", String(shown.contentsToByteArray()))
            assertEquals(installHint, note.text)
            editors.closeFile(shown)
        } finally {
            ApplicationManager.getApplication().runWriteAction {
                types.removeAssociatedExtension(PlainTextFileType.INSTANCE, "jpg")
                if (imageType != UnknownFileType.INSTANCE) types.associateExtension(imageType, "jpg")
            }
            made.forEach { it.toFile().deleteRecursively() }
            copies.forEach { it.deleteRecursively() }
        }
    }

    /**
     * The Proposals tab against a stand-in `saffron` whose status a run
     * rewrites: a tick survives a refresh, but not a new proposal filed
     * under the same name, which Accept Selected would decide unseen.
     */
    fun `test a ticked proposal comes back unticked once a later run replaced it`() {
        // The stand-in below is a shell script.
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val made = listOf(base.resolve("node_modules"), base.resolve(".saffron"))
        try {
            val status = base.resolve(".saffron/status.json")
            Files.createDirectories(status.parent)
            fun listed(revision: String) = Files.writeString(
                status,
                """{"packageInstalled":true,"proposals":[{"file":".saffron/proposals/login-saffron/sign-in.json",""" +
                    """"feature":"features/login.saffron","scenario":"Sign in","revision":"$revision"}]}""",
            )
            listed("a".repeat(64))
            val bin = base.resolve("node_modules/.bin/saffron")
            Files.createDirectories(bin.parent)
            Files.writeString(bin, "#!/bin/sh\ncat '$status'\n")
            bin.toFile().setExecutable(true)

            val tab = ProposalsTab(project, testRootDisposable)
            @Suppress("UNCHECKED_CAST")
            val list = UIUtil.findComponentOfType(tab, CheckBoxList::class.java) as CheckBoxList<StatusProposal>
            fun row() = if (list.itemsCount == 1) list.getItemAt(0) else null
            PlatformTestUtil.waitWithEventsDispatching("the status never loaded", { row()?.revision == "a".repeat(64) }, 60)
            val ticked = row()!!
            list.setItemSelected(ticked, true)

            // The same proposal, listed again: still ticked.
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("the status never reloaded", { row().let { it != null && it !== ticked } }, 60)
            assertTrue(list.isItemSelected(row()!!))

            // A run files a new proposal under the same name.
            listed("b".repeat(64))
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("the replacement never loaded", { row()?.revision == "b".repeat(64) }, 60)
            assertFalse(list.isItemSelected(row()!!))
        } finally {
            made.forEach { it.toFile().deleteRecursively() }
        }
    }

    /**
     * The CI Runs tab against a stand-in `saffron`: the runs `saffron runs`
     * prints, the pending count the status gives, an import whose outcome
     * lands under its run, and the Proposals tab naming the run a proposal
     * came from.
     */
    fun `test CI Runs lists saffron runs and imports one with saffron import --run`() {
        // The stand-in below is a shell script.
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val made = listOf(base.resolve("node_modules"), base.resolve(".saffron"))
        try {
            val dir = base.resolve(".saffron")
            Files.createDirectories(dir)
            val runs = dir.resolve("runs.json")
            Files.writeString(
                runs,
                """{"provider":"azure","branch":"feature/login","runs":[""" +
                    """{"id":"41","name":"e2e","number":"20261001.41","title":"<html><img src=https://example.com/x.png>","status":"completed","conclusion":"failure","branch":"feature/login","commit":"abc1234","url":"https://dev.azure.com/acme/shop/_build/results?buildId=41","pending":0},""" +
                    """{"id":"40","name":"e2e","number":"20261001.40","status":"in_progress","pending":0}]}""",
            )
            val imported = dir.resolve("import.json")
            Files.writeString(
                imported,
                """{"warnings":["this checkout is 1 commit behind"],"proposals":[""" +
                    """{"file":".saffron/proposals/login-saffron/sign-in.json","feature":"features/login.saffron","scenario":"Sign in","outcome":"imported"},""" +
                    """{"file":".saffron/proposals/cart-saffron/add.json","feature":"features/cart.saffron","scenario":"Add to cart","outcome":"refused","reason":"does not fit this checkout"}]}""",
            )
            val status = dir.resolve("status.json")
            fun proposal(name: String) =
                """{"file":".saffron/proposals/login-saffron/$name.json","feature":"features/login.saffron",""" +
                    """"scenario":"Sign in","mode":"heal","verified":true,"revision":"${"a".repeat(64)}",""" +
                    """"importedFrom":{"run":"azure:41","url":"https://dev.azure.com/acme/shop/_build/results?buildId=41","branch":"feature/login","commit":"abc1234def"}}"""
            fun proposals(vararg names: String) =
                Files.writeString(status, """{"packageInstalled":true,"proposals":[${names.joinToString(",") { proposal(it) }}]}""")
            proposals("sign-in")
            val log = dir.resolve("calls.log")
            val bin = base.resolve("node_modules/.bin/saffron")
            Files.createDirectories(bin.parent)
            Files.writeString(bin, "#!/bin/sh\necho \"\$*\" >> '$log'\ncase \"\$1\" in\n  runs) cat '$runs' ;;\n  import) cat '$imported'; exit 1 ;;\n  *) cat '$status' ;;\nesac\n")
            bin.toFile().setExecutable(true)

            // Shown while it lists (a hidden tab lists nothing), hidden once a run is selected: a shown tab would load
            // that run's results too, and this test is about the list and the import.
            var shownTree: Tree? = null
            val tab = CiRunsTab(project, testRootDisposable, visible = { shownTree?.selectionPath == null })
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            shownTree = tree
            fun runRows() = (0 until tree.model.getChildCount(tree.model.root)).map { tree.model.getChild(tree.model.root, it) as DefaultMutableTreeNode }
            fun detail(node: DefaultMutableTreeNode) = (node.userObject as RunNode).detail
            PlatformTestUtil.waitWithEventsDispatching("the runs never loaded", { runRows().size == 2 }, 60)
            assertEquals(listOf("e2e #20261001.41", "e2e #20261001.40"), runRows().map { it.toString() })
            // The status's notes count the run's proposal pending here.
            PlatformTestUtil.waitWithEventsDispatching("the status never counted", { detail(runRows()[0]).contains("1 proposal pending here") }, 60)
            assertTrue(detail(runRows()[0]), detail(runRows()[0]).startsWith("failure"))
            assertTrue(detail(runRows()[1]), detail(runRows()[1]).startsWith("in progress"))
            // The CI's title is text in the tooltip, never markup.
            val tip = (runRows()[0].userObject as RunNode).tooltip!!
            assertTrue(tip, tip.startsWith("<html>&lt;html&gt;&lt;img src=https://example.com/x.png&gt;<br>"))
            assertFalse(tip, tip.contains("<img"))

            tree.selectionPath = TreePath(runRows()[0].path)
            val toolbar = UIUtil.findComponentOfType(tab.toolbar as JComponent, ActionToolbarImpl::class.java)!!
            val importRun = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == "Import Run" }
            importRun.actionPerformed(TestActionEvent.createTestEvent(importRun))
            PlatformTestUtil.waitWithEventsDispatching("the import never finished", { runRows()[0].childCount == 3 }, 60)
            assertTrue(Files.readString(log).lines().contains("import --run 41 --json"))
            val outcomes = (0 until 3).map { runRows()[0].getChildAt(it) as DefaultMutableTreeNode }
            assertEquals(listOf("this checkout is 1 commit behind", "login.saffron › Sign in", "cart.saffron › Add to cart"), outcomes.map { it.toString() })
            assertEquals("not imported: does not fit this checkout", detail(outcomes[2]))
            val note = UIUtil.findComponentsOfType(tab, JBLabel::class.java).single()
            val summary = "1 proposal from e2e #20261001.41 ready for review in Proposals, 1 not imported, 1 warning."
            PlatformTestUtil.waitWithEventsDispatching("no summary", { note.text == summary }, 30)
            // A status reload keeps the rows, the selected run and the summary.
            proposals("sign-in", "sign-up")
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("the rows went with the reload", { runRows()[0].childCount == 3 && detail(runRows()[0]).contains("2 proposals pending here") }, 60)
            assertEquals(TreePath(runRows()[0].path), tree.selectionPath)
            assertEquals(summary, note.text)
            proposals("sign-in")

            // The same run again: nothing new.
            Files.writeString(imported, """{"proposals":[{"file":".saffron/proposals/login-saffron/sign-in.json","feature":"features/login.saffron","scenario":"Sign in","outcome":"unchanged"}]}""")
            importRun.actionPerformed(TestActionEvent.createTestEvent(importRun))
            PlatformTestUtil.waitWithEventsDispatching("no re-import summary", { note.text == "Nothing changed: this was already imported." }, 60)
            // A run with no proposals, imported again: the same words, never "0 proposals ready for review".
            Files.writeString(imported, """{"proposals":[],"evidence":{"written":0,"unchanged":2},"report":"unchanged"}""")
            note.text = ""
            importRun.actionPerformed(TestActionEvent.createTestEvent(importRun))
            PlatformTestUtil.waitWithEventsDispatching("no empty re-import summary", { note.text == "Nothing changed: this was already imported." }, 60)
            // A run that filed no proposal, its report imported: never "0 proposals ready for review".
            Files.writeString(imported, """{"proposals":[],"evidence":{"written":2,"unchanged":0},"report":"written"}""")
            importRun.actionPerformed(TestActionEvent.createTestEvent(importRun))
            PlatformTestUtil.waitWithEventsDispatching("no report-only summary", { note.text == "No new proposals from e2e #20261001.41; its report is now the last run." }, 60)
            // Screenshots written, the report not: it is not the last run.
            Files.writeString(imported, """{"proposals":[],"evidence":{"written":2,"unchanged":0},"report":"unchanged"}""")
            importRun.actionPerformed(TestActionEvent.createTestEvent(importRun))
            PlatformTestUtil.waitWithEventsDispatching("no evidence-only summary", { note.text == "No new proposals from e2e #20261001.41." }, 60)
            // A refusal: the reason, under the run and in the note.
            Files.writeString(imported, """{"error":"the bundle is from another repository"}""")
            importRun.actionPerformed(TestActionEvent.createTestEvent(importRun))
            PlatformTestUtil.waitWithEventsDispatching("no refusal", { note.text == "e2e #20261001.41 was not imported: the bundle is from another repository" }, 60)
            assertEquals(listOf("the bundle is from another repository"), (0 until runRows()[0].childCount).map { runRows()[0].getChildAt(it).toString() })

            // Proposals names the run each imported proposal came from, and that Accept All leaves it for review.
            val proposals = ProposalsTab(project, testRootDisposable)
            @Suppress("UNCHECKED_CAST")
            val list = UIUtil.findComponentOfType(proposals, CheckBoxList::class.java) as CheckBoxList<StatusProposal>
            PlatformTestUtil.waitWithEventsDispatching("the proposals never loaded", { list.itemsCount == 1 }, 60)
            assertTrue(list.model.getElementAt(0).text, list.model.getElementAt(0).text.endsWith("heal · verified · from run 41 · held from Accept All"))
            val from = list.getItemAt(0)!!.importedFrom!!
            assertEquals("imported from run azure:41 (https://dev.azure.com/acme/shop/_build/results?buildId=41) · on feature/login @ abc1234", from.description)
        } finally {
            made.forEach { it.toFile().deleteRecursively() }
        }
    }

    /** A stand-in `saffron` in [dir]: `runs` runs [runs] (shell), anything else prints a bare status. */
    private fun standIn(dir: Path, runs: String) {
        val bin = dir.resolve("node_modules/.bin/saffron")
        Files.createDirectories(bin.parent)
        Files.writeString(bin, "#!/bin/sh\ncase \"\$1\" in\n  runs) $runs ;;\n  *) echo '{\"packageInstalled\":true}' ;;\nesac\n")
        bin.toFile().setExecutable(true)
    }

    private fun runRows(tab: CiRunsTab): List<DefaultMutableTreeNode> {
        val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
        return (0 until tree.model.getChildCount(tree.model.root)).map { tree.model.getChild(tree.model.root, it) as DefaultMutableTreeNode }
    }

    private fun press(tab: com.intellij.openapi.ui.SimpleToolWindowPanel, name: String) {
        val toolbar = UIUtil.findComponentOfType(tab.toolbar as JComponent, ActionToolbarImpl::class.java)!!
        val action = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == name }
        action.actionPerformed(TestActionEvent.createTestEvent(action))
    }

    fun `test CI Runs says why there are no runs, signed out, a runner error or a runner without saffron runs`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standIn(base, """echo '{"provider":"github","problem":{"kind":"signed-out","message":"Run gh auth login"}}'; exit 1""")
            val tab = CiRunsTab(project, testRootDisposable, visible = { true })
            fun row() = runRows(tab).singleOrNull()?.userObject as? RunNode
            PlatformTestUtil.waitWithEventsDispatching("no problem row", { row()?.label == "Not signed in" }, 60)
            assertEquals("Run gh auth login", row()!!.detail)

            // Any other failure is the runner's {error}: its reason, never "No CI runs".
            standIn(base, """echo '{"error":"gh is not installed"}'; exit 2""")
            press(tab, "Refresh")
            PlatformTestUtil.waitWithEventsDispatching("no error row", { row()?.detail == "gh is not installed" }, 60)
            assertEquals("CI runs unavailable", row()!!.label)

            standIn(base, "echo \"error: unknown command 'runs'\" >&2; exit 1")
            press(tab, "Refresh")
            val update = " Update it: npm i -D saffron-ai@latest."
            PlatformTestUtil.waitWithEventsDispatching("no update hint", { row()?.detail == "CI runs need saffron-ai 0.9.3 or later.$update" }, 60)
            assertEquals("CI runs unavailable", row()!!.label)

            // With the status's version, the hint names it.
            standInCases(base, "  runs) echo \"error: unknown command 'runs'\" >&2; exit 1 ;;\n  status) echo '{\"version\":\"0.9.2\",\"packageInstalled\":true}' ;;")
            val service = SaffronStatusService.getInstance(project)
            service.refresh()
            PlatformTestUtil.waitWithEventsDispatching("the status never reloaded", { service.latest.status?.version == "0.9.2" }, 60)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            press(tab, "Refresh")
            PlatformTestUtil.waitWithEventsDispatching("no version in the hint", { row()?.detail == "CI runs need saffron-ai 0.9.3 or later; this project has 0.9.2.$update" }, 60)
        } finally {
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    fun `test CI Runs lists the runs once the project is trusted`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standIn(base, """echo '{"provider":"github","runs":[{"id":"7","name":"e2e","number":"7","status":"completed","conclusion":"success"}]}'""")
            var trust = false
            val tab = CiRunsTab(project, testRootDisposable, visible = { true }) { trust }
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            assertEquals(SaffronStatusService.UNTRUSTED, tree.emptyText.text)
            press(tab, "Import Run")
            assertEquals(SaffronStatusService.UNTRUSTED, UIUtil.findComponentsOfType(tab, JBLabel::class.java).single().text)
            // Trusting the project reloads the status, and with it the runs.
            trust = true
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("the runs never loaded", { runRows(tab).map { it.toString() } == listOf("e2e #7") }, 60)
            // The untrusted note went with the trust.
            assertEquals("", UIUtil.findComponentsOfType(tab, JBLabel::class.java).single().text)
        } finally {
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    private val viewed = """{"run":{"provider":"github","id":"7","attempt":1},""" +
        """"bundle":{"folder":".saffron/ci/github-7/attempt-1","cached":false,"artifacts":[{"name":"saffron-bundle","sizeBytes":123}]},""" +
        """"totals":{"green":10,"yellow":1,"red":1,"aiCalls":14,"costUsd":0.42},""" +
        """"scenarios":[{"feature":"features/cart.saffron","scenario":"Add","status":"yellow","verified":false,"narrative":"the button moved"},""" +
        """{"feature":"features/login.saffron","scenario":"Sign in","displayName":"<b>Sign in</b>","status":"red","failingStep":"When I click \"Log in\"",""" +
        """"error":"Timeout 30000ms\n    at x","trace":".saffron/ci/github-7/attempt-1/artifacts/t/trace.zip"},""" +
        """{"feature":"features/home.saffron","scenario":"Home","status":"green"}],""" +
        """"proposals":[{"feature":"features/cart.saffron","scenario":"Add","verified":true,"importable":true},""" +
        """{"feature":"features/login.saffron","scenario":"Sign in","verified":true,"importable":false,"reason":"the scenario changed since the run"}],""" +
        """"warnings":["this checkout is at def5678, the run tested abc1234"]}"""

    private fun node(n: DefaultMutableTreeNode) = n.userObject as RunNode

    fun `test a runner with no results page is told the release that brings it, and an unpriced CI run shows no cost`() {
        assertEquals("The results page arrives with saffron-ai 1.0.0; this project has 0.9.9.", ai.saffron.jetbrains.ui.panelNeedsRunner("0.9.9"))
        assertEquals("The results page arrives with saffron-ai 1.0.0.", ai.saffron.jetbrains.ui.panelNeedsRunner(null))
        fun totals(json: String) = (viewRows(Gson().fromJson("""{"bundle":{},"totals":$json}""", RunView::class.java), null)[0].userObject as RunNode).detail
        fun totalsLabel(view: String) = (viewRows(Gson().fromJson(view, RunView::class.java), null)[0].userObject as RunNode).label
        assertEquals("Run interrupted (3 not run): 0 failed · 0 pending review · 2 passed", totalsLabel("""{"bundle":{},"interrupted":true,"notRun":3,"totals":{"green":2}}"""))
        assertEquals("0 failed · 0 pending review · 2 passed", totalsLabel("""{"bundle":{},"totals":{"green":2}}"""))
        assertEquals("3 AI calls", totals("""{"aiCalls":3,"costUsd":0}"""))
        assertEquals("3 AI calls · $0.25", totals("""{"aiCalls":3,"costUsd":0.25}"""))
    }

    fun `test a runs answer keeps its structured problem and a bare error fails`() {
        val signedOut = listedRuns(Gson().fromJson(
            """{"provider":"github","branch":"main","runs":[],"problem":{"kind":"signed-out","message":"gh is not signed in"},"error":"gh is not signed in"}""",
            CiRuns::class.java,
        ), null)
        assertEquals("signed-out", signedOut.problem?.kind)
        assertEquals("github", signedOut.provider)
        assertEquals("main", signedOut.branch)
        val failed = listedRuns(Gson().fromJson("""{"error":"boom"}""", CiRuns::class.java), null)
        assertEquals("failed", failed.problem?.kind)
        assertEquals("boom", failed.problem?.message)
        assertEquals("no answer", listedRuns(null, "no answer").problem?.message)
    }

    fun `test a viewed CI run's results become rows`() {
        val rows = viewRows(Gson().fromJson(viewed, RunView::class.java), null)
        assertEquals(
            listOf("this checkout is at def5678, the run tested abc1234", "1 failed · 1 pending review · 10 passed", "<b>Sign in</b>", "Add", "2 proposals: 1 importable"),
            rows.map { it.toString() },
        )
        assertEquals("14 AI calls · $0.42", node(rows[1]).detail)
        // Red first: the failing step and the first line of the error only; the trace goes with the row.
        assertEquals("When I click \"Log in\" · Timeout 30000ms", node(rows[2]).detail)
        assertNotNull(node(rows[2]).scenario!!.trace)
        assertFalse(node(rows[2]).tooltip!!, node(rows[2]).tooltip!!.contains("<b>"))
        // Yellow is pending review, not "healed"; unverified says so, a red row with no verified field says nothing.
        assertEquals("pending review · unverified", node(rows[3]).detail)
        assertFalse(node(rows[2]).detail.contains("verified"))
        assertTrue(node(rows[3]).tooltip!!.contains("the button moved"))
        assertNull(node(rows[3]).scenario!!.trace)
        val proposals = (0 until rows[4].childCount).map { rows[4].getChildAt(it) as DefaultMutableTreeNode }
        assertEquals(listOf("cart.saffron › Add", "login.saffron › Sign in"), proposals.map { it.toString() })
        assertEquals(listOf("importable", "not importable: the scenario changed since the run"), proposals.map { node(it).detail })
    }

    fun `test a verified CI scenario says so`() {
        val view = Gson().fromJson(viewed.replace(""""verified":false""", """"verified":true"""), RunView::class.java)
        assertEquals("pending review · verified", node(viewRows(view, null)[3]).detail)
    }

    fun `test a last run red the run blocked reads as not run with the runner's reason`() {
        fun attention(json: String) = Gson().fromJson(json, StatusAttention::class.java)
        val blocked = attention("""{"feature":"features/a.saffron","scenario":"A","status":"red","blocked":"recorder"}""")
        assertTrue(ai.saffron.jetbrains.ui.attentionNotRun(blocked))
        assertEquals("not run · needs recording · features/a.saffron", ai.saffron.jetbrains.ui.attentionDetail(blocked))
        // A reason this plugin does not know yet still reads as not run; an older runner sends no field.
        assertEquals("not run · I pay", ai.saffron.jetbrains.ui.attentionDetail(attention("""{"feature":"f","scenario":"B","status":"red","blocked":"later","failedStep":"I pay"}""")))
        val older = attention("""{"feature":"f","scenario":"C","status":"red","failedStep":"I pay"}""")
        assertFalse(ai.saffron.jetbrains.ui.attentionNotRun(older))
        assertEquals("I pay", ai.saffron.jetbrains.ui.attentionDetail(older))
    }

    fun `test a browser matrix row says its browser and its replay opens that browser alone`() {
        val webkit = StatusAttention(feature = "features/a.saffron", scenario = "A", browser = "webkit")
        assertEquals("A · webkit", ai.saffron.jetbrains.ui.attentionLabel(webkit, matrix = true))
        // A run the Stop button cut short never reads as everything passed.
        val stopped = ProjectStatus(lastRun = StatusLastRun(attention = emptyList(), interrupted = true, notRun = 4))
        assertEquals("Run interrupted: 4 scenario(s) did not run, and count as neither passed nor failed", ai.saffron.jetbrains.ui.lastRunEmptyText(stopped))
        assertEquals("Everything passed: 0 green in the last run", ai.saffron.jetbrains.ui.lastRunEmptyText(ProjectStatus(lastRun = StatusLastRun(attention = emptyList()))))
        // A failed teardown after an all-green run (the runner exits 2) never reads as everything passed.
        // With accessibility.failTests "never" a written check that did not hold fails no test, and is no plain pass.
        fun checked(json: String) = Gson().fromJson("""{"totals":{"green":3},"attention":[],"accessibility":$json}""", StatusLastRun::class.java)
        val unmet = checked("""{"new":1,"known":0,"person":1,"notMet":2,"scanned":12}""")
        assertEquals("Every scenario passed, 2 accessibility checks not met: 3 green", ai.saffron.jetbrains.ui.lastRunEmptyText(ProjectStatus(lastRun = unmet)))
        assertEquals("1 new issue · 1 needs a person's review · 2 written checks did not hold", unmet.accessibility!!.text())
        assertEquals("0 new issues · 4 known", checked("""{"new":0,"known":4,"person":0,"notMet":0,"scanned":12}""").accessibility!!.text())
        assertEquals("0 new issues · 2 written checks did not run", checked("""{"new":0,"known":0,"person":0,"notMet":0,"notRun":2,"scanned":3}""").accessibility!!.text())
        // Ran without the scan beside others that had it: saffron a11y --check is no pass over them.
        assertEquals("0 new issues · 1 scenario ran without the scan or with other settings", checked("""{"new":0,"known":0,"person":0,"notMet":0,"scanned":3,"unchecked":1}""").accessibility!!.text())
        assertEquals("0 new issues · 3 page states or parts not checked", checked("""{"new":0,"known":0,"person":0,"notMet":0,"scanned":3,"notChecked":3}""").accessibility!!.text())
        // A run of one scenario, beside an earlier run's check that did not hold: not this run's.
        fun beside(own: Int) = Gson().fromJson("""{"counts":"1 passed","combined":{"earlierRows":2,"counts":"3 passed","checksNotMet":$own},"attention":[],"accessibility":{"notMet":2,"scanned":3}}""", StatusLastRun::class.java)
        assertEquals("Everything passed: 1 passed in this run, 2 more in the report from earlier runs", ai.saffron.jetbrains.ui.lastRunEmptyText(ProjectStatus(lastRun = beside(0))))
        assertEquals("Every scenario passed, 1 accessibility check not met: 1 passed in this run, 2 more in the report from earlier runs", ai.saffron.jetbrains.ui.lastRunEmptyText(ProjectStatus(lastRun = beside(1))))
        assertEquals("no page could be checked", checked("""{"new":0,"known":0,"person":0,"notMet":0,"scanned":0}""").accessibility!!.text())
        assertEquals("Teardown failed: the scenarios passed; check for processes or containers left running", ai.saffron.jetbrains.ui.lastRunEmptyText(ProjectStatus(lastRun = StatusLastRun(attention = emptyList())), teardownFailed = true))
        assertEquals("Update saffron-ai to 0.7.2 or later, which lists failure screenshots", ai.saffron.jetbrains.ui.lastRunEmptyText(ProjectStatus(lastRun = StatusLastRun(attention = null))))
        assertEquals("A", ai.saffron.jetbrains.ui.attentionLabel(webkit, matrix = false))
        assertEquals("features/a.saffron:A@webkit", ai.saffron.jetbrains.ui.attentionTraceSelector(webkit))
        assertEquals("features/a.saffron:A", ai.saffron.jetbrains.ui.attentionTraceSelector(StatusAttention(feature = "features/a.saffron", scenario = "A")))
        val ci = Gson().fromJson("""{"feature":"features/a.saffron","scenario":"A","displayName":"A","browser":"firefox"}""", ai.saffron.jetbrains.ui.CiScenario::class.java)
        assertEquals("features/a.saffron:A@firefox", ai.saffron.jetbrains.ui.ciTraceSelector(ci))
        val matrix = Gson().fromJson(
            """{"bundle":{"folder":"f"},"browsers":["chromium","firefox"],"scenarios":[{"feature":"features/a.saffron","scenario":"A","status":"red","browser":"chromium"},{"feature":"features/a.saffron","scenario":"A","status":"red","browser":"firefox"}]}""",
            RunView::class.java,
        )
        val labels = viewRows(matrix, null).map { node(it).label }
        assertTrue(labels.toString(), labels.containsAll(listOf("A · chromium", "A · firefox")))
        // A red the app did not cause is not run, as the runner's results page counts it.
        val blocked = Gson().fromJson(
            """{"bundle":{"folder":"f"},"totals":{"green":0,"yellow":0,"red":2},"scenarios":[{"feature":"features/a.saffron","scenario":"A","status":"red","blocked":"environment"},{"feature":"features/b.saffron","scenario":"B","status":"red"}]}""",
            RunView::class.java,
        )
        assertTrue(viewRows(blocked, null).map { node(it).label }.contains("1 failed (1 more not run) · 0 pending review · 0 passed"))
        // Its row is greyed as not run with the runner's reason, never the failed icon.
        val a = viewRows(blocked, null).map { node(it) }.first { it.label == "A" }
        assertEquals("not run · environment missing", a.detail)
        assertEquals(AllIcons.RunConfigurations.TestIgnored, a.icon)
        assertEquals(AllIcons.RunConfigurations.TestFailed, viewRows(blocked, null).map { node(it) }.first { it.label == "B" }.icon)
    }

    fun `test a row opens the screenshot the runner picks, failure then before-heal, and nothing else`() {
        fun ev(vararg kinds: String) = kinds.map { ai.saffron.jetbrains.ui.StatusEvidence(kind = it, file = "$it.png") }
        // A failed heal: the trace and the page before the heal come before the failure.
        assertEquals("failure", ai.saffron.jetbrains.ui.screenshotOf(ev("trace", "before-heal", "failure"))?.kind)
        assertEquals("before-heal", ai.saffron.jetbrains.ui.screenshotOf(ev("trace", "other", "before-heal"))?.kind)
        assertNull(ai.saffron.jetbrains.ui.screenshotOf(ev("trace", "other")))
        assertNull(ai.saffron.jetbrains.ui.screenshotOf(ev("trace")))
    }

    fun `test an API scenario's request transcript is no screenshot, and opens a replay`() {
        val requests = listOf(ai.saffron.jetbrains.ui.StatusEvidence(kind = "requests", file = ".saffron/artifacts/customers/subscribe/requests.json"))
        assertNull(ai.saffron.jetbrains.ui.screenshotOf(requests))
        assertTrue(ai.saffron.jetbrains.ui.hasReplay(requests))
        assertFalse(ai.saffron.jetbrains.ui.hasReplay(emptyList()))
    }

    fun `test a row without a replay or a video says where to turn it on, in the place the project's saffron-ai reads`() {
        fun row(browser: String?) = StatusAttention(scenario = "Buy", browser = browser)
        // saffron-ai 1.8.4 and older know no "results" block. The top of the file works in every version, so also in an unknown one.
        for ((version, block) in mapOf("" to false, "1.7.1" to false, "1.8.4" to false, "1.8.5" to true, "1.9.0" to true, "2.0.0" to true)) {
            fun place(what: String) = (if (block) "\"results\": { \"$what\": \"retain-on-failure\" }" else "\"$what\": \"retain-on-failure\"") + " in saffron.config.json"
            for (browser in listOf("ios", "android")) assertEquals(
                "No execution trace for \"Buy\". On a device Open Replay needs saffron-ai 1.6.2 or later, with ${place("trace")}; then run again.",
                ai.saffron.jetbrains.ui.noReplayNote(row(browser), version),
            )
            for (browser in listOf("chromium", null)) assertEquals(
                "No execution trace for \"Buy\". Open Replay needs saffron-ai 0.9.0 or later, with ${place("trace")}; then run again.",
                ai.saffron.jetbrains.ui.noReplayNote(row(browser), version),
            )
            assertEquals("No video of \"Buy\". Set ${place("video")}, then run again.", ai.saffron.jetbrains.ui.noVideoNote(row(null), version))
        }
    }

    fun `test a device row says its platform and its device's screen, from saffron-ai 1_6_3's platform or an older runner's browser`() {
        fun attention(json: String) = Gson().fromJson(json, StatusAttention::class.java)
        val ios = attention("""{"feature":"features/shop.saffron","scenario":"Buy","platform":"ios","browser":"ios"}""")
        // Without a browser matrix, and once only with one.
        assertEquals("Buy · iOS", ai.saffron.jetbrains.ui.attentionLabel(ios, matrix = false))
        assertEquals("Buy · iOS", ai.saffron.jetbrains.ui.attentionLabel(ios, matrix = true))
        // saffron-ai 1.6.0 to 1.6.2 named the platform in browser alone.
        assertEquals("Buy · Android", ai.saffron.jetbrains.ui.attentionLabel(attention("""{"scenario":"Buy","browser":"android"}"""), matrix = false))
        // A browser row is as before; its replay selector and noReplayNote still read browser.
        assertEquals("Buy", ai.saffron.jetbrains.ui.attentionLabel(attention("""{"scenario":"Buy","browser":"chromium"}"""), matrix = false))
        assertEquals("features/shop.saffron:Buy@ios", ai.saffron.jetbrains.ui.attentionTraceSelector(ios))
        assertTrue(attentionTooltip(ios, true)!!.contains("Double-click to open the screen of the iOS device at that moment."))
        // The tooltip is HTML: the apostrophe comes escaped.
        assertTrue(attentionTooltip(ios, false)!!.contains("No picture of the iOS device&#39;s screen for this one; double-click opens the scenario."))
        assertTrue(attentionTooltip(attention("""{"scenario":"Buy"}"""), true)!!.contains("Double-click to open the screenshot."))
    }

    fun `test a row's video opens as a streamed copy only while it is the video that run kept`() {
        val base = Files.createTempDirectory("saffron-video").toFile()
        val root = Files.createTempDirectory("saffron-copies").toFile()
        val rel = ".saffron/artifacts/shop-saffron/buy-shoes/ios/video.mp4"
        val file = File(base, rel).apply { parentFile.mkdirs(); writeText("frames of run 1") }
        fun video(sha: String?, path: String = rel) = ai.saffron.jetbrains.ui.StatusEvidence(kind = "video", file = path, sha256 = sha)
        fun show(v: ai.saffron.jetbrains.ui.StatusEvidence) = ai.saffron.jetbrains.ui.videoToShow(base.path, v, "Buy shoes", root)
        try {
            assertEquals(rel, ai.saffron.jetbrains.ui.videoOf(listOf(ai.saffron.jetbrains.ui.StatusEvidence(kind = "failure"), video(null)))?.file)
            // A device writes one video per hold of the device, in order, and failed in the last; a page's first is its main page.
            val holds = listOf(video(null), video(null, rel.replace("video.mp4", "video-2.mp4")))
            assertEquals(rel.replace("video.mp4", "video-2.mp4"), ai.saffron.jetbrains.ui.videoOf(holds, device = true)?.file)
            assertEquals(rel, ai.saffron.jetbrains.ui.videoOf(holds)?.file)
            val shown = show(video(sha256("frames of run 1")))
            // The checked copy, named by its scenario and platform, never the original a later run may overwrite.
            assertEquals("buy-shoes-ios-video.mp4", shown.file?.name)
            assertEquals("frames of run 1", shown.file?.readText())
            // Opened again, the copy a player may still have open is reused, never rewritten.
            val copy = shown.file!!
            copy.setLastModified(System.currentTimeMillis() - 60 * 60 * 1000L)
            val stamp = copy.lastModified()
            assertEquals(copy, show(video(sha256("frames of run 1"))).file)
            assertEquals(stamp, copy.lastModified())
            file.writeText("frames of run 2")
            assertEquals("A later run replaced the video of \"Buy shoes\". Refresh to see its results.", show(video(sha256("frames of run 1"))).problem)
            // The failed check keeps the good copy made before it.
            assertEquals("frames of run 1", copy.readText())
            // With no copy yet, a failed check leaves nothing behind: the bytes went to a temporary file, never the copy's name.
            copy.delete()
            assertEquals("A later run replaced the video of \"Buy shoes\". Refresh to see its results.", show(video(sha256("frames of run 1"))).problem)
            assertEquals(emptyList<String>(), copy.parentFile.list()!!.toList())
            // A page's video has no digest: it opens as it is.
            assertEquals(file, show(video(null)).file)
            // Only a video goes to the system's player, and only from inside the project.
            assertEquals("Not opened: .saffron/run.sh is not a video.", show(video(null, ".saffron/run.sh")).problem)
            assertEquals("Not opened: ../video.mp4 is outside the project.", show(video(null, "../video.mp4")).problem)
            file.delete()
            assertEquals("The video of \"Buy shoes\" is gone. Videos are kept for the latest run only.", show(video(null)).problem)
        } finally {
            base.deleteRecursively()
            root.deleteRecursively()
        }
    }

    fun `test a digest that is not a SHA-256 opens nothing and makes no folder outside the copies`() {
        val base = Files.createTempDirectory("saffron-digest").toFile()
        // Five folders deep, so a digest of "../../../../../x" would make its folder in base, where it can be seen.
        val root = File(base, "a/b/c/d/e").apply { mkdirs() }
        val dir = ".saffron/artifacts/shop-saffron/buy-shoes/ios"
        val video = File(base, "$dir/video.mp4").apply { parentFile.mkdirs(); writeText("frames") }
        File(base, "$dir/failure.jpg").writeText("picture")
        File(base, "$dir/crash.txt").writeText("FATAL")
        fun ev(kind: String, name: String, sha: String) = ai.saffron.jetbrains.ui.StatusEvidence(kind = kind, file = "$dir/$name", sha256 = sha)
        try {
            for (sha in listOf("../../../../../x", sha256("frames").uppercase(), sha256("frames").take(63), sha256("frames") + "0")) {
                assertFalse(sha, ai.saffron.jetbrains.ui.isSha256(sha))
                for (copy in listOf<() -> Unit>({ checkedCopy("frames".toByteArray(), sha, video, root) }, { ai.saffron.jetbrains.ui.checkedStreamCopy(video, sha, root) })) {
                    assertThrows(java.io.IOException::class.java, "the run's digest of video.mp4 is not a SHA-256", com.intellij.util.ThrowableRunnable<Throwable> { copy() })
                }
                assertEquals("Not opened: the digest the run gave for $dir/video.mp4 is not a SHA-256.", ai.saffron.jetbrains.ui.videoToShow(base.path, ev("video", "video.mp4", sha), "Buy shoes", root).problem)
                assertEquals("Not opened: the digest the run gave for $dir/failure.jpg is not a SHA-256.", ai.saffron.jetbrains.ui.screenshotToShow(base.path, ev("failure", "failure.jpg", sha), "Buy shoes").problem)
                assertEquals("Not opened: the digest the run gave for $dir/crash.txt is not a SHA-256.", ai.saffron.jetbrains.ui.crashToShow(base.path, ev("crash", "crash.txt", sha), "Buy shoes").problem)
            }
            assertFalse(File(root, "../../../../../x").exists())
            assertEquals(emptyList<String>(), root.list()!!.toList())
            assertTrue(ai.saffron.jetbrains.ui.isSha256(sha256("frames")))
        } finally {
            base.deleteRecursively()
        }
    }

    fun `test a row's crash report opens read-only, holding the text that run kept`() {
        val base = Files.createTempDirectory("saffron-crash").toFile()
        val rel = ".saffron/artifacts/shop-saffron/buy-shoes/android/crash.txt"
        val file = File(base, rel).apply { parentFile.mkdirs(); writeText("FATAL EXCEPTION: main") }
        val crash = ai.saffron.jetbrains.ui.StatusEvidence(kind = "crash", file = rel, sha256 = sha256("FATAL EXCEPTION: main"))
        try {
            assertEquals(crash, ai.saffron.jetbrains.ui.crashOf(listOf(ai.saffron.jetbrains.ui.StatusEvidence(kind = "video"), crash)))
            val shown = ai.saffron.jetbrains.ui.crashToShow(base.path, crash, "Buy shoes").file!!
            assertEquals("buy-shoes-android-crash.txt", shown.name)
            assertFalse(shown.isWritable)
            assertEquals("FATAL EXCEPTION: main", String(shown.contentsToByteArray()))
            // The tab keeps one file per report and digest: opened again, the editor tab already open comes forward.
            val opened = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, com.intellij.openapi.vfs.VirtualFile>()
            val once = ai.saffron.jetbrains.ui.crashToShow(base.path, crash, "Buy shoes", opened).file
            assertSame(once, ai.saffron.jetbrains.ui.crashToShow(base.path, crash, "Buy shoes", opened).file)
            // Opened twice, the same: nothing on disk to rewrite.
            assertEquals("FATAL EXCEPTION: main", String(ai.saffron.jetbrains.ui.crashToShow(base.path, crash, "Buy shoes").file!!.contentsToByteArray()))
            file.writeText("a later crash")
            assertEquals("A later run replaced the crash report of \"Buy shoes\". Refresh to see its results.", ai.saffron.jetbrains.ui.crashToShow(base.path, crash, "Buy shoes").problem)
            file.delete()
            assertEquals("The crash report of \"Buy shoes\" is gone. Crash reports are kept for the latest run only.", ai.saffron.jetbrains.ui.crashToShow(base.path, crash, "Buy shoes").problem)
        } finally {
            base.deleteRecursively()
        }
    }

    fun `test an iOS and an Android proposal of one scenario are told apart`() {
        fun title(file: String) = ai.saffron.jetbrains.ui.proposalTitle(StatusProposal(file = file, feature = "features/shop.saffron", scenario = "Buy"))
        assertEquals("shop.saffron › Buy · ios", title(".saffron/proposals/shop-saffron/buy.ios.json"))
        assertEquals("shop.saffron › Buy · android", title(".saffron/proposals/shop-saffron/buy.android.json"))
        assertEquals("shop.saffron › Buy", title(".saffron/proposals/shop-saffron/buy.json"))
    }

    fun `test Remove All refuses under a runner before 1_6_0 while @mobile recordings are listed`() {
        fun orphan(file: String) = ai.saffron.jetbrains.ui.StatusOrphan(file = file)
        val refusal = "update saffron-ai to 1.6.0 before pruning: it keeps these @mobile recordings"
        val device = listOf(orphan(".saffron/cache/a-saffron/old.json"), orphan(".saffron/proposals/a-saffron/buy.android.json"))
        assertEquals(refusal, ai.saffron.jetbrains.ui.olderRunnerPrunes("1.5.1", device))
        assertEquals(refusal, ai.saffron.jetbrains.ui.olderRunnerPrunes("", device))
        assertNull(ai.saffron.jetbrains.ui.olderRunnerPrunes("1.6.0", device))
        assertNull(ai.saffron.jetbrains.ui.olderRunnerPrunes("1.5.1", listOf(orphan(".saffron/cache/a-saffron/old.json"))))
        // A device's StepSet (step-sets/<set>.ios.json) is kept from 1.6.2 only.
        val set = listOf(orphan(".saffron/step-sets/log-in.ios.json"))
        assertEquals("update saffron-ai to 1.6.2 before pruning: it keeps a device's StepSet steps", ai.saffron.jetbrains.ui.olderRunnerPrunes("1.6.1", set))
        assertNull(ai.saffron.jetbrains.ui.olderRunnerPrunes("1.6.2", set))
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val log = base.resolve("prune.log")
        try {
            val ios = """{"file":".saffron/cache/shop-saffron/buy.ios.json","kind":"cache","feature":"features/shop.saffron","scenario":"Buy","reason":"scenario-gone"}"""
            standInCases(base, "  status) echo '{\"version\":\"1.5.1\",\"packageInstalled\":true,\"features\":[],\"orphans\":[$ios]}' ;;\n  prune) echo x >> '$log' ;;")
            val tab = OrphansTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            val root = tree.model.root as DefaultMutableTreeNode
            PlatformTestUtil.waitWithEventsDispatching("the orphan never listed", { root.childCount == 1 }, 60)
            val toolbar = UIUtil.findComponentOfType(tab.toolbar as JComponent, ActionToolbarImpl::class.java)!!
            val remove = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == "Remove All" }
            remove.actionPerformed(TestActionEvent.createTestEvent(remove))
            assertEquals(refusal, UIUtil.findComponentOfType(tab, JBLabel::class.java)!!.text)
            assertFalse(Files.exists(log))
        } finally {
            Files.deleteIfExists(base.resolve("node_modules/.bin/saffron"))
            Files.deleteIfExists(log)
        }
    }

    fun `test an unreadable features folder neither throws nor leaves the status Loading`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val features = base.resolve("features")
        // No saffron.config.json and no node_modules/saffron-ai: discovery lists the features folder, which threw.
        if (Files.exists(base.resolve("saffron.config.json")) || Files.exists(base.resolve("node_modules/saffron-ai"))) return
        try {
            Files.createDirectories(features)
            assertTrue(features.toFile().setReadable(false))
            assertFalse(SaffronProjectScan.isSaffronProject(base.toString()))
            assertEquals(emptyList<Path>(), ai.saffron.jetbrains.ui.SaffronRoots.discover(base))
            standInCases(base, """  status) echo '{"version":"1.6.0-unreadable","packageInstalled":true}' ;;""")
            val service = SaffronStatusService.getInstance(project)
            service.refresh()
            PlatformTestUtil.waitWithEventsDispatching("the status never loaded", { service.latest.status?.version == "1.6.0-unreadable" }, 60)
        } finally {
            features.toFile().setReadable(true)
            features.toFile().deleteRecursively()
            Files.deleteIfExists(base.resolve("node_modules/.bin/saffron"))
        }
    }

    fun `test a device proposal's StepSet is sent to the runner, which files it for its platform (saffron-ai 1_6_2)`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val log = base.resolve("accept.log")
        try {
            val ios = """{"file":".saffron/proposals/shop-saffron/buy.ios.json","feature":"features/shop.saffron","scenario":"Buy","stepSets":["Log in"]}"""
            standInCases(base, "  status) echo '{\"packageInstalled\":true,\"proposals\":[$ios]}' ;;\n  accept) echo x >> '$log' ;;")
            val tab = ProposalsTab(project, testRootDisposable)
            @Suppress("UNCHECKED_CAST")
            val list = UIUtil.findComponentOfType(tab, CheckBoxList::class.java) as CheckBoxList<StatusProposal>
            // This one: the status an earlier test left is listed first, and may hold one proposal too.
            PlatformTestUtil.waitWithEventsDispatching("the proposal never listed", { list.itemsCount == 1 && list.getItemAt(0)!!.stepSets == listOf("Log in") }, 60)
            list.setItemSelected(list.getItemAt(0), true)
            press(tab, "Accept a StepSet's Steps")
            PlatformTestUtil.waitWithEventsDispatching("the StepSet was never sent", { Files.exists(log) }, 60)
        } finally {
            Files.deleteIfExists(base.resolve("node_modules/.bin/saffron"))
            Files.deleteIfExists(log)
        }
    }

    fun `test CI proposals and import results name a device proposal's platform`() {
        val view = Gson().fromJson(
            """{"bundle":{},"proposals":[{"feature":"features/shop.saffron","scenario":"Buy","importable":true,"platform":"ios"},""" +
                """{"feature":"features/shop.saffron","scenario":"Buy","importable":true,"platform":"android"},{"feature":"features/shop.saffron","scenario":"Buy","importable":true}]}""",
            RunView::class.java,
        )
        val group = viewRows(view, null).last()
        assertEquals(listOf("shop.saffron › Buy · ios", "shop.saffron › Buy · android", "shop.saffron › Buy"), (0 until group.childCount).map { group.getChildAt(it).toString() })
        fun imported(file: String) = ai.saffron.jetbrains.ui.importedTitle(ai.saffron.jetbrains.ui.ImportedOutcome(file = file, feature = "features/shop.saffron", scenario = "Buy"))
        assertEquals("shop.saffron › Buy · ios", imported(".saffron/proposals/shop-saffron/buy.ios.json"))
        assertEquals("shop.saffron › Buy · android", imported(".saffron/proposals/shop-saffron/buy.android.json"))
        assertEquals("shop.saffron › Buy", imported(".saffron/proposals/shop-saffron/buy.json"))
    }

    fun `test Open Trace names the example row and passes --max-download only to report`() {
        val example = Gson().fromJson("""{"feature":"features/login.saffron","scenario":"Login","displayName":"Login (example 1)"}""", ai.saffron.jetbrains.ui.CiScenario::class.java)
        assertEquals("features/login.saffron:Login (example 1)", ai.saffron.jetbrains.ui.ciTraceSelector(example))
        val plain = Gson().fromJson("""{"feature":"features/login.saffron","scenario":"Login"}""", ai.saffron.jetbrains.ui.CiScenario::class.java)
        assertEquals("features/login.saffron:Login", ai.saffron.jetbrains.ui.ciTraceSelector(plain))
        // A feature path the runner left out (outside the project): the trace is still found by its name.
        val unnamed = Gson().fromJson("""{"feature":"","scenario":"Login","browser":"webkit"}""", ai.saffron.jetbrains.ui.CiScenario::class.java)
        assertEquals("Login@webkit", ai.saffron.jetbrains.ui.ciTraceSelector(unnamed))
        // saffron trace in saffron-ai 0.9.7 rejects --max-download.
        assertEquals(listOf("trace", "--run", "7", "--provider", "github"), ai.saffron.jetbrains.ui.ciRunArgs("trace", "7", "github", 100))
        assertEquals(listOf("report", "--run", "7", "--provider", "github", "--max-download", "100"), ai.saffron.jetbrains.ui.ciRunArgs("report", "7", "github", 100))
        assertEquals(listOf("report", "--run", "7"), ai.saffron.jetbrains.ui.ciRunArgs("report", "7", null, 0))
        // trace downloads a run no longer on disk, and takes the limit from saffron-ai 0.9.8.
        assertEquals(listOf("trace", "--run", "7", "--max-download", "100"), ai.saffron.jetbrains.ui.ciRunArgs("trace", "7", null, 100, "0.9.8"))
        assertEquals(listOf("trace", "--run", "7"), ai.saffron.jetbrains.ui.ciRunArgs("trace", "7", null, 100, "0.9.7"))
    }

    fun `test a viewed CI run without results, too large, refused or from an older runner says so in one row`() {
        val none = viewRows(Gson().fromJson("""{"run":{"id":"7"},"bundle":null,"reasonKind":"none","reason":"the run uploaded no bundle","warnings":[]}""", RunView::class.java), null)
        assertEquals(listOf("No results uploaded"), none.map { it.toString() })
        assertEquals("the run uploaded no bundle", node(none[0]).detail)
        val running = viewRows(Gson().fromJson("""{"bundle":null,"reasonKind":"running","reason":"the run is not finished"}""", RunView::class.java), null)
        assertEquals("No results yet", running.single().toString())

        val big = viewRows(Gson().fromJson("""{"error":"the results are 250.5 MB","kind":"too-large","sizeBytes":250500000}""", RunView::class.java), null, limitMb = 100)
        assertEquals("This run's results are 239 MB", big.single().toString())
        assertEquals("above the 100 MB download limit: double-click to download", node(big.single()).detail)
        assertEquals(250_500_000L, node(big.single()).tooLarge)
        assertEquals(1L, megabytes(1))
        assertEquals(1L, megabytes(1_000_001))
        assertEquals(1L, megabytes(1_048_576))
        assertEquals(2L, megabytes(1_048_577))

        val refused = viewRows(Gson().fromJson("""{"error":"the bundle is from another repository"}""", RunView::class.java), null)
        assertEquals("Results unavailable", refused.single().toString())
        assertEquals("the bundle is from another repository", node(refused.single()).detail)

        val old = viewRows(null, "error: unknown option '--run'", "0.9.6")
        assertEquals("Viewing results needs saffron-ai 0.9.7 or later", old.single().toString())
        assertEquals("this project has 0.9.6. Update it: npm i -D saffron-ai@latest.", node(old.single()).detail)
    }

    fun `test CI Runs loads a selected run's results only while shown, and asks before a large download`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val dir = Files.createTempDirectory("saffron-view")
        val log = dir.resolve("report.log")
        val results = dir.resolve("results.json")
        Files.writeString(results, viewed)
        System.setProperty("intellij.progress.task.ignoreHeadless", "true")
        PropertiesComponent.getInstance().setValue(CI_MAX_DOWNLOAD_KEY, 2, 100)
        TestDialogManager.setTestDialog(TestDialog.YES)
        try {
            val runs = """echo '{"provider":"github","runs":[{"id":"7","name":"e2e","number":"7","status":"completed","conclusion":"failure"}]}'"""
            standInCases(
                base,
                "  runs) $runs ;;\n  report) echo \"\$*\" >> '$log'; case \"\$*\" in *'--max-download 6 '*) cat '$results' ;;" +
                    " *) echo '{\"error\":\"too large\",\"kind\":\"too-large\",\"sizeBytes\":5000000}'; exit 2 ;; esac ;;",
            )
            // Listed while shown (a hidden tab lists nothing), then hidden.
            var shown = true
            val tab = CiRunsTab(project, testRootDisposable, visible = { shown })
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            PlatformTestUtil.waitWithEventsDispatching("never listed", { runRows(tab).map { it.toString() } == listOf("e2e #7") }, 60)
            shown = false
            // Hidden: selecting a run loads nothing.
            tree.selectionPath = TreePath(runRows(tab)[0].path)
            val until = System.currentTimeMillis() + 1_000
            PlatformTestUtil.waitWithEventsDispatching("", { System.currentTimeMillis() > until }, 10)
            assertFalse(Files.exists(log))

            shown = true
            tree.clearSelection()
            tree.selectionPath = TreePath(runRows(tab)[0].path)
            fun children() = (0 until runRows(tab)[0].childCount).map { runRows(tab)[0].getChildAt(it).toString() }
            PlatformTestUtil.waitWithEventsDispatching("the results never loaded", { children().contains("2 proposals: 1 importable") }, 60)
            // Above the 2 MB setting: asked, then loaded again with a limit above the 5 MB. Its page is a file the view wrote: no third call.
            assertEquals(
                listOf("report --run 7 --provider github --max-download 2 --json", "report --run 7 --provider github --max-download 6 --json"),
                Files.readAllLines(log),
            )
            // Cached: selecting it again runs nothing.
            tree.clearSelection()
            tree.selectionPath = TreePath(runRows(tab)[0].path)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals(2, Files.readAllLines(log).size)
        } finally {
            TestDialogManager.setTestDialog(TestDialog.DEFAULT)
            PropertiesComponent.getInstance().unsetValue(CI_MAX_DOWNLOAD_KEY)
            System.clearProperty("intellij.progress.task.ignoreHeadless")
            base.resolve("node_modules").toFile().deleteRecursively()
            dir.toFile().deleteRecursively()
        }
    }

    fun `test CI Runs drops a run's results that arrive after another project is chosen`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val a = base.resolve("a")
        val b = base.resolve("b")
        val service = SaffronStatusService.getInstance(project)
        System.setProperty("intellij.progress.task.ignoreHeadless", "true")
        try {
            for (dir in listOf(a, b)) {
                Files.createDirectories(dir)
                Files.writeString(dir.resolve("saffron.config.json"), "{}")
            }
            val started = a.resolve("report.started")
            fun runs(name: String) = """echo '{"provider":"github","runs":[{"id":"1","name":"$name","number":"1","status":"completed","conclusion":"failure"}]}'"""
            // Same run id in both: a's late answer must not land under b's run.
            standInCases(a, "  runs) ${runs("a")} ;;\n  report) touch '$started'; sleep 3; echo '{\"bundle\":null,\"reasonKind\":\"none\",\"reason\":\"from a\"}' ;;")
            standInCases(b, "  runs) ${runs("b")} ;;\n  report) sleep 30 ;;")
            service.choose(a)
            val tab = CiRunsTab(project, testRootDisposable, visible = { true })
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            PlatformTestUtil.waitWithEventsDispatching("a never listed", { runRows(tab).map { it.toString() } == listOf("a #1") }, 60)
            tree.selectionPath = TreePath(runRows(tab)[0].path)
            PlatformTestUtil.waitWithEventsDispatching("a's report never started", { Files.exists(started) }, 30)
            service.choose(b)
            PlatformTestUtil.waitWithEventsDispatching("b never listed", { runRows(tab).map { it.toString() } == listOf("b #1") }, 60)
            val until = System.currentTimeMillis() + 4_000
            PlatformTestUtil.waitWithEventsDispatching("", { System.currentTimeMillis() > until }, 10)
            assertEquals(0, runRows(tab)[0].childCount)
        } finally {
            System.clearProperty("intellij.progress.task.ignoreHeadless")
            PropertiesComponent.getInstance(project).unsetValue("ai.saffron.jetbrains.root")
            a.toFile().deleteRecursively()
            b.toFile().deleteRecursively()
            service.discoverRoots()
        }
    }

    fun `test CI Runs shows only the chosen project's runs and imports`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val a = base.resolve("a")
        val b = base.resolve("b")
        val service = SaffronStatusService.getInstance(project)
        try {
            for (dir in listOf(a, b)) {
                Files.createDirectories(dir)
                Files.writeString(dir.resolve("saffron.config.json"), "{}")
            }
            fun runs(name: String) = """echo '{"provider":"github","runs":[{"id":"1","name":"$name","number":"1","status":"completed","conclusion":"failure"}]}'"""
            standIn(a, runs("a") + """;; import) echo '{"proposals":[]}'""")
            // b answers slowly: a later choice of a must not be overwritten by it.
            standIn(b, "sleep 3; " + runs("b"))
            service.choose(a)
            // Shown while it lists (a hidden tab lists nothing), hidden once a run is selected: a shown tab would load
            // that run's results too, and this test is about the list and the import.
            var shownTree: Tree? = null
            val tab = CiRunsTab(project, testRootDisposable, visible = { shownTree?.selectionPath == null })
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            shownTree = tree
            fun names() = runRows(tab).map { it.toString() }
            PlatformTestUtil.waitWithEventsDispatching("a never listed", { names() == listOf("a #1") }, 60)
            tree.selectionPath = TreePath(runRows(tab)[0].path)
            press(tab, "Import Run")
            PlatformTestUtil.waitWithEventsDispatching("a never imported", { runRows(tab).firstOrNull()?.childCount == 1 }, 60)

            // a's rows go the moment b is chosen, not when b's status arrives: a selected a row
            // cannot be imported into b meanwhile.
            tree.selectionPath = TreePath(runRows(tab)[0].path)
            service.choose(b)
            assertEquals(emptyList<String>(), names())
            press(tab, "Import Run")
            service.choose(a)
            PlatformTestUtil.waitWithEventsDispatching("a never listed again", { names() == listOf("a #1") }, 60)
            // The import was a's earlier visit: gone with the switch.
            assertEquals(0, runRows(tab)[0].childCount)
            // b's late answer is dropped.
            val until = System.currentTimeMillis() + 4_000
            PlatformTestUtil.waitWithEventsDispatching("", { System.currentTimeMillis() > until }, 10)
            assertEquals(listOf("a #1"), names())
        } finally {
            PropertiesComponent.getInstance(project).unsetValue("ai.saffron.jetbrains.root")
            a.toFile().deleteRecursively()
            b.toFile().deleteRecursively()
            service.discoverRoots()
        }
    }

    fun `test CI Runs lists again when another branch is checked out`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val c = base.resolve("c")
        val service = SaffronStatusService.getInstance(project)
        try {
            Files.createDirectories(c)
            Files.writeString(c.resolve("saffron.config.json"), "{}")
            ProcessBuilder("git", "init", "-q", "-b", "main").directory(c.toFile()).start().waitFor()
            val log = c.resolve("runs.log")
            standIn(c, """echo x >> '$log'; echo '{"provider":"github","runs":[]}'""")
            service.choose(c)
            CiRunsTab(project, testRootDisposable, visible = { true })
            PlatformTestUtil.waitWithEventsDispatching("never listed", { Files.exists(log) && Files.readAllLines(log).size == 1 }, 60)
            // The tab finds and watches HEAD off the EDT.
            val head = c.resolve(".git/HEAD")
            val until = System.currentTimeMillis() + 2_000
            PlatformTestUtil.waitWithEventsDispatching("", { System.currentTimeMillis() > until }, 10)
            Files.writeString(head, "ref: refs/heads/feature/login\n")
            VfsUtil.markDirtyAndRefresh(false, false, false, head.toFile())
            PlatformTestUtil.waitWithEventsDispatching("the new branch's runs were never listed", { Files.readAllLines(log).size == 2 }, 60)
        } finally {
            PropertiesComponent.getInstance(project).unsetValue("ai.saffron.jetbrains.root")
            c.toFile().deleteRecursively()
            service.discoverRoots()
        }
    }

    fun `test Orphans reports unknown ownership until features parse and blocks removal`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(base, """  status) echo '{"packageInstalled":true,"features":[{"path":"features/broken.saffron","error":"Missing StepSet"}],"orphans":[]}' ;;""")
            val tab = OrphansTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            PlatformTestUtil.waitWithEventsDispatching("no unknown ownership message", { tree.emptyText.text == "Unknown until features/broken.saffron parses" }, 60)
            val toolbar = UIUtil.findComponentOfType(tab.toolbar as JComponent, ActionToolbarImpl::class.java)!!
            val remove = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == "Remove All" }
            remove.actionPerformed(TestActionEvent.createTestEvent(remove))
            val note = UIUtil.findComponentOfType(tab, com.intellij.ui.components.JBLabel::class.java)!!
            assertEquals("Unknown until features/broken.saffron parses", note.text)
            standInCases(base, """  status) echo '{"packageInstalled":true,"features":[],"orphans":[]}' ;;""")
            val refresh = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == "Refresh" }
            refresh.actionPerformed(TestActionEvent.createTestEvent(refresh))
            PlatformTestUtil.waitWithEventsDispatching("still unknown after parsing succeeds", { tree.emptyText.text == "Every recording belongs to a scenario" }, 60)
            // A broken feature outside the features folder: no feature errors, but the scan stopped.
            standInCases(base, """  status) echo '{"packageInstalled":true,"features":[],"orphans":[],"orphanScan":{"complete":false,"errors":["e2e/wip.saffron: Missing StepSet"]}}' ;;""")
            refresh.actionPerformed(TestActionEvent.createTestEvent(refresh))
            PlatformTestUtil.waitWithEventsDispatching("an incomplete scan looked healthy", { tree.emptyText.text == "Orphaned recordings not checked: e2e/wip.saffron: Missing StepSet" }, 60)
            remove.actionPerformed(TestActionEvent.createTestEvent(remove))
            assertEquals("Orphaned recordings not checked: e2e/wip.saffron: Missing StepSet", note.text)
            // An older runner lists no orphans at all: Remove All never says there is nothing to prune.
            standInCases(base, """  status) echo '{"packageInstalled":true,"features":[]}' ;;""")
            refresh.actionPerformed(TestActionEvent.createTestEvent(refresh))
            val older = "Update saffron-ai to 0.7.0 or later, which lists orphaned recordings"
            PlatformTestUtil.waitWithEventsDispatching("an older runner looked healthy", { tree.emptyText.text == older }, 60)
            remove.actionPerformed(TestActionEvent.createTestEvent(remove))
            assertEquals(older, note.text)
        } finally { Files.deleteIfExists(base.resolve("node_modules/.bin/saffron")) }
    }

    fun `test Orphans lists other files' orphans and ownership unknown while a file fails to parse`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            val orphan = """{"file":".saffron/cache/gone-saffron/old.json","kind":"cache","feature":"features/gone.saffron","scenario":"Old","reason":"feature-gone"}"""
            val unowned = """{"file":".saffron/cache/broken-saffron/b.json","kind":"cache","feature":"features/broken.saffron","scenario":"B","reason":"scenario-gone"}"""
            standInCases(
                base,
                """  status) echo '{"packageInstalled":true,"features":[{"path":"features/broken.saffron","error":"Missing StepSet"}],"orphans":[$orphan],"orphanScan":{"complete":false,"errors":["features/broken.saffron: Missing StepSet"],"ownershipUnknown":[$unowned]}}' ;;""",
            )
            val tab = OrphansTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            val root = tree.model.root as javax.swing.tree.DefaultMutableTreeNode
            fun labels() = root.children().toList().map { it.toString() }
            val warning = "Orphaned recordings not checked: features/broken.saffron: Missing StepSet"
            PlatformTestUtil.waitWithEventsDispatching(
                "the other files' orphans were hidden",
                { labels() == listOf(warning, "Caches", "Ownership unknown until it parses") },
                60,
            )
            assertEquals("Old", root.getChildAt(1).getChildAt(0).toString())
            assertEquals("B", root.getChildAt(2).getChildAt(0).toString())
            // prune deletes nothing until the file parses: Remove All refuses as well.
            val toolbar = UIUtil.findComponentOfType(tab.toolbar as JComponent, ActionToolbarImpl::class.java)!!
            val remove = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == "Remove All" }
            remove.actionPerformed(TestActionEvent.createTestEvent(remove))
            assertEquals(warning, UIUtil.findComponentOfType(tab, com.intellij.ui.components.JBLabel::class.java)!!.text)
        } finally { Files.deleteIfExists(base.resolve("node_modules/.bin/saffron")) }
    }

    fun `test a proposal Accept All skips is marked as held, as the runner decides`() {
        fun held(json: String) = Gson().fromJson(json, StatusProposal::class.java).heldFromAcceptAll
        assertFalse(held("""{"verified":true,"adaptations":["healed step 2"]}"""))
        assertTrue(held("""{"verified":false}"""))
        assertTrue(held("""{}"""))
        assertTrue(held("""{"verified":true,"importedFrom":{"label":"github:1"}}"""))
        // One that fails a row, with no note saying so.
        assertTrue(held("""{"verified":true,"failedRows":["2"]}"""))
        // The runner's `held` also counts the notes accept --all works out again against the committed
        // recording; it never clears an unverified, imported or row-failing one.
        assertTrue(held("""{"verified":true,"held":true}"""))
        assertFalse(held("""{"verified":true,"held":false}"""))
        assertTrue(held("""{"verified":false,"held":false}"""))
        assertTrue(held("""{"verified":true,"held":false,"failedRows":["2"]}"""))
        val notes = listOf(
            "behavior change:", "volatile locator:", "check weakened:", "insensitive check:", "mock differs:", "requirement not kept:", "unstable recording:", "page not finished:", "row not proved:",
            "write not finished:", "check changed the page:", "date not following the clock:", "data not followed:",
            "database check repaired after a schema change:", "database write added by the heal:", "old answer:",
        )
        assertEquals(notes, ai.saffron.jetbrains.ui.HELD_NOTES)
        for (note in notes) {
            assertTrue(note, held("""{"verified":true,"adaptations":["$note x"]}"""))
        }
    }

    /** Accept All past the notes ticked runs `accept --all --include-flagged` with the runner's own category names. */
    fun `test accept all past named notes uses the runner's categories, never a database check repaired`() {
        val categories = ai.saffron.jetbrains.ui.FLAGGABLE_NOTES.map { ai.saffron.jetbrains.ui.flaggedCategory(it) }
        assertFalse(categories.any { it.startsWith("database-check") })
        assertTrue(categories.contains("database-write-added"))
        assertNull(ai.saffron.jetbrains.ui.includeFlaggedArgs(emptyList()))
        val extra = ai.saffron.jetbrains.ui.includeFlaggedArgs(listOf("insensitive check:", "behavior change:"))!!
        val c = ai.saffron.jetbrains.run.SaffronRunner.prepare(project, "Saffron: accept all") { it.command = "accept"; it.extraArgs = extra }.configuration as ai.saffron.jetbrains.run.SaffronRunConfiguration
        assertEquals(listOf("accept", "--all", "--include-flagged", "insensitive-check,behavior-change"), ai.saffron.jetbrains.run.SaffronCommand.arguments(c))
    }

    /** The Proposals tab builds `saffron diff` (disk reads, the login-shell environment, the process start) off the UI thread. */
    fun `test a proposal's diff command is built off the UI thread`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(
                base,
                """  status) echo '{"packageInstalled":true,"proposals":[{"file":".saffron/proposals/a-saffron/b.json","feature":"features/a.saffron","scenario":"B","verified":true}]}' ;;""" +
                    "\n  diff) echo 'the diff' ;;",
            )
            val tab = ProposalsTab(project, testRootDisposable)
            val onEdt = mutableListOf<Boolean>()
            val built = tab.diffCommand
            tab.diffCommand = { b, f -> synchronized(onEdt) { onEdt += com.intellij.openapi.application.ApplicationManager.getApplication().isDispatchThread }; built(b, f) }
            @Suppress("UNCHECKED_CAST")
            val list = UIUtil.findComponentOfType(tab, CheckBoxList::class.java) as CheckBoxList<StatusProposal>
            val details = UIUtil.findComponentOfType(tab, javax.swing.JTextArea::class.java)!!
            PlatformTestUtil.waitWithEventsDispatching("the status never loaded", { list.itemsCount == 1 }, 60)
            list.selectedIndex = 0
            PlatformTestUtil.waitWithEventsDispatching("the diff never loaded", { details.text.contains("the diff") }, 60)
            assertEquals(listOf(false), synchronized(onEdt) { onEdt.toList() })
        } finally { base.resolve("node_modules").toFile().deleteRecursively() }
    }

    /** Eject "This File" passes the file as one path, quoted like every other: a space used to split it in two. */
    fun `test a folder named dot-dot-data is inside the project, a parent path is not`() {
        assertTrue(ai.saffron.jetbrains.ui.inProject("..data/x.saffron"))
        assertTrue(ai.saffron.jetbrains.ui.inProject("features/x.saffron"))
        assertFalse(ai.saffron.jetbrains.ui.inProject("../x.saffron"))
        assertFalse(ai.saffron.jetbrains.ui.inProject(".."))
    }

    /** A file outside the nested Saffron projects is not ejected in the IDE project. */
    fun `test Eject runs in the open file's own Saffron project, never a folder that is none`() {
        val base = java.nio.file.Files.createTempDirectory("saffron-eject")
        try {
            val app = java.nio.file.Files.createDirectories(base.resolve("app"))
            java.nio.file.Files.writeString(app.resolve("saffron.config.json"), "{}")
            java.nio.file.Files.createDirectories(app.resolve("features"))
            java.nio.file.Files.createDirectories(base.resolve("other"))
            val shown = app
            assertEquals(app, ai.saffron.jetbrains.ui.ejectRoot(app.resolve("features/x.saffron"), base, shown, listOf(app)))
            // Another tool's feature file: the IDE project is no Saffron project, so the shown one is used.
            assertEquals(shown, ai.saffron.jetbrains.ui.ejectRoot(base.resolve("other/x.feature"), base, shown, listOf(app)))
            // A project the tool window discovered without a config file of its own.
            assertEquals(base, ai.saffron.jetbrains.ui.ejectRoot(base.resolve("x.saffron"), base, shown, listOf(base)))
        } finally {
            base.toFile().deleteRecursively()
        }
    }

    fun `test Eject This File keeps a path with a space whole`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val feature = base.resolve("features/order checkout.saffron")
        TestDialogManager.setTestDialog(TestDialog.YES)
        try {
            standInCases(base, "")
            Files.createDirectories(feature.parent)
            Files.writeString(feature, "Feature: Order\n")
            val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(feature)!!
            FileEditorManager.getInstance(project).openFile(file, true)
            val tab = ProposalsTab(project, testRootDisposable)
            val toolbar = UIUtil.findComponentOfType(tab.toolbar as JComponent, ActionToolbarImpl::class.java)!!
            val eject = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == "Eject Recordings" }
            eject.actionPerformed(TestActionEvent.createTestEvent(eject))
            fun ejects() = com.intellij.execution.RunManager.getInstance(project).allConfigurationsList.filterIsInstance<ai.saffron.jetbrains.run.SaffronRunConfiguration>().filter { it.command == "eject" }
            // The file's Saffron project is found off the UI thread: nothing is asked or run before that.
            assertEquals(0, ejects().size)
            PlatformTestUtil.waitWithEventsDispatching("eject never ran", { ejects().size == 1 }, 30)
            val c = ejects().single()
            assertEquals(listOf("features/order checkout.saffron"), com.intellij.util.execution.ParametersListUtil.parse(c.paths))
        } finally {
            TestDialogManager.setTestDialog(TestDialog.DEFAULT)
            FileEditorManager.getInstance(project).openFiles.forEach { FileEditorManager.getInstance(project).closeFile(it) }
            listOf("node_modules", "features").forEach { base.resolve(it).toFile().deleteRecursively() }
        }
    }

    fun `test a command stopped at its time limit, or failing silently, says so`() {
        val timedOut = com.intellij.execution.process.ProcessOutput().apply { setTimeout() }
        assertEquals("saffron diff was stopped after 60 seconds. Run it in a terminal to see where it waits.", ai.saffron.jetbrains.ui.commandProblem(timedOut, "diff", 60))
        val silent = com.intellij.execution.process.ProcessOutput().apply { exitCode = 3 }
        assertEquals("saffron status exited with 3", ai.saffron.jetbrains.ui.commandProblem(silent, "status", 60))
        val said = com.intellij.execution.process.ProcessOutput("", "Error: boom\nNode.js v22.3.0", 1, false, false)
        assertEquals("Error: boom", ai.saffron.jetbrains.ui.commandProblem(said, "dashboard", 60))
    }

    // The runner missing, too old, or printing something else: no raw error.
    fun `test a status the runner could not give says why in one sentence, with the next step`() {
        fun said(stdout: String, stderr: String = "", exit: Int = 0) =
            ai.saffron.jetbrains.ui.statusOf(com.intellij.execution.process.ProcessOutput(stdout, stderr, exit, false, false), 60_000).error
        assertEquals("This saffron-ai is too old for the plugin: update it with npm i -D saffron-ai@latest.", said("", "error: unknown option '--json'\n", 1))
        assertEquals("saffron status printed nothing: run npx saffron status in a terminal to see why.", said(""))
        assertEquals("saffron status printed something other than its JSON, starting \"Debugger attached.\": run npx saffron status in a terminal to see it.", said("Debugger attached.\n{}"))
        assertEquals("Error: boom", said("", "Error: boom\nNode.js v22.3.0", 1))
        // An installed runner started with no node on the PATH (an IDE opened from the Dock, Node under nvm), and cmd.exe without it.
        assertEquals(ai.saffron.jetbrains.ui.NODE_MISSING, said("", "env: node: No such file or directory\n", 127))
        assertEquals(ai.saffron.jetbrains.ui.NODE_MISSING, said("", "'node' is not recognized as an internal or external command,\r\noperable program or batch file.", 1))
        // A status that answered is read, whatever its stderr says.
        assertEquals("1.6.0", ai.saffron.jetbrains.ui.statusOf(com.intellij.execution.process.ProcessOutput("{\"version\":\"1.6.0\"}", "warning: unknown option in a plugin\n", 0, false, false), 60_000).status!!.version)
        assertEquals("1.6.0", ai.saffron.jetbrains.ui.statusOf(com.intellij.execution.process.ProcessOutput("{\"version\":\"1.6.0\"}", "", 0, false, false), 60_000).status!!.version)
        // No program to start: nothing is spawned, and it names Node.
        val dir = Files.createTempDirectory("saffron-no-node")
        try {
            assertEquals(ai.saffron.jetbrains.ui.NODE_MISSING, SaffronStatusService.runStatus(dir.toString(), dir.resolve("no-such-saffron")).error)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // A first status through npx has 300 s, as in VS Code: npx downloads saffron-ai first.
    fun `test a status through npx may take five minutes, an installed runner one`() {
        assertEquals(300_000, SaffronStatusService.statusTimeoutMs(null))
        assertEquals(60_000, SaffronStatusService.statusTimeoutMs(Path.of("node_modules/.bin/saffron")))
        if (SystemInfo.isWindows) return
        val dir = Files.createTempDirectory("saffron-timeout")
        try {
            standInCases(dir, "")
            var given = 0
            val loaded = SaffronStatusService.runStatus(dir.toString(), dir.resolve("node_modules/.bin/saffron")) { handler, ms -> given = ms; handler.runProcess(ms, true) }
            assertEquals(60_000, given)
            assertTrue(loaded.status!!.packageInstalled)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** A stand-in `saffron` in [dir] from a whole shell `case` body. */
    private fun standInCases(dir: Path, cases: String) {
        val bin = dir.resolve("node_modules/.bin/saffron")
        Files.createDirectories(bin.parent)
        Files.writeString(bin, "#!/bin/sh\ncase \"\$1\" in\n$cases\n  *) echo '{\"packageInstalled\":true}' ;;\nesac\n")
        bin.toFile().setExecutable(true)
    }

    fun `test CI Runs imports a run once even across a project switch`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val a = base.resolve("a")
        val b = base.resolve("b")
        val service = SaffronStatusService.getInstance(project)
        // The import runs as a background task, here too.
        System.setProperty("intellij.progress.task.ignoreHeadless", "true")
        try {
            for (dir in listOf(a, b)) {
                Files.createDirectories(dir)
                Files.writeString(dir.resolve("saffron.config.json"), "{}")
            }
            val log = a.resolve("imports.log")
            val runs = """echo '{"provider":"github","runs":[{"id":"1","name":"a","number":"1","status":"completed","conclusion":"failure"}]}'"""
            standInCases(a, "  runs) $runs ;;\n  import) echo x >> '$log'; sleep 3; echo '{\"proposals\":[]}' ;;")
            standIn(b, """echo '{"provider":"github","runs":[]}'""")
            service.choose(a)
            // Shown while it lists (a hidden tab lists nothing), hidden once a run is selected: a shown tab would load
            // that run's results too, and this test is about the list and the import.
            var shownTree: Tree? = null
            val tab = CiRunsTab(project, testRootDisposable, visible = { shownTree?.selectionPath == null })
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            shownTree = tree
            fun names() = runRows(tab).map { it.toString() }
            PlatformTestUtil.waitWithEventsDispatching("a never listed", { names() == listOf("a #1") }, 60)
            tree.selectionPath = TreePath(runRows(tab)[0].path)
            press(tab, "Import Run")
            PlatformTestUtil.waitWithEventsDispatching("the import never started", { Files.exists(log) }, 30)

            service.choose(b)
            PlatformTestUtil.waitWithEventsDispatching("b never shown", { names().isEmpty() }, 60)
            service.choose(a)
            PlatformTestUtil.waitWithEventsDispatching("a never listed again", { names() == listOf("a #1") }, 60)
            // Still in flight: a second Import Run starts nothing.
            tree.selectionPath = TreePath(runRows(tab)[0].path)
            press(tab, "Import Run")
            PlatformTestUtil.waitWithEventsDispatching("the import never finished", { runRows(tab).firstOrNull()?.childCount == 1 }, 60)
            assertEquals(1, Files.readAllLines(log).size)
        } finally {
            System.clearProperty("intellij.progress.task.ignoreHeadless")
            PropertiesComponent.getInstance(project).unsetValue("ai.saffron.jetbrains.root")
            a.toFile().deleteRecursively()
            b.toFile().deleteRecursively()
            service.discoverRoots()
        }
    }

    fun `test CI Runs Refresh twice runs at most one more list, and the later answer wins`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val log = base.resolve("runs.log")
        try {
            // Each list names itself by how many came before it.
            standIn(base, """echo x >> '$log'; n=${'$'}(wc -l < '$log' | tr -d ' '); sleep 2; echo '{"provider":"github","runs":[{"id":"1","name":"r'${'$'}n'","number":"1","status":"completed"}]}'""")
            val tab = CiRunsTab(project, testRootDisposable, visible = { true })
            PlatformTestUtil.waitWithEventsDispatching("the first list never started", { Files.exists(log) }, 30)
            press(tab, "Refresh")
            press(tab, "Refresh")
            PlatformTestUtil.waitWithEventsDispatching("the follow-up never listed", { runRows(tab).map { it.toString() } == listOf("r2 #1") }, 60)
            val until = System.currentTimeMillis() + 3_000
            PlatformTestUtil.waitWithEventsDispatching("", { System.currentTimeMillis() > until }, 10)
            assertEquals(2, Files.readAllLines(log).size)
            assertEquals(listOf("r2 #1"), runRows(tab).map { it.toString() })
        } finally {
            base.resolve("node_modules").toFile().deleteRecursively()
            Files.deleteIfExists(log)
        }
    }

    fun `test CI Runs stops its CLI process when the project closes`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val pid = base.resolve("runs.pid")
        val closed = Disposer.newDisposable()
        Disposer.register(testRootDisposable, closed)
        try {
            standIn(base, "echo ${'$'}${'$'} > '$pid'; exec sleep 60")
            CiRunsTab(project, closed, visible = { true })
            PlatformTestUtil.waitWithEventsDispatching("saffron runs never started", { Files.exists(pid) && Files.readString(pid).isNotBlank() }, 30)
            val process = ProcessHandle.of(Files.readString(pid).trim().toLong()).get()
            Disposer.dispose(closed)
            PlatformTestUtil.waitWithEventsDispatching("saffron runs outlived the project", { !process.isAlive }, 10)
        } finally {
            base.resolve("node_modules").toFile().deleteRecursively()
            Files.deleteIfExists(pid)
        }
    }

    fun `test CI text in a tooltip is escaped, and runner errors and ages read plainly`() {
        assertEquals("<html>&lt;html&gt;&lt;img src=x&gt;<br>a b</html>", tooltipHtml("<html><img src=x>", null, "a\u0007b"))
        assertNull(tooltipHtml(null))
        // Last Run: an imported report's feature is CI text too.
        val tip = attentionTooltip(StatusAttention(feature = "<html><img src=x>", scenario = "Buy", error = "boom"), false)!!
        assertEquals("<html>&lt;html&gt;&lt;img src=x&gt; › Buy<br>boom<br>No screenshot for this one; double-click opens the scenario.</html>", tip)

        // npm and Node warnings are not the error; a line that names one is.
        assertEquals(
            "npm error could not determine executable to run",
            runnerError("npm warn exec The following package was not found and will be installed: saffron-ai\nnpm error could not determine executable to run\nnpm error A complete log of this run can be found in: /tmp/x.log"),
        )
        assertEquals("error: unknown option '--json'", runnerError("(node:4242) Warning: something old\nWarning: another\nerror: unknown option '--json'"))

        val crash = "/app/node_modules/saffron-ai/dist/cli.js:12\n    throw e;\n    ^\n\nError: Cannot find module 'x'\n    at Module._load (node:internal)\n\nNode.js v22.3.0"
        assertEquals("Error: Cannot find module 'x'", runnerError(crash))
        assertEquals("saffron: not a git repository", runnerError("saffron: not a git repository\nNode.js v22.3.0"))
        assertEquals("something broke", runnerError("    at x (y.js:1)\nsomething broke\nNode.js v22.3.0"))

        val now = Instant.parse("2026-10-01T12:00:00Z")
        assertEquals("5 min ago", ago("2026-10-01T11:55:00Z", now))
        assertEquals("3 h ago", ago("2026-10-01T09:00:00Z", now))
        assertEquals("3 days ago", ago("2026-09-28T12:00:00Z", now))
        assertNull(ago("2026-10-01T12:05:00Z", now))
        assertNull(ago("yesterday", now))
        assertNull(ago(null, now))
    }

    fun `test Open Replay names its run only to a runner that knows the option`() {
        assertTrue(ai.saffron.jetbrains.ui.runnerAtLeast("0.9.1", 0, 9, 1))
        assertTrue(ai.saffron.jetbrains.ui.runnerAtLeast("0.10.0-beta.1", 0, 9, 1))
        assertTrue(ai.saffron.jetbrains.ui.runnerAtLeast("1.0.0", 0, 9, 1))
        assertFalse(ai.saffron.jetbrains.ui.runnerAtLeast("0.9.0", 0, 9, 1))
        assertFalse(ai.saffron.jetbrains.ui.runnerAtLeast("", 0, 9, 1))
    }

    fun `test the Dashboard defines its opener before the page's own script`() {
        val page = "<html><head><style></style></head><body><script>use()</script></body></html>"
        val html = ai.saffron.jetbrains.ui.withOpener(page, "open(f, s)")
        assertTrue(html.indexOf("window.saffronOpen") in 0 until html.indexOf("</head>"))
        // The same policy as the CI results page: only the page's own scripts, each with the nonce, run.
        val nonce = Regex("'nonce-([0-9a-f]+)'").find(html)!!.groupValues[1]
        assertTrue(html.indexOf("Content-Security-Policy") < html.indexOf("window.saffronOpen"))
        assertEquals(2, html.split("<script nonce=\"$nonce\">").size - 1)
        assertEquals(html.split("<script").size - 1, html.split("<script nonce=\"$nonce\">").size - 1)
        val bare = ai.saffron.jetbrains.ui.withOpener(page, "")
        assertTrue(bare.contains("Content-Security-Policy") && !bare.contains("window.saffronOpen"))
    }

    fun `test the Dashboard loads the same runner output once, though each page gets a fresh nonce`() {
        val loads = mutableListOf<String>()
        val loader = ai.saffron.jetbrains.ui.PageLoader { loads += it }
        val stdout = "<html><head></head><body><script>use()</script></body></html>"
        val first = ai.saffron.jetbrains.ui.withOpener(stdout, "open(f, s)")
        val second = ai.saffron.jetbrains.ui.withOpener(stdout, "open(f, s)")
        assertFalse(first == second)
        loader.show("dashboard:$stdout", first)
        loader.show("dashboard:$stdout", second)
        assertEquals(listOf(first), loads)
        // New output, or a message between, loads again.
        loader.show("message:x", "x")
        loader.show("dashboard:$stdout", second)
        assertEquals(listOf(first, "x", second), loads)
    }

    fun `test both Accept All tooltips name every case the runner holds, the database ones too`() {
        for (tip in listOf(ai.saffron.jetbrains.ui.PROPOSALS_ACCEPT_ALL_TIP, ai.saffron.jetbrains.ui.FILES_ACCEPT_ALL_TIP)) {
            assertTrue(tip, tip.contains(ai.saffron.jetbrains.ui.ACCEPT_ALL_SKIPS))
            assertTrue(tip, tip.contains("a database check whose query was healed after a schema change"))
            // saffron-ai 1.4.1 holds a recording, first or made again, whose step now writes to the database, under the heal's note.
            assertTrue(tip, tip.contains("a database write that a heal or a new recording added"))
        }
    }

    fun `test a diff load cancelled before it starts never starts its process`() {
        val load = ai.saffron.jetbrains.ui.DiffLoad()
        load.cancel()
        var built = false
        assertNull(load.start { built = true; error("must not start") })
        assertFalse(built)
    }

    fun `test the install notice says the language server runs through npx until then`() {
        val hint = ai.saffron.jetbrains.INSTALL_HINT
        assertTrue(hint, hint.contains("npx") && hint.contains("trusted project"))
        assertFalse(hint, hint.contains("starts once the package is present"))
    }

    fun `test a run row says what it left to view, from saffron runs --json`() {
        val listed = Gson().fromJson(
            """{"provider":"github","runs":[{"id":"1","results":{"kind":"full","sizeBytes":3145728,"label":"results, 3 MB"}},{"id":"2","results":{"kind":"summary","sizeBytes":10,"label":"summary only, under 1 MB"}},{"id":"3","results":{"kind":"expired","label":"results expired"}},{"id":"4","results":{"kind":"running","label":"still running"}},{"id":"5"}]}""",
            ai.saffron.jetbrains.ui.CiRuns::class.java,
        )
        assertEquals(
            listOf("results, 3 MB", "summary only, under 1 MB", "results expired", null, null),
            listed.runs.map { ai.saffron.jetbrains.ui.resultsWords(it.results) },
        )
    }

    fun `test the results page defines saffronAct before its own script, and its payload reads back whole`() {
        val page = "<html><head><title>Run 9</title></head><body><script>use()</script></body></html>"
        val html = ai.saffron.jetbrains.ui.withActions(page, "act(a, f, s, b)")
        assertTrue(html.indexOf("window.saffronAct") in 0 until html.indexOf("</head>"))
        assertTrue(html.indexOf("Content-Security-Policy") in 0 until html.indexOf("window.saffronAct"))
        // The policy comes first in the head, and holds with no actions wired too.
        assertTrue(html.indexOf("Content-Security-Policy") < html.indexOf("<title>"))
        val bare = ai.saffron.jetbrains.ui.withActions(page, "")
        assertTrue(bare.contains("Content-Security-Policy") && !bare.contains("window.saffronAct"))
        // The page is a downloaded bundle's text: only the plugin's script carries the policy's nonce, and it does
        // what the page's own did. A script a bundle carried in runs no more than the page's own.
        val nonce = Regex("'nonce-([0-9a-f]+)'").find(html)!!.groupValues[1]
        assertEquals(1, html.split("<script nonce=\"$nonce\">").size - 1)
        assertTrue(html.contains("<script>use()</script>"))
        assertTrue(html.substringBefore("</head>").contains("closest(\"[data-act]\")"))
        val hostile = ai.saffron.jetbrains.ui.withActions("<html><head></head><body><div>name <script>window.saffronAct('import')</script></div></body></html>", "act(a, f, s, b)")
        assertTrue(hostile.contains("<script>window.saffronAct('import')</script>"))
        // A page this checkout's runner wrote (the dashboard) keeps its scripts.
        assertFalse(ai.saffron.jetbrains.ui.withPolicy(page, "open()").contains("<script>use()"))
        assertEquals(listOf("trace", "features/a.saffron", "Sign in\nwith a newline", "firefox"), ai.saffron.jetbrains.ui.parseAction("[\"trace\",\"features/a.saffron\",\"Sign in\\nwith a newline\",\"firefox\"]"))
        assertEquals(listOf("import", "", "", ""), ai.saffron.jetbrains.ui.parseAction("[\"import\"]"))
        assertEquals(listOf("", "", "", ""), ai.saffron.jetbrains.ui.parseAction("not json"))
    }

    fun `test Last Run calls its yellow rows pending review, not healed`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(base, """  *) echo '{"packageInstalled":true,"lastRun":{"totals":{"scenarios":1,"yellow":1},"attention":[{"feature":"features/a.saffron","scenario":"First","baseScenario":"First","status":"yellow","evidence":[]}]}}' ;;""")
            val tab = LastRunTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            fun groups() = (tree.model.root as DefaultMutableTreeNode).children().toList().map { it.toString() }
            // This status, not the one an earlier test left in the project's status service, which the tab shows first.
            PlatformTestUtil.waitWithEventsDispatching("the status never loaded: ${'$'}{groups()}", { groups() == listOf("Pending review") }, 60)
        } finally {
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    /** A run's note as the next saffron-ai keeps it while it goes; [live] is where it is now. */
    private fun runNote(pid: Long = ProcessHandle.current().pid(), host: String = ai.saffron.jetbrains.ui.hostName, at: Instant = Instant.now(), live: String = "") =
        """{"pid":$pid,"host":"$host","at":"$at","project":"p","command":"saffron run shop.saffron"${if (live.isEmpty()) "" else ""","live":$live"""}}"""

    private val liveRun = """{"startedAt":"s1","phase":"running","total":6,"passed":1,"pending":1,"failed":1,"notRun":1,"waiting":1,"aiCalls":2,"costUsd":0.5,"browsers":["chromium"],"now":[
        {"feature":"features/shop.saffron","scenario":"Pay (example 2)","name":"Pay","browser":"chromium","worker":"1","step":2,"steps":8},
        {"feature":"features/shop.saffron","scenario":"Refund","name":"Refund","browser":"chromium","worker":"agent","step":0,"steps":3,"agent":"recording step 1\nmore"}],"attention":[
        {"feature":"features/shop.saffron","scenario":"Sign in","name":"Sign in","browser":"chromium","status":"red","error":"Wrong password\nCall log"},
        {"feature":"features/shop.saffron","scenario":"Search","name":"Search","browser":"chromium","status":"red","blocked":"recorder"},
        {"feature":"features/shop.saffron","scenario":"Add","name":"Add","browser":"chromium","status":"yellow"}]}"""

    fun `test a run's note counts while the run lives, and says where it is`() {
        val base = Files.createTempDirectory("saffron-live")
        try {
            assertEmpty(ai.saffron.jetbrains.ui.liveRuns(base))
            val dir = Files.createDirectories(base.resolve(".saffron/reports/running"))
            Files.writeString(dir.resolve("99999999.json"), runNote(pid = 99999999))
            Files.writeString(dir.resolve("2.json"), runNote(host = "another-machine"))
            // Its number was taken by a later process: this one started after the note was written.
            Files.writeString(dir.resolve("3.json"), runNote(at = Instant.parse("2001-01-01T00:00:00Z")))
            Files.writeString(dir.resolve("4.json"), "{\"pid\":")
            Files.writeString(dir.resolve("5.json.tmp"), runNote())
            assertEmpty(ai.saffron.jetbrains.ui.liveRuns(base))
            // Left where they are: the next run takes them away.
            assertEquals(5, dir.toFile().list()!!.size)
            Files.writeString(dir.resolve("6.json"), runNote(live = liveRun))
            val run = ai.saffron.jetbrains.ui.liveRuns(base).single()
            assertTrue(ai.saffron.jetbrains.ui.runText(run), Regex("pid \\d+, started \\d\\d:\\d\\d: saffron run shop\\.saffron").matches(ai.saffron.jetbrains.ui.runText(run)))
            val earlier = ai.saffron.jetbrains.ui.runText(run.copy(at = "2026-01-05T12:32:00Z"))
            assertTrue(earlier, Regex("pid \\d+, started [456] Jan \\d\\d:\\d\\d: saffron run shop\\.saffron").matches(earlier))
            val live = run.live!!
            assertEquals("4 of 6 done · 1 failed · 1 pending review · 1 not run · 1 waiting for the agent · 2 AI calls, \$0.50", ai.saffron.jetbrains.ui.liveCounts(live))
            assertEquals(
                listOf("Sign in" to "failed · Wrong password", "Search" to "not run", "Add" to "pending review", "Pay (example 2)" to "step 3 of 8", "Refund" to "with the agent · recording step 1"),
                (live.attention + live.now).map { ai.saffron.jetbrains.ui.liveLabel(it, live) to ai.saffron.jetbrains.ui.liveDetail(it) },
            )
            // Several lanes: each row says its own, an app's by its platform's name.
            val lanes = live.copy(browsers = listOf("chromium", "ios"))
            assertEquals("Pay (example 2) · chromium", ai.saffron.jetbrains.ui.liveLabel(live.now[0], lanes))
            assertEquals("Pay (example 2) · iOS", ai.saffron.jetbrains.ui.liveLabel(live.now[0].copy(browser = "ios", platform = "ios"), lanes))
            assertEquals("getting ready", ai.saffron.jetbrains.ui.liveCounts(null))
            assertEquals("2 of 3 done · 1 accessibility check not met", ai.saffron.jetbrains.ui.liveCounts(ai.saffron.jetbrains.ui.LiveRun(phase = "running", total = 3, passed = 2, checksNotMet = 1)))
        } finally {
            base.toFile().deleteRecursively()
        }
    }

    fun `test a run with several workers counts its fixtures before any scenario in the words VS Code uses`() {
        val base = Files.createTempDirectory("saffron-live")
        try {
            val dir = Files.createDirectories(base.resolve(".saffron/reports/running"))
            // The runner's note counts them (saffron-ai 1.7.1); an older runner's has none, and a note that cannot be read as numbers shows as before.
            fun counts(phase: String, fixtures: String?): String {
                Files.writeString(dir.resolve("6.json"), runNote(live = liveRun.replace("\"phase\":\"running\"", "\"phase\":\"$phase\"" + (fixtures?.let { ",\"fixtures\":$it" } ?: ""))))
                return ai.saffron.jetbrains.ui.liveCounts(ai.saffron.jetbrains.ui.liveRuns(base).single().live)
            }
            assertEquals("fixtures first, 12 of 40", counts("setup", """{"done":12,"total":40}""").substringBefore(" · "))
            assertEquals("4 of 6 done · fixtures first, 3 of 8 · 1 failed · 1 pending review · 1 not run · 1 waiting for the agent · 2 AI calls, \$0.50", counts("running", """{"done":3,"total":8}"""))
            for (fixtures in listOf(null, "null", """{"done":"x","total":2}""", """{"done":"12","total":40}""", "{}")) {
                assertEquals(fixtures, "getting ready, 6 to run", counts("setup", fixtures).substringBefore(" · "))
            }
        } finally {
            base.toFile().deleteRecursively()
        }
    }

    fun `test this machine has the name Node gives it in a run's note`() {
        // The note's host is os.hostname(): another name here, and no run is ever shown.
        val node = runCatching { ProcessBuilder("node", "-p", "require('os').hostname()").start().inputStream.bufferedReader().readText().trim() }.getOrNull() ?: return
        assertEquals(node.lowercase(), ai.saffron.jetbrains.ui.hostName.lowercase())
    }

    fun `test Last Run shows a run while it goes, above the last run's results, and loads its results when it ends`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val note = base.resolve(".saffron/reports/running/${ProcessHandle.current().pid()}.json")
        try {
            Files.createDirectories(note.parent)
            for (f in listOf("a", "shop")) Files.writeString(Files.createDirectories(base.resolve("features")).resolve("$f.saffron"), "Feature: F\n")
            standInCases(base, """  *) sleep 0.5; echo x >> calls; echo '{"packageInstalled":true,"lastRun":{"totals":{"scenarios":1,"red":1},"attention":[{"feature":"features/a.saffron","scenario":"Before","baseScenario":"Before","status":"red","evidence":[]}]}}' ;;""")
            val tab = LastRunTab(project, testRootDisposable)
            fun tree(name: String) = UIUtil.findComponentsOfType(tab, Tree::class.java).singleOrNull { it.accessibleContext.accessibleName == name }
            fun rows(name: String) = tree(name)?.let { (it.model.root as DefaultMutableTreeNode).preorderEnumeration().toList().drop(1).map { n -> n.toString() } }
            fun calls() = base.resolve("calls").toFile().takeIf { it.exists() }?.readLines()?.size ?: 0
            PlatformTestUtil.waitWithEventsDispatching("the status never loaded", { rows("Last run results") == listOf("Failed", "Before") }, 60)
            assertNull(rows("Runs going now"))
            val before = calls()
            // Read first while it gets ready, with no row: the rows that come then are shown, not under a closed one.
            Files.writeString(note, runNote())
            tab.readLive()
            PlatformTestUtil.waitWithEventsDispatching("the run getting ready never showed", { rows("Runs going now") == listOf("Running now") }, 10)
            Files.writeString(note, runNote(live = liveRun))
            tab.readLive()
            PlatformTestUtil.waitWithEventsDispatching("the run never showed", { rows("Runs going now") == listOf("Running now", "Sign in", "Search", "Add", "Pay (example 2)", "Refund") }, 10)
            assertEquals(listOf("Failed", "Before"), rows("Last run results"))
            // The toolbar acts on the row selected last, of either tree, never on the other tree's.
            val live = tree("Runs going now")!!
            assertEquals(6, live.rowCount)
            val ended = tree("Last run results")!!
            fun opened() = FileEditorManager.getInstance(project).openFiles.map { it.name }
            ended.setSelectionRow(1)
            live.setSelectionRow(1)
            assertEquals(0, ended.selectionCount)
            press(tab, "Open Scenario")
            PlatformTestUtil.waitWithEventsDispatching("the live row's scenario never opened", { opened() == listOf("shop.saffron") }, 30)
            ended.setSelectionRow(1)
            assertEquals(0, live.selectionCount)
            press(tab, "Open Scenario")
            PlatformTestUtil.waitWithEventsDispatching("the last run's scenario never opened", { "a.saffron" in opened() }, 30)
            // Closed by hand, it stays closed at the next reading.
            live.collapseRow(0)
            Files.writeString(note, runNote(live = liveRun.replace("\"passed\":1", "\"passed\":2")))
            tab.readLive()
            PlatformTestUtil.waitWithEventsDispatching("the run was not read again", { live.rowCount == 1 && (((live.model.root as DefaultMutableTreeNode).firstChild as DefaultMutableTreeNode).userObject.let { u -> u.javaClass.getDeclaredField("detail").apply { isAccessible = true }.get(u) } as String).startsWith("5 of 6 done") }, 10)
            assertEquals(before, calls())
            Files.delete(note)
            tab.readLive()
            // Until its results are read, the run before it is not shown as them.
            PlatformTestUtil.waitWithEventsDispatching("the run never ended", { rows("Runs going now") == null }, 10)
            assertEquals(emptyList<String>(), rows("Last run results"))
            PlatformTestUtil.waitWithEventsDispatching("the ended run's results were not loaded", { calls() > before && rows("Last run results") == listOf("Failed", "Before") }, 60)
        } finally {
            FileEditorManager.getInstance(project).let { m -> m.openFiles.forEach(m::closeFile) }
            base.resolve("features").toFile().deleteRecursively()
            base.resolve("node_modules").toFile().deleteRecursively()
            base.resolve(".saffron").toFile().deleteRecursively()
            base.resolve("calls").toFile().delete()
        }
    }

    fun `test work off the UI thread never comes back to a tab disposed meanwhile`() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val returned = java.util.concurrent.CountDownLatch(2)
        val gone = Disposer.newCheckedDisposable()
        val open = Disposer.newCheckedDisposable(testRootDisposable)
        val came = mutableListOf<String>()
        offUiThread(project, gone, { gate.await(); returned.countDown(); "gone" }) { came += it }
        offUiThread(project, open, { gate.await(); returned.countDown(); "open" }) { came += it }
        Disposer.dispose(gone)
        gate.countDown()
        assertTrue(returned.await(10, java.util.concurrent.TimeUnit.SECONDS))
        PlatformTestUtil.waitWithEventsDispatching("the open tab's answer never came", { "open" in came }, 10)
        // The work that returned before the open tab's answer arrived queued its own by then: give it the same time.
        repeat(5) { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue(); Thread.sleep(20) }
        assertEquals(listOf("open"), came)
    }

    fun `test Last Run checks and opens a scenario's file off the UI thread`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("features/a.saffron"), "Feature: A\n  Scenario: First\n    Given x\n")
            val row = { feature: String, name: String -> """{"feature":"$feature","scenario":"$name","baseScenario":"$name","status":"red","evidence":[]}""" }
            standInCases(
                base,
                """  *) echo '{"packageInstalled":true,"features":[{"path":"features/a.saffron","scenarios":[{"name":"First","line":2}]}],"lastRun":{"totals":{"scenarios":3,"red":3},"attention":[${row("../outside.saffron", "Away")},${row("features/gone.saffron", "Gone")},${row("features/a.saffron", "First")}]}}' ;;""",
            )
            val tab = LastRunTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            fun rows() = (tree.model.root as DefaultMutableTreeNode).depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.filter { it.level == 2 }
            PlatformTestUtil.waitWithEventsDispatching("the status never loaded", { rows().size == 3 }, 60)
            val toolbar = UIUtil.findComponentOfType(tab.toolbar as JComponent, ActionToolbarImpl::class.java)!!
            val open = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == "Open Scenario" }
            val note = UIUtil.findComponentOfType(tab, JBLabel::class.java)!!
            tree.selectionPath = TreePath(rows().single { it.toString() == "Away" }.path)
            open.actionPerformed(TestActionEvent.createTestEvent(open))
            // Nothing read on the UI thread: the refusal comes once the check ran in the background.
            assertEquals("", note.text)
            PlatformTestUtil.waitWithEventsDispatching("never refused", { note.text.isNotEmpty() }, 30)
            assertEquals("Not opened: ../outside.saffron is outside the project.", note.text)
            // A file no longer on disk says so, instead of nothing happening.
            tree.selectionPath = TreePath(rows().single { it.toString() == "Gone" }.path)
            open.actionPerformed(TestActionEvent.createTestEvent(open))
            PlatformTestUtil.waitWithEventsDispatching("the missing file was never named", { note.text == "Not opened: features/gone.saffron is not on disk." }, 30)
            tree.selectionPath = TreePath(rows().single { it.toString() == "First" }.path)
            open.actionPerformed(TestActionEvent.createTestEvent(open))
            val editors = FileEditorManager.getInstance(project)
            PlatformTestUtil.waitWithEventsDispatching("the scenario never opened", { editors.selectedTextEditor != null }, 30)
            assertEquals("a.saffron", editors.openFiles.single().name)
            assertEquals(1, editors.selectedTextEditor!!.caretModel.logicalPosition.line)
            editors.closeFile(editors.openFiles.single())
        } finally {
            base.resolve("features").toFile().deleteRecursively()
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    fun `test the Files tab says which file the runner cannot parse`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            // saffron-ai refuses an outline whose Examples have a header and no rows: the file runs nothing.
            standInCases(base, """  status) echo '{"packageInstalled":true,"features":[{"path":"features/a.saffron","error":"features/a.saffron:4 the Examples of \"O\" have a header row and no rows"}]}' ;;""")
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/a.saffron"), "Feature: A\n  Scenario Outline: O\n    Given <x>\n    Examples:\n      | x |\n")
            Files.writeString(base.resolve("features/b.saffron"), "Feature: B\n  Scenario: S\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            val panel = ai.saffron.jetbrains.ui.SaffronPanel(project, testRootDisposable)
            val list = UIUtil.findComponentOfType(panel, CheckBoxList::class.java)!!
            fun labels() = (0 until list.itemsCount).map { (list.model.getElementAt(it) as javax.swing.JCheckBox).text }
            PlatformTestUtil.waitWithEventsDispatching(
                "the broken file was never marked",
                { labels() == listOf("features/a.saffron   does not parse, runs nothing", "features/b.saffron   1 scenario") },
                60,
            )
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    fun `test the Files tab opens a file and looks for its report off the UI thread`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(base, "")
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/b.saffron"), "Feature: B\n  Scenario: S\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            val panel = ai.saffron.jetbrains.ui.SaffronPanel(project, testRootDisposable)
            val list = UIUtil.findComponentOfType(panel, CheckBoxList::class.java)!!
            PlatformTestUtil.waitWithEventsDispatching("never listed", { list.itemsCount == 1 }, 60)
            val toolbar = UIUtil.findComponentOfType(panel.toolbar as JComponent, ActionToolbarImpl::class.java)!!
            val report = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == "Open Report" }
            fun said() = UIUtil.findComponentsOfType(panel, JBLabel::class.java).any { it.text == "No report yet: run something first." }
            report.actionPerformed(TestActionEvent.createTestEvent(report))
            assertFalse(said())
            PlatformTestUtil.waitWithEventsDispatching("no report was never said", ::said, 30)
            // A double click opens the file once the VFS found it in the background.
            val editors = FileEditorManager.getInstance(project)
            list.dispatchEvent(java.awt.event.MouseEvent(list, java.awt.event.MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 2, false))
            assertEquals(0, editors.openFiles.size)
            PlatformTestUtil.waitWithEventsDispatching("the file never opened", { editors.openFiles.any { it.name == "b.saffron" } }, 30)
            editors.openFiles.forEach { editors.closeFile(it) }
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    fun `test Health looks for its config file off the UI thread`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(base, "")
            val tab = ai.saffron.jetbrains.ui.HealthTab(project, testRootDisposable)
            val toolbar = UIUtil.findComponentOfType(tab.toolbar as JComponent, ActionToolbarImpl::class.java)!!
            val config = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == "Open saffron.config.json" }
            val note = UIUtil.findComponentOfType(tab, JBLabel::class.java)!!
            val missing = "No saffron.config.json yet: run npx saffron init."
            config.actionPerformed(TestActionEvent.createTestEvent(config))
            assertFalse(note.text == missing)
            PlatformTestUtil.waitWithEventsDispatching("the missing config was never said", { note.text == missing }, 30)
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            config.actionPerformed(TestActionEvent.createTestEvent(config))
            val editors = FileEditorManager.getInstance(project)
            PlatformTestUtil.waitWithEventsDispatching("the config never opened", { editors.openFiles.any { it.name == "saffron.config.json" } }, 30)
            editors.openFiles.forEach { editors.closeFile(it) }
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    /** The watch on git's HEAD folder used to be released only on the UI thread, a step a closing project skips. */
    fun `test the CI Runs HEAD watch goes with the tab, even before the UI thread takes it`() {
        val dir = Files.createTempDirectory("saffron-head")
        try {
            val tab = com.intellij.openapi.util.Disposer.newDisposable()
            val watch = ai.saffron.jetbrains.ui.watchFolder(tab, dir)!!
            var released = false
            com.intellij.openapi.util.Disposer.register(watch) { released = true }
            com.intellij.openapi.util.Disposer.dispose(tab)
            assertTrue(released)
            // A tab already gone keeps no watch.
            assertNull(ai.saffron.jetbrains.ui.watchFolder(tab, dir))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    fun `test the Files search keeps a tick on a file it hides`() {
        // The stand-in status is a shell script.
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(base, "")
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/a.saffron"), "Feature: A\n")
            Files.writeString(base.resolve("features/b.saffron"), "Feature: B\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            val panel = ai.saffron.jetbrains.ui.SaffronPanel(project, testRootDisposable)
            @Suppress("UNCHECKED_CAST")
            val list = UIUtil.findComponentOfType(panel, CheckBoxList::class.java) as CheckBoxList<ai.saffron.jetbrains.ui.SaffronFile>
            PlatformTestUtil.waitWithEventsDispatching("the files never loaded", { list.itemsCount == 2 }, 60)
            list.setItemSelected(list.getItemAt(0), true)
            val search = UIUtil.findComponentOfType(panel, com.intellij.ui.SearchTextField::class.java)!!
            search.text = "b.saffron"
            assertEquals(listOf("features/b.saffron"), (0 until list.itemsCount).map { list.getItemAt(it)!!.relativePath })
            search.text = ""
            assertEquals(listOf(true, false), (0 until list.itemsCount).map { list.isItemSelected(it) })
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    fun `test a file gone from the project does not come back ticked`() {
        // The stand-in status is a shell script.
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(base, "")
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/a.saffron"), "Feature: A\n")
            Files.writeString(base.resolve("features/b.saffron"), "Feature: B\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            val panel = ai.saffron.jetbrains.ui.SaffronPanel(project, testRootDisposable)
            @Suppress("UNCHECKED_CAST")
            val list = UIUtil.findComponentOfType(panel, CheckBoxList::class.java) as CheckBoxList<ai.saffron.jetbrains.ui.SaffronFile>
            val refresh = panel.javaClass.getDeclaredMethod("refresh").apply { isAccessible = true }
            PlatformTestUtil.waitWithEventsDispatching("the files never loaded", { list.itemsCount == 2 }, 60)
            list.setItemSelected(list.getItemAt(0), true)
            Files.delete(base.resolve("features/a.saffron"))
            refresh.invoke(panel)
            PlatformTestUtil.waitWithEventsDispatching("a.saffron never left", { list.itemsCount == 1 }, 60)
            Files.writeString(base.resolve("features/a.saffron"), "Feature: A\n")
            refresh.invoke(panel)
            PlatformTestUtil.waitWithEventsDispatching("a.saffron never came back", { list.itemsCount == 2 }, 60)
            assertEquals(listOf(false, false), (0 until list.itemsCount).map { list.isItemSelected(it) })
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    fun `test Run Tagged only passes tags --filter reads as one token`() {
        assertTrue(ai.saffron.jetbrains.ui.filterableTag("@smoke"))
        assertTrue(ai.saffron.jetbrains.ui.filterableTag("@issue(42)"))
        assertFalse(ai.saffron.jetbrains.ui.filterableTag("@a,b"))
        assertFalse(ai.saffron.jetbrains.ui.filterableTag("@a|b"))
        assertFalse(ai.saffron.jetbrains.ui.filterableTag("@a b"))
        assertFalse(ai.saffron.jetbrains.ui.filterableTag("@a)"))
    }

    fun `test a proposal's details list its feature edits with the file and line each rewrites, from status alone`() {
        val json = """{"file":"p.json","feature":"features/shop.saffron","scenario":"Buy","featureEdits":[""" +
            """{"index":0,"from":"I open the shop","to":"I open the store","fromStepSet":"Open the shop","file":"features/sets.saffron","line":4,"adaptation":"protected"},""" +
            """{"index":1,"from":"I am signed in","to":"I am logged in","file":"features/shop.saffron","line":3,"adaptation":"protected","skipped":"it is a Background step shared across scenarios; edit it by hand"}]}"""
        val text = ai.saffron.jetbrains.ui.featureEditText(Gson().fromJson(json, StatusProposal::class.java).featureEdits)
        assertTrue(text, text.contains("Feature file edits [protected], applied only by saffron accept --with-feature-edit:"))
        assertTrue(text, text.contains("""features/sets.saffron:4 (step set "Open the shop", every scenario that uses it): "I open the shop" becomes "I open the store""""))
        assertTrue(text, text.contains("""features/shop.saffron:3: "I am signed in" becomes "I am logged in" (accept skips this edit: it is a Background step"""))
        // No file (the feature no longer parses): the step set's reach still shows. An odd line is left out, never fails the parse.
        val unplaced = ai.saffron.jetbrains.ui.featureEditText(Gson().fromJson(
            """{"featureEdits":[{"index":0,"from":"a","to":"b","fromStepSet":"Open the shop"},{"index":1,"from":"c","to":"d","file":"f.saffron","line":4.5}]}""",
            StatusProposal::class.java,
        ).featureEdits)
        assertTrue(unplaced, unplaced.contains("""(step set "Open the shop", every scenario that uses it): "a" becomes "b""""))
        assertTrue(unplaced, unplaced.contains("""f.saffron: "c" becomes "d""""))
        // A loaded diff lists them itself: the pane does not list them twice.
        val edits = Gson().fromJson(json, StatusProposal::class.java).featureEdits
        assertEquals("", ai.saffron.jetbrains.ui.editsBeside(edits, ai.saffron.jetbrains.ui.DIFF_HEADING + "Feature file edits [protected], ..."))
        assertEquals(text, ai.saffron.jetbrains.ui.editsBeside(edits, "\n\n(could not load the diff: boom)"))
        // An older runner lists none: nothing is added.
        assertEquals("", ai.saffron.jetbrains.ui.featureEditText(Gson().fromJson("""{"file":"p.json"}""", StatusProposal::class.java).featureEdits))
    }

    /** A folder of feature files copied in or brought by a pull: the VFS reports the folder alone, never its files. */
    fun `test the Files tab lists a folder of feature files added to the test folder`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(base, "")
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/a.saffron"), "Feature: A\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            // The VFS knows the test folder and its files, as an IDE that has shown them does.
            val features = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base.resolve("features"))!!
            VfsUtil.markDirtyAndRefresh(false, true, true, features)
            val panel = ai.saffron.jetbrains.ui.SaffronPanel(project, testRootDisposable)
            @Suppress("UNCHECKED_CAST")
            val list = UIUtil.findComponentOfType(panel, CheckBoxList::class.java) as CheckBoxList<ai.saffron.jetbrains.ui.SaffronFile>
            PlatformTestUtil.waitWithEventsDispatching("the files never loaded", { list.itemsCount == 1 }, 60)
            Files.createDirectories(base.resolve("features/checkout"))
            Files.writeString(base.resolve("features/checkout/b.saffron"), "Feature: B\n")
            VfsUtil.markDirtyAndRefresh(false, true, true, features)
            PlatformTestUtil.waitWithEventsDispatching("the new folder's file was never listed", { list.itemsCount == 2 }, 20)
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    /** Selecting is reading: a status reload kept the ticks but dropped the proposal on screen and its diff. */
    fun `test a status reload keeps the proposal being read, unless a later run replaced it`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val made = listOf(base.resolve("node_modules"), base.resolve(".saffron"))
        try {
            val status = base.resolve(".saffron/status.json")
            Files.createDirectories(status.parent)
            fun listed(revision: String) = Files.writeString(
                status,
                """{"packageInstalled":true,"proposals":[{"file":".saffron/proposals/login-saffron/sign-in.json",""" +
                    """"feature":"features/login.saffron","scenario":"Sign in","narrative":"the button moved","revision":"$revision"}]}""",
            )
            listed("a".repeat(64))
            val bin = base.resolve("node_modules/.bin/saffron")
            Files.createDirectories(bin.parent)
            Files.writeString(bin, "#!/bin/sh\ncat '$status'\n")
            bin.toFile().setExecutable(true)
            val tab = ProposalsTab(project, testRootDisposable)
            @Suppress("UNCHECKED_CAST")
            val list = UIUtil.findComponentOfType(tab, CheckBoxList::class.java) as CheckBoxList<StatusProposal>
            val details = UIUtil.findComponentOfType(tab, javax.swing.JTextArea::class.java)!!
            fun row() = if (list.itemsCount == 1) list.getItemAt(0) else null
            PlatformTestUtil.waitWithEventsDispatching("the status never loaded", { row()?.revision == "a".repeat(64) }, 60)
            val first = row()!!
            list.selectedIndex = 0
            assertTrue(details.text, details.text.contains("the button moved"))
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("the status never reloaded", { row().let { it != null && it !== first } }, 60)
            assertEquals(0, list.selectedIndex)
            assertTrue(details.text, details.text.contains("the button moved"))
            // A run files a new proposal under the same name: never shown as the one being read.
            listed("b".repeat(64))
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("the replacement never loaded", { row()?.revision == "b".repeat(64) }, 60)
            assertEquals(-1, list.selectedIndex)
            assertEquals("", details.text)
        } finally {
            made.forEach { it.toFile().deleteRecursively() }
        }
    }

    /**
     * No status, no claim: while it could not load, Remove All said every recording belongs to a scenario, and the
     * Proposals and Tags tabs said nothing was pending and the files had no tags.
     */
    fun `test the tabs claim nothing about the project while the status is unavailable`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(base, """  status) echo '{"packageInstalled":true,"features":[],"orphans":[]}' ;;""")
            val tab = OrphansTab(project, testRootDisposable)
            val proposals = ProposalsTab(project, testRootDisposable)
            val tags = ai.saffron.jetbrains.ui.TagsTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            val note = UIUtil.findComponentOfType(tab, com.intellij.ui.components.JBLabel::class.java)!!
            fun empty(panel: JComponent) = UIUtil.findComponentOfType(panel, CheckBoxList::class.java)!!.emptyText.text
            PlatformTestUtil.waitWithEventsDispatching("never loaded", { tree.emptyText.text == "Every recording belongs to a scenario" }, 60)
            assertEquals("No proposals pending review", empty(proposals))
            assertEquals("No @tags in the feature files", empty(tags))
            standInCases(base, """  status) echo 'saffron.config.json is not valid JSON' >&2; exit 1 ;;""")
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("the failure never showed", { note.text.startsWith("Status unavailable") }, 60)
            assertEquals("Loading…", tree.emptyText.text)
            assertEquals("Loading…", empty(proposals))
            assertEquals("Loading…", empty(tags))
            press(tab, "Remove All")
            assertEquals("Orphaned recordings are unknown until the status loads", note.text)
        } finally { Files.deleteIfExists(base.resolve("node_modules/.bin/saffron")) }
    }

    /** A reload dropped the selected row: Open Replay then replayed every traced scenario, not the one selected. */
    fun `test Last Run keeps the selected scenario through a status reload, told apart from one of the same name`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            val row = { feature: String -> """{"feature":"$feature","scenario":"Sign in","baseScenario":"Sign in","status":"red","evidence":[]}""" }
            standInCases(base, """  *) echo '{"packageInstalled":true,"lastRun":{"totals":{"red":2},"attention":[${row("features/a.saffron")},${row("features/b.saffron")}]}}' ;;""")
            val tab = LastRunTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            fun rows() = (tree.model.root as DefaultMutableTreeNode).depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.filter { it.level == 2 }
            PlatformTestUtil.waitWithEventsDispatching("the status never loaded", { rows().size == 2 }, 60)
            val picked = rows()[1]
            tree.selectionPath = TreePath(picked.path)
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("the status never reloaded", { rows().size == 2 && rows()[1] !== picked }, 60)
            assertSame(rows()[1], tree.lastSelectedPathComponent)
        } finally { base.resolve("node_modules").toFile().deleteRecursively() }
    }

    /** Two features' "Sign in" in one CI run: a reload put the selection back on the first, and Open Trace replayed it. */
    fun `test CI Runs keeps the selected scenario through a status reload, told apart from one of the same name`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val dir = Files.createTempDirectory("saffron-same-name")
        val results = dir.resolve("results.json")
        val red = { feature: String -> """{"feature":"$feature","scenario":"Sign in","status":"red","trace":".saffron/ci/github-7/attempt-1/t.zip"}""" }
        Files.writeString(results, """{"bundle":{"folder":".saffron/ci/github-7/attempt-1"},"totals":{"red":2},"scenarios":[${red("features/a.saffron")},${red("features/b.saffron")}]}""")
        System.setProperty("intellij.progress.task.ignoreHeadless", "true")
        try {
            val runs = """echo '{"provider":"github","runs":[{"id":"7","name":"e2e","number":"7","status":"completed","conclusion":"failure"}]}'"""
            standInCases(base, "  runs) $runs ;;\n  report) cat '$results' ;;")
            val tab = CiRunsTab(project, testRootDisposable, visible = { true })
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            PlatformTestUtil.waitWithEventsDispatching("never listed", { runRows(tab).map { it.toString() } == listOf("e2e #7") }, 60)
            tree.selectionPath = TreePath(runRows(tab)[0].path)
            fun scenarios() = (0 until runRows(tab)[0].childCount).map { runRows(tab)[0].getChildAt(it) as DefaultMutableTreeNode }.filter { node(it).scenario != null }
            PlatformTestUtil.waitWithEventsDispatching("the results never loaded", { scenarios().size == 2 }, 60)
            val picked = scenarios()[1]
            tree.selectionPath = TreePath(picked.path)
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("the status never reloaded", { scenarios().size == 2 && scenarios()[1] !== picked }, 60)
            assertEquals("features/b.saffron", ((tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject as RunNode).scenario?.feature)
        } finally {
            System.clearProperty("intellij.progress.task.ignoreHeadless")
            base.resolve("node_modules").toFile().deleteRecursively()
            dir.toFile().deleteRecursively()
        }
    }

    // The runner refuses every command on a `db` it cannot use; the Files
    // tab, which works without the runner, says so in its words. Cases from the runner's db and named-databases tests.
    fun `test a db config the runner refuses is said in the Files tab, one database or several by name`() {
        fun p(json: String) = ai.saffron.jetbrains.ui.dbSettingsProblem(com.google.gson.JsonParser.parseString(json))
        assertNull(p("""{"url":"{env:DATABASE_URL}","writes":true,"allow":["localhost"],"timeout":0,"cleanup":"inserts","redactColumns":["ssn","Date_Of_Birth"]}"""))
        assertNull(p("""{"databases":{"default":{"url":"{env:A}"},"orders":{"url":"{env:B}","writes":true,"allow":["x"]}}}"""))
        assertTrue(p("null")!!.startsWith("db in saffron.config.json must be an object"))
        assertTrue(p("""{"url":"postgres://u:secret@localhost/db"}""")!!.startsWith("db.url in saffron.config.json must read the connection string from the environment"))
        assertEquals("db.writes in saffron.config.json must be true or false, without quotes", p("""{"url":"{env:A}","writes":"true"}"""))
        assertEquals("db in saffron.config.json has \"alow\", which Saffron does not read: it takes url, writes, allow, timeout, cleanup and redactColumns, or databases", p("""{"url":"{env:A}","alow":[]}"""))
        assertTrue(p("""{"url":"{env:A}","timeout":-1}""")!!.startsWith("db.timeout in saffron.config.json"))
        assertTrue(p("""{"url":"{env:A}","timeout":"3000"}""")!!.startsWith("db.timeout in saffron.config.json"))
        assertEquals("db.cleanup in saffron.config.json must be \"all\", \"inserts\" or \"none\"", p("""{"url":"{env:A}","cleanup":"some"}"""))
        assertTrue(p("""{"url":"{env:A}","allow":["  "]}""")!!.startsWith("db.allow in saffron.config.json must list host or database names"))
        assertTrue(p("""{"url":"{env:A}","redactColumns":"ssn"}""")!!.startsWith("db.redactColumns in saffron.config.json must list column names"))
        assertTrue(p("""{"databases":{"hr":{"url":"{env:A}","redactColumns":[""]}}}""")!!.startsWith("db.databases.hr.redactColumns"))
        assertTrue(p("""{"url":"{env:A}","databases":{"orders":{"url":"{env:B}"}}}""")!!.contains("both settings of one database (\"url\") and databases"))
        assertTrue(p("""{"databases":{}}""")!!.startsWith("db.databases in saffron.config.json must name each database"))
        assertTrue(p("""{"databases":null}""")!!.startsWith("db.databases in saffron.config.json must name each database"))
        assertTrue(p("""{"databases":{"1st":{"url":"{env:B}"}}}""")!!.contains("a database name is letters"))
        assertTrue(p("""{"databases":{"orders":"{env:B}"}}""")!!.startsWith("db.databases.orders in saffron.config.json must be an object"))
        assertEquals("db.databases.orders in saffron.config.json has \"alow\", which Saffron does not read: it takes url, writes, allow, timeout, cleanup and redactColumns", p("""{"databases":{"orders":{"url":"{env:B}","alow":[]}}}"""))
        val root = Files.createTempDirectory("saffron-db-config").toRealPath()
        try {
            Files.writeString(root.resolve("saffron.config.json"), "﻿{\"db\":{\"url\":\"{env:A}\",\"writes\":\"yes\"}}")
            val state = SaffronProjectScan.scan(root.toString())
            assertEquals("db.writes in saffron.config.json must be true or false, without quotes", ai.saffron.jetbrains.ui.filesHint(state))
            // No db, or a file that is not JSON yet: nothing said, the install hint as before.
            Files.writeString(root.resolve("saffron.config.json"), "{\"features\":\"features\"}")
            assertNull(SaffronProjectScan.configProblem(root))
            Files.writeString(root.resolve("saffron.config.json"), "{\"db\":")
            assertNull(SaffronProjectScan.configProblem(root))
            // JSON the runner refuses to read at all is not checked as if it were: Gson's own parser would read these.
            for (loose in listOf("{'db': {'url': 1}}", "{db: {\"url\": 1}}", "{\"db\": {\"url\": 1}} // note", "{\"db\": {\"url\": 1}} {}")) {
                Files.writeString(root.resolve("saffron.config.json"), loose)
                assertNull(loose, SaffronProjectScan.configProblem(root))
            }
            assertTrue(ai.saffron.jetbrains.ui.filesHint(SaffronProjectScan.scan(root.toString())).startsWith("saffron-ai is not installed here"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    // The rows a database check found are in the run's report (dbRows on a step result), not in status. A Last
    // Run row's tooltip shows them as the runner's report does: the count, the statement, the first rows, "... N more".
    fun `test a Last Run row shows the rows its database checks found, from this run's report only`() {
        fun scenario(browser: String?) = """{"feature":"features/orders.saffron","scenario":"Order saved","status":"red",${browser?.let { "\"browser\":\"$it\"," } ?: ""}"steps":[
            {"gherkin":"I place an order","status":"passed"},
            {"gherkin":"the order should be saved","status":"failed","dbRows":[null,{"database":"orders","sql":"SELECT id, total\n  FROM orders WHERE email = ${'$'}1","count":7,"rows":[{"id":1,"total":"9.50"},{"id":2,"total":"<b>x</b>"}]}]}]}"""
        val root = Files.createTempDirectory("saffron-db-rows").toRealPath()
        try {
            Files.createDirectories(root.resolve(".saffron/reports"))
            Files.writeString(root.resolve(".saffron/reports/latest.json"), """{"startedAt":"s1","scenarios":[${scenario("firefox")},${scenario(null)}]}""")
            val a = Gson().fromJson("""{"feature":"features/orders.saffron","scenario":"Order saved","status":"red","failedStep":"the order should be saved"}""", StatusAttention::class.java)
            val report = ai.saffron.jetbrains.ui.runReport(root, "s1")
            assertNotNull(report)
            assertNull(ai.saffron.jetbrains.ui.runReport(root, "s2"))
            val lines = ai.saffron.jetbrains.ui.reportStepLines(report, a)
            assertEquals(listOf(
                "In \"the order should be saved\", the orders database: 7 rows · SELECT id, total FROM orders WHERE email = ${'$'}1",
                """{"id":1,"total":"9.50"}""",
                """{"id":2,"total":"<b>x</b>"}""",
                "... 5 more",
            ), lines)
            // Escaped in the tooltip: the report may be an imported CI run's.
            val tip = ai.saffron.jetbrains.ui.attentionTooltip(a, false, lines)!!
            assertTrue(tip, tip.contains("&lt;b&gt;x&lt;/b&gt;") && tip.contains("... 5 more"))
            // Another scenario, or another browser's row, finds nothing of these.
            assertEquals(emptyList<String>(), ai.saffron.jetbrains.ui.reportStepLines(report, Gson().fromJson("""{"feature":"features/orders.saffron","scenario":"Other"}""", StatusAttention::class.java)))
            assertEquals(emptyList<String>(), ai.saffron.jetbrains.ui.reportStepLines(report, Gson().fromJson("""{"feature":"features/orders.saffron","scenario":"Order saved","browser":"webkit"}""", StatusAttention::class.java)))
            // Rows cleanup could not undo: a listed scenario's in its tooltip; the run's own (a Fixture's) and a scenario's
            // status does not list (a green one) in one row, in the runner's report's words.
            val cleaned = com.google.gson.JsonParser.parseString("""{"startedAt":"s3","scenarios":[
                {"feature":"features/orders.saffron","scenario":"Order saved","steps":[],"dbCleanup":["orders id=1"]},
                {"feature":"features/orders.saffron","scenario":"Green","steps":[],"dbCleanup":["orders id=2","orders id=3"]}],
                "dbCleanup":[{"feature":"features/orders.saffron","scenario":"Seed","fixture":true,"rows":["customers id=9"]}]}""").asJsonObject
            assertEquals(listOf("database cleanup", "Cleanup could not undo 1 row this scenario wrote: remove it by hand. The verdict stands.", "orders id=1"), ai.saffron.jetbrains.ui.reportStepLines(cleaned, a))
            val (count, box) = ai.saffron.jetbrains.ui.cleanupSummary(cleaned, listOf(a))!!
            assertEquals(3, count)
            assertEquals(listOf(
                "database cleanup",
                "Cleanup could not undo these rows: remove them by hand. The verdicts stand.",
                "fixture \"Seed\" · features/orders.saffron", "Its rows were the feature's, kept for its scenarios until the run ended.", "customers id=9",
                "scenario \"Green\" · features/orders.saffron", "orders id=2", "orders id=3",
            ), box)
            assertNull(ai.saffron.jetbrains.ui.cleanupSummary(report, listOf(a)))
            // A row a run of named scenarios kept from the last report (ranAt before this run): its rows are not this run's.
            val folded = com.google.gson.JsonParser.parseString("""{"startedAt":"2026-11-20T10:00:00.000Z","scenarios":[
                {"feature":"f.saffron","scenario":"Old","ranAt":"2026-11-19T08:30:00.000Z","steps":[],"dbCleanup":["orders id=7"]},
                {"feature":"f.saffron","scenario":"New","ranAt":"2026-11-20T10:00:01.000Z","steps":[],"dbCleanup":["orders id=8"]}]}""").asJsonObject
            assertEquals(1, ai.saffron.jetbrains.ui.cleanupSummary(folded, emptyList())!!.first)
            assertEquals("From the run of 2026-11-19 08:30 UTC: kept from an earlier run, this run did not run this scenario.",
                ai.saffron.jetbrains.ui.reportStepLines(folded, Gson().fromJson("""{"feature":"f.saffron","scenario":"Old"}""", StatusAttention::class.java)).first())
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    // The runner reads ``` doc strings as it reads """ ones, and the grammar colours both. A fence closes only on its
    // own kind.
    fun `test the grammar colours backtick doc strings, with or without a media type`() {
        val text = javaClass.getResourceAsStream("/textmate/syntaxes/saffron.tmLanguage.json")!!.use { String(it.readAllBytes(), Charsets.UTF_8) }
        val grammar = com.google.gson.JsonParser.parseString(text).asJsonObject
        val repository = grammar.getAsJsonObject("repository")
        val rule = repository.getAsJsonObject("docstring-backticks")
        assertTrue(grammar.getAsJsonArray("patterns").any { it.asJsonObject.get("include")?.asString == "#docstring-backticks" })
        assertEquals(repository.getAsJsonObject("docstring").get("name").asString, rule.get("name").asString)
        val begin = Regex(rule.get("begin").asString)
        val end = Regex(rule.get("end").asString)
        for (line in listOf("    ```", "    ```json", "```")) assertTrue(line, begin.containsMatchIn(line))
        assertTrue(end.containsMatchIn("    ```"))
        // ^ holds at a line's start only (Oniguruma, no multiline flag): anchored, the rule opens nothing on a step line holding a ```.
        assertTrue(rule.get("begin").asString.startsWith("^"))
        for (line in listOf("    Given I paste ```json into the box", "    Then the page shows ``` and more")) assertFalse(line, begin.containsMatchIn(line))
        assertFalse(end.containsMatchIn("    \"\"\""))
        assertFalse(Regex(repository.getAsJsonObject("docstring").get("end").asString).containsMatchIn("    ```"))
    }

    // `saffron init` in the open project brings the tool window and the language server, which are otherwise decided
    // once, at project open.
    fun `test a saffron config added under the project is noticed, a config elsewhere or another file is not`() {
        val fs = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
        val base = Path.of(project.basePath!!)
        Files.createDirectories(base)
        val dir = fs.refreshAndFindFileByNioFile(base)!!
        fun create(name: String, directory: Boolean = false) = com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent(null, dir, name, directory, null, null, null)
        val b = base.toString()
        val none = emptyList<String>()
        assertTrue(SaffronConfigListener.touchesConfig(b, listOf(create("saffron.config.json")), none))
        // A folder only while no Saffron project is known, and never an install or build output.
        assertTrue(SaffronConfigListener.touchesConfig(b, listOf(create("e2e", directory = true)), none))
        assertFalse(SaffronConfigListener.touchesConfig(b, listOf(create("e2e", directory = true)), listOf(b)))
        for (ignored in listOf("node_modules", "build", "out", ".gradle", ".git", "dist", "target")) {
            assertFalse(ignored, SaffronConfigListener.touchesConfig(b, listOf(create(ignored, directory = true)), none))
        }
        Files.createDirectories(base.resolve("node_modules/pkg"))
        val deep = fs.refreshAndFindFileByNioFile(base.resolve("node_modules/pkg"))!!
        assertFalse(SaffronConfigListener.touchesConfig(b, listOf(com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent(null, deep, "saffron.config.json", false, null, null, null)), none))
        assertFalse(SaffronConfigListener.touchesConfig(b, listOf(create("package.json")), none))
        assertFalse(SaffronConfigListener.touchesConfig("/elsewhere", listOf(create("saffron.config.json")), none))
        // A save of the config changes nothing discovery reads; its removal does.
        Files.writeString(base.resolve("saffron.config.json"), "{}")
        try {
            val config = fs.refreshAndFindFileByNioFile(base.resolve("saffron.config.json"))!!
            // A save too: it can add or change the environments that runs go by.
            assertTrue(SaffronConfigListener.touchesConfig(b, listOf(com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent(null, config, 0, 1)), listOf(b)))
            assertTrue(SaffronConfigListener.touchesConfig(b, listOf(com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent(null, config)), listOf(b)))
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("node_modules").toFile().deleteRecursively()
            VfsUtil.markDirtyAndRefresh(false, true, true, dir)
        }
    }

    fun `test a saffron config written into the open project registers the tool window`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val manager = com.intellij.openapi.wm.ToolWindowManager.getInstance(project)
        try {
            Files.createDirectories(base)
            // The runner stand-in: the status the registration loads never runs npx.
            standInCases(base, "")
            if (manager.getToolWindow("Saffron") != null) manager.unregisterToolWindow("Saffron")
            val props = com.intellij.ide.util.PropertiesComponent.getInstance(project)
            props.unsetValue(SaffronStartupActivity.HINT_SHOWN_KEY)
            assertTrue(SaffronStatusService.getInstance(project).discoverRoots().none { Files.exists(it.resolve("saffron.config.json")) })
            // The VFS knows the project folder's children, as an IDE showing the project does: a file added there is an event.
            val dir = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base)!!
            VfsUtil.markDirtyAndRefresh(false, true, true, dir)
            dir.children
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            VfsUtil.markDirtyAndRefresh(false, true, true, dir)
            PlatformTestUtil.waitWithEventsDispatching("the tool window was never registered", { manager.getToolWindow("Saffron") != null }, 20)
            assertEquals(listOf(base.toRealPath()), SaffronStatusService.getInstance(project).roots.map { it.toRealPath() })
            // What opening the project says, said now: no saffron-ai package here.
            PlatformTestUtil.waitWithEventsDispatching("the install hint was never given", { props.getBoolean(SaffronStartupActivity.HINT_SHOWN_KEY, false) }, 20)
            // The config removed: the project is found to be gone.
            Files.delete(base.resolve("saffron.config.json"))
            VfsUtil.markDirtyAndRefresh(false, true, true, dir)
            PlatformTestUtil.waitWithEventsDispatching("the removal was never noticed", { SaffronStatusService.getInstance(project).roots.none { Files.exists(it.resolve("saffron.config.json")) } && SaffronStatusService.getInstance(project).roots.isEmpty() }, 20)
        } finally {
            if (manager.getToolWindow("Saffron") != null) manager.unregisterToolWindow("Saffron")
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("node_modules").toFile().deleteRecursively()
            // The VFS forgets the config too: a later test finding it there would open a file that is gone.
            com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base)?.let { VfsUtil.markDirtyAndRefresh(false, true, true, it) }
        }
    }

    // An all-green run lists no scenario, and still names the rows database cleanup could not undo.
    fun `test Last Run shows the rows cleanup left after an all-green run, from that run's report`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(base, """  *) echo '{"packageInstalled":true,"lastRun":{"startedAt":"c1","totals":{"scenarios":1,"green":1},"attention":[]}}' ;;""")
            Files.createDirectories(base.resolve(".saffron/reports"))
            Files.writeString(base.resolve(".saffron/reports/latest.json"), """{"startedAt":"c1","scenarios":[],"dbCleanup":[{"feature":"features/a.saffron","scenario":"Seed","fixture":true,"rows":["customers id=9"]}]}""")
            val tab = LastRunTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            fun rows() = (tree.model.root as DefaultMutableTreeNode).children().toList().map { it.toString() }
            PlatformTestUtil.waitWithEventsDispatching("the cleanup row never came: ${'$'}{rows()}", { rows() == listOf("Everything passed: 1 green in the last run", "Database cleanup") }, 60)
            // An interrupted run that lists nothing names them too.
            standInCases(base, """  *) echo '{"packageInstalled":true,"lastRun":{"startedAt":"c1","interrupted":true,"notRun":2,"totals":{"scenarios":1,"green":1},"attention":[]}}' ;;""")
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("the interrupted run's cleanup row never came: ${'$'}{rows()}", { rows().firstOrNull()?.startsWith("Run interrupted") == true && rows().last() == "Database cleanup" }, 60)
        } finally {
            base.resolve("node_modules").toFile().deleteRecursively()
            base.resolve(".saffron").toFile().deleteRecursively()
        }
    }

    // saffron-ai 1.6.4: a result run on a cloud device or a real iPhone names that device, from this run's report (status
    // leaves it out) and in an imported run's results, as text of one line.
    fun `test a Last Run app row and a CI results row name the device they ran on, as text`() {
        val root = Files.createTempDirectory("saffron-device-label").toRealPath()
        try {
            Files.createDirectories(root.resolve(".saffron/reports"))
            Files.writeString(root.resolve(".saffron/reports/latest.json"), """{"startedAt":"p1","scenarios":[{"feature":"features/app.saffron","scenario":"Sign in","browser":"ios","platform":"ios","steps":[],"device":{"label":"iPhone 15 Pro on BrowserStack, 27\n<b>x</b>"}}]}""")
            val a = Gson().fromJson("""{"feature":"features/app.saffron","scenario":"Sign in","status":"red","platform":"ios","browser":"ios"}""", StatusAttention::class.java)
            val lines = ai.saffron.jetbrains.ui.reportLines(root, "p1", listOf(a))!!
            assertEquals("iPhone 15 Pro on BrowserStack, 27", lines.deviceFor(a))
            assertEquals("Sign in · iOS, iPhone 15 Pro on BrowserStack, 27", ai.saffron.jetbrains.ui.attentionLabel(a, matrix = false, device = lines.deviceFor(a)))
            assertEquals(listOf("Ran on iPhone 15 Pro on BrowserStack, 27."), lines.linesFor(a))
            assertTrue(lines.anyRows)
            // Another run's report names no device.
            assertNull(ai.saffron.jetbrains.ui.reportLines(root, "p2", listOf(a)))
        } finally {
            root.toFile().deleteRecursively()
        }
        val view = viewed.replace(""""scenario":"Add","status":"yellow",""", """"scenario":"Add","status":"yellow","browser":"android","device":"Samsung Galaxy S25 on BrowserStack, 17.0\nmore",""")
        val add = viewRows(Gson().fromJson(view, RunView::class.java), null).map(::node).first { it.scenario?.scenario == "Add" }
        assertEquals("Add · Samsung Galaxy S25 on BrowserStack, 17.0", add.label)
        assertTrue(add.tooltip!!, add.tooltip!!.contains("(android, Samsung Galaxy S25 on BrowserStack, 17.0)"))
    }

    // The report is indexed once, off the UI thread, and each listed row looked up by key: a scan of every report
    // scenario for each row, at every render, would freeze the IDE on 5,000 red rows.
    fun `test Last Run works out a large report's lines once, by key`() {
        val n = 5000
        val root = Files.createTempDirectory("saffron-large-report").toRealPath()
        try {
            Files.createDirectories(root.resolve(".saffron/reports"))
            val scenarios = (0 until n).joinToString(",") { """{"feature":"f.saffron","scenario":"S$it","steps":[{"gherkin":"x","dbRows":[{"sql":"SELECT 1","count":1,"rows":[{"n":$it}]}]}]}""" }
            Files.writeString(root.resolve(".saffron/reports/latest.json"), """{"startedAt":"p1","scenarios":[$scenarios]}""")
            val attention = (0 until n).map { Gson().fromJson("""{"feature":"f.saffron","scenario":"S$it","status":"red"}""", StatusAttention::class.java) }
            val started = System.nanoTime()
            val lines = ai.saffron.jetbrains.ui.reportLines(root, "p1", attention)!!
            val ms = (System.nanoTime() - started) / 1_000_000
            assertTrue("$ms ms", ms < 5000)
            assertEquals(listOf("In \"x\", database: 1 row · SELECT 1", """{"n":4999}"""), lines.linesFor(attention[n - 1]))
            assertNull(lines.cleanup)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    // A run of named scenarios folds the earlier report's other rows into its own. The runner's report marks them by
    // ranAt and headlines this run alone (invocation.totals): Last Run marks each such row too, database lines or not,
    // and the Files tab's line counts this run alone.
    fun `test rows kept from an earlier run are marked as such, and the last run line counts this run alone`() {
        val root = Files.createTempDirectory("saffron-folded").toRealPath()
        try {
            Files.createDirectories(root.resolve(".saffron/reports"))
            Files.writeString(root.resolve(".saffron/reports/latest.json"), """{"startedAt":"2026-11-20T10:00:00.000Z",
                "totals":{"green":2,"yellow":0,"red":1,"costUsd":0,"aiCalls":0},
                "invocation":{"scenarios":1,"totals":{"green":1,"yellow":0,"red":0,"costUsd":0,"aiCalls":0}},
                "scenarios":[{"feature":"f.saffron","scenario":"New","status":"green","ranAt":"2026-11-20T10:00:01.000Z","steps":[{"status":"passed"}]},
                {"feature":"f.saffron","scenario":"Older","status":"green","ranAt":"2026-11-19T08:00:00.000Z"},
                {"feature":"f.saffron","scenario":"Old","status":"red","blocked":"recorder","ranAt":"2026-11-19T08:30:00.000Z","steps":[]}]}""")
            val old = Gson().fromJson("""{"feature":"f.saffron","scenario":"Old","status":"red"}""", StatusAttention::class.java)
            val lines = ai.saffron.jetbrains.ui.reportLines(root, "2026-11-20T10:00:00.000Z", listOf(old))!!
            assertEquals(listOf("From the run of 2026-11-19 08:30 UTC: kept from an earlier run, this run did not run this scenario."), lines.linesFor(old))
            assertEquals("Last run: 1 passed · 0 pending review · 0 failed · $0.00 · this run; 2 more in the report from earlier runs",
                SaffronProjectScan.scan(root.toString()).lastRun?.summary(""))
            val report = root.resolve(".saffron/reports/latest.json")
            // A written accessibility check that did not hold is beside the passes here too, and this run's alone.
            val whole = Files.readString(report)
            fun unmet(vararg of: String) = Files.writeString(report, whole.replaceFirst("{", """{"accessibility":{"checksNotMet":[${of.joinToString(",") { """{"feature":"f.saffron","scenario":"$it","step":0,"why":"issues"}""" }}]},"""))
            unmet("Older", "New")
            assertEquals("Last run: 1 passed · 0 pending review · 0 failed · $0.00 · 1 accessibility check not met · this run; 2 more in the report from earlier runs",
                SaffronProjectScan.scan(root.toString()).lastRun?.summary(""))
            unmet("Older")
            assertEquals("Last run: 1 passed · 0 pending review · 0 failed · $0.00 · this run; 2 more in the report from earlier runs",
                SaffronProjectScan.scan(root.toString()).lastRun?.summary(""))
            // One that failed its step is a failed scenario already, as the runner counts it.
            Files.writeString(report, whole.replace(""""steps":[{"status":"passed"}]""", """"steps":[{"status":"failed"}]""").replaceFirst("{", """{"accessibility":{"checksNotMet":[{"feature":"f.saffron","scenario":"New","step":0,"why":"issues"}]},"""))
            assertEquals("Last run: 1 passed · 0 pending review · 0 failed · $0.00 · this run; 2 more in the report from earlier runs",
                SaffronProjectScan.scan(root.toString()).lastRun?.summary(""))
            // The row heading such a run says a check of its own that did not hold.
            assertEquals("This run: 1 passed, 1 accessibility check not met", ai.saffron.jetbrains.ui.thisRunLabel(ai.saffron.jetbrains.ui.ThisRun("1 passed", 2), 1))
            Files.writeString(report, whole)
            // A Ctrl-C that stopped the named run is said under invocation, so the suite's rows stay.
            Files.writeString(report, Files.readString(report).replace(""""invocation":{"scenarios":1,""", """"invocation":{"interrupted":true,"notRun":3,"scenarios":1,"""))
            assertEquals("Run interrupted (3 not run): 1 passed · 0 pending review · 0 failed · $0.00 · this run; 2 more in the report from earlier runs",
                SaffronProjectScan.scan(root.toString()).lastRun?.summary(""))
            // An interrupted suite run still says it at the top.
            Files.writeString(report, Files.readString(report).replace(""""interrupted":true,"notRun":3,""", "").replace("{\"startedAt\"", "{\"interrupted\":true,\"notRun\":5,\"startedAt\""))
            assertEquals("Run interrupted (5 not run): 1 passed · 0 pending review · 0 failed · $0.00 · this run; 2 more in the report from earlier runs",
                SaffronProjectScan.scan(root.toString()).lastRun?.summary(""))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    fun `test Last Run marks a row from an earlier run and headlines this run's own counts`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val started = "2026-11-20T10:00:00.000Z"
        val attention = """[{"feature":"f.saffron","scenario":"New","status":"red"},{"feature":"f.saffron","scenario":"Old","status":"red"}]"""
        try {
            Files.createDirectories(base.resolve(".saffron/reports"))
            Files.writeString(base.resolve(".saffron/reports/latest.json"), """{"startedAt":"$started","totals":{"green":1,"yellow":0,"red":2},
                "invocation":{"scenarios":2,"totals":{"green":1,"yellow":0,"red":1}},
                "scenarios":[{"feature":"f.saffron","scenario":"New","status":"red","ranAt":"2026-11-20T10:00:01.000Z"},
                {"feature":"f.saffron","scenario":"Old","status":"red","ranAt":"2026-11-19T08:30:00.000Z"},
                {"feature":"f.saffron","scenario":"Green","status":"green","ranAt":"2026-11-20T10:00:02.000Z"}]}""")
            // saffron-ai with lastRun.counts and combined: its words.
            standInCases(base, """  *) echo '{"packageInstalled":true,"lastRun":{"startedAt":"$started","totals":{"scenarios":3,"green":1,"red":2},"counts":"1 passed, 0 pending review, 1 failed","combined":{"earlierRows":1,"counts":"1 passed, 0 pending review, 2 failed"},"attention":$attention}}' ;;""")
            val tab = LastRunTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            val top = tree.model.root as DefaultMutableTreeNode
            fun shown(node: Any): String {
                val c = tree.cellRenderer.getTreeCellRendererComponent(tree, node, false, false, true, 0, false)
                return (c as com.intellij.ui.SimpleColoredComponent).getCharSequence(false).toString()
            }
            fun rows() = top.depthFirstEnumeration().toList().filter { it !== top }.reversed().map { shown(it) }
            PlatformTestUtil.waitWithEventsDispatching("the row from an earlier run was never marked: ${rows()} ${tree.emptyText.text}", { rows().any { it.startsWith("Old") && it.contains("from an earlier run") } }, 60)
            assertTrue(rows().toString(), rows().any { it.startsWith("This run: 1 passed, 0 pending review, 1 failed") && it.contains("1 more in the report from earlier runs") })
            assertTrue(rows().toString(), rows().none { it.startsWith("New") && it.contains("earlier") })
            // An older runner's status, without counts: the report's own counts and ranAt.
            standInCases(base, """  *) echo '{"packageInstalled":true,"lastRun":{"startedAt":"$started","totals":{"scenarios":3,"green":1,"red":2},"attention":[{"feature":"f.saffron","scenario":"Old","status":"red"}]}}' ;;""")
            SaffronStatusService.getInstance(project).refresh()
            PlatformTestUtil.waitWithEventsDispatching("an older runner's run had no headline of its own: ${rows()}", {
                rows().none { it.startsWith("New") } &&
                rows().any { it.startsWith("This run: 1 passed, 0 pending review, 1 failed") && it.contains("1 more in the report from earlier runs") } &&
                    rows().any { it.startsWith("Old") && it.contains("from an earlier run") }
            }, 60)
            // All green, with earlier rows in the report: the empty tree says this run's counts.
            val green = Gson().fromJson("""{"lastRun":{"startedAt":"s","totals":{"scenarios":3,"green":3},"counts":"1 passed, 0 pending review, 0 failed","combined":{"earlierRows":2,"counts":"3 passed, 0 pending review, 0 failed"},"attention":[]}}""", ProjectStatus::class.java)
            assertEquals("Everything passed: 1 passed, 0 pending review, 0 failed in this run, 2 more in the report from earlier runs", ai.saffron.jetbrains.ui.lastRunEmptyText(green))
        } finally {
            base.resolve("node_modules").toFile().deleteRecursively()
            base.resolve(".saffron").toFile().deleteRecursively()
        }
    }

    // saffron-ai lists a StepSet recording whose StepSet is gone as an orphan of kind "step-set": the Orphans tab counted
    // it for Remove All and listed nothing, saying every recording belongs to a scenario. A kind it does not know is listed too.
    fun `test Orphans lists StepSet recordings and kinds it does not know`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            val stepSet = """{"file":".saffron/step-sets/log-in.json","kind":"step-set","scenario":"StepSet: Log in","reason":"scenario-gone"}"""
            val other = """{"file":".saffron/widgets/w.json","kind":"widget","reason":"unknown"}"""
            standInCases(base, """  status) echo '{"packageInstalled":true,"features":[],"orphans":[$stepSet,$other],"orphanScan":{"complete":true,"errors":[]}}' ;;""")
            val tab = OrphansTab(project, testRootDisposable)
            val tree = UIUtil.findComponentOfType(tab, Tree::class.java)!!
            val root = tree.model.root as javax.swing.tree.DefaultMutableTreeNode
            fun labels() = root.children().toList().map { it.toString() }
            PlatformTestUtil.waitWithEventsDispatching("the StepSet recording was not listed: ${labels()}", { labels() == listOf("StepSet recordings", "Other recordings") }, 60)
            assertEquals("Log in", root.getChildAt(0).getChildAt(0).toString())
            assertEquals("w.json", root.getChildAt(1).getChildAt(0).toString())
        } finally { Files.deleteIfExists(base.resolve("node_modules/.bin/saffron")) }
    }

    // Accept Selected takes unverified and row-failing proposals only when confirmed, Reject Selected deletes only when
    // confirmed, and a STALE row is never accepted.
    fun `test Accept Selected asks before an unproven proposal, refuses a stale one, and Reject asks first`() {
        val tab = ProposalsTab(project, testRootDisposable)
        val asked = mutableListOf<String>()
        val ran = mutableListOf<String>()
        var answer = false
        tab.confirm = { question, _, _ -> asked += question; answer }
        tab.execute = { name, configure ->
            val c = ai.saffron.jetbrains.run.SaffronRunner.prepare(project, name, configure).configuration as ai.saffron.jetbrains.run.SaffronRunConfiguration
            ran += "${c.command} ${c.paths}"
        }
        val proven = StatusProposal(file = ".saffron/proposals/a/ok.json", feature = "features/a.saffron", scenario = "Ok", verified = true, revision = "r1")
        val unverified = StatusProposal(file = ".saffron/proposals/a/u.json", feature = "features/a.saffron", scenario = "U", verified = false, revision = "r2")
        val unchecked = StatusProposal(file = ".saffron/proposals/a/n.json", feature = "features/a.saffron", scenario = "N", verified = null, revision = "r3")
        val rowFails = StatusProposal(file = ".saffron/proposals/a/r.json", feature = "features/a.saffron", scenario = "R", verified = true, failedRows = listOf("example 2"), revision = "r4")
        val stale = StatusProposal(file = ".saffron/proposals/a/s.json", feature = "features/a.saffron", scenario = "S", verified = true, stale = "the scenario changed", revision = "r5")
        try {
            // A verified proposal is accepted without a question.
            tab.act("accept", listOf(proven))
            assertEquals(emptyList<String>(), asked)
            assertEquals(1, ran.size)
            // Unverified, not checked or failing a row: asked once, and declining accepts nothing.
            tab.act("accept", listOf(proven, unverified, unchecked, rowFails))
            assertEquals(1, asked.size)
            assertTrue(asked[0], asked[0].contains("a.saffron › U") && asked[0].contains("a.saffron › N") && asked[0].contains("failed example 2") && !asked[0].contains("› Ok"))
            assertEquals(1, ran.size)
            answer = true
            tab.act("accept", listOf(unverified))
            assertEquals(2, ran.size)
            // A stale proposal is never accepted, and nothing is asked: it can only be rejected.
            asked.clear()
            tab.act("accept", listOf(proven, stale))
            assertEquals(emptyList<String>(), asked)
            assertEquals(2, ran.size)
            // A reject asks first, stale ones too.
            answer = false
            tab.act("reject", listOf(stale))
            assertEquals(1, asked.size)
            assertTrue(asked[0], asked[0].startsWith("Reject a.saffron › S?"))
            assertEquals(2, ran.size)
            answer = true
            tab.act("reject", listOf(stale))
            assertEquals("reject ${stale.target}", ran.last())
        } finally {
            val runManager = com.intellij.execution.RunManager.getInstance(project)
            runManager.getConfigurationSettingsList(ai.saffron.jetbrains.run.SaffronConfigurationType.INSTANCE).forEach(runManager::removeConfiguration)
        }
    }

    // Found after 1.7.4: a stale proposal whose Examples row is gone was told to run the scenario again, which files no other.
    fun `test a stale proposal whose Examples row is gone is not told to run again`() {
        fun proposal(scenario: String, stale: String) = StatusProposal(file = ".saffron/proposals/a/s.json", feature = "features/a.saffron", scenario = scenario, stale = stale)
        // The runner's reason.
        val gone = "no Examples row holds the values it was recorded with any more (<n> \"2\"): put that row back, or reject the proposal and run again"
        assertEquals("STALE, cannot be accepted: $gone.\n", staleDetails(gone))
        assertEquals("STALE, cannot be accepted: the scenario changed. Run the scenario again for a fresh proposal, or reject this one.\n", staleDetails("the scenario changed"))
        assertEquals("Not accepted: a.saffron › S is STALE and can only be rejected. Untick it, or reject it.", staleRefusal(listOf(proposal("S", gone))))
        assertEquals("Not accepted: a.saffron › S is STALE and can only be rejected. Untick it, or run the scenario again for a fresh proposal.", staleRefusal(listOf(proposal("S", "the scenario changed"))))
        assertEquals("Not accepted: a.saffron › S, a.saffron › T are STALE and can only be rejected. Untick them, or reject them.", staleRefusal(listOf(proposal("S", gone), proposal("T", "the scenario changed"))))
    }

    // Only `saffron reject <file>` removes an unreadable proposal, as `reject --all` skips it: the tab lets one be
    // ticked for it.
    fun `test an unreadable proposal can be ticked and rejected by its plain file, never accepted`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        try {
            standInCases(base, """  status) echo '{"packageInstalled":true,"proposals":[],"unreadableProposals":[{"file":".saffron/proposals/x/y.json","problem":"not JSON"}]}' ;;""")
            val tab = ProposalsTab(project, testRootDisposable)
            val ran = mutableListOf<String>()
            val asked = mutableListOf<String>()
            tab.confirm = { question, _, _ -> asked += question; true }
            tab.execute = { name, configure ->
                val c = ai.saffron.jetbrains.run.SaffronRunner.prepare(project, name, configure).configuration as ai.saffron.jetbrains.run.SaffronRunConfiguration
                ran += "${c.command} ${c.paths}"
            }
            @Suppress("UNCHECKED_CAST")
            val lists = UIUtil.findComponentsOfType(tab, CheckBoxList::class.java) as List<CheckBoxList<Any>>
            assertEquals(2, lists.size)
            val broken = lists[1]
            PlatformTestUtil.waitWithEventsDispatching("the unreadable proposal was not listed", { broken.itemsCount == 1 }, 60)
            broken.setItemSelected(broken.getItemAt(0), true)
            val toolbar = UIUtil.findComponentOfType(tab.toolbar as JComponent, ActionToolbarImpl::class.java)!!
            fun press(name: String) = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs.single { it.templateText == name }.let { it.actionPerformed(TestActionEvent.createTestEvent(it)) }
            press("Accept Selected")
            assertEquals(emptyList<String>(), ran)
            assertTrue(UIUtil.findComponentsOfType(tab, com.intellij.ui.components.JBLabel::class.java).any { it.text.orEmpty().contains("cannot be read cannot be accepted") })
            press("Reject Selected")
            assertEquals(listOf("Reject y.json? The proposal is deleted, and a later run with the agent records or heals the scenario again."), asked)
            assertEquals(listOf("reject .saffron/proposals/x/y.json"), ran)
        } finally {
            Files.deleteIfExists(base.resolve("node_modules/.bin/saffron"))
            val runManager = com.intellij.execution.RunManager.getInstance(project)
            runManager.getConfigurationSettingsList(ai.saffron.jetbrains.run.SaffronConfigurationType.INSTANCE).forEach(runManager::removeConfiguration)
        }
    }

    // A status reload does not blank the details pane or scroll it to the top.
    fun `test a status reload leaves the proposal being read as it is`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val log = base.resolve("diff-calls.txt")
        try {
            standInCases(base,
                """  status) echo '{"packageInstalled":true,"proposals":[{"file":".saffron/proposals/a-saffron/b.json","feature":"features/a.saffron","scenario":"B","verified":true,"createdAt":"2026-11-30T00:00:00Z","narrative":"n"}]}' ;;""" +
                    "\n  diff) echo x >> '$log'; echo 'the diff' ;;")
            val tab = ProposalsTab(project, testRootDisposable)
            @Suppress("UNCHECKED_CAST")
            val list = UIUtil.findComponentOfType(tab, CheckBoxList::class.java) as CheckBoxList<StatusProposal>
            val details = UIUtil.findComponentOfType(tab, javax.swing.JTextArea::class.java)!!
            PlatformTestUtil.waitWithEventsDispatching("status", { list.itemsCount == 1 }, 60)
            list.selectedIndex = 0
            PlatformTestUtil.waitWithEventsDispatching("diff", { details.text.contains("the diff") }, 60)
            details.caretPosition = details.text.length
            val reading = details.caretPosition
            val text = details.text
            fun calls() = runCatching { Files.readAllLines(log).size }.getOrDefault(0)
            var blanked = false
            details.document.addDocumentListener(object : javax.swing.event.DocumentListener {
                override fun insertUpdate(e: javax.swing.event.DocumentEvent) {}
                override fun removeUpdate(e: javax.swing.event.DocumentEvent) { blanked = true }
                override fun changedUpdate(e: javax.swing.event.DocumentEvent) {}
            })
            repeat(2) { i ->
                SaffronStatusService.getInstance(project).refresh()
                // The diff loads again (the committed cache may have changed), reading the same.
                PlatformTestUtil.waitWithEventsDispatching("diff again", { calls() == i + 2 }, 60)
                val settle = System.currentTimeMillis() + 500
                while (System.currentTimeMillis() < settle) PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            }
            assertFalse("the details pane was emptied", blanked)
            assertEquals(text, details.text)
            assertEquals(reading, details.caretPosition)
            assertEquals(0, list.selectedIndex)
        } finally {
            base.resolve("node_modules").toFile().deleteRecursively(); Files.deleteIfExists(log)
        }
    }

    // Hidden, the tab never runs saffron runs (gh or az), when the project opens or on a checkout.
    fun `test a hidden CI Runs tab asks gh or az nothing`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val log = base.resolve("runs-calls.txt")
        try {
            standInCases(base, "  runs) echo x >> '$log'; echo '{\"provider\":\"github\",\"runs\":[]}' ;;")
            CiRunsTab(project, testRootDisposable, visible = { false })
            PlatformTestUtil.waitWithEventsDispatching("status", { SaffronStatusService.getInstance(project).latest.status != null }, 60)
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline && !Files.exists(log)) PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertFalse("saffron runs ran for a hidden tab", Files.exists(log))
        } finally {
            base.resolve("node_modules").toFile().deleteRecursively(); Files.deleteIfExists(log)
        }
    }

    // A run writes screenshots, traces, history lines and HTML reports all the time.
    fun `test what a run writes under saffron reloads no status, recordings and proposals do`() {
        listOf(
            "/p/.saffron/artifacts", "/p/.saffron/artifacts/buy-shoes/failure.jpg", "/p/.saffron/history.jsonl", "/p/.saffron/coverage/map.json",
            "/p/.saffron/reports/latest.html", "/p/.saffron/reports/run-download-1/b.zip", "/p/.saffron/reports/traces/a.zip",
        ).forEach { assertTrue(it, ai.saffron.jetbrains.ui.runOutput(it)) }
        listOf(
            "/p/.saffron/cache/a-saffron/b.json", "/p/.saffron/proposals/a-saffron/b.json", "/p/.saffron/reports/latest.json",
            "/p/.saffron/reports/imported.json", "/p/features/a.saffron", "/p/saffron.config.json",
        ).forEach { assertFalse(it, ai.saffron.jetbrains.ui.runOutput(it)) }
    }

    fun `test a screenshot folder written under artifacts reloads no status`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val log = base.resolve("status-calls.txt")
        try {
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            standInCases(base, "  status) echo x >> '$log'; echo '{\"packageInstalled\":true}' ;;")
            SaffronStatusService.getInstance(project).discoverRoots()
            ai.saffron.jetbrains.ui.SaffronPanel(project, testRootDisposable)
            fun calls() = runCatching { Files.readAllLines(log).size }.getOrDefault(0)
            PlatformTestUtil.waitWithEventsDispatching("status", { calls() >= 1 }, 60)
            val settle = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < settle) PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            // The .saffron folder is there from an earlier run: making it is a change the status follows.
            com.intellij.openapi.application.WriteAction.runAndWait<Throwable> {
                VfsUtil.createDirectoryIfMissing(com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base)!!, ".saffron")
            }
            val quiet = System.currentTimeMillis() + 2000
            while (System.currentTimeMillis() < quiet) PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val before = calls()
            com.intellij.openapi.application.WriteAction.runAndWait<Throwable> {
                val root = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base)!!
                VfsUtil.createDirectoryIfMissing(root, ".saffron/artifacts/buy-shoes")!!.createChildData(this, "failure.jpg")
            }
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline && calls() == before) PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals("an artifact write ran saffron status", before, calls())
        } finally {
            listOf("node_modules", ".saffron").forEach { base.resolve(it).toFile().deleteRecursively() }
            Files.deleteIfExists(log); Files.deleteIfExists(base.resolve("saffron.config.json"))
        }
    }

    // Without an install, npx runs the version the Saffron project's package.json declares, not the IDE root's.
    fun `test the language server runs the saffron-ai the Saffron project declares, and restarts on a new command`() {
        val base = Path.of(project.basePath!!)
        val app = base.resolve("app")
        try {
            Files.createDirectories(app.resolve("features"))
            Files.writeString(app.resolve("saffron.config.json"), "{}")
            Files.writeString(app.resolve("package.json"), """{"devDependencies":{"saffron-ai":"^1.5.0"}}""")
            SaffronStatusService.getInstance(project).discoverRoots()
            val lsp = SaffronLanguageServer(project).commandLine
            val run = ai.saffron.jetbrains.run.SaffronCommand.base(app.toString())
            assertEquals(run.parametersList.list, lsp.parametersList.list.dropLast(1))
            assertEquals("lsp", lsp.parametersList.list.last())
            // It still runs in the IDE root, where it finds nested projects.
            assertEquals(project.basePath, lsp.workDirectory?.path)
            assertFalse(SaffronLanguageServer.needsRestart(null, listOf("npx", "lsp")))
            assertFalse(SaffronLanguageServer.needsRestart(listOf("npx", "lsp"), listOf("npx", "lsp")))
            assertTrue(SaffronLanguageServer.needsRestart(listOf("npx", "lsp"), listOf("/app/node_modules/.bin/saffron", "lsp")))
        } finally {
            app.toFile().deleteRecursively()
            project.putUserData(SaffronLanguageServer.LAUNCHED, null)
        }
    }

    // saffron-ai 1.6.0 orphans a platform file of a scenario that now runs on one platform only.
    fun `test an orphan whose scenario dropped its platform says which`() {
        val status = Gson().fromJson("""{"orphans":[{"file":".saffron/cache/a-saffron/buy.android.json","kind":"cache","feature":"features/a.saffron","scenario":"Buy","reason":"platform-dropped","platform":"android"}]}""", ProjectStatus::class.java)
        assertEquals("the scenario no longer runs on android", ai.saffron.jetbrains.ui.orphanReason(status.orphans!!.single()))
        assertEquals("the scenario no longer runs on that platform", ai.saffron.jetbrains.ui.orphanReason(ai.saffron.jetbrains.ui.StatusOrphan(reason = "platform-dropped")))
        assertEquals("it names no scenario", ai.saffron.jetbrains.ui.orphanReason(ai.saffron.jetbrains.ui.StatusOrphan(reason = "unknown")))
    }

    fun `test the Files tab shows the Platform choice with a mobile block, offering the configured platforms, and keeps it`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val service = SaffronStatusService.getInstance(project)
        try {
            standInCases(base, "")
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), """{"mobile":{"android":{"apk":"a.apk"}}}""")
            Files.writeString(base.resolve("features/b.saffron"), "Feature: B\n  Scenario: S\n")
            service.discoverRoots()
            val panel = ai.saffron.jetbrains.ui.SaffronPanel(project, testRootDisposable)
            PlatformTestUtil.waitWithEventsDispatching("no Platform choice", { panel.platform.isVisible }, 60)
            assertEquals(listOf("", "android"), (0 until panel.platform.model.size).map { panel.platform.model.getElementAt(it) })
            panel.platform.selectedItem = "android"
            assertEquals("android", service.platform)
            assertEquals("android", PropertiesComponent.getInstance(project).getValue("ai.saffron.jetbrains.platform"))
            // Without a mobile block it is hidden, and the kept choice is passed nowhere.
            panel.showPlatforms(null)
            assertFalse(panel.platform.isVisible)
            assertEquals("android", service.platform)
        } finally {
            service.platform = ""
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    fun `test the Files tab offers the named environments, and Last Run says where the run was`() {
        if (SystemInfo.isWindows) return
        val base = Path.of(project.basePath!!)
        val service = SaffronStatusService.getInstance(project)
        try {
            standInCases(base, "")
            val status = base.resolve("status.json")
            Files.writeString(status, """{"packageInstalled":true,"environment":"dev","lastRun":{"environment":"staging","totals":{"green":1},"attention":[]}}""")
            Files.writeString(base.resolve("node_modules/.bin/saffron"), "#!/bin/sh\ncat '$status'\n")
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), """{"env":"dev","environments":{"dev":{},"staging":{}}}""")
            Files.writeString(base.resolve("features/b.saffron"), "Feature: B\n  Scenario: S\n")
            service.discoverRoots()
            val panel = ai.saffron.jetbrains.ui.SaffronPanel(project, testRootDisposable)
            val tab = LastRunTab(project, testRootDisposable)
            PlatformTestUtil.waitWithEventsDispatching("no Environment choice", { panel.environment.parent.isVisible && tab.ranOn.isVisible }, 60)
            assertEquals(listOf("", "dev", "staging"), (0 until panel.environment.model.size).map { panel.environment.model.getElementAt(it) })
            assertEquals("Ran on staging. Runs you start here use dev (Environment, in the Files tab)", tab.ranOn.text)
            panel.environment.selectedItem = "staging"
            assertEquals("staging", service.environmentFor(service.root))
            assertEquals("staging", panel.environment.selectedItem)
            assertEquals("Ran on staging", tab.ranOn.text)
            // The environments gone from the config, then back: the choice follows as soon as they are read, and is the one runs pass.
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            service.discoverRoots()
            PlatformTestUtil.waitWithEventsDispatching("still shown", { !panel.environment.parent.isVisible }, 10)
            assertEquals("", service.environmentFor(service.root))
            Files.writeString(base.resolve("saffron.config.json"), """{"env":"dev","environments":{"dev":{},"staging":{}}}""")
            service.discoverRoots()
            PlatformTestUtil.waitWithEventsDispatching("not shown again", { panel.environment.parent.isVisible }, 10)
            assertEquals("staging", panel.environment.selectedItem)
            assertEquals("staging", service.environmentFor(service.root))
        } finally {
            service.chooseEnvironment(service.root, "")
            Files.deleteIfExists(base.resolve("status.json"))
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    // saffron-ai after 1.6.0: totals carry unpricedSessions and tokensIncompleteSessions, absent when zero.
    fun `test a run's cost says how many sessions reported no price, and when token counts are a floor`() {
        val root = Files.createTempDirectory("saffron-unpriced").toRealPath()
        try {
            Files.createDirectories(root.resolve(".saffron/reports"))
            Files.writeString(root.resolve("saffron.config.json"), "{}")
            fun line(totals: String): String? {
                Files.writeString(root.resolve(".saffron/reports/latest.json"), """{"totals":{"green":1,"yellow":0,"red":0,$totals}}""")
                return SaffronProjectScan.scan(root.toString()).lastRun?.summary("")
            }
            assertEquals("Last run: 1 passed · 0 pending review · 0 failed · $1.23", line(""""aiCalls":3,"costUsd":1.23"""))
            assertEquals(
                "Last run: 1 passed · 0 pending review · 0 failed · $1.23, plus 2 sessions with no price reported · tokens incomplete for 1 stopped session",
                line(""""aiCalls":3,"costUsd":1.23,"unpricedSessions":2,"tokensIncompleteSessions":1"""),
            )
            // No price at all: "cost not reported" already says it.
            assertEquals("Last run: 1 passed · 0 pending review · 0 failed · cost not reported", line(""""aiCalls":3,"costUsd":0,"unpricedSessions":3"""))
            val ci = viewRows(Gson().fromJson(viewed.replace(""""costUsd":0.42}""", """"costUsd":0.42,"unpricedSessions":1}"""), RunView::class.java), null)
            assertEquals("14 AI calls · $0.42, plus 1 session with no price reported", node(ci[1]).detail)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
