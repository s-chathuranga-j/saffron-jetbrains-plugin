package ai.saffron.jetbrains

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.lang.LanguageDocumentation
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.jetbrains.jsonSchema.impl.inspections.JsonSchemaComplianceInspection
import java.nio.file.Files
import java.nio.file.Path

/** Help in saffron.extensions.json and saffron.config.json, from the schema of the saffron-ai installed on disk. */
class SaffronSchemaTest : BasePlatformTestCase() {

    private lateinit var top: Path

    override fun setUp() {
        super.setUp()
        top = Files.createTempDirectory("saffron-schema").toRealPath()
        VfsRootAccess.allowRootAccess(testRootDisposable, top.toString())
        myFixture.enableInspections(JsonSchemaComplianceInspection())
    }

    override fun tearDown() {
        try {
            FileEditorManager.getInstance(project).run { openFiles.forEach(::closeFile) }
            top.toFile().deleteRecursively()
            refresh()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun refresh() = VfsUtil.markDirtyAndRefresh(false, true, false, LocalFileSystem.getInstance().findFileByNioFile(top))

    /** saffron-ai as npm installs it in [dir], with a schema of one block, [block]; none for an older release. */
    private fun install(dir: String, block: String?, schema: String = "saffron.extensions.schema.json", at: String = "node_modules/saffron-ai") {
        val pkg = Files.createDirectories(top.resolve(dir).resolve(at))
        Files.writeString(pkg.resolve("package.json"), """{"name":"saffron-ai"}""")
        if (block != null) Files.writeString(
            pkg.resolve(schema),
            """{"${'$'}schema":"http://json-schema.org/draft-07/schema#","type":"object","additionalProperties":false,""" +
                """"properties":{"${'$'}schema":{"type":"string"},"$block":{"type":"object","description":"About $block."}}}""",
        )
    }

    private fun open(path: String, text: String) {
        val file = top.resolve(path)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(top)
        refresh()
        myFixture.configureFromExistingVirtualFile(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!)
        // The IDE completes nothing here while it still indexes.
        IndexingTestUtil.waitUntilIndexesAreReady(project)
    }

    private fun marks(): List<String> = myFixture.doHighlighting(HighlightSeverity.WEAK_WARNING).map { it.description }

    /** The blocks completion offers in [path], a file with none yet. */
    private fun offered(path: String): List<String> {
        open(path, "{\n  \"\"\n}\n")
        myFixture.editor.caretModel.moveToOffset(5)
        myFixture.completeBasic()
        return myFixture.lookupElementStrings.orEmpty() - "\$schema"
    }

    fun `test the installed schema completes, explains and checks saffron extensions json`() {
        install("", "helpers")
        assertEquals(listOf("helpers"), offered("saffron.extensions.json"))

        open("saffron.extensions.json", """{ "helpers": {} }""")
        assertEquals(emptyList<String>(), marks())
        val name = myFixture.file.findElementAt(3)!!
        val doc = LanguageDocumentation.INSTANCE.forLanguage(name.language).generateDoc(name.parent.parent, name)
        assertTrue(doc, doc!!.contains("About helpers."))

        open("saffron.extensions.json", """{ "helper": {}, "helpers": 1 }""")
        assertEquals(listOf("Property 'helper' is not allowed", "Incompatible types.\n Required: object. Actual: integer."), marks())
    }

    fun `test without the schema in the install, or without an install, the file gets no help and no marks`() {
        for (install in listOf({}, { install("", null) })) {
            install()
            for (file in listOf("saffron.extensions.json", "saffron.config.json")) {
                assertEquals(emptyList<String>(), offered(file))
                open(file, """{ "helper": {}, "helpers": 1 }""")
                assertEquals(emptyList<String>(), marks())
            }
        }
    }

    fun `test saffron config json has its own schema, and no other file gets either`() {
        install("", "helpers")
        install("", "browser", "saffron.schema.json")
        assertEquals(listOf("browser"), offered("saffron.config.json"))
        assertEquals(listOf("helpers"), offered("saffron.extensions.json"))
        assertEquals(emptyList<String>(), offered("other.json"))
    }

    fun `test each project gets the schema of its own install, the nearest one in its folder or above it`() {
        install("", "helpers")
        install("own", "plugins")
        install("old", null)
        assertEquals(listOf("helpers"), offered("packages/web/saffron.extensions.json"))
        assertEquals(listOf("plugins"), offered("own/saffron.extensions.json"))
        // The nearest install is an older release: the newer one above it is not this project's.
        assertEquals(emptyList<String>(), offered("old/saffron.extensions.json"))
    }

    fun `test a linked install is followed, as pnpm links it`() {
        if (SystemInfo.isWindows) return
        install("", "helpers", at = "node_modules/.pnpm/saffron-ai@1.0.0/node_modules/saffron-ai")
        Files.createSymbolicLink(top.resolve("node_modules/saffron-ai"), Path.of(".pnpm/saffron-ai@1.0.0/node_modules/saffron-ai"))
        assertEquals(listOf("helpers"), offered("saffron.extensions.json"))
    }

    fun `test an install, an update and a removal reach a file already open`() {
        open("saffron.extensions.json", """{ "plugins": {} }""")
        assertEquals(emptyList<String>(), marks())
        // An older release first, then one with the schema.
        install("", null)
        refresh()
        assertEquals(emptyList<String>(), marks())
        install("", "helpers")
        refresh()
        assertEquals(listOf("Property 'plugins' is not allowed"), marks())
        install("", "plugins")
        refresh()
        assertEquals(emptyList<String>(), marks())
        install("", "helpers")
        refresh()
        assertEquals(listOf("Property 'plugins' is not allowed"), marks())
        top.resolve("node_modules/saffron-ai").toFile().deleteRecursively()
        refresh()
        assertEquals(emptyList<String>(), marks())
    }

    fun `test an install the IDE did not see, as in a folder above the opened project, comes when the file is opened again`() {
        open("packages/web/saffron.extensions.json", """{ "plugins": {} }""")
        assertEquals(emptyList<String>(), marks())
        for ((block, expected) in listOf("helpers" to listOf("Property 'plugins' is not allowed"), "plugins" to emptyList())) {
            install("", block)
            FileEditorManager.getInstance(project).closeFile(myFixture.file.virtualFile)
            myFixture.openFileInEditor(myFixture.file.virtualFile)
            PlatformTestUtil.waitWithEventsDispatching("The $block schema did not come", { marks() == expected }, 10)
        }
    }

    // From here on with the two schemas as the saffron-ai package ships them, copied into the test resources.

    private val config = "saffron.config.json"
    private val extensions = "saffron.extensions.json"
    private val shipped = mapOf(config to "saffron.schema.json", extensions to "saffron.extensions.schema.json")

    private fun shippedSchema(file: String): String = javaClass.getResource("/${shipped[file]}")!!.readText()

    private fun installShipped() {
        val pkg = Files.createDirectories(top.resolve("node_modules/saffron-ai"))
        Files.writeString(pkg.resolve("package.json"), """{"name":"saffron-ai"}""")
        for (file in shipped.keys) Files.writeString(pkg.resolve(shipped[file]!!), shippedSchema(file))
    }

    /** What completion offers at the | in [text]. */
    private fun offeredIn(file: String, text: String): List<String> {
        open(file, text.replace("|", ""))
        myFixture.editor.caretModel.moveToOffset(text.indexOf('|'))
        myFixture.completeBasic()
        return myFixture.lookupElementStrings.orEmpty()
    }

    /** The settings the schema has in [block], such as "db.databases.*" where * is any name. */
    private fun settings(file: String, block: String): Set<String> {
        val root = JsonParser.parseString(shippedSchema(file)).asJsonObject
        fun child(of: JsonObject, name: String): JsonObject {
            val next = if (name == "*") of.getAsJsonObject("additionalProperties") else of.getAsJsonObject("properties").getAsJsonObject(name)
            return next.get("\$ref")?.asString?.removePrefix("#/")?.split("/")?.fold(root) { at, key -> at.getAsJsonObject(key) } ?: next
        }
        val at = block.split(".").filter { it.isNotEmpty() }.fold(root, ::child)
        return at.getAsJsonObject("properties").keySet().toSet()
    }

    fun `test completion offers every setting and no other, at the top and in each block of both files`() {
        installShipped()
        val blocks = mapOf(
            config to listOf(
                "", "ai", "ai.models", "results", "hooks", "api", "api.services.*", "db", "db.databases.*", "mobile", "mobile.ios", "mobile.android", "mobile.ios.cloud", "mobile.android.cloud",
                "accessibility", "transport", "transport.browser", "transport.api", "ci", "secrets", "explore", "sessions.*",
                "environments.*",
            ),
            extensions to listOf("", "helpers.*", "plugins.*"),
        )
        assertTrue(settings(config, "").containsAll(listOf("baseURL", "browser", "ai", "results", "hooks")))
        assertEquals(setOf("trace", "video", "screenshot", "junit"), settings(config, "results"))
        for ((file, paths) in blocks) for (block in paths) {
            val text = block.split(".").filter { it.isNotEmpty() }.foldRight("{ \"|\" }") { name, inner -> "{ \"${name.replace("*", "one")}\": $inner }" }
            assertEquals("$file, in \"$block\"", settings(file, block).sorted(), offeredIn(file, text).sorted())
        }
        // An environment's own blocks take what the ones at the top take, but for the contract, which stands at the top alone.
        val environment = { inner: String -> offeredIn(config, "{ \"env\": \"test\", \"environments\": { \"test\": $inner } }") }
        assertEquals(settings(config, "api.services.*") - "contract", environment("{ \"api\": { \"services\": { \"one\": { \"|\" } } } }").toSet() - "contract")
        assertEquals(settings(config, "hooks"), environment("{ \"hooks\": { \"|\" } }").toSet())
        assertEquals(settings(config, "db"), environment("{ \"db\": { \"|\" } }").toSet())
    }

    fun `test completion offers the values a setting takes`() {
        installShipped()
        assertEquals(listOf("antigravity", "claude", "codex", "cursor"), offeredIn(config, """{ "ai": { "provider": "|" } }""").sorted())
        val accounts = listOf("antigravity:plan", "claude:cloud", "claude:key", "claude:plan", "codex:key", "codex:plan", "cursor:plan")
        assertEquals(accounts, offeredIn(config, """{ "ai": { "accounts": ["|"] } }""").sorted())
        assertEquals(listOf("off", "on", "retain-on-failure"), offeredIn(config, """{ "results": { "trace": "|" } }""").sorted())
        val browsers = listOf("chrome", "chromium", "firefox", "msedge", "webkit")
        assertEquals(browsers, offeredIn(config, """{ "browser": "|" }""").sorted())
        assertEquals(browsers, offeredIn(config, """{ "browser": ["|"] }""").sorted())
        assertEquals(listOf("false", "true"), offeredIn(config, """{ "strict": | }""").sorted())
    }

    fun `test the documentation of a setting says what it is for, and of one at the top where its place is now`() {
        installShipped()
        fun doc(file: String, text: String): String {
            open(file, text.replace("|", ""))
            val name = myFixture.file.findElementAt(text.indexOf('|') + 1)!!
            return LanguageDocumentation.INSTANCE.forLanguage(name.language).generateDoc(name.parent.parent, name).orEmpty()
        }
        for ((file, text, says) in listOf(
            Triple(config, """{ "|ai": {} }""", "Who records and heals, how carefully, and what it may cost."),
            Triple(config, """{ "ai": { "|maxCostUsd": 5 } }""", "Starts no new AI session once the run has cost this many dollars."),
            Triple(config, """{ "|maxCostUsd": 5 }""", "Its place is in &quot;ai&quot; now."),
            Triple(config, """{ "|trace": "on" }""", "Its place is in &quot;results&quot; now."),
            Triple(config, """{ "ai": { "|accounts": ["claude:plan"] } }""", "When one runs out, the next takes over."),
            Triple(config, """{ "ai": { "models": { "|codex:key": "m" } } }""", "The model of your Codex API key alone."),
            // A name in a wrong place: where it goes.
            Triple(config, """{ "|accounts": ["claude:plan"] }""", "This setting goes in &quot;ai&quot;."),
            Triple(config, """{ "ai": { "|trace": "on" } }""", "This setting goes in &quot;results&quot;."),
            Triple(config, """{ "ai": { "|workers": 2 } }""", "at the top of the file, not in &quot;ai&quot;."),
            Triple(config, """{ "|helpers": {} }""", "Helpers and plugins go in saffron.extensions.json"),
            Triple(extensions, """{ "helpers": { "queue": { "|package": "saffron-plugin-queue" } } }""", "A package from npm goes under &quot;plugins&quot;."),
            Triple(config, """{ "db": { "|url": "{env:DATABASE_URL}" } }""", "The address, read from your environment"),
            Triple(config, """{ "db": { "databases": { "one": { "|url": "{env:ONE_URL}" } } } }""", "The address, read from your environment"),
            Triple(extensions, """{ "helpers": { "queue": { "|start": "node queue.mjs" } } }""", "The command that starts it"),
            Triple(extensions, """{ "plugins": { "queue": { "|package": "saffron-plugin-queue" } } }""", "The npm package, by its name."),
        )) doc(file, text).let { assertTrue("$text: $it", it.contains(says)) }
    }

    fun `test a wrong place, a setting given twice, an unknown name, a wrong type and a wrong value are marked`() {
        installShipped()
        // The IDE's own words for a name that has another place, or stands there too. The documentation of the name says which place.
        val elsewhere = "Validates against 'not' schema"
        for ((file, text, mark) in listOf(
            Triple(config, """{ "ai": { "trace": "on" } }""", elsewhere),
            Triple(config, """{ "ai": { "workers": 2 } }""", elsewhere),
            Triple(config, """{ "results": { "strict": true } }""", elsewhere),
            Triple(config, """{ "hooks": { "maxTurns": 5 } }""", elsewhere),
            Triple(config, """{ "ci": { "maxCostUsd": 5 } }""", elsewhere),
            Triple(config, """{ "helpers": {} }""", elsewhere),
            Triple(config, """{ "results": { "trace": "on" }, "trace": "on" }""", elsewhere),
            Triple(config, """{ "api": { "services": { "orders": { "baseURL": "https://orders.example.com", "start": "node orders.mjs" } } } }""", elsewhere),
            Triple(config, """{ "db": { "url": "{env:A}", "databases": { "one": { "url": "{env:B}" } } } }""", elsewhere),
            Triple(config, """{ "db": { "databases": { "one": { "url": "{env:A}", "port": 1 } } } }""", "Property 'port' is not allowed"),
            Triple(config, """{ "mobile": { "ios": { "bundleId": "a" } } }""", elsewhere),
            Triple(config, """{ "mobile": { "ios": { "bundleId": "a", "device": "x", "devices": ["y"] } } }""", elsewhere),
            Triple(config, """{ "mobile": { "ios": { "bundleId": "a", "app": "a.ipa", "device": "x", "cloud": { "provider": "testmu" } } } }""", elsewhere),
            Triple(config, """{ "colour": 1 }""", "Property 'colour' is not allowed"),
            Triple(config, """{ "ai": { "modle": "x" } }""", "Property 'modle' is not allowed"),
            Triple(config, """{ "workers": "4" }""", "Incompatible types.\n Required: integer. Actual: string."),
            Triple(config, """{ "maxCostUsd": "5" }""", "Incompatible types.\n Required: number. Actual: string."),
            Triple(config, """{ "hooks": { "setup": 5 } }""", "Incompatible types.\n Required one of: array, string. Actual: integer."),
            Triple(config, """{ "results": { "trace": "yes" } }""", "Value should be one of: \"off\", \"on\", \"retain-on-failure\""),
            Triple(config, """{ "ai": { "provider": "github" } }""", "Value should be one of: \"claude\", \"codex\", \"antigravity\", \"cursor\""),
            Triple(config, """{ "ci": { "provider": "claude" } }""", "Value should be one of: \"github\", \"azure\""),
            Triple(config, """{ "workers": 0 }""", "Less than the minimum 1"),
            Triple(config, """{ "db": {} }""", "property 'url'"),
            Triple(config, """{ "accounts": ["claude:plan"] }""", elsewhere),
            Triple(config, """{ "models": { "claude": "m" } }""", elsewhere),
            Triple(config, """{ "ai": { "accounts": ["claude"] } }""", "Value should be one of: \"claude:plan\", \"claude:key\", \"claude:cloud\""),
            Triple(config, """{ "ai": { "models": { "claud": "m" } } }""", "Property 'claud' is not allowed"),
            // Two answers to one question.
            Triple(config, """{ "ai": { "accounts": ["claude:plan"], "provider": "claude" } }""", elsewhere),
            Triple(config, """{ "ai": { "models": { "claude": "m" }, "healModel": "h" } }""", elsewhere),
            Triple(config, """{ "provider": "claude", "ai": { "accounts": ["claude:plan"] } }""", elsewhere),
            Triple(extensions, """{ "workers": 4 }""", elsewhere),
            Triple(extensions, """{ "helpers": { "queue": { "start": "node queue.mjs", "baseURL": "http://127.0.0.1:4555", "contract": "queue.json", "port": 1 } } }""", "Property 'port' is not allowed"),
            Triple(extensions, """{ "helpers": { "queue": { "start": "node queue.mjs", "baseURL": "http://127.0.0.1:4555" } } }""", "Missing required property 'contract'"),
            Triple(extensions, """{ "plugins": { "queue": { "package": "saffron-plugin-queue", "start": "node queue.mjs" } } }""", elsewhere),
            Triple(extensions, """{ "plugins": ["queue"] }""", "Incompatible types.\n Required: object. Actual: array."),
        )) {
            open(file, text)
            marks().let { assertTrue("$text: $it", it.size == 1 && it[0].contains(mark)) }
        }
    }

    fun `test a good file has no mark, with every block, and with the settings of the blocks at the top`() {
        installShipped()
        val all = """
            {
              "${'$'}schema": "./node_modules/saffron-ai/saffron.schema.json",
              "baseURL": "https://shop.example.com", "features": "features", "browser": ["chromium", "webkit"], "device": "iPhone 15", "viewport": "1280x720",
              "workers": 4, "shardBy": "file", "retries": 0, "actionTimeoutMs": 8000, "pollIntervalMs": 50, "strict": true, "storageState": "auth/all.json",
              "sessions": { "buyer": { "storageState": "auth/buyer.json" } }, "dataDir": "data", "env": "staging", "environments": { "staging": { "baseURL": "https://staging.example.com", "api": { "services": { "orders": { "baseURL": "https://orders.staging.example.com" } } } } }, "recordOn": "staging", "timezone": "Europe/Berlin", "dateLocale": "de-DE",
              "requirementTag": "^@REQ", "capabilities": { "sso": false },
              "ai": {
                "provider": "claude", "model": "m", "healModel": "h", "antigravityApiKey": false, "maxTurns": 150, "snapshotMode": "full", "agentWorkers": 2, "reuseSteps": true,
                "verifyProposals": true, "stabilityProofs": 2, "rowProofs": 1, "assertionPolicy": "strict", "maxCostUsd": 5, "maxAgentMinutes": 30, "maxSessionMinutes": 10
              },
              "results": { "trace": "retain-on-failure", "video": "off", "screenshot": "full-page" },
              "hooks": { "setup": ["npm run seed", "npm run warm"], "teardown": "npm run clean", "reset": "npm run reset", "hookTimeoutMs": 60000 },
              "api": {
                "baseURL": "https://api.example.com", "contract": "openapi.json", "transcript": "on-failure",
                "services": { "orders": { "baseURL": "https://orders.example.com", "contract": "orders.json", "headers": { "X-Key": "{env:ORDERS_KEY}" } } }
              },
              "db": { "url": "{env:DATABASE_URL}", "allow": ["localhost"], "writes": true, "cleanup": "inserts", "timeout": 5000, "redactColumns": ["ssn"] },
              "mobile": {
                "ios": { "bundleId": "com.example.app", "app": "app.ipa", "locale": "en-US", "cloud": { "provider": "saucelabs", "device": "iPhone 1[56]", "os": "17", "region": "eu-central-1" } },
                "android": { "bundleId": "com.example.app", "app": "app.apk", "devices": ["Pixel_9_Pro", "Pixel_7"] },
                "platforms": ["ios", "android"], "actionTimeoutMs": 15000, "readyTimeoutMs": 30000, "scrollLimit": 10
              },
              "accessibility": { "scan": true, "failTests": "steps", "standard": "wcag22aa", "exclude": ["iframe"] },
              "transport": {
                "browser": { "cdpEndpoint": "http://127.0.0.1:9222" }, "module": "transport.mjs",
                "api": { "proxy": "http://proxy.example.com", "ignoreHTTPSErrors": true, "headers": { "X-Team": "{env:TEAM}" } }
              },
              "ci": { "provider": "azure", "organization": "https://dev.azure.com/example", "project": "shop", "cacheRuns": 20, "cacheMB": 500 },
              "secrets": { "origins": ["https://login.example.com"] },
              "explore": { "hosts": ["https://help.example.com"], "readOnly": true }
            }
        """.trimIndent()
        // Every setting there is, so a new one is added here too.
        assertEquals(settings(config, ""), JsonParser.parseString(all).asJsonObject.keySet().toSet())
        open(config, all)
        assertEquals(emptyList<String>(), marks())

        open(config, """{ "db": { "databases": { "default": { "url": "{env:A}" }, "orders": { "url": "{env:B}", "writes": true, "allow": ["localhost"], "timeout": 5, "cleanup": "all", "redactColumns": ["ssn"] } } } }""")
        assertEquals(emptyList<String>(), marks())

        // The accounts take the place of a provider and its models.
        open(config, """{ "ai": { "accounts": ["claude:plan", "codex:plan", "codex:key"], "models": { "claude": "m", "codex": { "record": "m", "heal": "h" }, "codex:key": { "heal": "h" } }, "maxCostUsd": 5 } }""")
        assertEquals(emptyList<String>(), marks())
        open(config, """{ "ai": { "provider": "codex", "models": { "codex": "m" } } }""")
        assertEquals(emptyList<String>(), marks())

        // As a file was written before the blocks. That goes on working, so nothing is marked.
        open(config, """
            {
              "provider": "codex", "model": "m", "healModel": "h", "antigravityApiKey": false, "maxTurns": 150, "snapshotMode": "none", "agentWorkers": 1, "reuseSteps": false,
              "verifyProposals": false, "stabilityProofs": 0, "rowProofs": 0, "assertionPolicy": "adaptable-mid", "maxCostUsd": 0.5, "maxAgentMinutes": 30, "maxSessionMinutes": 10,
              "trace": "on", "video": "on", "screenshot": "off", "setup": "npm run seed", "teardown": ["npm run clean"], "reset": "npm run reset", "hookTimeoutMs": 1000
            }
        """.trimIndent())
        assertEquals(emptyList<String>(), marks())

        open(extensions, """
            {
              "helpers": { "queue": { "start": "node helpers/queue.mjs", "baseURL": "http://127.0.0.1:4555", "contract": "helpers/queue.json", "env": ["QUEUE_URL"], "headers": { "X-Key": "{env:QUEUE_KEY}" } } },
              "plugins": { "mail": { "package": "@team/saffron-plugin-mail", "env": ["MAIL_URL"], "baseURL": "http://127.0.0.1:4666" } }
            }
        """.trimIndent())
        assertEquals(emptyList<String>(), marks())
    }
}
