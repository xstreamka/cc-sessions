package dev.xstreamka.ccsessions.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

class CodexDeleteTest {
    @get:Rule val folder = TemporaryFolder()

    private val uuid = "00000000-0000-4000-8000-000000000001"
    private val id = CodexIds.key(uuid)
    private val paths by lazy { ClaudePaths(folder.root.toPath().resolve(".claude")) }
    private val home by lazy { folder.newFolder("test profile").toPath() }
    private val name = "rollout-2026-01-02T03-04-05-$uuid.jsonl"
    private val file by lazy { rollout(home) }
    private val args = listOf("delete", uuid, "--force")

    private fun attributes() = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

    private fun rollout(root: Path, day: String = "sessions/2026/01/02"): Path =
        Files.writeString(Files.createDirectories(root.resolve(day)).resolve(name), "--unexpected argument")

    private fun stub(script: String): String {
        assumeTrue(File.separatorChar == '/')
        val executable = folder.newFile("test cli")
        executable.writeText("#!/bin/sh\nset -eu\n$script\n")
        assumeTrue(executable.setExecutable(true))
        return executable.absolutePath
    }

    @Test
    fun localAndBundledCommandsUseNativeId() {
        val local = CodexDelete.builder("codex", paths, home, id)
        assertEquals(listOf("codex") + args, local.command())
        assertEquals(home.toFile(), local.directory())
        assertEquals(home.toString(), local.environment()["CODEX_HOME"])
        val cli = CodexPaths.CHATGPT_LINUX_CLI
        assertEquals(listOf(cli, "--no-daemon") + args, CodexDelete.builder(cli, paths, home, id).command())
    }

    @Test
    fun wslUsesRegisteredLinuxProfileAndDistroWithoutShell() {
        val wsl = ClaudePaths.forWsl("Test Linux", folder.root.toPath(), "/home/test user")
        val profile = CodexPaths.home(wsl)
        val linux = "/home/test user/.codex"
        val command = CodexDelete.builder("codex", wsl, profile, id)
        val prefix = listOf(
            "wsl.exe", "-d", "Test Linux", "--cd", linux, "-e", "/usr/bin/env",
            "PATH=/home/test user/.local/bin:/home/test user/.npm-global/bin:/usr/local/bin:/usr/bin:/bin",
            "CODEX_HOME=$linux", "/usr/bin/timeout", "--signal=KILL", "28s",
        )
        assertEquals(prefix + "codex" + args, command.command())
        assertFalse(command.environment().containsKey("CODEX_HOME"))
        val tools = Files.createDirectories(folder.root.toPath().resolve("opt/test tools"))
        Files.createFile(tools.resolve("cli"))
        val cli = "/opt/test tools/cli"
        assertEquals(prefix + cli + args, CodexDelete.builder(cli, wsl, profile, id).command())
        Files.createFile(tools.resolve("cli=extra"))
        assertThrows(IllegalArgumentException::class.java) { CodexDelete.builder("codex", wsl, home, id) }
        for (bad in listOf("CODEX_HOME=/tmp", "$cli=extra", "$cli --flag", "C:\\tools\\cli.exe")) {
            assertThrows(IllegalArgumentException::class.java) { CodexDelete.builder(bad, wsl, profile, id) }
        }
    }

    @Test
    fun wslRejectsWindowsCommandsAndMountedDrives() {
        val root = folder.root.toPath()
        val wsl = ClaudePaths.forWsl("Demo", root, "/home/test")
        val profile = CodexPaths.home(wsl)
        val tools = Files.createDirectories(root.resolve("opt"))
        for (ext in listOf("ExE", "BAT", "cmd", "Ps1", "CoM")) {
            val cmd = "codex.$ext"
            Files.createFile(tools.resolve(cmd))
            for (bad in listOf(cmd, "/opt/$cmd")) {
                assertThrows(IllegalArgumentException::class.java) { CodexDelete.builder(bad, wsl, profile, id) }
            }
        }
        for (drive in listOf("c", "D")) {
            Files.createFile(Files.createDirectories(root.resolve("mnt/$drive")).resolve("codex"))
            for (bad in listOf("/mnt/$drive/codex", "/mnt//$drive/codex", "/opt/../mnt/$drive/codex")) {
                assertThrows(IllegalArgumentException::class.java) { CodexDelete.builder(bad, wsl, profile, id) }
            }
        }
        assertEquals("codex.exe", CodexDelete.builder("codex.exe", paths, home, id).command().first())
    }

