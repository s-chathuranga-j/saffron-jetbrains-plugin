package ai.saffron.jetbrains

import com.intellij.util.execution.ParametersListUtil
import ai.saffron.jetbrains.run.SaffronCommand
import ai.saffron.jetbrains.run.SaffronConfigurationType
import ai.saffron.jetbrains.run.SaffronRunConfiguration
import ai.saffron.jetbrains.run.SaffronRunner
import ai.saffron.jetbrains.run.SaffronScenarioRun
import ai.saffron.jetbrains.run.SaffronSettingsEditor
import ai.saffron.jetbrains.ui.SaffronProjectScan
import ai.saffron.jetbrains.ui.SaffronRoots
import ai.saffron.jetbrains.ui.SaffronStatusService
import ai.saffron.jetbrains.ui.ProjectStatus
import ai.saffron.jetbrains.ui.StatusProposal
import com.google.gson.Gson
import com.intellij.execution.PsiLocation
import com.intellij.execution.Location
import com.intellij.execution.RunManager
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ThrowableRunnable
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JLabel

class SaffronRunConfigurationTest : BasePlatformTestCase() {

    fun `test a Run lens runs its scenario by name, in a configuration of its own that nothing else leaks into`() {
        val root = FileUtil.toSystemIndependentName(project.basePath!!)
        val runManager = RunManager.getInstance(project)
        val type = SaffronConfigurationType.INSTANCE
        // The user saved the lens's configuration once and gave it an environment.
        val saved = runManager.createConfiguration("Run 'Successful login'", type.factory)
        runManager.addConfiguration(saved)
        (saved.configuration as SaffronRunConfiguration).apply { paths = "features/login.saffron"; extraArgs = "--env staging" }
        // A template with switches of its own: none may reach a lens run.
        val template = runManager.getConfigurationTemplate(type.factory).configuration as SaffronRunConfiguration
        template.tags = "@smoke"; template.rerecord = true; template.extraArgs = "--workers 2"
        try {
            val first = SaffronScenarioRun.configuration(project, root, "features/login.saffron:Successful login", "Successful login", "run")
            val c = first.configuration as SaffronRunConfiguration
            assertNotSame(saved, first)
            assertEquals("Saffron: Run 'Successful login'", first.name)
            assertTrue(first.isTemporary)
            assertEquals(root, c.workingDirectory)
            assertEquals(listOf("run", "--", "features/login.saffron:Successful login"), SaffronCommand.arguments(c))
            assertSame(first, SaffronScenarioRun.configuration(project, root, "features/login.saffron:Successful login", "Successful login", "run"))
            assertSame(first, runManager.selectedConfiguration)
            // The saved one is the user's: still there, still running what it ran.
            assertSame(saved, runManager.findConfigurationByTypeAndName(type, "Run 'Successful login'"))
            assertEquals(listOf("run", "--env", "staging", "--", "features/login.saffron"), SaffronCommand.arguments(saved.configuration as SaffronRunConfiguration))
            // Replay only and Headed are configurations of their own.
            val replay = SaffronScenarioRun.configuration(project, root, "features/login.saffron:Successful login", "Successful login", "replay")
            val headed = SaffronScenarioRun.configuration(project, root, "features/login.saffron:Successful login", "Successful login", "headed")
            assertEquals("Run 'Successful login' (replay only)", replay.name)
            assertEquals(listOf("run", "--no-agent", "--", "features/login.saffron:Successful login"), SaffronCommand.arguments(replay.configuration as SaffronRunConfiguration))
            assertEquals(listOf("run", "--headed", "--", "features/login.saffron:Successful login"), SaffronCommand.arguments(headed.configuration as SaffronRunConfiguration))
        } finally {
            template.tags = ""; template.rerecord = false; template.extraArgs = ""
            runManager.getConfigurationSettingsList(type).forEach(runManager::removeConfiguration)
        }
    }

    fun `test a scenario is named by its name, or by its line when the runner would read the name as one`() {
        assertEquals("features/a.saffron:Login", SaffronScenarioRun.target("features/a.saffron", "Login", 3))
        assertEquals("features/a.saffron:3", SaffronScenarioRun.target("features/a.saffron", "42", 3))
        assertEquals("features/a.saffron:3", SaffronScenarioRun.target("features/a.saffron", "10:30", 3))
        assertEquals("features/a.saffron:3", SaffronScenarioRun.target("features/a.saffron", "", 3))
        // A name ending in a comma keeps it through the configuration's paths field.
        val paths = SaffronCommand.joinPaths(listOf("features/x.saffron:Pay, then ship,"))
        assertEquals(listOf("features/x.saffron:Pay, then ship,"), SaffronCommand.splitPaths(paths))
        assertEquals(listOf("a.saffron", "b.saffron"), SaffronCommand.splitPaths("a.saffron, b.saffron"))
        assertEquals("features/a.saffron:10:30 sharp", SaffronScenarioRun.target("features/a.saffron", "10:30 sharp", 3))
        // A name with ":" in it: the file ends at the first .saffron or .feature, as in the runner.
        assertEquals("features/a.saffron", SaffronScenarioRun.fileOf("features/a.saffron:Pay: then ship"))
        assertEquals("features/b.feature", SaffronScenarioRun.fileOf("features/b.feature:10:30 sharp"))
    }

    fun `test a tag line followed by a comment belongs to the scenario it tags, in the file's own language`() {
        val tagged = "Feature: F\n  Scenario: A\n    Given x\n\n  @smoke\n  # flaky on CI\n\n  Scenario: B\n"
        assertEquals(listOf("A" to 2, "A" to 2, "B" to 8, "B" to 8, "B" to 8, "B" to 8), (2..7).map { SaffronScenarioRun.scenarioAt(tagged, it) })
        // Italian keywords, an outline English does not know included: the scenario at the caret, and its duplicate counted.
        val italian = "# language: it\nFunzionalità: F\n  Scenario: Primo\n    Dato x\n  Schema dello scenario: Secondo\n    Dato <y>\n  Esempio: Secondo\n"
        assertEquals("Secondo" to 5, SaffronScenarioRun.scenarioAt(italian, 5))
        assertEquals("Primo" to 3, SaffronScenarioRun.scenarioAt(italian, 3))
        assertEquals(2, SaffronScenarioRun.named(italian, "Secondo"))
        assertEquals("Works" to 2, SaffronScenarioRun.scenarioAt("# language: en\nScenario: Works\n", 1))
        // A Rule's header and Background in the file's own language are no scenario.
        val german = "# language: de\nFunktionalität: F\n  Regel: Eins\n    Szenario: Erstes\n      Angenommen x\n  Regel: Zwei\n    Grundlage:\n      Angenommen y\n"
        assertEquals(null, SaffronScenarioRun.scenarioAt(german, 5))
        assertEquals(null, SaffronScenarioRun.scenarioAt(german, 7))
        assertEquals("Erstes" to 4, SaffronScenarioRun.scenarioAt(german, 4))
        // A Fixture's steps are no scenario's: the runner refuses a line in one.
        assertEquals(null, SaffronScenarioRun.scenarioAt("Feature: F\n  Scenario: A\n    Given x\n  Fixture: Signed in\n    Given I sign in\n", 4))
    }

