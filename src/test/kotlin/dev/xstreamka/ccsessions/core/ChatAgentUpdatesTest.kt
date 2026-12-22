package dev.xstreamka.ccsessions.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class ChatAgentUpdatesTest {
    @get:Rule val folder = TemporaryFolder()

    private val system by lazy { folder.newFolder("IDE cache").toPath() }
    private val home by lazy { folder.newFolder("home").toPath() }
    private val project by lazy { folder.newFolder("project").toPath() }
    private val bin by lazy { folder.newFolder("bin & tools").toPath() }
    private val windows = File.separatorChar == '\\'
    private val env by lazy { AgentEnvironment(system, home, mapOf("PATH" to bin.toString()), windows, listOf(project)) }
    private val codex = AgentTool.CODEX_ACP
    private val claude = AgentTool.CLAUDE_ACP

    private fun root(tool: AgentTool) = system.resolve("cc-sessions/acp/${tool.name}")

    private fun adapter(prefix: Path, tool: AgentTool, version: String, name: String = tool.pkg): Path {
        val dir = prefix.resolve("node_modules/${tool.pkg}")
        Files.createDirectories(dir.resolve("dist"))
        Files.writeString(dir.resolve("package.json"), """{"name":"$name","version":"$version"}""")
        return Files.createFile(dir.resolve("dist/index.js"))
    }

    private fun launch(agent: ChatAgent, configured: String = "") = CodexAcpLauncher.builder(
        system, configured, "", ClaudePaths(home.resolve(".claude")), project.toString(),
        env.env, home, windows, agent = agent,
    ).command().last()

    @Test fun launchAndDetectionAgreeAcrossBothCachesAndPreferIdeOnTies() {
        Files.createFile(bin.resolve(if (windows) "node.exe" else "node")).toFile().setExecutable(true)
        for ((tool, agent, cache) in listOf(
            Triple(codex, ChatAgent.CODEX, "codex-acp"), Triple(claude, ChatAgent.CLAUDE, "claude-acp"),
        )) {
            val ide = system.resolve("acp-agents/$cache")
            val old = adapter(ide.resolve("2.9.9"), tool, "2.9.9")
            val own = adapter(root(tool).resolve("2.10.0"), tool, "2.10.0")
            adapter(root(tool).resolve("2.11.0"), tool, "2.11.0", "wrong")
            Files.delete(adapter(ide.resolve("3.0.0"), tool, "3.0.0"))
            fun selected(path: Path, version: String) {
                assertEquals(path.toString(), launch(agent))
                assertEquals(InstalledAgent(version, path, AgentMethod.CHAT), ChatAgentUpdates.detect(env, tool, ""))
            }
            selected(own, "2.10.0")
            selected(adapter(ide.resolve("2.10.0"), tool, "2.10.0"), "2.10.0")
            selected(adapter(ide.resolve("2.10.1"), tool, "2.10.1"), "2.10.1")
            assertEquals(old.toString(), launch(agent, old.toString()))
            assertEquals(InstalledAgent("2.9.9", old, AgentMethod.EXTERNAL), ChatAgentUpdates.detect(env, tool, old.toString()))
            assertNull(ChatAgentUpdates.detect(env, tool, "$old --flag"))
        }
    }

    @Test fun ideFoldersKeepLauncherVersionRulesIndependentOfPackageMetadata() {
        Files.createFile(bin.resolve(if (windows) "node.exe" else "node")).toFile().setExecutable(true)
        val ide = system.resolve("acp-agents/codex-acp")
        adapter(root(codex).resolve("1.2.0"), codex, "1.2.0")
        val short = adapter(ide.resolve("1.2"), codex, "1.2.0")
        Files.delete(short.parent.parent.resolve("package.json"))
        assertEquals(short.toString(), launch(ChatAgent.CODEX))
        assertNull(ChatAgentUpdates.detect(env, codex, ""))

        val beta = adapter(ide.resolve("1.2.3-beta.1"), codex, "1.2.3-beta.1")
        assertEquals(beta.toString(), launch(ChatAgent.CODEX))
        assertNull(ChatAgentUpdates.detect(env, codex, ""))

        adapter(root(codex).resolve("9.0.0-beta.1"), codex, "9.0.0-beta.1")
        adapter(root(codex).resolve("v9.0.0"), codex, "9.0.0")

        val release = adapter(root(codex).resolve("1.2.3"), codex, "1.2.3")
        assertEquals(release.toString(), launch(ChatAgent.CODEX))
        val mismatched = adapter(ide.resolve("v1.2.4"), codex, "1.1.0")
        assertEquals(mismatched.toString(), launch(ChatAgent.CODEX))
        assertEquals(InstalledAgent("1.1.0", mismatched, AgentMethod.CHAT), ChatAgentUpdates.detect(env, codex, ""))
    }

    @Test fun pathNpmShimUsesPackageMetadataWithoutRunningTheAdapter() {
        assertNull(ChatAgentUpdates.detect(env, claude, ""))
        val script = adapter(bin, claude, "0.12.3")
        val shim = Files.createFile(bin.resolve("claude-agent-acp.cmd"))
        val win = AgentEnvironment(system, home, env.env, true, listOf(project))
        assertEquals(InstalledAgent("0.12.3", script, AgentMethod.CHAT), ChatAgentUpdates.detect(win, claude, ""))
        assertEquals(InstalledAgent("0.12.3", script, AgentMethod.EXTERNAL),
            ChatAgentUpdates.detect(win, claude, shim.toString()))
        if (!windows) {
            Files.createSymbolicLink(bin.resolve("claude-agent-acp"), script)
            assertEquals(InstalledAgent("0.12.3", script.toRealPath(), AgentMethod.CHAT),
                ChatAgentUpdates.detect(env, claude, ""))
        }
    }

    @Test fun installPublishesOnlyAfterValidationAndLeavesPreviousVersionsInPlace() {
        val previous = adapter(root(codex).resolve("1.0.0"), codex, "1.0.0")
        val target = root(codex).resolve("1.1.0")
        ChatAgentUpdates.install(env, codex, "1.1.0") { tmp ->
            assertEquals(root(codex), tmp.parent)
            assertTrue(Files.list(tmp).use { it.findAny().isEmpty })
            adapter(tmp, codex, "1.1.0")
            assertFalse(Files.exists(target))
            assertEquals(previous, ChatAgentUpdates.detect(env, codex, "")?.path)
        }
        val entry = target.resolve("node_modules/${codex.pkg}/dist/index.js")
        assertEquals(InstalledAgent("1.1.0", entry, AgentMethod.CHAT), ChatAgentUpdates.detect(env, codex, ""))
        assertTrue(Files.isRegularFile(previous))
        assertFalse(Files.exists(system.resolve("acp-agents")))
        assertThrows(IllegalStateException::class.java) {
            ChatAgentUpdates.install(env, codex, "1.1.0") { fail("unexpected reinstall") }
        }
        assertTrue(Files.isRegularFile(entry))
    }

    @Test fun firstInstallCanCreateAMissingSystemDirectory() {
        val fresh = AgentEnvironment(system.resolve("new"), home, emptyMap(), windows, listOf(project))
        ChatAgentUpdates.install(fresh, claude, "1.2.3") { adapter(it, claude, "1.2.3") }
        assertEquals("1.2.3", ChatAgentUpdates.detect(fresh, claude, "")?.version)
    }

    @Test fun failedOrInvalidInstallsLeaveNoTemporaryOrFinalVersion() {
        fun rejected(install: (Path) -> Unit) {
            assertThrows(Exception::class.java) { ChatAgentUpdates.install(env, claude, "1.2.3", install) }
            assertTrue(Files.list(root(claude)).use { it.findAny().isEmpty })
        }
        rejected { adapter(it, claude, "1.2.3", codex.pkg) }
        rejected { adapter(it, claude, "1.2.4") }
        rejected { Files.delete(adapter(it, claude, "1.2.3")) }
        rejected {
            adapter(it, claude, "1.2.3")
            throw IOException("npm")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ChatAgentUpdates.install(env, claude, "../1.2.3") { fail("unexpected npm") }
        }
    }

    @Test fun projectLinksCannotSupplyAnAdapterManifestOrInstallationDirectory() {
        assumeFalse(windows)
        val script = adapter(project, codex, "9.0.0")
        val link = Files.createSymbolicLink(bin.resolve("codex-acp"), script)
        assertNull(ChatAgentUpdates.detect(env, codex, ""))
        assertNull(ChatAgentUpdates.detect(env, codex, link.toString()))
        val cached = adapter(system.resolve("acp-agents/codex-acp/9.0.0"), codex, "9.0.0")
        val manifest = cached.parent.parent.resolve("package.json")
        Files.delete(manifest)
        Files.createSymbolicLink(manifest, script.parent.parent.resolve("package.json"))
        assertNull(ChatAgentUpdates.detect(env, codex, ""))
        Files.createSymbolicLink(system.resolve("cc-sessions"), project)
        assertThrows(IllegalStateException::class.java) {
            ChatAgentUpdates.install(env, codex, "1.0.0") { fail("unexpected npm") }
        }
        assertFalse(Files.exists(project.resolve("acp")))
    }

    @Test fun cleanupNeverFollowsLinksFromAnInvalidInstallation() {
        assumeFalse(windows)
        val external = adapter(home, codex, "1.0.0")
        assertThrows(IllegalStateException::class.java) {
            ChatAgentUpdates.install(env, codex, "1.0.0") { tmp ->
                Files.createSymbolicLink(tmp.resolve("node_modules"), home.resolve("node_modules"))
            }
        }
        assertTrue(Files.isRegularFile(external))
        assertTrue(Files.list(root(codex)).use { it.findAny().isEmpty })
    }
}