    @Test
    fun rejectsMalformedIdsAndCommandLines() {
        for (bad in listOf("", uuid, "codex-$id", "codex-1-1-1-1-1", "$id ", "$id\n", "$id;echo")) {
            assertThrows(IllegalArgumentException::class.java) { CodexDelete.builder("codex", paths, home, bad) }
        }
        for (bad in listOf("", "codex --flag", "--help", "codex\n", "codex;echo", "$home/cli --flag", home.toString())) {
            assertThrows(IllegalArgumentException::class.java) { CodexDelete.builder(bad, paths, home, id) }
        }
    }

    @Test
    fun rejectsMissingForeignOrMisnamedRolloutsBeforeLaunch() {
        val cli = stub("echo started > marker")
        val other = Files.writeString(file.resolveSibling(name.replace(uuid, uuid.dropLast(1) + "2")), "")
        val invalid = listOf(
            other, file.resolveSibling("rollout-missing-$uuid.jsonl"),
            Files.writeString(file.resolveSibling("other-$uuid.jsonl"), ""),
            rollout(folder.newFolder("other").toPath()), rollout(home, "sessions/2026/1/02"),
            rollout(home, "sessions/2026/01/03/sub"), rollout(home, "archived_sessions/2026/01/02"),
            file.parent.resolve("../02").resolve(name), Files.createDirectory(file.resolveSibling("rollout-dir-$uuid.jsonl")),
        )
        for (bad in invalid) {
            assertThrows(IllegalArgumentException::class.java) { CodexDelete.delete(cli, paths, home, id, bad, attributes()) }
        }
        assertFalse(Files.exists(home.resolve("marker")))
    }

