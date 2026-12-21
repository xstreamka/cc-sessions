package dev.xstreamka.ccsessions.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class CodexAcpLauncherTest {
    @get:Rule val folder = TemporaryFolder()

    private val root by lazy { folder.root.toPath() }
    private val home by lazy { folder.newFolder("test home").toPath() }
    private val system by lazy { folder.newFolder("IDE cache").toPath() }
    private val project by lazy { folder.newFolder("work & test").toPath() }
    private val bin by lazy { folder.newFolder("test tools").toPath() }
    private val local by lazy { ClaudePaths(home.resolve(".claude")) }
    private val wsl by lazy { ClaudePaths.forWsl("Test Linux", folder.newFolder("linux").toPath(), "/home/test user") }
    private val windows = File.separatorChar == '\\'
    private val adapterName = if (windows) "codex-acp.exe" else "codex-acp"
    private val claudeName = if (windows) "claude-agent-acp.exe" else "claude-agent-acp"
    private val claudeEntry = "node_modules/@agentclientprotocol/claude-agent-acp/dist/index.js"
    private val nodeName = if (windows) "node.exe" else "node"

    private fun file(path: Path, executable: Boolean = true): Path {
        Files.createDirectories(path.parent)
        Files.createFile(path)
        if (executable) assumeTrue(path.toFile().setExecutable(true))
        return path
    }

    private fun cache(version: String) = file(system.resolve("acp-agents/codex-acp/$version")
        .resolve("node_modules/@agentclientprotocol/codex-acp/dist/index.js"), false)

    private fun launch(
        adapter: String = "", cli: String = "codex", path: String = bin.toString(),
        paths: ClaudePaths = local, cwd: String = if (paths.isWsl) "/work & test" else project.toString(),
        windowsHost: Boolean = windows, projectRoot: String = cwd, agent: ChatAgent = ChatAgent.CODEX,
    ): ProcessBuilder {
        val env = mapOf(
            "PATH" to path, "CODEX_HOME" to home.resolve("custom profile").toString(),
            "CODEX_PATH" to "inherited", "APP_SERVER_LOGS" to "debug", "DEBUG" to "*",
            "NODE_OPTIONS" to "--inspect", "INITIAL_AGENT_MODE" to "override",
            "CLAUDE_CODE_EXECUTABLE" to "inherited", "CLAUDE_CONFIG_DIR" to "other",
            "CLAUDE_AGENT_LOGS" to "logs", "CLAUDE_AGENT_ACP_PROTOCOL" to "v2",
            "WSLENV" to "CODEX_HOME/p:CODEX_PATH/p:PATH/l",
        )
        return CodexAcpLauncher.builder(system, adapter, cli, paths, cwd, env, home, windowsHost, projectRoot, agent)
    }

    @Test fun ordinaryClaudeLoginKeepsTheDefaultProfileLocation() {
        file(bin.resolve(claudeName))
        val pb = CodexAcpLauncher.builder(system, "", "claude", local, project.toString(),
            mapOf("PATH" to bin.toString()), home, windows, agent = ChatAgent.CLAUDE)
        assertNull(pb.environment()["CLAUDE_CONFIG_DIR"])
    }

    @Test fun claudeUsesNewestIdePackageAndBundledCliWithSelectedProfile() {
        cache("99.0.0")
        val agents = system.resolve("acp-agents/claude-acp")
        file(agents.resolve("0.99.0/$claudeEntry"), false)
        val script = file(agents.resolve("0.118.1/$claudeEntry"), false)
        Files.createDirectories(agents.resolve("0.119.0"))
        file(bin.resolve(claudeName))
        val node = file(bin.resolve(nodeName))
        val paths = ClaudePaths(home.resolve("custom & profile"))
        for (cli in listOf("", "claude")) {
            val process = launch(cli = cli, paths = paths, agent = ChatAgent.CLAUDE)
            assertEquals(listOf(node.toString(), script.toString()), process.command())
            assertEquals(project.toFile(), process.directory())
            assertFalse(process.redirectErrorStream())
            val env = process.environment()
            assertEquals(paths.configDir.toString(), env["CLAUDE_CONFIG_DIR"])
            assertNull(env["CLAUDE_AGENT_ACP_PROTOCOL"])
            for (key in listOf("CLAUDE_CODE_EXECUTABLE", "CLAUDE_AGENT_LOGS", "CODEX_PATH", "CODEX_HOME",
                "APP_SERVER_LOGS", "NODE_OPTIONS")) assertNull(key, env[key])
        }
    }

    @Test fun claudePathFallbackAndManualOverrideKeepCliOutOfArguments() {
        cache("1.0.0")
        file(bin.resolve(adapterName))
        val failure = assertThrows(IllegalStateException::class.java) {
            launch(cli = "claude", agent = ChatAgent.CLAUDE)
        }
        assertEquals(I18n.msg("chat.launch.claude.adapter"), failure.message)
        val acp = file(bin.resolve(claudeName))
        val cli = file(bin.resolve("my & cli.exe"))
        val process = launch(cli = cli.toString(), agent = ChatAgent.CLAUDE)
        assertEquals(listOf(acp.toString()), process.command())
        assertEquals(cli.toString(), process.environment()["CLAUDE_CODE_EXECUTABLE"])
        val script = file(bin.resolve("my & adapter.js"), false)
        assertEquals(I18n.msg("chat.launch.claude.node"), assertThrows(IllegalStateException::class.java) {
            launch(script.toString(), "claude", agent = ChatAgent.CLAUDE)
        }.message)
        val node = file(bin.resolve(nodeName))
        val manual = launch(script.toString(), "claude", agent = ChatAgent.CLAUDE)
        assertEquals(listOf(node.toString(), script.toString()), manual.command())
    }

    @Test fun claudeRejectsRelativeProfileProjectToolsAndCommandLines() {
        val good = file(bin.resolve(claudeName))
        val bad = file(project.resolve("tools/$claudeName"))
        val cwd = Files.createDirectories(project.resolve("src")).toString()
        for (value in listOf("claude --version", "$good --flag", "codex", bad.toString())) {
            assertThrows(IllegalArgumentException::class.java) {
                launch(value, "claude", cwd = cwd, projectRoot = project.toString(), agent = ChatAgent.CLAUDE)
            }
            assertThrows(IllegalArgumentException::class.java) {
                launch(cli = value, cwd = cwd, projectRoot = project.toString(), agent = ChatAgent.CLAUDE)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            launch(cli = "claude", paths = ClaudePaths(Path.of(".claude")), agent = ChatAgent.CLAUDE)
        }
    }

    @Test fun claudeNpmLinkResolvesToScriptButProjectLinksCannotSupplyTools() {
        assumeTrue(!windows)
        val npm = Files.createDirectories(bin.resolve("node_modules/.bin"))
        val script = file(bin.resolve(claudeEntry))
        Files.createSymbolicLink(npm.resolve(claudeName), npm.relativize(script))
        Files.createSymbolicLink(npm.resolve("node"), file(project.resolve("node")))
        val cli = Files.createSymbolicLink(npm.resolve("claude"), file(project.resolve("cli")))
        val node = file(home.resolve(".nvm/versions/node/v22.12.0/bin/node"))
        val process = launch(cli = "claude", path = npm.toString(), agent = ChatAgent.CLAUDE)
        assertEquals(listOf(node.toString(), script.toString()), process.command())
        val failure = assertThrows(IllegalArgumentException::class.java) {
            launch(cli = cli.toString(), path = npm.toString(), agent = ChatAgent.CLAUDE)
        }
        assertEquals(I18n.msg("chat.launch.claude.cli"), failure.message)
    }

    @Test fun claudeWindowsNpmShimUsesNodeAndIgnoresMixedCaseOverrides() {
        val shim = file(bin.resolve("claude-agent-acp.cmd"), false)
        val script = file(bin.resolve(claudeEntry), false)
        val node = file(bin.resolve("node.exe"))
        val env = mapOf("Path" to bin.toString(), "Claude_Code_Executable" to "override",
            "Claude_Config_Dir" to "other", "Claude_Agent_Logs" to "logs")
        for (adapter in listOf("", shim.toString())) {
            val process = CodexAcpLauncher.builder(system, adapter, "claude", local, project.toString(),
                env, home, true, agent = ChatAgent.CLAUDE)
            assertEquals(listOf(node.toString(), script.toString()), process.command())
            assertEquals(local.configDir.toString(), process.environment()["CLAUDE_CONFIG_DIR"])
            assertFalse(process.environment().values.any { it in listOf("override", "other", "logs") })
        }
    }

    @Test fun claudeWslUsesOnlyLinuxAdapterAndSelectedLinuxProfile() {
        file(system.resolve("acp-agents/claude-acp/0.118.1/$claudeEntry"), false)
        file(bin.resolve(claudeName))
        val linux = wsl.wsl!!.root
        val paths = ClaudePaths(linux.resolve("home/test user/custom profile"), wsl.wsl)
        file(linux.resolve("usr/bin/claude-agent-acp"), false)
        val process = launch(cli = "claude", paths = paths, agent = ChatAgent.CLAUDE)
        val args = process.command()
        assertEquals("/usr/bin/claude-agent-acp", args.last())
        assertTrue("CLAUDE_CONFIG_DIR=/home/test user/custom profile" in args)
        assertTrue(args.windowed(2).contains(listOf("-u", "CLAUDE_CODE_EXECUTABLE")))
        assertTrue(args.none { it.startsWith("CLAUDE_CODE_EXECUTABLE=") || it.startsWith("CODEX_HOME=") })
        for (key in listOf("CLAUDE_CODE_EXECUTABLE", "CLAUDE_CONFIG_DIR", "CLAUDE_AGENT_LOGS", "WSLENV")) {
            assertNull(process.environment()[key])
        }
        val cli = "/opt/tools/my cli"
        file(linux.resolve(cli.drop(1)), false)
        file(linux.resolve("opt/tools/index.js"), false)
        file(linux.resolve("usr/bin/node"), false)
        val manual = CodexAcpLauncher.builder(system, "/opt/tools/index.js", cli, wsl, "/work & test",
            agent = ChatAgent.CLAUDE).command()
        assertEquals(listOf("/usr/bin/node", "/opt/tools/index.js"), manual.takeLast(2))
        assertTrue("CLAUDE_CODE_EXECUTABLE=$cli" in manual)
        assertTrue("CLAUDE_CONFIG_DIR=/home/test user/.claude" in manual)
        for (profile in listOf(home, linux.resolve("mnt/c/profile"))) {
            assertThrows(IllegalArgumentException::class.java) {
                launch(cli = "claude", paths = ClaudePaths(profile, wsl.wsl), agent = ChatAgent.CLAUDE)
            }
        }
    }

    @Test fun explicitBinaryWinsAndCliIsOnlyAnEnvironmentValue() {
        cache("2.16.1")
        file(bin.resolve(adapterName))
        val adapter = file(root.resolve("custom & tools/adapter.exe"))
        val cli = file(root.resolve("custom & tools/app cli.exe"))
        val process = launch(adapter.toString(), cli.toString())
        assertEquals(listOf(adapter.toString()), process.command())
        assertEquals(project.toFile(), process.directory())
        assertFalse(process.redirectErrorStream())
        val env = process.environment()
        assertEquals(home.resolve("custom profile").toString(), env["CODEX_HOME"])
        assertEquals(cli.toString(), env["CODEX_PATH"])
        for (key in listOf("APP_SERVER_LOGS", "DEBUG", "NODE_OPTIONS", "INITIAL_AGENT_MODE")) assertNull(env[key])
    }

    @Test fun latestInstalledAdapterUsesPathNodeBeforeNvm() {
        cache("2.9.9")
        val script = cache("2.10.11")
        cache("2.10.9")
        cache("latest")
        Files.createDirectories(system.resolve("acp-agents/codex-acp/3.0.0"))
        file(home.resolve(".nvm/versions/node/v99.0.0/bin/$nodeName"))
        file(bin.resolve(adapterName))
        val node = file(bin.resolve(nodeName))
        for (cli in listOf("", "codex")) {
            val process = launch(cli = cli)
            assertEquals(listOf(node.toString(), script.toString()), process.command())
            assertNull(process.environment()["CODEX_PATH"])
        }
    }

    @Test fun explicitScriptUsesLatestInstalledNvmNodeWhenPathHasNone() {
        val script = file(bin.resolve("my adapter.js"), false)
        cache("2.9.0")
        file(home.resolve(".nvm/versions/node/v22.9.1/bin/$nodeName"))
        val node = file(home.resolve(".nvm/versions/node/v22.10.0/bin/$nodeName"))
        Files.createDirectories(home.resolve(".nvm/versions/node/v24.0.0"))
        assertEquals(listOf(node.toString(), script.toString()), launch(script.toString()).command())
    }

    @Test fun fallbackIgnoresEmptyRelativeAndProjectPathEntries() {
        val bad = file(project.resolve("bin/$adapterName"))
        val good = file(bin.resolve(adapterName))
        val path = listOf("", ".", "tools", bad.parent.toString(), bin.toString()).joinToString(File.pathSeparator)
        val process = launch(path = path)
        assertEquals(listOf(good.toString()), process.command())
        assertEquals(bin.toString(), process.environment()["PATH"])
    }

    @Test fun projectSymlinksCannotSupplyAdapterOrNode() {
        assumeTrue(!windows)
        Files.createSymbolicLink(bin.resolve("codex-acp"), file(project.resolve("agent")))
        Files.createSymbolicLink(bin.resolve("node"), file(project.resolve("node")))
        assertThrows(IllegalStateException::class.java) { launch() }
        cache("1.0.0")
        assertThrows(IllegalStateException::class.java) { launch() }
    }

    @Test fun nestedSessionRejectsToolsFromSiblingDirectories() {
        val cwd = Files.createDirectories(project.resolve("src/module"))
        val bad = file(project.resolve("tools/$adapterName"))
        val good = file(bin.resolve(adapterName))
        val path = listOf(bad.parent, bin).joinToString(File.pathSeparator)
        val process = launch(path = path, cwd = cwd.toString(), projectRoot = project.toString())
        assertEquals(cwd.toFile(), process.directory())
        assertEquals(listOf(good.toString()), process.command())
        assertEquals(bin.toString(), process.environment()["PATH"])
        assertThrows(IllegalArgumentException::class.java) {
            CodexAcpLauncher.builder(system, bad.toString(), "", local, cwd.toString(), projectRoot = project.toString())
        }
    }

    @Test fun separateSessionAndProjectDirectoriesBothExcludeCliAndNode() {
        val cwd = folder.newFolder("session").toPath()
        val script = cache("2.16.1")
        val node = file(bin.resolve(nodeName))
        for (dir in listOf(project, cwd)) {
            val bad = file(dir.resolve("tools/$nodeName"))
            assertThrows(IllegalArgumentException::class.java) {
                launch(cli = bad.toString(), cwd = cwd.toString(), projectRoot = project.toString())
            }
        }
        val path = listOf(project.resolve("tools"), cwd.resolve("tools"), bin).joinToString(File.pathSeparator)
        val process = launch(path = path, cwd = cwd.toString(), projectRoot = project.toString())
        assertEquals(listOf(node.toString(), script.toString()), process.command())
    }

    @Test fun invalidSettingsDoNotSilentlyFallBack() {
        val good = file(bin.resolve(adapterName))
        val bad = file(project.resolve("agent.exe"))
        for (value in listOf("relative/acp", "./codex", "$good --flag", bad.toString(), bin.toString())) {
            assertThrows(IllegalArgumentException::class.java) { launch(adapter = value) }
            assertThrows(IllegalArgumentException::class.java) { launch(cli = value) }
        }
        assertThrows(IllegalArgumentException::class.java) { launch(cwd = ".") }
    }

    @Test fun relativeCodexHomeCannotSelectAProfileInTheWorkingDirectory() {
        val binary = file(bin.resolve(adapterName))
        val env = mapOf("CODEX_HOME" to ".codex")
        assertThrows(IllegalArgumentException::class.java) {
            CodexAcpLauncher.builder(system, binary.toString(), "", local, project.toString(), env, home, windows)
        }
    }

    @Test fun missingAdapterAndMissingNodeHaveDistinctSetupHints() {
        assertEquals(I18n.msg("chat.launch.adapter"), assertThrows(IllegalStateException::class.java) { launch() }.message)
        cache("1.0.0")
        assertEquals(I18n.msg("chat.launch.node"), assertThrows(IllegalStateException::class.java) { launch() }.message)
    }

    @Test fun windowsUsesExeOrNpmScriptWithoutCmd() {
        val exe = file(bin.resolve("codex-acp.exe"))
        val path = "\"$bin\";."
        assertEquals(listOf(exe.toString()), launch(path = path, windowsHost = true).command())
        val npm = folder.newFolder("npm bin").toPath()
        val cmd = file(npm.resolve("codex-acp.cmd"), false)
        val script = file(npm.resolve("node_modules/@agentclientprotocol/codex-acp/dist/index.js"), false)
        val node = file(bin.resolve("node.exe"))
        for (adapter in listOf("", cmd.toString())) {
            val process = launch(adapter, path = "$npm;$bin", windowsHost = true)
            assertEquals(listOf(node.toString(), script.toString()), process.command())
        }
    }

    @Test fun windowsEnvironmentNamesIgnoreCase() {
        val adapter = file(bin.resolve("codex-acp.exe"))
        val profile = home.resolve("custom profile").toString()
        val env = mapOf("Path" to bin.toString(), "Codex_Path" to "override",
            "Codex_Home" to profile, "App_Server_Logs" to "debug")
        val process = CodexAcpLauncher.builder(system, "", "codex", local, project.toString(), env, home, true)
        assertEquals(listOf(adapter.toString()), process.command())
        assertEquals(profile, process.environment()["CODEX_HOME"])
        assertTrue(process.environment().keys.none {
            it.equals("CODEX_PATH", true) || it.equals("APP_SERVER_LOGS", true)
        })
    }

    @Test fun npmSymlinkUsesNvmInsteadOfLookingForNodeInTheProject() {
        assumeTrue(!windows)
        val script = file(bin.resolve("npm/index.js"))
        Files.createSymbolicLink(bin.resolve("codex-acp"), script)
        file(project.resolve("node"))
        val node = file(home.resolve(".nvm/versions/node/v22.12.0/bin/node"))
        assertEquals(listOf(node.toString(), script.toString()), launch().command())
    }

    @Test fun filteringAllOfPathDoesNotLeaveAnEmptyComponent() {
        val binary = file(bin.resolve(adapterName))
        val process = launch(binary.toString(), path = ".${File.pathSeparator}$project")
        val path = process.environment()["PATH"]
        assertTrue(path == null || path.split(File.pathSeparator).all { it.isNotBlank() && it != project.toString() })
    }

    @Test fun wslUsesOnlyLinuxProfileAndTools() {
        cache("2.16.1")
        file(bin.resolve(adapterName))
        file(wsl.wsl!!.root.resolve("usr/local/bin/codex-acp"), false)
        val process = launch(paths = wsl)
        val args = process.command()
        assertEquals(listOf("wsl.exe", "-d", "Test Linux", "--cd", "/work & test", "-e", "/usr/bin/env"), args.take(7))
        assertTrue(args.contains("CODEX_HOME=/home/test user/.codex"))
        assertTrue(args.single { it.startsWith("PATH=") }.contains("/usr/local/bin"))
        assertTrue(args.none { it.startsWith("CODEX_PATH=") || it.contains(root.toString()) })
        assertEquals("/usr/local/bin/codex-acp", args.last())
        assertNull(process.directory())
        for (key in listOf("CODEX_PATH", "CODEX_HOME", "APP_SERVER_LOGS", "WSLENV")) assertNull(process.environment()[key])
    }

    @Test fun wslRejectsSymlinksToProjectAndWindowsFiles() {
        assumeTrue(!windows)
        val linux = wsl.wsl!!.root
        val binDir = Files.createDirectories(linux.resolve("usr/bin"))
        Files.createSymbolicLink(binDir.resolve("codex-acp"), file(linux.resolve("work & test/agent")))
        Files.createSymbolicLink(binDir.resolve("custom"), file(linux.resolve("mnt/c/profile/agent.exe")))
        assertThrows(IllegalStateException::class.java) { launch(paths = wsl) }
        assertThrows(IllegalArgumentException::class.java) { launch("/usr/bin/custom", paths = wsl) }
    }

    @Test fun wslExcludesProjectAndSeparateSessionDirectory() {
        val linux = wsl.wsl!!.root
        val cwd = "/session"
        val projectRoot = "/home/test user"
        for (dir in listOf(projectRoot, cwd)) {
            val adapter = "$dir/.local/bin/codex-acp"
            file(linux.resolve(adapter.drop(1)), false)
            assertThrows(IllegalArgumentException::class.java) {
                launch(adapter, paths = wsl, cwd = cwd, projectRoot = projectRoot)
            }
        }
        file(linux.resolve("usr/bin/codex-acp"), false)
        val args = launch(paths = wsl, cwd = cwd, projectRoot = projectRoot).command()
        assertEquals("/usr/bin/codex-acp", args.last())
        assertFalse(args.single { it.startsWith("PATH=") }.contains(projectRoot))
    }

    @Test fun wslExecutesResolvedBinariesWithoutAnotherPathSearch() {
        assumeTrue(!windows)
        val linux = wsl.wsl!!.root
        val tools = Files.createDirectories(linux.resolve("usr/local/bin"))
        Files.createSymbolicLink(tools.resolve("codex-acp"), file(linux.resolve("opt/tools/adapter")))
        Files.createSymbolicLink(tools.resolve("node"), file(linux.resolve("opt/tools/node")))
        Files.createSymbolicLink(tools.resolve("cli"), file(linux.resolve("opt/tools/cli")))
        file(linux.resolve("usr/bin/codex-acp"))
        file(linux.resolve("usr/bin/node"))
        file(linux.resolve("opt/tools/adapter.js"), false)
        val args = launch(cli = "/usr/local/bin/cli", paths = wsl).command()
        assertEquals("/opt/tools/adapter", args.last())
        assertTrue(args.contains("CODEX_PATH=/opt/tools/cli"))
        val js = launch("/opt/tools/adapter.js", paths = wsl).command()
        assertEquals(listOf("/opt/tools/node", "/opt/tools/adapter.js"), js.takeLast(2))
    }

    @Test fun wslScriptNeedsLinuxNodeEvenIfHostNodeExists() {
        file(bin.resolve(nodeName))
        val linux = wsl.wsl!!.root
        file(linux.resolve("opt/tools/adapter.js"), false)
        assertThrows(IllegalStateException::class.java) { launch("/opt/tools/adapter.js", paths = wsl) }
        file(linux.resolve("usr/bin/node"), false)
        val args = launch("/opt/tools/adapter.js", paths = wsl).command()
        assertEquals(listOf("/usr/bin/node", "/opt/tools/adapter.js"), args.takeLast(2))
    }

    @Test fun wslNpmSymlinkAlsoChecksForLinuxNode() {
        assumeTrue(!windows)
        val linux = wsl.wsl!!.root
        val binDir = Files.createDirectories(linux.resolve("usr/bin"))
        Files.createSymbolicLink(binDir.resolve("codex-acp"), file(linux.resolve("opt/npm/index.js")))
        val failure = assertThrows(IllegalStateException::class.java) { launch(paths = wsl) }
        assertEquals(I18n.msg("chat.launch.node"), failure.message)
    }

    @Test fun wslExplicitPathsRemainSingleLinuxArguments() {
        val adapter = "/opt/test tools/my adapter"
        val cli = "/opt/test tools/my cli"
        for (name in listOf(adapter, cli)) file(wsl.wsl!!.root.resolve(name.drop(1)), false)
        val args = CodexAcpLauncher.builder(system, adapter, cli, wsl, "/work & test").command()
        assertEquals(adapter, args.last())
        assertTrue(args.contains("CODEX_PATH=$cli"))
    }

    @Test fun wslRejectsWindowsPathsProjectAndEnvironmentAssignments() {
        file(wsl.wsl!!.root.resolve("usr/bin/codex-acp"), false)
        for (value in listOf("C:\\tools\\acp.exe", "//server/share/acp", "/mnt/c/bin/acp", "/opt/../mnt/c/acp",
            "/work & test/acp", "/opt/acp.EXE", "/opt/acp=other", "CODEX_HOME=/other", "bin/acp")) {
            if (value.startsWith("/") && !value.startsWith("//") && ".." !in value) {
                file(wsl.wsl!!.root.resolve(value.drop(1)), false)
            }
            assertThrows(IllegalArgumentException::class.java) { launch(value, paths = wsl) }
            assertThrows(IllegalArgumentException::class.java) { launch(cli = value, paths = wsl) }
        }
        assertThrows(IllegalArgumentException::class.java) { launch(paths = wsl, cwd = "C:\\work") }
    }
}
