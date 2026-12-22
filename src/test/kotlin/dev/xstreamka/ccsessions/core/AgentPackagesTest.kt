package dev.xstreamka.ccsessions.core

import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class AgentPackagesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun onlyStableVersionsOfTheRequestedPackageAreOffered() {
        val pkg = AgentTool.CODEX_CLI.pkg
        assertEquals("0.179.0", agentPackageVersion("""{"name":"@openai/codex","version":"0.179.0"}""", pkg))
        assertNull(agentPackageVersion("""{"name":"other","version":"1.0.0"}""", pkg))
        assertNull(agentPackageVersion("<html>", pkg))
        for (invalid in listOf("0.179.0-beta.1", "2.0.1+dev", "1.0.0 --flag", "../1.0.0", "01.2.3", "1.0", "2.0.0\n")) {
            assertFalse(stableVersion(invalid))
            assertFalse(newerVersion(invalid, "0.1.0"))
        }
        assertTrue(newerVersion("1.10.0", "1.9.9"))
        assertTrue(newerVersion("2.0.0", "1.99.99"))
        assertFalse(newerVersion("0.1.2", "0.1.2"))
        assertFalse(newerVersion("1.9.1", "1.10.1"))
    }

    private val cache by lazy { folder.newFolder("system").toPath() }
    private val home by lazy { folder.newFolder("test home").toPath() }
    private val bin by lazy { Files.createDirectories(home.resolve("bin")) }

    private fun env(path: Path = bin) = AgentEnvironment(cache, home, mapOf("PATH" to path.toString(),
        "HOME" to home.toString(), "NODE_OPTIONS" to "unsafe", "npm_config_prefix" to "untrusted"), false, emptyList())

    @Test fun checksAndDowngradesDoNotLaunchTheUpdater() {
        val packages = AgentPackages(env())
        val external = InstalledAgent("1.0.0", bin.resolve("codex"), AgentMethod.EXTERNAL)
        assertFalse(packages.hasInstaller(external))
        assertThrows(IllegalStateException::class.java) { packages.install(AgentTool.CODEX_CLI, external, "1.1.0") }
        assertThrows(IllegalArgumentException::class.java) { packages.install(AgentTool.CODEX_CLI, external, "0.9.0") }
        assertThrows(IllegalArgumentException::class.java) { packages.install(AgentTool.CODEX_CLI, external, "1.0.0") }
    }

    @Test fun nativeClaudeUsesItsUpdaterOutsideProjectWithNoInheritedNodeFlags() {
        assumeFalse(File.separatorChar == '\\')
        val target = Files.createDirectories(home.resolve(".local/share/claude/versions")).resolve("2.1.1")
        val link = Files.createDirectories(home.resolve(".local/bin")).resolve("claude")
        Files.writeString(target, "#!/bin/sh\nprintf '%s\\n' \"\$PWD\" \"\$@\" \"\$NODE_OPTIONS\" > \"\$HOME/log\"\n")
        target.toFile().setExecutable(true)
        Files.createSymbolicLink(link, target)
        val packages = AgentPackages(env(link.parent))
        val agent = checkNotNull(packages.detect(AgentTool.CLAUDE_CLI, "claude"))
        assertFalse(Files.exists(home.resolve("log")))
        packages.install(AgentTool.CLAUDE_CLI, agent, "2.1.2")
        assertEquals(listOf(cache.resolve("cc-sessions").toString(), "update", ""), Files.readAllLines(home.resolve("log")))
    }

    @Test fun npmUsesTheDetectedPrefixAndExactVersion() {
        assumeFalse(File.separatorChar == '\\')
        val tool = AgentTool.CODEX_CLI
        val node = bin.resolve("node")
        Files.writeString(node, "#!/bin/sh\nprintf '%s\\n' \"\$@\" \"\$npm_config_prefix\" > \"\$HOME/log\"\n")
        node.toFile().setExecutable(true)
        val npm = Files.createDirectories(home.resolve("lib/node_modules/npm/bin")).resolve("npm-cli.js")
        Files.createSymbolicLink(bin.resolve("npm"), Files.createFile(npm))
        val packages = AgentPackages(env())
        val prefix = folder.newFolder("second prefix").toPath()
        val agent = InstalledAgent("0.1.0", prefix.resolve("bin/codex"), AgentMethod.NPM, prefix)
        packages.install(tool, agent, "0.2.0")
        val args = Files.readAllLines(home.resolve("log"))
        assertEquals(npm.toString(), args.first())
        assertEquals(prefix.toString(), args[args.indexOf("--prefix") + 1])
        assertTrue(args.containsAll(listOf("--global", "--ignore-scripts", "@openai/codex@0.2.0")))
        assertFalse(args.contains("untrusted"))
    }

    @Test fun installerDoesNotSwitchToADifferentNodeBehindTheLauncher() {
        assumeFalse(File.separatorChar == '\\')
        val first = folder.newFolder("first node").toPath()
        Files.createFile(first.resolve("node")).toFile().setExecutable(true)
        Files.createFile(bin.resolve("node")).toFile().setExecutable(true)
        Files.createSymbolicLink(bin.resolve("npm"), Files.createFile(home.resolve("npm-cli.js")))
        val env = AgentEnvironment(cache, home, mapOf("PATH" to "$first:$bin"), false, emptyList())
        assertEquals(first.resolve("node"), env.node())
        assertFalse(AgentPackages(env).hasInstaller(InstalledAgent("1.0.0", home.resolve("chat"), AgentMethod.CHAT)))
    }
}