    @Test
    fun rejectsSymlinksAtFileDirectoryAndHome() {
        val cli = stub("echo started > marker")
        val outside = rollout(folder.newFolder("other").toPath())
        try {
            val linkedFile = Files.createSymbolicLink(file.resolveSibling("rollout-link-$uuid.jsonl"), outside)
            val linkedDay = Files.createSymbolicLink(file.parent.resolveSibling("03"), outside.parent)
            val linkedHome = Files.createSymbolicLink(folder.root.toPath().resolve("link"), home)
            for (bad in listOf(linkedFile, linkedDay.resolve(name))) {
                assertThrows(IllegalArgumentException::class.java) { CodexDelete.delete(cli, paths, home, id, bad, attributes()) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                CodexDelete.delete(cli, paths, linkedHome, id, linkedHome.resolve(home.relativize(file)), attributes())
            }
        } catch (e: IOException) {
            assumeNoException(e)
        } catch (e: UnsupportedOperationException) {
            assumeNoException(e)
        }
        assertFalse(Files.exists(home.resolve("marker")))
        assertTrue(Files.exists(outside))
    }

    @Test
    fun refusesSizeOrTimestampChangeSinceScan() {
        val cli = stub("echo started > marker")
        val expected = attributes()
        Files.setLastModifiedTime(file, FileTime.fromMillis(expected.lastModifiedTime().toMillis() - 5000))
        assertThrows(IllegalStateException::class.java) { CodexDelete.delete(cli, paths, home, id, file, expected) }
        Files.writeString(file, "changed")
        Files.setLastModifiedTime(file, expected.lastModifiedTime())
        assertThrows(IllegalStateException::class.java) { CodexDelete.delete(cli, paths, home, id, file, expected) }
        assertFalse(Files.exists(home.resolve("marker")))
    }

    @Test
    fun refusesReplacementEvenWithSameSizeAndTimestamp() {
        val cli = stub("echo started > marker")
        val expected = attributes()
        assumeTrue(expected.fileKey() != null)
        val original = Files.move(file, file.resolveSibling("original"))
        Files.copy(original, file)
        Files.setLastModifiedTime(file, expected.lastModifiedTime())
        assertEquals(expected.lastModifiedTime(), attributes().lastModifiedTime())
        assertTrue(expected.fileKey() != attributes().fileKey())
        val error = assertThrows(IllegalStateException::class.java) { CodexDelete.delete(cli, paths, home, id, file, expected) }
        assertEquals(I18n.msg("codex.delete.changed"), error.message)
        assertFalse(Files.exists(home.resolve("marker")))
    }

    @Test(timeout = 10000)
    fun runsOnlyStubWithClosedStdinAndExactArguments() {
        val cli = stub("""
            if read -r line; then exit 11; fi
            printf '%s\n' "${'$'}CODEX_HOME" "$@" > received
            mv "sessions/2026/01/02/$name" handled
        """.trimIndent())
        CodexDelete.delete(cli, paths, home, id, file, attributes())
        assertEquals(listOf(home.toString()) + args, Files.readAllLines(home.resolve("received")))
        assertTrue(Files.notExists(file))
        assertEquals("--unexpected argument", Files.readString(home.resolve("handled")))
    }

    @Test(timeout = 10000)
    fun drainsLargeStreamsAndReportsBoundedDiagnosticOnFailure() {
        val cli = stub("""
            printf 'failed\033\007\n' >&2
            head -c 262144 /dev/zero | tr '\000' X
            head -c 262144 /dev/zero >&2
            exit 19
        """.trimIndent())
        val error = assertThrows(IOException::class.java) { CodexDelete.delete(cli, paths, home, id, file, attributes()) }
        val text = error.message.orEmpty()
        assertTrue(text.contains(I18n.msg("codex.delete.exit", 19)))
        assertTrue(text.contains("failed"))
        assertTrue(text.length in 4000..4500 && text.none { it in "\u0000\u001b\u0007" })
        assertEquals("--unexpected argument", Files.readString(file))
    }

    @Test
    fun zeroExitRequiresRolloutToDisappear() {
        val cli = stub("exit 0")
        val error = assertThrows(IOException::class.java) { CodexDelete.delete(cli, paths, home, id, file, attributes()) }
        assertEquals(I18n.msg("codex.delete.remains"), error.message)
        assertTrue(Files.isRegularFile(file))
    }

    @Test(timeout = 5000)
    fun timeoutStopsWrapperAndItsChild() {
        val cli = stub("""
            echo $$ > wrapper.pid
            sleep 3 &
            echo $! > child.pid
            wait "$!"
        """.trimIndent())
        val builder = CodexDelete.builder(cli, paths, home, id)
        val error = assertThrows(IOException::class.java) { CodexDelete.runCli(builder, timeoutMillis = 300) }
        assertEquals(I18n.msg("codex.delete.timeout"), error.message)
        for (name in listOf("wrapper.pid", "child.pid")) {
            val pid = Files.readString(home.resolve(name)).trim().toLong()
            assertFalse(name, ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        }
    }

    @Test(timeout = 5000)
    fun stopsHangingProcess() {
        val cli = stub("echo $$ > pid\nexec sleep 20")
        val builder = CodexDelete.builder(cli, paths, home, id)
        val error = assertThrows(IOException::class.java) { CodexDelete.runCli(builder, timeoutMillis = 200) }
        assertEquals(I18n.msg("codex.delete.timeout"), error.message)
        val pid = Files.readString(home.resolve("pid")).trim().toLong()
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
    }
}
