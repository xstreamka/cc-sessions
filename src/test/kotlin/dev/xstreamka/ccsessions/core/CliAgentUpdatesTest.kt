package dev.xstreamka.ccsessions.core

import dev.xstreamka.ccsessions.core.AgentTool.CLAUDE_CLI
import dev.xstreamka.ccsessions.core.AgentTool.CODEX_CLI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class CliAgentUpdatesTest {
    @get:Rule val folder = TemporaryFolder()

    private val home by lazy { folder.newFolder("test home").toPath().toRealPath() }
    private val project by lazy { folder.newFolder("project").toPath().toRealPath() }

    private fun environment(path: String = "", windows: Boolean = false, extra: Map<String, String> = emptyMap()) =
        AgentEnvironment(home.resolve("system"), home, mapOf("PATH" to path) + extra, windows,
            listOf(project, Path.of("/usr/lib/chatgpt"), Path.of("/opt/Codex"), Path.of("/Applications")))

    private fun detect(tool: AgentTool, command: String = "", env: AgentEnvironment = environment()) =
        CliAgentUpdates.detect(env, tool, command) { throw AssertionError("Unexpected --version: $it") }

    private fun file(path: Path, text: String = ""): Path {
        Files.createDirectories(path.parent)
        return Files.writeString(path, text)
    }

    private fun executable(path: Path, text: String = ""): Path {
        assumeTrue(File.separatorChar == '/')
        assumeTrue(file(path, text).toFile().setExecutable(true))
        return path
    }

    private fun link(path: Path, target: Path): Path {
        Files.createDirectories(path.parent)
        return Files.createSymbolicLink(path, path.parent.relativize(target))
    }

    private fun npm(prefix: Path, tool: AgentTool, version: String, entry: String = "bin/codex.js"): Path {
        val name = if (tool == CODEX_CLI) "codex" else "claude"
        val pkg = prefix.resolve("lib/node_modules/${tool.pkg}")
        file(pkg.resolve("package.json"), """{"name":"${tool.pkg}","version":"$version","bin":{"$name":"$entry"}}""")
        return link(prefix.resolve("bin/$name"), executable(pkg.resolve(entry)))
    }

    @Test fun firstPathInstallWinsAndExplicitPathOverridesIt() {
        val first = home.resolve("prefix one")
        val second = home.resolve(".npm-global")
        val a = npm(first, CODEX_CLI, "0.9.0")
        val b = npm(second, CODEX_CLI, "0.10.0")
        val env = environment("${a.parent}:${b.parent}")
        for (command in listOf("", "codex")) {
            assertEquals(InstalledAgent("0.9.0", a, AgentMethod.NPM, first), detect(CODEX_CLI, command, env))
        }
        assertEquals(InstalledAgent("0.10.0", b, AgentMethod.NPM, second), detect(CODEX_CLI, b.toString(), env))
        assertEquals(InstalledAgent("0.10.0", b, AgentMethod.EXTERNAL), detect(CODEX_CLI))
    }

    @Test fun modernAndLegacyClaudeNpmEntriesAreNeverLaunched() {
        for (entry in listOf("bin/claude.exe", "cli.js")) {
            val prefix = home.resolve(entry.substringAfterLast('/'))
            val path = npm(prefix, CLAUDE_CLI, "2.1.0", entry)
            val agent = InstalledAgent("2.1.0", path, AgentMethod.NPM, prefix)
            assertEquals(agent, detect(CLAUDE_CLI, "claude", environment(path.parent.toString())))
            assertEquals(agent, detect(CLAUDE_CLI, "\"$path\""))
        }
    }

    @Test fun nvmUsesActiveThenNewestNodeWithTheTool() {
        val nvm = home.resolve(".nvm/versions/node")
        val active = npm(nvm.resolve("v22.9.0"), CODEX_CLI, "0.10.0")
        val newer = npm(nvm.resolve("v22.10.0"), CODEX_CLI, "0.9.0")
        npm(nvm.resolve("v99.0.0-beta"), CODEX_CLI, "0.11.0")
        Files.createDirectories(nvm.resolve("v23.0.0/bin"))
        assertEquals(InstalledAgent("0.9.0", newer, AgentMethod.EXTERNAL), detect(CODEX_CLI))
        val env = environment(extra = mapOf("NVM_BIN" to active.parent.toString()))
        assertEquals(InstalledAgent("0.10.0", active, AgentMethod.EXTERNAL), detect(CODEX_CLI, env = env))
        val selected = InstalledAgent("0.10.0", active, AgentMethod.NPM, active.parent.parent)
        assertEquals(selected, detect(CODEX_CLI, env = environment(active.parent.toString())))
        assertEquals(selected, detect(CODEX_CLI, active.toString()))
    }

    @Test fun localNpmFallbackIsReadOnlyEvenWithAValidPackage() {
        val prefix = home.resolve(".local")
        val path = npm(prefix, CLAUDE_CLI, "2.1.0", "bin/claude.exe")
        assertEquals(InstalledAgent("2.1.0", path, AgentMethod.EXTERNAL), detect(CLAUDE_CLI, "claude"))
        val selected = InstalledAgent("2.1.0", path, AgentMethod.NPM, prefix)
        assertEquals(selected, detect(CLAUDE_CLI, env = environment(path.parent.toString())))
        assertEquals(selected, detect(CLAUDE_CLI, Shell.quote(path.toString())))
    }

    @Test fun claudeUsesExactlyOneArgumentAsParsedByTheTerminal() {
        val prefix = home.resolve("with spaces")
        val path = npm(prefix, CLAUDE_CLI, "2.1.0", "cli.js")
        val env = environment(path.parent.toString())
        val expected = InstalledAgent("2.1.0", path, AgentMethod.NPM, prefix)
        for (command in listOf(Shell.quote(path.toString()), path.toString().replace(" ", "\\ "), "\"$path\"")) {
            assertEquals(Shell.quote(path.toString()), Shell.claude(command, "", emptyList()))
            assertEquals(expected, detect(CLAUDE_CLI, command, env))
        }
        assertEquals(expected, detect(CLAUDE_CLI, "clau'de'", env))
        for (command in listOf(path.toString(), "'$path' --version", "claude ''", "npx claude")) {
            assertNull(command, detect(CLAUDE_CLI, command, env))
        }
    }

    @Test fun nativeClaudeUsesTheLinkedVersionOnly() {
        val versions = home.resolve(".local/share/claude/versions")
        executable(versions.resolve("2.5.0"))
        val path = link(home.resolve(".local/bin/claude"), executable(versions.resolve("2.3.1")))
        assertEquals(InstalledAgent("2.3.1", path, AgentMethod.EXTERNAL), detect(CLAUDE_CLI))
        val selected = InstalledAgent("2.3.1", path, AgentMethod.NATIVE)
        assertEquals(selected, detect(CLAUDE_CLI, "claude", environment(path.parent.toString())))
        assertEquals(selected, detect(CLAUDE_CLI, Shell.quote(path.toString())))
        val win = link(home.resolve(".local/bin/claude.exe"), executable(versions.resolve("2.3.2.exe")))
        val fallback = environment(windows = true)
        assertEquals(InstalledAgent("2.3.2", win, AgentMethod.EXTERNAL), detect(CLAUDE_CLI, env = fallback))
        val selectedWin = InstalledAgent("2.3.2", win, AgentMethod.NATIVE)
        assertEquals(selectedWin, detect(CLAUDE_CLI, env = environment(win.parent.toString(), windows = true)))
        assertEquals(selectedWin, detect(CLAUDE_CLI, Shell.quote(win.toString()), fallback))
    }

    @Test fun unrelatedVersionsAndWrongPackageMetadataAreRejected() {
        link(home.resolve(".local/bin/claude"), executable(home.resolve("other/versions/2.0.0")))
        assertNull(detect(CLAUDE_CLI))
        val path = npm(home.resolve("prefix"), CLAUDE_CLI, "2.1.0-beta", "bin/claude.exe")
        val manifest = path.toRealPath().parent.parent.resolve("package.json")
        assertNull(detect(CLAUDE_CLI, Shell.quote(path.toString())))
        file(manifest, """{"name":"@other/claude-code","version":"1.0.0"}""")
        assertNull(detect(CLAUDE_CLI, Shell.quote(path.toString())))
        file(manifest, """{"name":"@anthropic-ai/claude-code","version":"1.0.0","bin":{"claude":"cli.js"}}""")
        assertNull(detect(CLAUDE_CLI, Shell.quote(path.toString())))
    }

    @Test fun projectPathsAndLinksToProjectFilesAreIgnored() {
        val path = npm(project, CODEX_CLI, "1.0.0")
        assertNull(detect(CODEX_CLI, path.toString()))
        val alias = link(home.resolve("bin/codex"), path)
        assertNull(detect(CODEX_CLI, alias.toString()))
        val other = npm(home.resolve("prefix"), CODEX_CLI, "1.0.0")
        val manifest = other.toRealPath().parent.parent.resolve("package.json")
        Files.delete(manifest)
        link(manifest, path.toRealPath().parent.parent.resolve("package.json"))
        assertNull(detect(CODEX_CLI, other.toString()))
    }

    @Test fun projectCommandShadowsGlobalInstallButEmptyProjectDirectoryDoesNot() {
        val prefix = home.resolve(".npm-global")
        val global = npm(prefix, CODEX_CLI, "1.0.0")
        val selected = InstalledAgent("1.0.0", global, AgentMethod.NPM, prefix)
        val env = environment("$project:${global.parent}")
        assertEquals(selected, detect(CODEX_CLI, env = env))
        executable(project.resolve("codex"))
        assertNull(detect(CODEX_CLI, env = env))
        assertEquals(selected, detect(CODEX_CLI, global.toString(), env))
        assertEquals(selected, detect(CODEX_CLI, env = environment("${global.parent}:$project")))
    }

    @Test fun symlinkIntoProjectStopsPathSearchAndNativeFallback() {
        val shadow = link(home.resolve("bin/claude"), executable(project.resolve("claude")))
        val native = link(home.resolve(".local/bin/claude"), executable(home.resolve(".local/share/claude/versions/2.1.0")))
        assertNull(detect(CLAUDE_CLI, "claude", environment("${shadow.parent}:${native.parent}")))
        assertNull(detect(CLAUDE_CLI, env = environment(shadow.parent.toString())))
    }

    @Test fun unknownWrappersDoNotFallThroughToAnotherInstallation() {
        val known = npm(home.resolve(".local"), CODEX_CLI, "1.0.0")
        val wrapper = executable(home.resolve("unknown/codex"), "#!/bin/sh\n")
        val env = environment("${wrapper.parent}:${known.parent}")
        assertNull(detect(CODEX_CLI, "codex", env))
        assertNull(detect(CODEX_CLI, wrapper.toString(), env))
        val alias = link(home.resolve("other/bin/codex"), known)
        assertNull(detect(CODEX_CLI, alias.toString()))
        val local = link(home.resolve("node_modules/.bin/codex"), known.toRealPath())
        assertNull(detect(CODEX_CLI, local.toString()))
    }

    @Test fun configuredExpressionsAreNotCommandsOrFallbacks() {
        val path = npm(home.resolve(".local"), CLAUDE_CLI, "2.0.0", "cli.js")
        for (cmd in listOf("npx @anthropic-ai/claude-code", "claude --help", "claude; echo x", "./claude",
            "claude\n", "claude\u0000", "$path --flag", "$(echo claude)", "codex", "missing/claude")) {
            assertNull(cmd, detect(CLAUDE_CLI, cmd))
        }
        assertNull(detect(AgentTool.CLAUDE_ACP, path.toString()))
    }

    @Test fun onlyKnownExternalBinaryGoesToVersionCallback() {
        val path = executable(home.resolve("Applications/ChatGPT.app/Contents/Resources/codex"), "#!/bin/sh\n")
        assertNull(detect(CODEX_CLI, path.toString()))
        val header = byteArrayOf(0xcf.toByte(), 0xfa.toByte(), 0xed.toByte(), 0xfe.toByte())
        Files.write(path, header)
        val result = CliAgentUpdates.detect(environment(), CODEX_CLI, path.toString()) {
            assertEquals(path, it)
            "0.10.0"
        }
        assertEquals(InstalledAgent("0.10.0", path, AgentMethod.EXTERNAL), result)
        assertNull(CliAgentUpdates.detect(environment(), CODEX_CLI, path.toString()) { "0.10.0-beta" })
        assertNull(CliAgentUpdates.detect(environment(), CODEX_CLI, path.toString()) { error("Agent command exit 1") })
        val other = executable(home.resolve("other/codex"))
        Files.write(other, header)
        assertNull(detect(CODEX_CLI, other.toString()))
    }

    @Test fun windowsCodexShimMustPointToItsOwnPackage() {
        val prefix = home.resolve("npm")
        val pkg = prefix.resolve("node_modules/@openai/codex")
        file(pkg.resolve("package.json"), """{"name":"@openai/codex","version":"0.21.0","bin":{"codex":"./bin/codex.js"}}""")
        file(pkg.resolve("bin/codex.js"))
        val cmd = file(prefix.resolve("codex.cmd"), """
            @ECHO off
            GOTO start
            :find_dp0
            SET dp0=%~dp0
            EXIT /b
            :start
            SETLOCAL
            CALL :find_dp0

            IF EXIST "%dp0%\node.exe" (
              SET "_prog=%dp0%\node.exe"
            ) ELSE (
              SET "_prog=node"
              SET PATHEXT=%PATHEXT:;.JS;=;%
            )

            endLocal & goto #_undefined_# 2>NUL || title %COMSPEC% & "%_prog%"  "%dp0%\node_modules\@openai\codex\bin\codex.js" %*
        """.trimIndent())
        val env = environment(prefix.toString(), windows = true)
        assertEquals(InstalledAgent("0.21.0", cmd, AgentMethod.NPM, prefix), detect(CODEX_CLI, "codex", env))
        file(project.resolve("codex.cmd"))
        assertNull(detect(CODEX_CLI, env = environment("$project;$prefix", windows = true)))
        file(cmd, Files.readString(cmd).replace("@openai", "@other"))
        assertNull(detect(CODEX_CLI, cmd.toString(), env))
    }

    @Test fun windowsRequiresAnExactNpmShimAndMatchingEntry() {
        val prefix = home.resolve("npm")
        val pkg = prefix.resolve("node_modules/@anthropic-ai/claude-code")
        file(pkg.resolve("package.json"), """{"name":"@anthropic-ai/claude-code","version":"2.2.0"}""")
        val cmd = file(prefix.resolve("claude.cmd"), """
            @ECHO off
            GOTO start
            :find_dp0
            SET dp0=%~dp0
            EXIT /b
            :start
            SETLOCAL
            CALL :find_dp0
            "%dp0%\node_modules\@anthropic-ai\claude-code\bin\claude.exe"   %*
        """.trimIndent().replace("\n", "\r\n"))
        val env = environment(prefix.toString(), windows = true)
        assertNull(detect(CLAUDE_CLI, env = env))
        file(pkg.resolve("bin/claude.exe"))
        assertEquals(InstalledAgent("2.2.0", cmd, AgentMethod.NPM, prefix), detect(CLAUDE_CLI, env = env))
        file(cmd, "@echo wrong\r\n" + Files.readString(cmd))
        assertNull(detect(CLAUDE_CLI, env = env))
    }
}