    fun `test without an install, the version check reads the version package json pins npx to`() {
        assertEquals("0.9.7", SaffronCommand.lowerBound("0.9.7"))
        assertEquals("1.0.0", SaffronCommand.lowerBound("^1.0.0"))
        assertEquals("0.9.5", SaffronCommand.lowerBound("~0.9.5"))
        assertEquals("0.9.0", SaffronCommand.lowerBound(">=0.9.0"))
        assertEquals("0.9.0", SaffronCommand.lowerBound("0.9.*"))
        assertEquals("0.0.0", SaffronCommand.lowerBound("<1.0.0"))
        assertNull(SaffronCommand.lowerBound(""))
        assertNull(SaffronCommand.lowerBound("latest"))
        val dir = Files.createTempDirectory("saffron-npx")
        try {
            fun runs(spec: String?): Boolean {
                Files.writeString(dir.resolve("package.json"), if (spec == null) "{}" else """{"devDependencies":{"saffron-ai":"$spec"}}""")
                return SaffronScenarioRun.runnerRunsScenarios(dir.toString())
            }
            assertFalse(runs("^0.9.5"))
            assertFalse(runs("0.9.*"))
            assertTrue(runs("^0.9.8"))
            assertTrue(runs(">=1.0.0"))
            assertTrue(runs(null))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    fun `test the walk up for an install stops at the innermost IDE project holding the path`() {
        assertEquals("/work/app", SaffronCommand.topOf("/work/app/e2e", listOf("/work", "/work/app", "/other")))
        assertNull(SaffronCommand.topOf("/elsewhere", listOf("/work")))
    }

    fun `test a lens on a scenario of the same name in another file gets its own configuration`() {
        val root = FileUtil.toSystemIndependentName(project.basePath!!)
        val runManager = RunManager.getInstance(project)
        try {
            val a = SaffronScenarioRun.configuration(project, root, "features/a.saffron:Happy path", "Happy path", "run")
            val b = SaffronScenarioRun.configuration(project, root, "features/b.saffron:Happy path", "Happy path", "run")
            assertNotSame(a, b)
            assertEquals(listOf("Run 'Happy path'", "Run 'Happy path' in features/b.saffron"), listOf(a.name, b.name))
            // a's still runs a's scenario: its Run tab reruns what it ran.
            assertEquals(listOf("run", "--", "features/a.saffron:Happy path"), SaffronCommand.arguments(a.configuration as SaffronRunConfiguration))
            assertSame(b, SaffronScenarioRun.configuration(project, root, "features/b.saffron:Happy path", "Happy path", "run"))
        } finally {
            runManager.getConfigurationSettingsList(SaffronConfigurationType.INSTANCE).forEach(runManager::removeConfiguration)
        }
        // With a saved "Run 'Login'", the lenses reuse "Saffron: Run 'Login'": a second file's gets its own there too.
        val saved = runManager.createConfiguration("Run 'Login'", SaffronConfigurationType.INSTANCE.factory)
        runManager.addConfiguration(saved)
        try {
            val a = SaffronScenarioRun.configuration(project, root, "features/a.saffron:Login", "Login", "run")
            val b = SaffronScenarioRun.configuration(project, root, "features/b.saffron:Login", "Login", "run")
            assertEquals(listOf("Saffron: Run 'Login'", "Run 'Login' in features/b.saffron"), listOf(a.name, b.name))
            assertEquals(listOf("run", "--", "features/a.saffron:Login"), SaffronCommand.arguments(a.configuration as SaffronRunConfiguration))
        } finally {
            runManager.getConfigurationSettingsList(SaffronConfigurationType.INSTANCE).forEach(runManager::removeConfiguration)
        }
        // Three nested projects with the same file: each its own, and running one again reuses its own.
        try {
            val made = listOf("a", "b", "c").map { SaffronScenarioRun.configuration(project, "$root/apps/$it", "features/login.saffron:Login", "Login", "run") }
            assertEquals(listOf("Run 'Login'", "Run 'Login' in features/login.saffron", "Run 'Login' in apps/c/features/login.saffron"), made.map { it.name })
            assertEquals(listOf("$root/apps/a", "$root/apps/b", "$root/apps/c"), made.map { (it.configuration as SaffronRunConfiguration).workingDirectory })
            assertSame(made[1], SaffronScenarioRun.configuration(project, "$root/apps/b", "features/login.saffron:Login", "Login", "run"))
            assertEquals("$root/apps/b", (made[1].configuration as SaffronRunConfiguration).workingDirectory)
        } finally {
            runManager.getConfigurationSettingsList(SaffronConfigurationType.INSTANCE).forEach(runManager::removeConfiguration)
        }
    }

    fun `test the scenario at a line is the one whose block holds it`() {
        val text = listOf(
            "Feature: Login", //           0
            "  Background:", //            1
            "    Given I am on the page", // 2
            "  @smoke", //                 3
            "  Scenario: Works", //        4
            "    Given a doc string", //   5
            "      \"\"\"", //              6
            "      Scenario: Quoted", //   7
            "      \"\"\"", //              8
            "  Scenario Outline: Roles", // 9
            "    Examples:", //            10
            "      | role |", //           11
            "  StepSet: Login", //         12
            "    Given x", //              13
        ).joinToString("\n")
        val at = (0..13).map { SaffronScenarioRun.scenarioAt(text, it) }
        assertEquals(listOf(null, null, null), at.subList(0, 3))
        // A tag line belongs to the scenario it tags; a doc string's text is not a scenario.
        assertEquals(List(6) { "Works" to 5 }, at.subList(3, 9))
        assertEquals(List(3) { "Roles" to 10 }, at.subList(9, 12))
        assertEquals(listOf(null, null), at.subList(12, 14))
    }

    fun `test right-click Run in the editor runs the scenario at the caret, and the whole file outside one`() {
        val base = Path.of(project.basePath!!)
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/login.saffron"), "Feature: Login\n\nScenario: Works\n    Given I am on the login page\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base.resolve("features/login.saffron"))!!
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            myFixture.configureFromExistingVirtualFile(vf)
            fun offeredAt(line: Int): SaffronRunConfiguration {
                myFixture.editor.caretModel.moveToLogicalPosition(com.intellij.openapi.editor.LogicalPosition(line, 0))
                val dataContext = SimpleDataContext.builder()
                    .add(CommonDataKeys.PROJECT, project)
                    .add(CommonDataKeys.EDITOR, myFixture.editor)
                    .add(Location.DATA_KEY, PsiLocation(myFixture.file))
                    .build()
                val context = ConfigurationContext.getFromContext(dataContext, ActionPlaces.UNKNOWN)
                return (context.configurationsFromContext ?: emptyList()).mapNotNull { it.configuration as? SaffronRunConfiguration }.single()
            }
            val inScenario = offeredAt(3)
            assertEquals("Run 'Works'", inScenario.name)
            assertEquals("features/login.saffron:Works", inScenario.paths)
            val inHeader = offeredAt(0)
            assertEquals("Run login.saffron", inHeader.name)
            assertEquals("features/login.saffron", inHeader.paths)
            // The lens's Replay only configuration has the same paths, and is not what a plain right-click Run reuses.
            val replay = SaffronScenarioRun.configuration(project, FileUtil.toSystemIndependentName(base.toString()), "features/login.saffron:Works", "Works", "replay")
            myFixture.editor.caretModel.moveToLogicalPosition(com.intellij.openapi.editor.LogicalPosition(3, 0))
            val inWorks = SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.EDITOR, myFixture.editor)
                .add(Location.DATA_KEY, PsiLocation(myFixture.file))
                .build()
            assertNotSame(replay, ConfigurationContext.getFromContext(inWorks, ActionPlaces.UNKNOWN).findExisting())
            RunManager.getInstance(project).removeConfiguration(replay)
            // A runner from before scenario targets: the whole file, as before. Its version is the one the status gave,
            // never read from the disk on a context evaluation: an install on disk alone changes nothing.
            Files.createDirectories(base.resolve("node_modules/saffron-ai"))
            Files.writeString(base.resolve("node_modules/saffron-ai/package.json"), """{"version":"0.9.7"}""")
            assertEquals("features/login.saffron:Works", offeredAt(3).paths)
            if (!SystemInfo.isWindows) {
                val bin = base.resolve("node_modules/.bin/saffron")
                Files.createDirectories(bin.parent)
                Files.writeString(bin, "#!/bin/sh\necho '{\"packageInstalled\":true,\"version\":\"0.9.7\"}'\n")
                bin.toFile().setExecutable(true)
                SaffronStatusService.getInstance(project).refresh()
                com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("status", { SaffronStatusService.getInstance(project).latest.status?.version == "0.9.7" }, 60)
                assertEquals("features/login.saffron", offeredAt(3).paths)
                // The service outlives the test: leave it with a status other tests run scenarios under.
                Files.writeString(bin, "#!/bin/sh\necho '{\"packageInstalled\":true,\"version\":\"1.6.0\"}'\n")
                SaffronStatusService.getInstance(project).refresh()
                com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("status", { SaffronStatusService.getInstance(project).latest.status?.version == "1.6.0" }, 60)
            }
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    fun `test right-click Run on a scenario whose name the file has twice runs it by line`() {
        val base = Path.of(project.basePath!!)
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/twice.saffron"), "Feature: T\n\nScenario: Same\n  Given a\n\nScenario: Same\n  Given b\n\nScenario: Other\n  Given c\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base.resolve("features/twice.saffron"))!!
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            myFixture.configureFromExistingVirtualFile(vf)
            fun offeredAt(line: Int): SaffronRunConfiguration {
                myFixture.editor.caretModel.moveToLogicalPosition(com.intellij.openapi.editor.LogicalPosition(line, 0))
                val dataContext = SimpleDataContext.builder()
                    .add(CommonDataKeys.PROJECT, project)
                    .add(CommonDataKeys.EDITOR, myFixture.editor)
                    .add(Location.DATA_KEY, PsiLocation(myFixture.file))
                    .build()
                val context = ConfigurationContext.getFromContext(dataContext, ActionPlaces.UNKNOWN)
                return (context.configurationsFromContext ?: emptyList()).mapNotNull { it.configuration as? SaffronRunConfiguration }.single()
            }
            // The runner's name selector would take the first "Same": each one runs by its line.
            assertEquals("features/twice.saffron:3", offeredAt(3).paths)
            assertEquals("features/twice.saffron:6", offeredAt(6).paths)
            assertEquals("features/twice.saffron:Other", offeredAt(9).paths)
            assertEquals(2, SaffronScenarioRun.named("Scenario: Same\n\"\"\"\nScenario: Other\n\"\"\"\nScenario: Same\n", "Same"))
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
        }
    }

    fun `test right-click Run on a by-line scenario is not another scenario's configuration that had its line`() {
        val base = Path.of(project.basePath!!)
        val runManager = RunManager.getInstance(project)
        val file = base.resolve("features/years.saffron")
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(file, "Feature: Y\n\nScenario: 2024\n  Given a\n\nScenario: 2025\n  Given b\n")
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val settings = contextAt(vf, 3).configuration!!
            runManager.addConfiguration(settings)
            // The blocks swapped: right-click on 2025, now on line 3, is not the 2024 configuration, and that one runs 2024.
            Files.writeString(file, "Feature: Y\n\nScenario: 2025\n  Given b\n\nScenario: 2024\n  Given a\n")
            com.intellij.openapi.vfs.VfsUtil.markDirtyAndRefresh(false, false, false, vf)
            com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().reloadFiles(vf)
            val found = contextAt(vf, 3).findExisting()
            assertTrue(found?.name, found == null || found.name == "Run '2025'")
            assertEquals("features/years.saffron:6", SaffronCommand.forConfiguration(settings.configuration as SaffronRunConfiguration).parametersList.list.last())
        } finally {
            runManager.getConfigurationSettingsList(SaffronConfigurationType.INSTANCE).forEach(runManager::removeConfiguration)
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
        }
    }

    fun `test a by-line target whose scenario is gone refuses to run, and the stored scenario is cleared where paths are set anew`() {
        val base = Path.of(project.basePath!!)
        val file = base.resolve("features/twice.saffron")
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(file, "Feature: T\n\nScenario: Same\n  Given a\n\nScenario: Same\n  Given b\n")
            val root = FileUtil.toSystemIndependentName(base.toString())
            // A name ending in a time is a name: nothing stored to move it to a line.
            assertEquals(-1, (SaffronScenarioRun.configuration(project, root, "features/twice.saffron:Checkout at 10:30", "Checkout at 10:30", "run").configuration as SaffronRunConfiguration).scenarioIndex)
            // The lens's second "Same": its place among that name's, from the file on disk.
            assertEquals(1, SaffronScenarioRun.indexOnDisk(root, "features/twice.saffron:6", "Same"))
            val lens = SaffronScenarioRun.configuration(project, root, "features/twice.saffron:6", "Same", "run", 1)
            val c = lens.configuration as SaffronRunConfiguration
            Files.writeString(file, "Feature: T\n\nScenario: Same\n  Given a\n")
            assertThrows(com.intellij.execution.ExecutionException::class.java, "Scenario 'Same' is no longer in features/twice.saffron", ThrowableRunnable<Throwable> { SaffronCommand.forConfiguration(c) })
            // A by-name run reuses the slot: nothing of the by-line one carries in.
            SaffronRunner.prepare(project, lens.name) { it.paths = "features/twice.saffron" }
            assertEquals(-1, c.scenarioIndex)
            assertEquals(listOf("run", "--", "features/twice.saffron"), SaffronCommand.forConfiguration(c).parametersList.list.takeLast(3))
            // Paths typed by hand run as typed.
            c.scenario = "Same"; c.scenarioIndex = 0; c.paths = "features/twice.saffron:3"
            val editor = SaffronSettingsEditor()
            Disposer.register(testRootDisposable, editor)
            editor.resetFrom(c)
            editor.applyTo(c)
            assertEquals(0, c.scenarioIndex)
            UIUtil.findComponentsOfType(editor.component, com.intellij.ui.components.JBTextField::class.java).first { it.text == "features/twice.saffron:3" }.text = "features/twice.saffron:4"
            editor.applyTo(c)
            assertEquals(-1, c.scenarioIndex)
            assertEquals("features/twice.saffron:4", SaffronCommand.forConfiguration(c).parametersList.list.last())
        } finally {
            RunManager.getInstance(project).let { m -> m.getConfigurationSettingsList(SaffronConfigurationType.INSTANCE).forEach(m::removeConfiguration) }
            base.resolve("features").toFile().deleteRecursively()
        }
    }

    fun `test right-click Run on a scenario with no name finds its configuration again and follows its line`() {
        val base = Path.of(project.basePath!!)
        val runManager = RunManager.getInstance(project)
        val file = base.resolve("features/unnamed.saffron")
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(file, "Feature: U\n\nScenario:\n  Given a\n")
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val settings = contextAt(vf, 3).configuration!!
            runManager.addConfiguration(settings)
            assertSame(settings, contextAt(vf, 3).findExisting())
            Files.writeString(file, "Feature: U\n\n# a note\nScenario:\n  Given a\n")
            assertEquals("features/unnamed.saffron:4", SaffronCommand.forConfiguration(settings.configuration as SaffronRunConfiguration).parametersList.list.last())
        } finally {
            runManager.getConfigurationSettingsList(SaffronConfigurationType.INSTANCE).forEach(runManager::removeConfiguration)
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
        }
    }

    /** The configurations right-click Run offers in [file]'s editor at a 0-based [line], or on the file itself (no editor) when [line] is null. */
    private fun contextAt(file: com.intellij.openapi.vfs.VirtualFile, line: Int?): ConfigurationContext {
        // The Saffron projects as the IDE finds them at open and on a config change: right-click Run reads only those.
        ai.saffron.jetbrains.ui.SaffronStatusService.getInstance(project).discoverRoots()
        val builder = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project)
        if (line != null) {
            myFixture.configureFromExistingVirtualFile(file)
            myFixture.editor.caretModel.moveToLogicalPosition(com.intellij.openapi.editor.LogicalPosition(line, 0))
            builder.add(CommonDataKeys.EDITOR, myFixture.editor).add(Location.DATA_KEY, PsiLocation(myFixture.file))
        } else {
            builder.add(Location.DATA_KEY, PsiLocation(PsiManager.getInstance(project).findFile(file)!!))
        }
        return ConfigurationContext.getFromContext(builder.build(), ActionPlaces.UNKNOWN)
    }

    // Right-click Run is a plain run: it takes no saved configuration with extra arguments, and a new one takes none of
    // the template's switches (saffron run --rerecord --workers 4).
    fun `test right-click Run never reuses a configuration with extra arguments`() {
        val base = Path.of(project.basePath!!)
        val runManager = RunManager.getInstance(project)
        val type = SaffronConfigurationType.INSTANCE
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/login.saffron"), "Feature: Login\n\nScenario: Works\n    Given x\n")
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base.resolve("features/login.saffron"))!!
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val nightly = runManager.createConfiguration("Nightly re-record", type.factory)
            (nightly.configuration as SaffronRunConfiguration).apply {
                command = "run"; workingDirectory = FileUtil.toSystemIndependentName(base.toString()); paths = "features/login.saffron"; extraArgs = "--rerecord --headed"
            }
            runManager.addConfiguration(nightly)
            assertNotSame(nightly, contextAt(vf, null).findExisting())
        } finally {
            runManager.getConfigurationSettingsList(type).forEach(runManager::removeConfiguration)
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
        }
    }

    fun `test right-click Run takes none of the template's switches`() {
        val base = Path.of(project.basePath!!)
        val runManager = RunManager.getInstance(project)
        val type = SaffronConfigurationType.INSTANCE
        val template = runManager.getConfigurationTemplate(type.factory).configuration as SaffronRunConfiguration
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/login.saffron"), "Feature: Login\n\nScenario: Works\n    Given x\n")
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base.resolve("features/login.saffron"))!!
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            template.rerecord = true; template.headed = true; template.replayOnly = true; template.tags = "@smoke"; template.extraArgs = "--workers 4"
            val offered = (contextAt(vf, null).configurationsFromContext ?: emptyList()).mapNotNull { it.configuration as? SaffronRunConfiguration }.single()
            assertEquals(listOf("run", "--", "features/login.saffron"), SaffronCommand.arguments(offered))
        } finally {
            template.rerecord = false; template.headed = false; template.replayOnly = false; template.tags = ""; template.extraArgs = ""
            runManager.getConfigurationSettingsList(type).forEach(runManager::removeConfiguration)
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
        }
    }

    // A scenario the runner selects by line (a name it reads as lines, or one the file has twice) is found again by its
    // name: stored as file:LINE, Rerun after an edit above it would run whichever block owns that line.
    fun `test a by-line scenario target follows its scenario when lines move`() {
        val base = Path.of(project.basePath!!)
        val runManager = RunManager.getInstance(project)
        val file = base.resolve("features/years.saffron")
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(file, "Feature: Y\n\nScenario: 2024\n  Given a\n\nScenario: 2025\n  Given b\n")
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val settings = contextAt(vf, 3).configuration!!
            runManager.addConfiguration(settings)
            val c = settings.configuration as SaffronRunConfiguration
            assertEquals("Run '2024'", c.name)
            assertEquals("features/years.saffron:3", c.paths)
            // Two lines added above it: the run targets the scenario where it is now.
            Files.writeString(file, "Feature: Y\n\n# a note\n# another\nScenario: 2024\n  Given a\n\nScenario: 2025\n  Given b\n")
            assertEquals("features/years.saffron:5", SaffronCommand.forConfiguration(c).parametersList.list.last())
            // The same for a Run lens's configuration of a by-line target.
            val lens = SaffronScenarioRun.configuration(project, FileUtil.toSystemIndependentName(base.toString()), "features/years.saffron:5", "2024", "run")
            Files.writeString(file, "Feature: Y\n\n# a note\n# another\n\nScenario: 2024\n  Given a\n\nScenario: 2025\n  Given b\n")
            assertEquals("features/years.saffron:6", SaffronCommand.forConfiguration(lens.configuration as SaffronRunConfiguration).parametersList.list.last())
        } finally {
            runManager.getConfigurationSettingsList(SaffronConfigurationType.INSTANCE).forEach(runManager::removeConfiguration)
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
        }
    }

    fun `test the runner is found in a folder above the project, and npx is pinned to the declared range`() {
        val top = Files.createTempDirectory("saffron-up").toRealPath()
        try {
            val app = top.resolve("apps/web")
            Files.createDirectories(app)
            val t = top.toString()
            assertNull(SaffronCommand.localBinary(app.toString(), t))
            assertNull(SaffronCommand.installedVersion(app.toString(), t))
            assertEquals("saffron-ai", SaffronCommand.npxPackage(app.toString(), t))
            // The root's package.json declares the range: npx runs that, not the newest.
            Files.writeString(top.resolve("package.json"), """{"devDependencies":{"saffron-ai":"^1.0.0"}}""")
            assertEquals("saffron-ai@^1.0.0", SaffronCommand.npxPackage(app.toString(), t))
            Files.writeString(top.resolve("package.json"), """{"dependencies":{"saffron-ai":"file:../saffron"}}""")
            assertEquals("saffron-ai", SaffronCommand.npxPackage(app.toString(), t))
            // Installed in the monorepo's root: found from the nested project, as Node finds it.
            Files.createDirectories(top.resolve("node_modules/saffron-ai"))
            Files.writeString(top.resolve("node_modules/saffron-ai/package.json"), """{"version":"1.0.1"}""")
            assertEquals("1.0.1", SaffronCommand.installedVersion(app.toString(), t))
            if (!SystemInfo.isWindows) {
                val bin = top.resolve("node_modules/.bin/saffron")
                Files.createDirectories(bin.parent)
                Files.writeString(bin, "#!/bin/sh\n")
                bin.toFile().setExecutable(true)
                assertEquals(bin, SaffronCommand.localBinary(app.toString(), t))
                // Never above the IDE project's folder.
                assertNull(SaffronCommand.localBinary(app.toString(), app.toString()))
            }
        } finally {
            top.toFile().deleteRecursively()
        }
    }

    fun `test scenario counts read the file's language and skip doc strings`() {
        val italian = listOf("# language: it", "Funzionalità: F", "  Scenario: Primo", "    Dato x", "  Schema dello scenario: Secondo", "    Dato <y>", "    Esempi:")
        assertEquals(2 to 0, SaffronProjectScan.count(italian))
        val quoted = listOf("Feature: F", "Scenario: A", "  Given a doc string", "    \"\"\"", "    Scenario: Quoted", "    StepSet: Quoted", "    \"\"\"", "StepSet: S")
        assertEquals(1 to 1, SaffronProjectScan.count(quoted))
    }

    fun `test a fence in a description is text, as the runner reads it`() {
        // A Feature's description quoting a name: the runner opens no doc string there, so both scenarios count and run.
        val described = listOf("Feature: Orders", "  \"\"\"Orders\"\"\" lists every order", "  Scenario: A", "    Given x", "  Scenario: B", "    Given y")
        assertEquals(2 to 0, SaffronProjectScan.count(described))
        assertEquals("B" to 5, SaffronScenarioRun.scenarioAt(described.joinToString("\n"), 5))
        // An Examples description too; a doc string after a StepSet invocation still hides its text.
        val outline = listOf("Feature: F", "  Scenario Outline: O", "    Given <a>", "    Examples:", "      ```notes```", "      | a |", "      | 1 |", "  Scenario: After", "    StepSet Login", "      \"\"\"", "      Scenario: Quoted", "      \"\"\"")
        assertEquals(2 to 0, SaffronProjectScan.count(outline))
        assertEquals("After" to 8, SaffronScenarioRun.scenarioAt(outline.joinToString("\n"), 10))
        // In the file's own language: an Italian step opens one.
        val italian = listOf("# language: it", "Funzionalità: F", "  Scenario: Primo", "    Dato x", "      \"\"\"", "      Scenario: Quoted", "      \"\"\"")
        assertEquals(1 to 0, SaffronProjectScan.count(italian))
    }

    fun `test the language comment is read whole, as Gherkin reads it`() {
        assertEquals("fr", SaffronProjectScan.languageOf(listOf("# language: fr  ")))
        assertEquals("en-pirate", SaffronProjectScan.languageOf(listOf("#language:en-pirate")))
        // A byte order mark and a no-break space are spaces, as the runner's JavaScript reads them.
        assertEquals("fr", SaffronProjectScan.languageOf(listOf("\uFEFF# language: fr", "Fonctionnalité: F")))
        assertEquals("fr", SaffronProjectScan.languageOf(listOf("# language: fr\u00A0")))
        // Anything after the language makes it no language comment: English, as the runner parses it.
        assertNull(SaffronProjectScan.languageOf(listOf("# language: it, then en")))
        assertEquals(1 to 0, SaffronProjectScan.count(listOf("# language: it, then en", "Feature: F", "  Scenario: A", "  Schema dello scenario: B")))
    }

    fun `test a file the runner cannot parse is listed as running nothing`() {
        val outline = ai.saffron.jetbrains.ui.SaffronFile("features/a.saffron", 1, 0)
        assertEquals("features/a.saffron   1 scenario", ai.saffron.jetbrains.ui.fileLabel(outline, false))
        // An outline whose Examples have a header and no rows: saffron-ai refuses the file, so it runs no scenario.
        assertEquals("features/a.saffron   does not parse, runs nothing", ai.saffron.jetbrains.ui.fileLabel(outline, true))
    }

    // A broken recording is not an unrecorded one: the runner's next run fails it.
    fun `test a recording the runner cannot read is named on its file's row, with the reason`() {
        val f = fixture().features[0]
        val unreadable = f.scenarios.filter { it.cacheState == "invalid" }
        assertEquals(listOf("Login errors"), unreadable.map { it.name })
        assertEquals(
            "features/login.saffron   2 scenarios, a recording cannot be read (\"Login errors\": steps[0].actions: expected an array). The next run fails it: fix the file, or re-record with saffron run --rerecord.",
            ai.saffron.jetbrains.ui.fileLabel(ai.saffron.jetbrains.ui.SaffronFile("features/login.saffron", 2, 0), false, unreadable),
        )
        // One a newer saffron-ai wrote: recording it again with this one would lose what that one keeps.
        val newer = unreadable.map { com.google.gson.Gson().fromJson("""{"name":"${it.name}","cacheState":"invalid","cacheProblem":"is schema version 29; this saffron-ai reads versions 1 to 28. Update saffron-ai to the release that wrote it"}""", it.javaClass) }
        assertEquals(
            "features/login.saffron   2 scenarios, a recording cannot be read (\"Login errors\": is schema version 29; this saffron-ai reads versions 1 to 28. Update saffron-ai to the release that wrote it). The next run fails it: update saffron-ai (npm i -D saffron-ai@latest), as a newer release wrote it.",
            ai.saffron.jetbrains.ui.fileLabel(ai.saffron.jetbrains.ui.SaffronFile("features/login.saffron", 2, 0), false, newer),
        )
        // After a platform's name, and beside a broken one: each is told its own way out.
        val onIos = newer.map { com.google.gson.Gson().fromJson("""{"name":"Login on iOS","cacheState":"invalid","cacheProblem":"on ios: is schema version 29; this saffron-ai reads versions 1 to 28. Update saffron-ai to the release that wrote it"}""", it.javaClass) }
        assertTrue(ai.saffron.jetbrains.ui.fileLabel(ai.saffron.jetbrains.ui.SaffronFile("features/login.saffron", 2, 0), false, onIos).endsWith("The next run fails it: update saffron-ai (npm i -D saffron-ai@latest), as a newer release wrote it."))
        assertTrue(ai.saffron.jetbrains.ui.fileLabel(ai.saffron.jetbrains.ui.SaffronFile("features/login.saffron", 2, 0), false, unreadable + onIos).endsWith("The next run fails them: fix the file, or re-record with saffron run --rerecord, and update saffron-ai (npm i -D saffron-ai@latest) for the 1 a newer release wrote."))
    }

    fun `test a Run lens works while the IDE indexes`() {
        assertTrue(ActionManager.getInstance().getAction("saffron.runScenario") is com.intellij.openapi.project.DumbAware)
    }

    fun `test LSP4IJ finds the action a Run lens names`() {
        assertTrue(ActionManager.getInstance().getAction("saffron.runScenario") is SaffronRunScenarioAction)
    }

    fun `test a Run lens's argument reads into the action's model`() {
        // As lsp4j hands it over: the arguments are JSON elements.
        val lens = org.eclipse.lsp4j.Command(
            "Replay only",
            "saffron.runScenario",
            listOf(com.google.gson.JsonParser.parseString("""{"root":"/p","target":"features/login.saffron:Successful login","scenario":"Successful login","mode":"replay"}""")),
        )
        val make = com.redhat.devtools.lsp4ij.commands.LSPCommand::class.java
            .getDeclaredConstructor(org.eclipse.lsp4j.Command::class.java, ClassLoader::class.java)
            .apply { isAccessible = true }
        val argument = make.newInstance(lens, javaClass.classLoader).getArgumentAt(0, RunScenarioArgument::class.java)
        assertEquals(listOf("/p", "features/login.saffron:Successful login", "Successful login", "replay"), listOf(argument?.root, argument?.target, argument?.scenario, argument?.mode))
        // An older runner, or a browser scenario, names no platforms.
        assertNull(argument?.platforms)
        // saffron-ai 1.6.3 names an @mobile scenario's platforms this project sets up.
        val device = org.eclipse.lsp4j.Command(
            "▶ Run scenario",
            "saffron.runScenario",
            listOf(com.google.gson.JsonParser.parseString("""{"root":"/p","target":"features/shop.saffron:Buy","scenario":"Buy","mode":"run","platforms":["ios","android"]}""")),
        )
        assertEquals(listOf("ios", "android"), make.newInstance(device, javaClass.classLoader).getArgumentAt(0, RunScenarioArgument::class.java)?.platforms)
    }

    fun `test a Run lens on a scenario of both platforms asks which with All picked, and runs each in a configuration of its own`() {
        // All picked: two platforms are asked between, both passing no --platform; one runs on it alone.
        assertEquals(listOf("ios", "android", ""), SaffronScenarioRun.lensPlatforms("", listOf("ios", "android")))
        assertEquals(listOf("Run on iOS", "Run on Android", "Run on both"), listOf("ios", "android", "").map(SaffronScenarioRun::lensPlatformLabel))
        assertEquals(listOf("android"), SaffronScenarioRun.lensPlatforms("", listOf("android")))
        // As before: an older runner or a browser scenario (no platforms), and a project choice of iOS or Android (platformOnDisk).
        assertNull(SaffronScenarioRun.lensPlatforms("", null))
        assertNull(SaffronScenarioRun.lensPlatforms("", emptyList()))
        assertNull(SaffronScenarioRun.lensPlatforms("ios", listOf("ios", "android")))
        // A platform this plugin does not know is never passed on.
        assertNull(SaffronScenarioRun.lensPlatforms("", listOf("tvos")))
        withPlatformProject("""{"mobile":{"ios":{"bundleId":"a","device":"P"},"android":{"apk":"a.apk"}}}""") { base ->
            val root = FileUtil.toSystemIndependentName(base.toString())
            fun lens(platform: String) = SaffronScenarioRun.configuration(project, root, "features/p.saffron:Both", "Both", "run", platform = platform)
            val ios = lens("ios")
            val android = lens("android")
            val both = lens("")
            // Each Run tab reruns what it ran: a run on Android does not rewrite the iOS one.
            assertEquals(listOf("Run 'Both' on iOS", "Run 'Both' on Android", "Run 'Both'"), listOf(ios, android, both).map { it.name })
            assertEquals(listOf("run", "--platform", "ios", "--", "features/p.saffron:Both"), SaffronCommand.arguments(ios.configuration as SaffronRunConfiguration))
            assertEquals(listOf("run", "--platform", "android", "--", "features/p.saffron:Both"), SaffronCommand.arguments(android.configuration as SaffronRunConfiguration))
            assertEquals(listOf("run", "--", "features/p.saffron:Both"), SaffronCommand.arguments(both.configuration as SaffronRunConfiguration))
            assertSame(ios, lens("ios"))
        }
    }

    fun `test a lens run is named for a platform only on a device scenario, and never takes over another platform's configuration`() = withPlatformProject("""{"mobile":{"ios":{"bundleId":"a","device":"P"},"android":{"apk":"a.apk"}}}""") { base ->
        val root = FileUtil.toSystemIndependentName(base.toString())
        fun args(s: com.intellij.execution.RunnerAndConfigurationSettings) = SaffronCommand.arguments(s.configuration as SaffronRunConfiguration)
        // The platforms a lens names make it a device scenario's: a browser or API scenario's names none, nor does an older runner's.
        assertEquals("ios", SaffronScenarioRun.lensNamedPlatform(listOf("ios", "android"), "ios"))
        assertEquals("", SaffronScenarioRun.lensNamedPlatform(listOf("ios", "android"), ""))
        assertEquals("", SaffronScenarioRun.lensNamedPlatform(null, "ios"))
        assertEquals("", SaffronScenarioRun.lensNamedPlatform(emptyList(), "ios"))
        // A browser scenario with the Platform choice on iOS: still passed, never claimed in the name.
        val web = SaffronScenarioRun.configuration(project, root, "features/p.saffron:Web", "Web", "run", platform = "ios", named = SaffronScenarioRun.lensNamedPlatform(null, "ios"))
        assertEquals("Run 'Web'", web.name)
        assertEquals(listOf("run", "--platform", "ios", "--", "features/p.saffron:Web"), args(web))
        // An iOS run under the plain name (an older runner's lens) is not rewritten by a run on both: its Run tab reruns iOS.
        val ios = SaffronScenarioRun.configuration(project, root, "features/p.saffron:Both", "Both", "run", platform = "ios", named = "")
        val both = SaffronScenarioRun.configuration(project, root, "features/p.saffron:Both", "Both", "run")
        assertNotSame(ios, both)
        assertEquals("Run 'Both' in features/p.saffron", both.name)
        assertEquals(listOf("run", "--platform", "ios", "--", "features/p.saffron:Both"), args(ios))
        assertEquals(listOf("run", "--", "features/p.saffron:Both"), args(both))
        assertSame(ios, SaffronScenarioRun.configuration(project, root, "features/p.saffron:Both", "Both", "run", platform = "ios", named = ""))
    }

    private fun newConfiguration(name: String = "t"): SaffronRunConfiguration {
        val type = SaffronConfigurationType.INSTANCE
        val settings = RunManager.getInstance(project).createConfiguration(name, type.factory)
        return settings.configuration as SaffronRunConfiguration
    }

    fun `test the Saffron configuration type is registered`() {
        val type = ConfigurationTypeUtil.findConfigurationType(SaffronConfigurationType::class.java)
        assertEquals("Saffron", type.displayName)
        assertTrue(type.factory.createTemplateConfiguration(project) is SaffronRunConfiguration)
    }

    fun `test a path with a space stays one argument`() {
        val c = newConfiguration()
        c.command = "run"
        // What the plugin writes for a ticked or right-clicked file.
        c.paths = SaffronCommand.joinPaths(listOf("features/order checkout.saffron", "features/login.saffron"))
        assertEquals(
            listOf("run", "--", "features/order checkout.saffron", "features/login.saffron"),
            SaffronCommand.arguments(c),
        )
        // What a person types: quotes keep the path whole, a comma inside a name survives.
        c.paths = "\"features/order checkout.saffron\" features/a,b.saffron"
        assertEquals(
            listOf("run", "--", "features/order checkout.saffron", "features/a,b.saffron"),
            SaffronCommand.arguments(c),
        )
        // A file whose name starts with a dash is a file, never an option.
        c.paths = "-wip.saffron"
        assertEquals(listOf("run", "--", "-wip.saffron"), SaffronCommand.arguments(c))
    }

    fun `test run arguments follow the CLI flags`() {
        val c = newConfiguration()
        c.command = "run"
        c.paths = "features/login.saffron, features/checkout"
        c.tags = "@smoke"
        c.replayOnly = true
        c.headed = true
        c.rerecord = true
        c.extraArgs = "--strict --workers 4"
        assertEquals(
            listOf("run", "--filter", "@smoke", "--headed", "--rerecord", "--strict", "--workers", "4", "--", "features/login.saffron", "features/checkout"),
            SaffronCommand.arguments(c),
        )
        assertEquals("saffron run --filter @smoke --headed --rerecord --strict --workers 4 -- features/login.saffron features/checkout", c.suggestedName())
        // Both ticked never send --no-agent --rerecord, which the runner refuses (exit 2). Replay only alone still sends --no-agent.
        c.rerecord = false
        assertEquals(listOf("run", "--filter", "@smoke", "--no-agent", "--headed", "--strict", "--workers", "4", "--", "features/login.saffron", "features/checkout"), SaffronCommand.arguments(c))
    }

    fun `test report and accept ignore the run-only fields`() {
        val c = newConfiguration()
        c.command = "report"; c.paths = "x"; c.tags = "@y"; c.replayOnly = true
        assertEquals(listOf("report"), SaffronCommand.arguments(c))
        c.command = "accept"; c.paths = ""
        assertEquals(listOf("accept", "--all"), SaffronCommand.arguments(c))
        c.command = "accept"; c.paths = ".saffron/proposals/a/b.json .saffron/proposals/a/c.json"
        assertEquals(listOf("accept", ".saffron/proposals/a/b.json", ".saffron/proposals/a/c.json"), SaffronCommand.arguments(c))
        c.command = "reject"; c.paths = ".saffron/proposals/a/b.json"
        assertEquals(listOf("reject", ".saffron/proposals/a/b.json"), SaffronCommand.arguments(c))
        // Blank paths mean every proposal: only the explicit bulk action may do this.
        c.command = "reject"; c.paths = ""
        assertEquals(listOf("reject", "--all"), SaffronCommand.arguments(c))
    }

    fun `test trace sends one scenario name, with or without the quotes the field asks for`() {
        val c = newConfiguration()
        c.command = "trace"
        c.paths = ""
        assertEquals(listOf("trace"), SaffronCommand.arguments(c))
        // Quoted, as the tooltip says for a value with a space: the quotes are not sent along.
        c.paths = "\"features/a.saffron:Buy shoes\""
        assertEquals(listOf("trace", "--", "features/a.saffron:Buy shoes"), SaffronCommand.arguments(c))
        // Unquoted, as people type anyway: still one name.
        c.paths = "features/a.saffron:Buy shoes"
        assertEquals(listOf("trace", "--", "features/a.saffron:Buy shoes"), SaffronCommand.arguments(c))
        c.paths = "\"\""
        assertEquals(listOf("trace"), SaffronCommand.arguments(c))
        // Pasted as the runner lists it: the quotes in the name are the name's.
        val name = "features/a.saffron:Search for \"red  shoes\""
        c.paths = name
        assertEquals(listOf("trace", "--", name), SaffronCommand.arguments(c))
        c.paths = "Say \"hi\""
        assertEquals(listOf("trace", "--", "Say \"hi\""), SaffronCommand.arguments(c))
        // Wrapped whole, with the inner quotes escaped: unquoted once.
        c.paths = SaffronCommand.joinPaths(listOf(name))
        assertEquals(listOf("trace", "--", name), SaffronCommand.arguments(c))
        // What Open Replay writes, feature:scenario as it is, arrives as it is.
        for (written in listOf(name, "features/a.saffron:Say\"hi\"", "features/my checkout.saffron:Buy shoes")) {
            c.paths = written
            assertEquals(listOf("trace", "--", written), SaffronCommand.arguments(c))
        }
        // The run-only fields stay out of it.
        c.paths = name
        c.tags = "@smoke"; c.replayOnly = true; c.headed = true
        assertEquals(listOf("trace", "--", name), SaffronCommand.arguments(c))
        // A CI name that reads as an option stays a name, after the run's own options.
        c.paths = "--port 1"; c.extraArgs = "--run 7 --provider github"
        assertEquals(listOf("trace", "--run", "7", "--provider", "github", "--", "--port 1"), SaffronCommand.arguments(c))
    }

    fun `test an unknown command is told every command there is`() {
        val c = newConfiguration()
        c.command = "bogus"
        assertThrows(
            RuntimeConfigurationError::class.java,
            "Unknown Saffron command \"bogus\"; use run, report, trace, accept, reject, prune, login, export, eject or ui",
            ThrowableRunnable<Throwable> { c.checkConfiguration() },
        )
    }

    fun `test the paths field is named for what the command reads from it`() {
        val editor = SaffronSettingsEditor()
        Disposer.register(testRootDisposable, editor)
        val c = newConfiguration()
        fun labels() = UIUtil.findComponentsOfType(editor.component, JLabel::class.java).map { it.text }
        c.command = "trace"
        editor.resetFrom(c)
        assertTrue(labels().toString(), "Scenario:" in labels())
        c.command = "reject"
        editor.resetFrom(c)
        assertTrue(labels().toString(), "Proposal files:" in labels())
        c.command = "run"
        editor.resetFrom(c)
        assertTrue(labels().toString(), "Files or folders:" in labels())
    }

    fun `test the command line runs in the project directory with the saffron binary`() {
        val c = newConfiguration()
        c.command = "run"
        val line = SaffronCommand.forConfiguration(c)
        assertEquals(project.basePath, line.workDirectory?.path)
        val all = listOf(line.exePath) + line.parametersList.parameters
        // either "<node_modules/.bin/saffron> run" or "npx -y -p saffron-ai saffron run"
        assertTrue(all.toString(), all.takeLast(2).let { it[0].endsWith("saffron") && it[1] == "run" })
    }

    /** The Saffron configurations the run menu offers for [target] (a file or folder on disk). */
    private fun offered(target: Path): List<SaffronRunConfiguration> {
        // The Saffron projects as the IDE finds them at open and on a config change: right-click Run reads only those.
        ai.saffron.jetbrains.ui.SaffronStatusService.getInstance(project).discoverRoots()
        // Files written on disk reach the VFS, as the IDE's file watcher brings them: right-click Run reads only the VFS.
        com.intellij.openapi.vfs.VfsUtil.markDirtyAndRefresh(false, true, true, Path.of(project.basePath!!).toFile())
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target)!!
        // Files made on disk are indexed, and during indexing the menu offers no Saffron run.
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val psi = PsiManager.getInstance(project).let { if (vf.isDirectory) it.findDirectory(vf)!! else it.findFile(vf)!! }
        val dataContext = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(Location.DATA_KEY, PsiLocation(psi))
            .build()
        val context = ConfigurationContext.getFromContext(dataContext, ActionPlaces.UNKNOWN)
        return (context.configurationsFromContext ?: emptyList()).mapNotNull { it.configuration as? SaffronRunConfiguration }
    }

    fun `test right-clicking a saffron file offers a run configuration for it`() {
        val base = Path.of(project.basePath!!)
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/login.saffron"), "Feature: Login\n\nScenario: Works\n    Given I am on the login page\n")
            val saffron = offered(base.resolve("features/login.saffron")).single()
            assertEquals("run", saffron.command)
            assertEquals("features/login.saffron", saffron.paths)
            assertEquals("Run login.saffron", saffron.name)
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
        }
    }

    fun `test a feature file outside any Saffron project offers no Saffron configuration`() {
        // Cucumber-JVM, SpecFlow, Behat: .feature files, no Saffron.
        val base = Path.of(project.basePath!!)
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("features/cart.feature"), "Feature: Cart\n\nScenario: Add\n    Given x\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            assertEmpty(offered(base.resolve("features/cart.feature")))
            assertEmpty(offered(base.resolve("features")))
        } finally {
            base.resolve("features").toFile().deleteRecursively()
            SaffronStatusService.getInstance(project).discoverRoots()
        }
    }

    fun `test a folder holding another Saffron project is not run from the outer one`() {
        val base = Path.of(project.basePath!!)
        try {
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.createDirectories(base.resolve("apps/web/features"))
            Files.writeString(base.resolve("apps/web/saffron.config.json"), "{}")
            Files.writeString(base.resolve("apps/web/features/a.saffron"), "Feature: A\n\nScenario: A\n    Given x\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            assertEmpty(offered(base.resolve("apps")))
            // The nested project itself still runs, from its own root.
            val web = offered(base.resolve("apps/web")).single()
            assertEquals(FileUtil.toSystemIndependentName(base.resolve("apps/web").toString()), web.workingDirectory)
            assertEquals("", web.paths)
            // And the outer scan leaves the nested project's files to it.
            assertEmpty(SaffronProjectScan.scan(base.toString()).files)
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("apps").toFile().deleteRecursively()
            SaffronStatusService.getInstance(project).discoverRoots()
        }
    }

    fun `test right-click Run on a file in a test folder outside the project never runs it from that project`() {
        val base = Path.of(project.basePath!!)
        try {
            Files.createDirectories(base.resolve("app"))
            Files.writeString(base.resolve("app/saffron.config.json"), """{"features":"../shared"}""")
            Files.createDirectories(base.resolve("shared"))
            Files.writeString(base.resolve("shared/x.saffron"), "Feature: X\n\nScenario: A\n  Given x\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            // The runner refuses a feature file outside its project: the nearest config decides, as before.
            val app = FileUtil.toSystemIndependentName(base.resolve("app").toString())
            assertTrue(offered(base.resolve("shared/x.saffron")).none { it.workingDirectory == app })
            assertTrue(offered(base.resolve("shared")).none { it.workingDirectory == app })
        } finally {
            listOf("app", "shared").forEach { base.resolve(it).toFile().deleteRecursively() }
            SaffronStatusService.getInstance(project).discoverRoots()
        }
    }

    fun `test right-click Run on the project root looks in its test folder, not build or target`() {
        val base = Path.of(project.basePath!!)
        try {
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.createDirectories(base.resolve("build"))
            Files.writeString(base.resolve("build/copy.saffron"), "Feature: C\n\nScenario: A\n  Given x\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            // Nothing in the test folder: nothing the runner would run.
            assertEmpty(offered(base))
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("features/a.saffron"), "Feature: A\n\nScenario: A\n  Given x\n")
            assertEquals("", offered(base).single().paths)
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            listOf("build", "features").forEach { base.resolve(it).toFile().deleteRecursively() }
            SaffronStatusService.getInstance(project).discoverRoots()
        }
    }

    fun `test a linked folder in the test folder is listed and runnable, as the runner follows it`() {
        val base = Path.of(project.basePath!!)
        val shared = Files.createTempDirectory("saffron-shared-features")
        try {
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.createDirectories(base.resolve("features"))
            Files.writeString(shared.resolve("checkout.saffron"), "Feature: C\n\nScenario: Checkout\n  Given y\n")
            // features/shared -> a folder outside the project, the only feature files there are.
            Files.createSymbolicLink(base.resolve("features/shared"), shared)
            SaffronStatusService.getInstance(project).discoverRoots()
            assertEquals(listOf("features/shared/checkout.saffron"), SaffronProjectScan.scan(base.toString()).files.map { it.relativePath })
            assertEquals("", offered(base).single().paths)
            assertEquals("features", offered(base.resolve("features")).single().paths)
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            shared.toFile().deleteRecursively()
            SaffronStatusService.getInstance(project).discoverRoots()
        }
    }

    fun `test right-click Run counts a linked folder without reading through it`() {
        val base = Path.of(project.basePath!!)
        val shared = Files.createTempDirectory("saffron-locked-features")
        try {
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.createDirectories(base.resolve("features/only-link"))
            Files.writeString(shared.resolve("checkout.saffron"), "Feature: C\n\nScenario: Checkout\n  Given y\n")
            Files.createSymbolicLink(base.resolve("features/only-link/shared"), shared)
            SaffronStatusService.getInstance(project).discoverRoots()
            // Unreadable behind the link: Run is offered all the same, and the runner says why it fails.
            assertTrue(shared.toFile().setReadable(false))
            assertEquals("features/only-link", offered(base.resolve("features/only-link")).single().paths)
        } finally {
            shared.toFile().setReadable(true)
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            shared.toFile().deleteRecursively()
            SaffronStatusService.getInstance(project).discoverRoots()
        }
    }

    fun `test a configuration saved with a blank working directory is found again, not duplicated`() {
        val base = Path.of(project.basePath!!)
        val runManager = RunManager.getInstance(project)
        val settings = runManager.createConfiguration("Run login.saffron", SaffronConfigurationType.INSTANCE.factory)
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), "{}")
            Files.writeString(base.resolve("features/login.saffron"), "Feature: Login\n\nScenario: Works\n    Given x\n")
            // What 0.3.2 wrote: no working directory, paths from the project directory.
            (settings.configuration as SaffronRunConfiguration).apply { command = "run"; workingDirectory = null; paths = "features/login.saffron" }
            runManager.addConfiguration(settings)
            SaffronStatusService.getInstance(project).discoverRoots()
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base.resolve("features/login.saffron"))!!
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val dataContext = SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(Location.DATA_KEY, PsiLocation(PsiManager.getInstance(project).findFile(vf)!!))
                .build()
            assertSame(settings, ConfigurationContext.getFromContext(dataContext, ActionPlaces.UNKNOWN).findExisting())
        } finally {
            runManager.removeConfiguration(settings)
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
        }
    }

    fun `test a relative working directory is taken from the project directory and must exist`() {
        val base = Path.of(project.basePath!!)
        val c = newConfiguration()
        c.command = "run"
        c.workingDirectory = "apps/web"
        val expected = base.resolve("apps/web").toString()
        assertEquals(expected, c.resolvedWorkingDirectory)
        assertEquals(expected, SaffronCommand.forConfiguration(c).workDirectory?.path)
        assertThrows(RuntimeConfigurationError::class.java, "does not exist", ThrowableRunnable<Throwable> { c.checkConfiguration() })
        try {
            Files.createDirectories(base.resolve("apps/web"))
            c.checkConfiguration()
        } finally {
            base.resolve("apps").toFile().deleteRecursively()
        }
    }

    fun `test a plain text file offers no Saffron configuration`() {
        val file = myFixture.configureByText("notes.txt", "hello")
        val dataContext = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.PSI_FILE, file)
            .add(Location.DATA_KEY, PsiLocation(file))
            .build()
        val context = ConfigurationContext.getFromContext(dataContext, ActionPlaces.UNKNOWN)
        val saffron = (context.configurationsFromContext ?: emptyList()).mapNotNull { it.configuration as? SaffronRunConfiguration }
        assertTrue(saffron.isEmpty())
    }

    fun `test the project scan lists feature files with scenario counts and the last run`() {
        val dir = Files.createTempDirectory("saffron-scan")
        Files.createDirectories(dir.resolve("features"))
        Files.createDirectories(dir.resolve("node_modules/saffron-ai"))
        Files.createDirectories(dir.resolve("node_modules/other/features"))
        Files.writeString(dir.resolve("features/login.saffron"), "Feature: L\n\nScenario: A\n  Given x\n\nScenario Outline: B\n  Given <y>\n")
        Files.writeString(dir.resolve("features/shared.steps.saffron"), "Feature: S\n\nStepSet: Log in\n  Given x\n")
        Files.writeString(dir.resolve("features/cart.feature"), "Feature: C\n\nScenario: Add\n  Given x\n")
        Files.writeString(dir.resolve("node_modules/other/features/ignored.saffron"), "Scenario: nope\n")
        Files.createDirectories(dir.resolve(".saffron/reports"))
        Files.createDirectories(dir.resolve(".saffron/proposals/login-saffron"))
        Files.writeString(dir.resolve(".saffron/proposals/login-saffron/a.json"), "{}")
        // The runner lists proposals/<feature>/*.json only: neither a file beside the feature folders nor one deeper is a proposal.
        Files.writeString(dir.resolve(".saffron/proposals/stray.json"), "{}")
        Files.createDirectories(dir.resolve(".saffron/proposals/login-saffron/old"))
        Files.writeString(dir.resolve(".saffron/proposals/login-saffron/old/b.json"), "{}")
        Files.writeString(dir.resolve(".saffron/reports/latest.html"), "<html></html>")
        Files.writeString(
            dir.resolve(".saffron/reports/latest.json"),
            """{"tool":"saffron","finishedAt":"2026-09-16T10:00:00.000Z","totals":{"scenarios":3,"green":2,"yellow":1,"red":0,"costUsd":1.5}}""",
        )
        assertTrue(SaffronProjectScan.isSaffronProject(dir.toString()))
        val state = SaffronProjectScan.scan(dir.toString())
        assertEquals(listOf("features/cart.feature", "features/login.saffron", "features/shared.steps.saffron"), state.files.map { it.relativePath })
        assertEquals(1, state.files[0].scenarios)
        assertEquals(2, state.files[1].scenarios)
        assertTrue(state.files[2].isLibrary)
        assertEquals(2, state.lastRun!!.green)
        assertEquals(1, state.lastRun!!.yellow)
        assertEquals(1.5, state.lastRun!!.costUsd)
        assertEquals(1, state.pendingProposals)
        assertTrue(state.packageInstalled)
    }

    fun `test the scan and right-click Run keep to the configured test folder`() {
        val base = Path.of(project.basePath!!)
        try {
            Files.createDirectories(base.resolve("e2e/node_modules/x"))
            Files.createDirectories(base.resolve("features"))
            Files.createDirectories(base.resolve("src/test"))
            Files.writeString(base.resolve("saffron.config.json"), """{"features":"e2e"}""")
            Files.writeString(base.resolve("e2e/login.saffron"), "Feature: L\n\nScenario: A\n  Given x\n")
            Files.writeString(base.resolve("e2e/node_modules/x/dep.feature"), "Feature: D\n\nScenario: A\n  Given x\n")
            Files.writeString(base.resolve("features/old.feature"), "Feature: O\n\nScenario: A\n  Given x\n")
            Files.writeString(base.resolve("src/test/cart.feature"), "Feature: C\n\nScenario: A\n  Given x\n")
            // The runner skips only .saffron, node_modules and .git: build-like folders, a nested
            // config and a deep folder are all run, so all listed and runnable.
            val deep = "e2e/" + (1..14).joinToString("/") { "d$it" } + "/deep.saffron"
            val runs = listOf("e2e/.idea/i.saffron", "e2e/build/b.saffron", "e2e/dist/d.feature", "e2e/sub/s.saffron", "e2e/target/t.saffron", deep)
            for (f in runs) {
                Files.createDirectories(base.resolve(f).parent)
                Files.writeString(base.resolve(f), "Feature: X\n\nScenario: A\n  Given x\n")
            }
            Files.writeString(base.resolve("e2e/sub/saffron.config.json"), """{"features":"."}""")
            SaffronStatusService.getInstance(project).discoverRoots()
            assertEquals((runs + "e2e/login.saffron").sorted(), SaffronProjectScan.scan(base.toString()).files.map { it.relativePath })
            assertEquals("e2e/login.saffron", offered(base.resolve("e2e/login.saffron")).single().paths)
            assertEquals("e2e/build/b.saffron", offered(base.resolve("e2e/build/b.saffron")).single().paths)
            assertEquals("e2e/build", offered(base.resolve("e2e/build")).single().paths)
            assertEquals(deep, offered(base.resolve(deep)).single().paths)
            runs.forEach { base.resolve(it).toFile().delete() }
            listOf(".idea", "build", "dist", "sub", "target", "d1").forEach { base.resolve("e2e/$it").toFile().deleteRecursively() }
            SaffronStatusService.getInstance(project).discoverRoots()
            assertEquals(listOf("e2e/login.saffron"), SaffronProjectScan.scan(base.toString()).files.map { it.relativePath })
            assertEmpty(offered(base.resolve("features/old.feature")))
            assertEmpty(offered(base.resolve("src/test/cart.feature")))
            assertEmpty(offered(base.resolve("src")))
            assertEquals("", offered(base).single().paths)
            // "." is the whole project, still without its dependencies or .saffron.
            Files.writeString(base.resolve("saffron.config.json"), """{"features":"."}""")
            assertEquals(
                listOf("e2e/login.saffron", "features/old.feature", "src/test/cart.feature"),
                SaffronProjectScan.scan(base.toString()).files.map { it.relativePath },
            )
            assertEquals("src/test/cart.feature", offered(base.resolve("src/test/cart.feature")).single().paths)
            assertEmpty(offered(base.resolve("e2e/node_modules/x/dep.feature")))
            // Blank is the runner's default, "features", as missing is.
            for (blank in listOf("", "   ")) {
                Files.writeString(base.resolve("saffron.config.json"), """{"features":"$blank"}""")
                assertEquals(base.resolve("features").toAbsolutePath().normalize(), SaffronProjectScan.featuresDir(base))
                assertEquals(listOf("features/old.feature"), SaffronProjectScan.scan(base.toString()).files.map { it.relativePath })
            }
        } finally {
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            listOf("e2e", "features", "src").forEach { base.resolve(it).toFile().deleteRecursively() }
            SaffronStatusService.getInstance(project).discoverRoots()
        }
    }

    /** What `saffron status --json` prints in 0.9.2: no cost from an unpriced provider, unreadable proposals, cache states, data. */
    private fun fixture(): ProjectStatus =
        Gson().fromJson(javaClass.getResource("/status-0.9.2.json")!!.readText(), ProjectStatus::class.java)

    fun `test the status JSON from the runner maps onto the data classes`() {
        val digest = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
        val s = fixture()
        assertEquals("0.9.2", s.version)
        assertEquals("Login", s.features[0].name)
        assertEquals(7, s.features[0].scenarios[0].line)
        assertEquals("green", s.features[0].scenarios[0].lastStatus)
        assertEquals(1, s.proposals.size)
        assertEquals(true, s.proposals[0].verified)
        assertEquals(digest, s.proposals[0].revision)
        assertEquals("the scenario changed since it was filed", s.proposals[0].stale)
        assertEquals(true, s.proposals[0].unbound)
        assertEquals(20.0, s.lastRun!!.totals.plan!!.fiveHourAfter)
        assertEquals("x", s.vocabulary.divergent[0])
        assertEquals(listOf("p", "q"), s.vocabulary.duplicateWordings[0].steps)
        assertEquals("http://x", s.config.effective.get("baseURL").asString)
        assertEquals("feature-gone", s.orphans!!.single().reason)
        val attention = s.lastRun.attention!!.single()
        assertEquals("I should see the error", attention.failedStep)
        assertEquals(listOf("trace", "failure"), attention.evidence.map { it.kind })
        assertNull(attention.evidence[0].sha256)
        // The screenshot check trusts a picture with no digest, so a renamed
        // field would switch it off without anything else failing.
        assertEquals(digest, attention.evidence[1].sha256)
        assertEquals("I should see the error", attention.evidence[1].step)
    }

    /** What `saffron status --json` prints in 1.4.0, with its `database` block: the plugin reads what it knows and is not thrown by the rest. */
    fun `test the 1_4_0 status JSON parses`() {
        val s = Gson().fromJson(javaClass.getResource("/status-1.4.0.json")!!.readText(), ProjectStatus::class.java)
        assertEquals("1.4.0", s.version)
        assertFalse(s.packageInstalled)
        assertEquals("features", s.featuresDir)
        assertEquals("Save", s.features.single().scenarios.single().name)
        assertEquals(3, s.features.single().scenarios.single().line)
        assertEquals("{env:DATABASE_URL}", s.config.effective.getAsJsonObject("db").get("url").asString)
        assertEquals(emptyList<Any>(), s.proposals)
        assertEquals(true, s.orphanScan!!.complete)
        assertNull(s.lastRun)
    }

    fun `test a cost the runner omits is not reported, never a measured zero`() {
        val s = fixture()
        assertNull(s.lastRun!!.totals.costUsd)
        assertNull(s.history.single().costUsd)
        assertNull(s.proposals.single().costUsd)
        assertEquals(3, s.lastRun.totals.aiCalls)
    }

    fun `test unreadable proposals are read with their reason`() {
        val broken = fixture().unreadableProposals.single()
        assertEquals(".saffron/proposals/login-saffron/broken.json", broken.file)
        assertEquals("Unexpected end of JSON input", broken.problem)
        // An older runner's status has no such list.
        assertEmpty(Gson().fromJson("{}", ProjectStatus::class.java).unreadableProposals)
    }

    fun `test a folder of plain Gherkin feature files is not a Saffron project`() {
        val top = Files.createTempDirectory("saffron-cucumber")
        try {
            Files.createDirectories(top.resolve("features"))
            Files.writeString(top.resolve("features/x.feature"), "Feature: X\n\nScenario: Y\n  Given z\n")
            assertFalse(SaffronProjectScan.isSaffronProject(top.toString()))
            assertEmpty(SaffronRoots.discover(top))
            Files.writeString(top.resolve("features/x.saffron"), "Feature: X\n\nExample: Y\n  Given z\n")
            assertTrue(SaffronProjectScan.isSaffronProject(top.toString()))
            // Example: is a scenario to the runner too.
            assertEquals(1, SaffronProjectScan.scan(top.toString()).files.single { it.relativePath == "features/x.saffron" }.scenarios)
        } finally {
            top.toFile().deleteRecursively()
        }
    }

    fun `test discover finds every nested project and falls back to the root`() {
        val top = Files.createTempDirectory("saffron-roots")
        try {
            // No config anywhere, no package, no features: nothing.
            assertEmpty(SaffronRoots.discover(top))
            // A plain project at the root, without a config: the root.
            Files.createDirectories(top.resolve("node_modules/saffron-ai"))
            assertEquals(listOf(top), SaffronRoots.discover(top))
            for (dir in listOf("apps/web", "apps/admin", "node_modules/pkg", "a/b/c/d/e")) {
                Files.createDirectories(top.resolve(dir))
                Files.writeString(top.resolve("$dir/saffron.config.json"), "{}")
            }
            // Skipped folders and folders below the depth limit are not searched.
            assertEquals(listOf(top.resolve("apps/admin"), top.resolve("apps/web")), SaffronRoots.discover(top))
            assertEquals(
                listOf(top.resolve("a/b/c/d/e"), top.resolve("apps/admin"), top.resolve("apps/web")),
                SaffronRoots.discover(top, maxDepth = 5),
            )
        } finally {
            top.toFile().deleteRecursively()
        }
    }

    fun `test rootFor walks up to the nearest config, never above the top`() {
        val top = Files.createTempDirectory("saffron-root-for")
        try {
            Files.createDirectories(top.resolve("apps/web/features/deep"))
            Files.writeString(top.resolve("apps/web/saffron.config.json"), "{}")
            assertEquals(top.resolve("apps/web"), SaffronRoots.rootFor(top.resolve("apps/web/features/deep/a.saffron"), top))
            assertEquals(top.resolve("apps/web"), SaffronRoots.rootFor(top.resolve("apps/web/saffron.config.json"), top))
            // No config on the way up: the top.
            assertEquals(top, SaffronRoots.rootFor(top.resolve("other/a.feature"), top))
            // A config above the top is not looked at.
            Files.writeString(top.resolve("saffron.config.json"), "{}")
            val inner = top.resolve("apps")
            assertEquals(inner, SaffronRoots.rootFor(inner.resolve("mobile/a.feature"), inner))
            assertEquals(inner, SaffronRoots.rootFor(top.resolve("elsewhere/a.feature"), inner))
        } finally {
            top.toFile().deleteRecursively()
        }
    }

    fun `test right-clicking a file in a nested project runs it from that project`() {
        val base = Path.of(project.basePath!!)
        val nested = base.resolve("apps/web")
        try {
            Files.createDirectories(nested.resolve("features"))
            Files.writeString(nested.resolve("saffron.config.json"), "{}")
            Files.writeString(nested.resolve("features/cart.feature"), "Feature: Cart\n\nScenario: Add\n    Given x\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(nested.resolve("features/cart.feature"))!!
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val file = PsiManager.getInstance(project).findFile(vf)!!
            val dataContext = SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.PSI_FILE, file)
                .add(Location.DATA_KEY, PsiLocation(file))
                .build()
            val context = ConfigurationContext.getFromContext(dataContext, ActionPlaces.UNKNOWN)
            val saffron = (context.configurationsFromContext ?: emptyList()).mapNotNull { it.configuration as? SaffronRunConfiguration }.single()
            assertEquals(FileUtil.toSystemIndependentName(nested.toString()), saffron.workingDirectory)
            assertEquals("features/cart.feature", saffron.paths)
            assertEquals(saffron.workingDirectory, SaffronCommand.forConfiguration(saffron).workDirectory?.path?.let(FileUtil::toSystemIndependentName))
        } finally {
            base.resolve("apps").toFile().deleteRecursively()
        }
    }

    fun `test a reused tool window configuration keeps nothing from its last use`() {
        val name = "Saffron: reuse test"
        val runManager = RunManager.getInstance(project)
        try {
            val first = SaffronRunner.prepare(project, name) {
                it.rerecord = true; it.headed = true; it.tags = "@wip"; it.extraArgs = "--strict"; it.workingDirectory = "/elsewhere"
            }
            val second = SaffronRunner.prepare(project, name) { it.paths = "features/a.saffron" }
            assertSame(first, second)
            val c = second.configuration as SaffronRunConfiguration
            assertFalse(c.rerecord)
            assertFalse(c.headed)
            assertEquals("", c.tags)
            assertEquals("", c.extraArgs)
            assertEquals(SaffronStatusService.getInstance(project).root.toString(), c.workingDirectory)
            assertEquals(listOf("run", "--", "features/a.saffron"), SaffronCommand.arguments(c))
        } finally {
            runManager.findConfigurationByTypeAndName(SaffronConfigurationType.INSTANCE, name)?.let(runManager::removeConfiguration)
        }
    }

    // Asked for after 1.3.3: export, eject and accept --step-set, as the runner takes them.
    fun `test export, eject and a StepSet's accept are sent as the runner takes them`() {
        val c = newConfiguration()
        c.command = "export"
        assertEquals(listOf("export"), SaffronCommand.arguments(c))
        c.extraArgs = ParametersListUtil.join(listOf("--branch", "saffron/review"))
        assertEquals(listOf("export", "--branch", "saffron/review"), SaffronCommand.arguments(c))
        c.command = "eject"; c.extraArgs = ""; c.paths = ""
        assertEquals(listOf("eject"), SaffronCommand.arguments(c))
        // A file after `--`: one named -wip.saffron is a file.
        c.paths = "features/-wip.saffron"
        assertEquals(listOf("eject", "--", "features/-wip.saffron"), SaffronCommand.arguments(c))
        c.command = "accept"; c.paths = ".saffron/proposals/a/b.json#abc"; c.extraArgs = ParametersListUtil.join(listOf("--step-set", "Sign in"))
        assertEquals(listOf("accept", ".saffron/proposals/a/b.json#abc", "--step-set", "Sign in"), SaffronCommand.arguments(c))
        assertTrue(SaffronCommand.isBranchName("saffron/proposals-2026-11-05"))
        assertFalse(SaffronCommand.isBranchName("--force"))
        assertFalse(SaffronCommand.isBranchName("a b"))
    }

    fun `test an export, eject or prune never becomes the configuration the Run button repeats, and export and eject check out`() {
        val runManager = RunManager.getInstance(project)
        val type = SaffronConfigurationType.INSTANCE
        try {
            val run = SaffronRunner.prepare(project, "Saffron: run all") {}
            val export = SaffronRunner.prepare(project, "Saffron: export to x") { it.command = "export" }
            val eject = SaffronRunner.prepare(project, "Saffron: eject") { it.command = "eject" }
            SaffronRunner.prepare(project, "Saffron: prune") { it.command = "prune"; it.extraArgs = "--yes" }
            assertSame(run, runManager.selectedConfiguration)
            // A command missing from COMMANDS fails this check, so the action would never start.
            (export.configuration as SaffronRunConfiguration).checkConfiguration()
            (eject.configuration as SaffronRunConfiguration).checkConfiguration()
        } finally {
            listOf("Saffron: run all", "Saffron: export to x", "Saffron: eject", "Saffron: prune").forEach { n -> runManager.findConfigurationByTypeAndName(type, n)?.let(runManager::removeConfiguration) }
        }
    }

    fun `test a run beside one going in its project, started in a terminal, is asked about by name`() {
        val base = Path.of(project.basePath!!)
        val note = base.resolve(".saffron/reports/running/${ProcessHandle.current().pid()}.json")
        val asked = mutableListOf<String>()
        var answer = Messages.CANCEL
        val c = SaffronConfigurationType.INSTANCE.factory.createTemplateConfiguration(project) as SaffronRunConfiguration
        try {
            TestDialogManager.setTestDialog { asked += it; answer }
            assertTrue(SaffronRunner.mayRunBeside(c))
            assertEmpty(asked)
            Files.createDirectories(note.parent)
            Files.writeString(note, """{"pid":${ProcessHandle.current().pid()},"host":"${ai.saffron.jetbrains.ui.hostName}","at":"${java.time.Instant.now()}","command":"saffron run shop.saffron"}""")
            assertFalse(SaffronRunner.mayRunBeside(c))
            assertTrue(asked.single(), Regex("(?s)Going now: pid \\d+, started \\d\\d:\\d\\d: saffron run shop\\.saffron\\.\n.+").matches(asked.single()))
            // Asked where every launch goes through, the Run button and Rerun included: refused, nothing starts and nothing is said.
            val executor = com.intellij.execution.executors.DefaultRunExecutor.getRunExecutorInstance()
            val environment = com.intellij.execution.runners.ExecutionEnvironmentBuilder.create(project, executor, c).build()
            assertThrows(com.intellij.execution.RunCanceledByUserException::class.java, ThrowableRunnable<Throwable> { c.getState(executor, environment).execute(executor, environment.runner) })
            assertSize(2, asked)
            // A plan runs nothing beside it.
            c.extraArgs = "--plan --json"
            assertTrue(SaffronRunner.mayRunBeside(c))
            c.extraArgs = ""
            assertSize(2, asked)
            answer = Messages.OK
            assertTrue(SaffronRunner.mayRunBeside(c))
        } finally {
            TestDialogManager.setTestDialog(TestDialog.DEFAULT)
            base.resolve(".saffron").toFile().deleteRecursively()
        }
    }

    fun `test the runner UI starts as saffron ui`() {
        val c = SaffronConfigurationType.INSTANCE.factory.createTemplateConfiguration(project) as SaffronRunConfiguration
        Files.createDirectories(Path.of(project.basePath!!))
        c.command = "ui"
        assertEquals(listOf("ui"), SaffronCommand.arguments(c))
        c.checkConfiguration()
    }

    fun `test Accept All never becomes the configuration the Run button repeats`() {
        val runManager = RunManager.getInstance(project)
        val type = SaffronConfigurationType.INSTANCE
        try {
            val run = SaffronRunner.prepare(project, "Saffron: run all") {}
            assertSame(run, runManager.selectedConfiguration)
            val accept = SaffronRunner.prepare(project, "Saffron: accept all") { it.command = "accept" }
            assertNotSame(accept, runManager.selectedConfiguration)
            assertSame(run, runManager.selectedConfiguration)
        } finally {
            listOf("Saffron: run all", "Saffron: accept all").forEach { n -> runManager.findConfigurationByTypeAndName(type, n)?.let(runManager::removeConfiguration) }
        }
    }

    fun `test a tool window button never resets a saved configuration of the same name`() {
        val name = "Run login.saffron"
        val runManager = RunManager.getInstance(project)
        val type = SaffronConfigurationType.INSTANCE
        // What right-click, Run and then Save Configuration leave behind.
        val saved = runManager.createConfiguration(name, type.factory)
        runManager.addConfiguration(saved)
        assertFalse(saved.isTemporary)
        val mine = saved.configuration as SaffronRunConfiguration
        mine.paths = "features/login.saffron"
        mine.tags = "@smoke"
        mine.extraArgs = "--workers 2"
        try {
            // Run Selected with login.saffron ticked.
            val used = SaffronRunner.prepare(project, name) { it.paths = "features/login.saffron"; it.headed = true }
            assertNotSame(saved, used)
            assertTrue(used.isTemporary)
            assertEquals("Saffron: $name", used.name)
            assertSame(saved, runManager.findConfigurationByTypeAndName(type, name))
            assertEquals("@smoke", mine.tags)
            assertEquals("--workers 2", mine.extraArgs)
            assertFalse(mine.headed)
            // Pressed again: the same temporary one is reused.
            assertSame(used, SaffronRunner.prepare(project, name) { it.paths = "features/login.saffron" })
        } finally {
            listOf(name, "Saffron: $name").forEach { n -> runManager.findConfigurationByTypeAndName(type, n)?.let(runManager::removeConfiguration) }
        }
    }

    fun `test login passes the provider typed in the field`() {
        val c = newConfiguration()
        c.command = "login"
        c.paths = ""
        assertEquals(listOf("login"), SaffronCommand.arguments(c))
        c.paths = " codex "
        assertEquals(listOf("login", "codex"), SaffronCommand.arguments(c))
    }

    fun `test Accept and Reject Selected name each proposal by the revision the tab showed`() {
        val digest = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
        val shown = StatusProposal(file = ".saffron/proposals/login-saffron/sign-in.json", revision = digest)
        // An older runner's status has no revision: the plain file, as before.
        val older = StatusProposal(file = ".saffron/proposals/login-saffron/sign-out.json")
        val c = newConfiguration()
        for (command in listOf("accept", "reject")) {
            c.command = command
            c.paths = SaffronCommand.joinPaths(listOf(shown, older).map { it.target })
            assertEquals(
                listOf(command, ".saffron/proposals/login-saffron/sign-in.json#$digest", ".saffron/proposals/login-saffron/sign-out.json"),
                SaffronCommand.arguments(c),
            )
        }
    }

    // Kept in the run list after Remove All, "Saffron: prune" would still carry --yes, and Rerun would delete what is
    // orphaned then, unasked; "Saffron: accept all" the same with --all.
    fun `test a prune or accept all the tool window ran launches once and leaves the run list when it ends`() {
        val runManager = RunManager.getInstance(project)
        val type = SaffronConfigurationType.INSTANCE
        try {
            for ((name, command) in listOf("Saffron: prune" to "prune", "Saffron: accept all" to "accept")) {
                val settings = SaffronRunner.prepare(project, name) { it.command = command; if (command == "prune") it.extraArgs = "--yes" }
                val c = settings.configuration as SaffronRunConfiguration
                assertTrue(SaffronRunner.mayLaunch(c))
                val handler = object : com.intellij.execution.process.ProcessHandler() {
                    override fun destroyProcessImpl() = notifyProcessTerminated(0)
                    override fun detachProcessImpl() = notifyProcessDetached()
                    override fun detachIsDefault() = false
                    override fun getProcessInput(): java.io.OutputStream? = null
                }
                SaffronRunner.launched(c, handler)
                // Rerun in its Run tab launches the same configuration: refused.
                assertFalse(SaffronRunner.mayLaunch(c))
                handler.startNotify()
                handler.destroyProcess()
                com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("removed", { runManager.findSettings(c) == null }, 10)
                // Asked again from the tool window: a fresh one-time launch.
                val again = SaffronRunner.prepare(project, name) { it.command = command }
                assertTrue(SaffronRunner.mayLaunch(again.configuration as SaffronRunConfiguration))
            }
            // A run is no one-time action.
            val run = SaffronRunner.prepare(project, "Saffron: run all") {}.configuration as SaffronRunConfiguration
            SaffronRunner.launched(run, object : com.intellij.execution.process.ProcessHandler() {
                override fun destroyProcessImpl() {}
                override fun detachProcessImpl() {}
                override fun detachIsDefault() = false
                override fun getProcessInput(): java.io.OutputStream? = null
            })
            assertTrue(SaffronRunner.mayLaunch(run))
        } finally {
            runManager.getConfigurationSettingsList(type).forEach(runManager::removeConfiguration)
        }
    }

    // Nor saffron.config.json, its parents or package.json: right-click Run is worked out on the UI thread too.
    fun `test right-click Run reads the test folder found at discovery, not the disk`() {
        val base = Path.of(project.basePath!!)
        try {
            Files.createDirectories(base.resolve("e2e"))
            Files.writeString(base.resolve("saffron.config.json"), """{"features":"e2e"}""")
            Files.writeString(base.resolve("e2e/login.saffron"), "Feature: Login\n\nScenario: Works\n    Given I am on the login page\n")
            SaffronStatusService.getInstance(project).discoverRoots()
            // Edited on disk without the IDE noticing yet: what was discovered is what counts.
            Files.writeString(base.resolve("saffron.config.json"), """{"features":"spec"}""")
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base.resolve("e2e/login.saffron"))!!
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val context = ConfigurationContext.getFromContext(
                SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).add(Location.DATA_KEY, PsiLocation(PsiManager.getInstance(project).findFile(vf)!!)).build(),
                ActionPlaces.UNKNOWN,
            )
            val offered = (context.configurationsFromContext ?: emptyList()).mapNotNull { it.configuration as? SaffronRunConfiguration }
            assertEquals(listOf("e2e/login.saffron"), offered.map { it.paths })
        } finally {
            val runManager = RunManager.getInstance(project)
            runManager.getConfigurationSettingsList(SaffronConfigurationType.INSTANCE).forEach(runManager::removeConfiguration)
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("e2e").toFile().deleteRecursively()
            SaffronStatusService.getInstance(project).discoverRoots()
        }
    }

    // On Windows cmd.exe expands %NAME% in a scenario's name, and the run would look for another scenario.
    fun `test on Windows a scenario whose name holds a percent sign runs by its line`() {
        val dir = Files.createTempDirectory("saffron-percent")
        try {
            Files.createDirectories(dir.resolve("features"))
            Files.writeString(dir.resolve("features/pay.saffron"), "Feature: Pay\n\nScenario: Pay %USERNAME% now\n    Given I pay\n\nScenario: Ship\n    Given I ship\n")
            val c = newConfiguration()
            c.workingDirectory = dir.toString()
            c.paths = SaffronCommand.joinPaths(listOf("features/pay.saffron:Pay %USERNAME% now", "features/pay.saffron:Ship"))
            assertEquals(listOf("run", "--", "features/pay.saffron:3", "features/pay.saffron:Ship"), SaffronCommand.forConfiguration(c, windows = true).parametersList.list.takeLast(4))
            // The configuration keeps the name, found again at each launch; elsewhere the name is passed as it is.
            assertEquals("features/pay.saffron:Pay %USERNAME% now", SaffronCommand.splitPaths(c.paths)[0])
            assertEquals("features/pay.saffron:Pay %USERNAME% now", SaffronCommand.forConfiguration(c, windows = false).parametersList.list.takeLast(2)[0])
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // saffron run --platform ios|android (saffron-ai 1.6.0): the project's Platform choice on every run the plugin starts.
    private val platformFeature = "Feature: P\n  Scenario: Web\n    When I go\n  @mobile\n  Scenario: Both\n    When I tap\n  @mobile @android\n  Scenario: Droid\n    When I tap\n"

    private fun withPlatformProject(config: String, body: (Path) -> Unit) {
        val base = Path.of(project.basePath!!)
        val service = SaffronStatusService.getInstance(project)
        try {
            Files.createDirectories(base.resolve("features"))
            Files.writeString(base.resolve("saffron.config.json"), config)
            Files.writeString(base.resolve("features/p.saffron"), platformFeature)
            service.discoverRoots()
            body(base)
        } finally {
            service.platform = ""
            RunManager.getInstance(project).getConfigurationSettingsList(SaffronConfigurationType.INSTANCE).forEach(RunManager.getInstance(project)::removeConfiguration)
            Files.deleteIfExists(base.resolve("saffron.config.json"))
            base.resolve("features").toFile().deleteRecursively()
            service.discoverRoots()
        }
    }

    fun `test the Platform choice is kept per project and passed on every launch path`() = withPlatformProject("""{"mobile":{"ios":{"bundleId":"a","device":"P"},"android":{"apk":"a.apk"}}}""") { base ->
        val service = SaffronStatusService.getInstance(project)
        val root = FileUtil.toSystemIndependentName(base.toString())
        service.platform = "ios"
        assertEquals("ios", com.intellij.ide.util.PropertiesComponent.getInstance(project).getValue("ai.saffron.jetbrains.platform"))
        assertEquals("ios", service.platform)
        val ios = listOf("--platform", "ios")
        fun args(s: com.intellij.execution.RunnerAndConfigurationSettings) = SaffronCommand.arguments(s.configuration as SaffronRunConfiguration)
        // The tool window's buttons (Run All, Run Selected, Run Tagged) all go through prepare.
        assertEquals(listOf("run") + ios, args(SaffronRunner.prepare(project, "Saffron: run all") {}))
        assertEquals(listOf("run") + ios + listOf("--", "features/p.saffron"), args(SaffronRunner.prepare(project, "Run features/p.saffron") { it.paths = "features/p.saffron" }))
        assertEquals(listOf("run", "--filter", "@smoke", "--no-agent", "--headed") + ios, args(SaffronRunner.prepare(project, "Saffron: run @smoke") { it.tags = "@smoke"; it.replayOnly = true; it.headed = true }))
        // Run lenses: Run, Replay only, Headed; a scenario tagged for Android only runs on Android, without the flag.
        for (mode in listOf("run", "replay", "headed")) {
            val p = SaffronScenarioRun.platformOnDisk(service.platform, root, "features/p.saffron:Web", "Web")
            assertTrue(mode, args(SaffronScenarioRun.configuration(project, root, "features/p.saffron:Web", "Web", mode, platform = p)).containsAll(ios))
        }
        assertEquals("ios", SaffronScenarioRun.platformOnDisk("ios", root, "features/p.saffron:Both", "Both"))
        assertEquals("", SaffronScenarioRun.platformOnDisk("ios", root, "features/p.saffron:Droid", "Droid"))
        assertEquals("", SaffronScenarioRun.platformOnDisk("ios", root, "features/p.saffron:8", ""))
        assertEquals("android", SaffronScenarioRun.platformOnDisk("android", root, "features/p.saffron:Droid", "Droid"))
        // Right-click Run (Explorer, editor) and the gutter's run on the scenario at the caret.
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base.resolve("features/p.saffron"))!!
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        fun offered(line: Int?) = (contextAt(vf, line).configurationsFromContext ?: emptyList()).mapNotNull { it.configuration as? SaffronRunConfiguration }.single()
        assertEquals(listOf("run") + ios + listOf("--", "features/p.saffron"), SaffronCommand.arguments(offered(null)))
        assertEquals(listOf("run") + ios + listOf("--", "features/p.saffron:Both"), SaffronCommand.arguments(offered(5)))
        assertEquals(listOf("run", "--", "features/p.saffron:Droid"), SaffronCommand.arguments(offered(8)))
        // A configuration made under another choice is not what right-click Run reuses now.
        val made = RunManager.getInstance(project).createConfiguration("Run p.saffron", SaffronConfigurationType.INSTANCE.factory)
        (made.configuration as SaffronRunConfiguration).apply { workingDirectory = root; paths = "features/p.saffron" }
        RunManager.getInstance(project).addConfiguration(made)
        assertNotSame(made, contextAt(vf, null).findExisting())
        // All passes nothing.
        service.platform = ""
        assertEquals(listOf("run"), args(SaffronRunner.prepare(project, "Saffron: run all") {}))
        assertSame(made, contextAt(vf, null).findExisting())
    }

    fun `test a run on files whose scenarios are all tagged for the other platform launches without --platform`() = withPlatformProject("""{"mobile":{"ios":{"bundleId":"a","device":"P"},"android":{"apk":"a.apk"}}}""") { base ->
        Files.writeString(base.resolve("features/droid.feature"), "@mobile @android\nFeature: D\n  Scenario: One\n    When I tap\n  Scenario: Two\n    When I tap\n")
        val root = FileUtil.toSystemIndependentName(base.toString())
        fun launched(paths: String) = SaffronCommand.forConfiguration(newConfiguration().apply { workingDirectory = root; platform = "ios"; this.paths = paths }, windows = false).parametersList.list.dropWhile { it != "run" }
        // A file, or a selection of such files, runs on its own platform, as a lens's scenario does.
        assertEquals(listOf("run", "--", "features/droid.feature"), launched("features/droid.feature"))
        assertEquals(listOf("run", "--", "features/droid.feature", "features/p.saffron:Droid"), launched("features/droid.feature features/p.saffron:Droid"))
        // A file with a scenario on iOS or the browser keeps it; so do Run all, Run tagged and a folder.
        assertEquals(listOf("run", "--platform", "ios", "--", "features/droid.feature", "features/p.saffron"), launched("features/droid.feature features/p.saffron"))
        assertEquals(listOf("run", "--platform", "ios"), launched(""))
        assertEquals(listOf("run", "--platform", "ios", "--", "features"), launched("features"))
    }

    fun `test the Platform choice is offered and passed only where saffron config json sets it up`() {
        withPlatformProject("{}") { base ->
            val service = SaffronStatusService.getInstance(project)
            service.platform = "ios"
            assertNull(SaffronProjectScan.mobilePlatforms(base))
            assertEquals(listOf("run"), SaffronCommand.arguments(SaffronRunner.prepare(project, "Saffron: run all") {}.configuration as SaffronRunConfiguration))
            assertEquals("", SaffronScenarioRun.platformOnDisk("ios", FileUtil.toSystemIndependentName(base.toString()), "features/p.saffron:Both", "Both"))
            // The run configuration's form hides the field without a mobile block.
            val editor = SaffronSettingsEditor()
            Disposer.register(testRootDisposable, editor)
            val c = newConfiguration().apply { workingDirectory = base.toString() }
            editor.resetFrom(c)
            assertFalse(UIUtil.findComponentsOfType(editor.component, JLabel::class.java).single { it.text == "Platform:" }.isVisible)
            // A platform a project does not set up is refused before the runner refuses it (exit 2).
            c.platform = "ios"
            assertThrows(RuntimeConfigurationError::class.java, "--platform ios: saffron.config.json sets up no mobile.ios device", ThrowableRunnable<Throwable> { c.checkConfiguration() })
        }
        withPlatformProject("""{"mobile":{"platforms":["android"],"ios":{"bundleId":"a","device":"P"},"android":{"apk":"a.apk"}}}""") { base ->
            val service = SaffronStatusService.getInstance(project)
            assertEquals(listOf("android"), SaffronProjectScan.mobilePlatforms(base))
            service.platform = "ios"
            assertEquals("", service.platformFor(base))
            assertEquals(listOf("run"), SaffronCommand.arguments(SaffronRunner.prepare(project, "Saffron: run all") {}.configuration as SaffronRunConfiguration))
            val editor = SaffronSettingsEditor()
            Disposer.register(testRootDisposable, editor)
            val c = newConfiguration().apply { workingDirectory = base.toString() }
            editor.resetFrom(c)
            assertTrue(UIUtil.findComponentsOfType(editor.component, JLabel::class.java).single { it.text == "Platform:" }.isVisible)
            val combo = UIUtil.findComponentsOfType(editor.component, com.intellij.openapi.ui.ComboBox::class.java).single { box -> (0 until box.model.size).any { box.model.getElementAt(it) == "android" } }
            assertEquals(listOf("", "android"), (0 until combo.model.size).map { combo.model.getElementAt(it) })
            combo.selectedItem = "android"
            editor.applyTo(c)
            assertEquals("android", c.platform)
            c.checkConfiguration()
            c.platform = "ios"
            assertThrows(RuntimeConfigurationError::class.java, "--platform ios: mobile.platforms in saffron.config.json does not list ios: add it", ThrowableRunnable<Throwable> { c.checkConfiguration() })
        }
    }

    private val named = """{"env":"dev","environments":{"dev":{},"staging":{}}}"""

    /** [withPlatformProject] with a saffron-ai of [version] installed. */
    private fun withEnvironments(config: String = named, version: String = "1.8.8", body: (Path, SaffronStatusService) -> Unit) = withPlatformProject(config) { base ->
        val service = SaffronStatusService.getInstance(project)
        val pkg = base.resolve("node_modules/saffron-ai")
        try {
            Files.createDirectories(pkg)
            Files.writeString(pkg.resolve("package.json"), """{"version":"$version"}""")
            service.discoverRoots()
            body(base, service)
        } finally {
            service.chooseEnvironment(base, "")
            base.resolve("node_modules").toFile().deleteRecursively()
        }
    }

    // saffron-ai 1.8.7: named environments.
    fun `test the Environment choice is passed on every launch path, and each environment keeps a configuration of its own`() = withEnvironments { base, service ->
        val root = FileUtil.toSystemIndependentName(base.toString())
        fun args(s: com.intellij.execution.RunnerAndConfigurationSettings) = SaffronCommand.arguments(s.configuration as SaffronRunConfiguration)
        fun lens(mode: String = "run") = SaffronScenarioRun.configuration(project, root, "features/p.saffron:Web", "Web", mode)
        val onDefault = lens()
        assertEquals(listOf("run", "--", "features/p.saffron:Web"), args(onDefault))
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base.resolve("features/p.saffron"))!!
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val made = RunManager.getInstance(project).createConfiguration("Run p.saffron", SaffronConfigurationType.INSTANCE.factory)
        (made.configuration as SaffronRunConfiguration).apply { workingDirectory = root; paths = "features/p.saffron" }
        RunManager.getInstance(project).addConfiguration(made)
        assertSame(made, contextAt(vf, null).findExisting())

        service.chooseEnvironment(base, "staging")
        assertEquals("staging", service.environmentFor(base))
        val staging = listOf("--env", "staging")
        for (mode in listOf("run", "replay", "headed")) assertTrue(mode, args(lens(mode)).containsAll(staging))
        // The Run tab of the run on the default environment reruns that one: its configuration is not rewritten.
        assertEquals("Run 'Web' on staging", lens().name)
        assertEquals(listOf("run", "--", "features/p.saffron:Web"), args(onDefault))
        // Right-click Run, and the gutter's; a configuration made on the default is not what they reuse now.
        val offered = (contextAt(vf, null).configurationsFromContext ?: emptyList()).mapNotNull { it.configuration as? SaffronRunConfiguration }.single()
        assertEquals(listOf("run") + staging + listOf("--", "features/p.saffron"), SaffronCommand.arguments(offered))
        assertNotSame(made, contextAt(vf, null).findExisting())
        // Before the extra arguments: an --env typed there is the last one, which the runner takes.
        offered.extraArgs = "--env dev"
        assertEquals(listOf("run") + staging + listOf("--env", "dev", "--", "features/p.saffron"), SaffronCommand.arguments(offered))
        // No other command takes it.
        offered.command = "report"; offered.extraArgs = ""
        assertEquals(listOf("report"), SaffronCommand.arguments(offered))

        // The run configuration's form keeps it.
        val editor = SaffronSettingsEditor()
        Disposer.register(testRootDisposable, editor)
        val c = newConfiguration().apply { workingDirectory = base.toString() }
        editor.resetFrom(c)
        val combo = UIUtil.findComponentsOfType(editor.component, com.intellij.openapi.ui.ComboBox::class.java).single { box -> (0 until box.model.size).any { box.model.getElementAt(it) == "staging" } }
        assertEquals(listOf("", "dev", "staging"), (0 until combo.model.size).map { combo.model.getElementAt(it) })
        combo.selectedItem = "staging"
        editor.applyTo(c)
        assertEquals("staging", c.environment)
        c.checkConfiguration()
    }

    fun `test a chosen environment that is gone is refused, never run on another one, and nothing is passed where none can be`() {
        withEnvironments { base, service ->
            service.chooseEnvironment(base, "qa")
            assertEquals("qa", service.environmentFor(base))
            val c = newConfiguration().apply { workingDirectory = base.toString(); environment = "qa" }
            assertThrows(RuntimeConfigurationError::class.java, "--env qa: saffron.config.json has no such environment. It has dev, staging", ThrowableRunnable<Throwable> { c.checkConfiguration() })
        }
        // 1.8.6 would take staging's data to the top address, and run the top's setup commands there.
        withEnvironments(version = "1.8.6") { base, service ->
            service.chooseEnvironment(base, "staging")
            // Chosen before: given, and refused, never run on the default instead.
            assertEquals("staging", service.environmentFor(base))
            val c = newConfiguration().apply { workingDirectory = base.toString(); environment = "staging" }
            val need = "--env staging: named environments need saffron-ai 1.8.7 or later, installed in the project: npm i -D saffron-ai@latest"
            assertThrows(RuntimeConfigurationError::class.java, need, ThrowableRunnable<Throwable> { c.checkConfiguration() })
            assertTrue(ai.saffron.jetbrains.ui.filesHint(SaffronProjectScan.scan(base.toString())).startsWith("Named environments need saffron-ai 1.8.7"))
            // Without an install npx may run an older one of the range too.
            base.resolve("node_modules/saffron-ai").toFile().deleteRecursively()
            Files.writeString(base.resolve("package.json"), """{"devDependencies":{"saffron-ai":"^1.8.0"}}""")
            try { assertTrue(SaffronProjectScan.environments(base)!!.old) } finally { Files.delete(base.resolve("package.json")) }
        }
        // Changed on disk since the plugin last looked: the launch looks again.
        withEnvironments { base, _ ->
            val c = newConfiguration().apply { workingDirectory = base.toString(); environment = "staging" }
            assertTrue(SaffronCommand.forConfiguration(c, windows = false).parametersList.list.containsAll(listOf("--env", "staging")))
            Files.writeString(base.resolve("node_modules/saffron-ai/package.json"), """{"version":"1.8.6"}""")
            assertThrows(com.intellij.execution.ExecutionException::class.java, "Nothing was run. --env staging: named environments need", ThrowableRunnable<Throwable> { SaffronCommand.forConfiguration(c, windows = false) })
            Files.writeString(base.resolve("node_modules/saffron-ai/package.json"), """{"version":"1.8.8"}""")
            Files.writeString(base.resolve("saffron.config.json"), """{"env":"dev","environments":{"dev":{}}}""")
            assertThrows(com.intellij.execution.ExecutionException::class.java, "Nothing was run. --env staging: saffron.config.json has no such environment. It has dev", ThrowableRunnable<Throwable> { SaffronCommand.forConfiguration(c, windows = false) })
        }
        // Without `environments`, --env means the test data only: a configuration may name one, the choice passes none.
        withEnvironments("""{"env":"dev"}""") { base, service ->
            service.chooseEnvironment(base, "staging")
            assertEquals("", service.environmentFor(base))
            assertNull(service.environmentsOf(base))
            newConfiguration().apply { workingDirectory = base.toString(); environment = "staging" }.checkConfiguration()
        }
    }

    fun `test an environment says whether it records, and Last Run where the run was`() {
        val e = ai.saffron.jetbrains.ui.SaffronEnvironments(listOf("dev", "staging"), "dev", "dev")
        assertEquals("Default (dev)", e.label(""))
        // SAFFRON_ENV sets another default, which the status names.
        assertEquals("Default (staging, replays only)", e.label("", "staging"))
        assertEquals("dev", e.label("dev"))
        assertEquals("staging, replays only", e.label("staging"))
        assertEquals("qa, not in saffron.config.json", e.label("qa"))
        assertEquals("Ran on staging. Runs you start here use dev (Environment, in the Files tab)", ai.saffron.jetbrains.ui.ranOnText("staging", "dev"))
        assertEquals("Ran on staging", ai.saffron.jetbrains.ui.ranOnText("staging", "staging"))
        withPlatformProject("""{"env":"dev","recordOn":"staging","environments":{"dev":{},"staging":{}}}""") { base ->
            assertEquals("staging", SaffronProjectScan.environments(base)?.records)
            val reports = Files.createDirectories(base.resolve(".saffron/reports"))
            try {
                Files.writeString(reports.resolve("latest.json"), """{"totals":{"green":2,"yellow":0,"red":0},"scenarios":[],"provenance":{"environment":"staging"}}""")
                assertEquals("Last run on staging: 2 passed · 0 pending review · 0 failed · ${'$'}0.00", SaffronProjectScan.scan(base.toString()).lastRun?.summary(""))
            } finally { base.resolve(".saffron").toFile().deleteRecursively() }
        }
    }

    fun `test the tags a scenario runs with are the feature's, its Rule's, its own and its Examples'`() {
        val text = "@mobile\nFeature: F\n  Scenario: A\n    Given a\n  @ios\n  Rule: R\n    @x\n    Scenario Outline: B\n      Given <v>\n      @android\n      Examples:\n        | v |\n        | 1 |\n    Scenario: C\n"
        assertEquals(setOf("@mobile"), SaffronScenarioRun.scenarioTags(text, 3))
        assertEquals(setOf("@mobile", "@ios", "@x", "@android"), SaffronScenarioRun.scenarioTags(text, 8))
        assertEquals(setOf("@mobile", "@ios"), SaffronScenarioRun.scenarioTags(text, 14))
        assertEquals("", SaffronScenarioRun.platformFor("android", setOf("@mobile", "@ios")))
        assertEquals("android", SaffronScenarioRun.platformFor("android", setOf("@ios")))
        assertEquals("ios", SaffronScenarioRun.platformFor("ios", setOf("@mobile")))
    }
}
