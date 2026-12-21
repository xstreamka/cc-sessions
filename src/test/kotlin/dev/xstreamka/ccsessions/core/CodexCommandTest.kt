package dev.xstreamka.ccsessions.core

import dev.xstreamka.ccsessions.core.CodexCommand.Terminal
import dev.xstreamka.ccsessions.ide.CodexCommandWatch
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class CodexCommandTest {
    private val uuid = "00000000-0000-4000-8000-000000000001"
    private val id = CodexIds.key(uuid)
    private val second = CodexIds.key("00000000-0000-4000-8000-000000000002")
    private val start = Instant.ofEpochMilli(1000)
    private val cli = SessionSummary(id, cwd = "/project", entrypoint = "cli", createdAt = start)
    private val waiting = PendingCodexTabs<String>()

    @Test
    fun commandsUseOnlyNativeId() {
        assertEquals("codex", CodexCommand.new("codex"))
        assertEquals("codex resume $uuid", CodexCommand.resume("codex", id))
        assertEquals("codex fork $uuid", CodexCommand.fork("codex", id))
        assertEquals("/opt/tools/codex", CodexCommand.new("/opt/tools/codex"))
    }

    @Test
    fun bundledChatGptCliRunsWithoutDaemon() {
        val binary = "/usr/lib/chatgpt/resources/codex"
        assertEquals("$binary --no-daemon resume $uuid", CodexCommand.resume(binary, id))
        assertEquals("$binary --no-daemon fork $uuid", CodexCommand.fork(binary, id))
        assertEquals("$binary --no-daemon", CodexCommand.new(binary))
        assertEquals("codex resume $uuid", CodexCommand.resume("codex", id))
        assertEquals("/usr/local/bin/codex resume $uuid", CodexCommand.resume("/usr/local/bin/codex", id))
    }

    @Test
    fun executableIsOneShellWord() {
        assertEquals("'/opt/a b/codex' resume $uuid", CodexCommand.resume("/opt/a b/codex", id))
        assertEquals("'/opt/a'\\''b & c/codex'", CodexCommand.new("/opt/a'b & c/codex"))
        val win = "C:\\Program Files\\a'b & c\\codex.exe"
        assertEquals("& 'C:\\Program Files\\a''b & c\\codex.exe' fork $uuid", CodexCommand.fork(win, id))
        assertEquals("\"$win\" resume $uuid", CodexCommand.resume(win, id, Terminal.CMD))
        assertEquals("& '\\\\server\\shared tools\\codex.exe'", CodexCommand.new("\\\\server\\shared tools\\codex.exe"))
        assertEquals("'C:/a b/codex.exe'", CodexCommand.new("C:/a b/codex.exe", Terminal.POSIX))
    }

    @Test
    fun rejectNonCodexAndMalformedKeys() {
        for (bad in listOf("", uuid, "codex-1-1-1-1-1", "codex-$id", "$id ", "$id\n", "$id;echo", id.dropLast(1) + "z")) {
            assertThrows(IllegalArgumentException::class.java) { CodexCommand.resume("codex", bad) }
            assertThrows(IllegalArgumentException::class.java) { CodexCommand.fork("codex", bad) }
        }
    }

    @Test
    fun rejectTerminalControlCharacters() {
        for (ch in "\r\n\t\u0000\u001b\u0085\u2028\u2029") {
            assertThrows(IllegalArgumentException::class.java) { CodexCommand.new("codex$ch") }
            assertThrows(IllegalArgumentException::class.java) { CodexCommand.resume("a${ch}b", id) }
            assertThrows(IllegalArgumentException::class.java) { CodexCommand.fork("C:\\a${ch}b", id) }
        }
        for (ch in "\"%!") {
            assertThrows(IllegalArgumentException::class.java) { CodexCommand.new("C:\\a${ch}b", Terminal.CMD) }
        }
    }

    private fun match(vararg sessions: SessionSummary, taken: Set<String> = emptySet(), now: Instant = start.plusSeconds(1)) =
        waiting.match(sessions.toList(), taken, now) { it.cwd }

    @Test
    fun onlyNewCliInExactDirectoryCanMatch() {
        waiting.add("tab", "/project/", start, setOf(second))
        val ignored = listOf(
            cli.copy(entrypoint = "vscode"), cli.copy(entrypoint = null), cli.copy(id = uuid),
            cli.copy(createdAt = start.minusMillis(1), updatedAt = start.plusMillis(1)), cli.copy(createdAt = null),
            cli.copy(cwd = "/project/sub"), cli.copy(cwd = "/Project"), cli.copy(cwd = null), cli.copy(id = second),
        )
        for (s in ignored) assertTrue(match(s).isEmpty())
        assertTrue(match(cli, taken = setOf(id)).isEmpty())
        assertEquals(mapOf("tab" to id), match(cli))
        assertTrue(match(cli).isEmpty())
    }

    @Test
    fun distinctDirectoriesAndHostPaths() {
        waiting.add("win", "C:/Project", start, emptySet())
        waiting.add("linux", "//wsl.localhost/Demo/project", start, emptySet())
        val windows = cli.copy(id = second, cwd = "\\\\?\\c:\\project\\")
        val sessions = listOf(cli, windows)
        assertTrue(waiting.match(listOf(cli), emptySet(), start) { "//wsl.localhost/Other/project" }.isEmpty())
        assertTrue(waiting.match(listOf(cli), emptySet(), start) { "//wsl.localhost/Demo/Project" }.isEmpty())
        val result = waiting.match(sessions, emptySet(), start) { if (it == cli) "\\\\wsl$\\demo\\project" else it.cwd }
        assertEquals(mapOf("win" to second, "linux" to id), result)
    }

    @Test
    fun timestampsSeparateOverlappingLaunches() {
        waiting.add("first", "/project", start, emptySet())
        waiting.add("second", "/project", start.plusMillis(1), emptySet())
        val later = cli.copy(id = second, createdAt = start.plusMillis(2))
        assertEquals(mapOf("first" to id, "second" to second), match(later, cli))
    }

    @Test
    fun incompleteScanCanBeResolvedByTheNextScan() {
        waiting.add("first", "/project", start, emptySet())
        waiting.add("second", "/project", start.plusMillis(1), emptySet())
        val later = cli.copy(id = second, createdAt = start.plusMillis(2))
        assertTrue(match(later).isEmpty())
        assertTrue(match(cli).isEmpty()) // ранее замеченная сессия пропала
        assertEquals(mapOf("first" to id, "second" to second), match(later, cli))
        assertTrue(waiting.isEmpty())
    }

    @Test
    fun twoMinuteDeadlineAppliesWithoutCommandConfirmation() {
        val deadline = waiting.add("tab", "/project", start, emptySet())
        assertEquals(start.plusSeconds(120), deadline)
        assertTrue(match(cli.copy(createdAt = deadline.plusSeconds(1)), now = deadline.plusSeconds(1)).isEmpty())
        assertTrue(waiting.isEmpty())
        waiting.add("lateScan", "/project", start, emptySet())
        assertTrue(match(cli, now = deadline).isEmpty())
        assertTrue(waiting.isEmpty())
        waiting.add("onTime", "/project", start, emptySet())
        assertEquals(mapOf("onTime" to id), match(cli, now = deadline.minusMillis(1)))
    }

    @Test
    fun earlyResumeExitIsDeliveredOnceAndLeavesShellAlive() {
        val tab = Job()
        val command = CodexCommand.resume("codex", id)
        val watch = CodexCommandWatch(command, tab)
        watch.finished("codex")
        assertFalse(watch.done.isCompleted)
        watch.finished(command)
        var removals = 0
        watch.done.invokeOnCompletion { removals++ }
        assertEquals(1, removals)
        assertTrue(tab.isActive)
        watch.finished(command)
        tab.cancel()
        assertEquals(1, removals)
    }

    @Test
    fun timerCannotEndAnAlreadyMatchedCommand() {
        val tab = Job()
        val watch = CodexCommandWatch("codex", tab)
        val deadline = waiting.add("tab", "/project", start, emptySet()) { watch.confirmed.isCompleted }
        watch.started("codex fork $uuid")
        assertFalse(watch.confirmed.isCompleted)
        assertEquals(mapOf("tab" to id), match(cli))
        waiting.expire(deadline)
        assertTrue(watch.done.isActive)
        tab.cancel()
        assertTrue(watch.done.isCompleted)
    }

    @Test
    fun confirmedLaunchSurvivesTimerAndLateFirstRequest() {
        val tab = Job()
        val watch = CodexCommandWatch("codex", tab)
        val deadline = waiting.add("tab", "/project", start, emptySet()) { watch.confirmed.isCompleted }
        waiting.add("other", "/other", start, emptySet())
        watch.started(" codex ")
        waiting.expire(deadline)
        val late = start.plusSeconds(600)
        val request = cli.copy(createdAt = late)
        val unrelated = request.copy(id = second, cwd = "/other")
        assertEquals(mapOf("tab" to id), match(request, unrelated, now = late))
        assertTrue(waiting.isEmpty())
        watch.finished("codex")
        assertTrue(watch.done.isCompleted)
        tab.cancel()
    }

    @Test
    fun closingConfirmedTabProtectsTheEntireOverlapBeyondTwoMinutes() {
        waiting.add("first", "/project", start, emptySet()) { true }
        waiting.add("second", "/project", start.plusSeconds(130), emptySet()) { true }
        val shared = cli.copy(createdAt = start.plusSeconds(140))
        assertTrue(match(shared, now = start.plusSeconds(145)).isEmpty())
        waiting.removeIf(start.plusSeconds(150)) { it == "first" }
        assertTrue(match(shared, now = start.plusSeconds(151)).isEmpty())
    }

    @Test
    fun lateDiscoveryAfterConfirmedExitCannotBeClaimedByAnotherTab() {
        waiting.add("first", "/project", start, emptySet()) { true }
        waiting.add("second", "/project", start.plusSeconds(130), emptySet())
        waiting.removeIf(start.plusSeconds(150)) { it == "first" }
        val shared = cli.copy(createdAt = start.plusSeconds(140))
        val fresh = cli.copy(id = second, createdAt = start.plusSeconds(151))
        assertEquals(mapOf("second" to second), match(shared, fresh, now = start.plusSeconds(152)))
    }

    @Test
    fun timeoutCannotResolveAnOverlapAndDoesNotExtendOnScan() {
        waiting.add("first", "/project", start, emptySet())
        waiting.add("second", "/project", start.plusSeconds(30), emptySet())
        val shared = cli.copy(createdAt = start.plusSeconds(60))
        assertTrue(match(shared, now = start.plusSeconds(119)).isEmpty())
        assertTrue(match(shared, now = start.plusSeconds(120)).isEmpty())
        assertFalse(waiting.isEmpty())
        waiting.expire(start.plusSeconds(150))
        assertTrue(waiting.isEmpty())
    }

    @Test
    fun scheduledCleanupAlsoProtectsAgainstLateDiscovery() {
        waiting.add("first", "/project", start, emptySet())
        waiting.add("second", "/project", start.plusSeconds(30), emptySet())
        waiting.expire(start.plusSeconds(122))
        val shared = cli.copy(createdAt = start.plusSeconds(60))
        val fresh = cli.copy(id = second, createdAt = start.plusSeconds(121))
        assertEquals(mapOf("second" to second), match(shared, fresh, now = start.plusSeconds(123)))
    }

    @Test
    fun twoWaitingTabsMustNotClaimOneSession() {
        waiting.add("a", "/project", start, emptySet())
        waiting.add("b", "/project", start, emptySet())
        assertTrue(match(cli).isEmpty())
        waiting.removeIf(start.plusSeconds(1)) { it == "a" }
        assertTrue(match(cli).isEmpty())
    }

    @Test
    fun closingBeforeScanDoesNotMakeAnOverlappingSessionUnique() {
        waiting.add("a", "/project", start, emptySet())
        waiting.add("b", "/project", start, emptySet())
        waiting.removeIf(start.plusMillis(1)) { it == "a" }
        assertTrue(match(cli).isEmpty())
        assertEquals(mapOf("b" to second), match(cli.copy(id = second, createdAt = start.plusMillis(2))))
    }

    @Test
    fun equalCountsDoNotResolveAmbiguity() {
        waiting.add("a", "/project", start, emptySet())
        waiting.add("b", "/project", start, emptySet())
        assertTrue(match(cli, cli.copy(id = second)).isEmpty())
        assertFalse(waiting.isEmpty())
        assertTrue(match(cli, cli.copy(id = second), now = start.plusSeconds(120)).isEmpty())
        assertTrue(waiting.isEmpty())
    }

    @Test
    fun missingCandidateDoesNotResolveAmbiguity() {
        waiting.add("tab", "/project", start, emptySet())
        assertTrue(match(cli, cli.copy(id = second)).isEmpty())
        assertTrue(match(cli).isEmpty())
        assertTrue(match(cli.copy(id = second)).isEmpty())
        assertFalse(waiting.isEmpty())
    }

    @Test
    fun closedTabNeverMatches() {
        waiting.add("closed", "/project", start, emptySet())
        waiting.removeIf(start.plusMillis(1)) { it == "closed" }
        assertTrue(match(cli).isEmpty())
    }
}
