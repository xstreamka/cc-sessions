package dev.xstreamka.ccsessions.core

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Path
import java.nio.file.Files

class CodexSessionsTest {
    private val id = "01234567-89ab-cdef-8012-3456789abcde"
    private val key = CodexIds.key(id)

    @Test fun providerSpecificIds() {
        val codex = SessionSummary(key, customTitle = "[archived] test")
        val claude = SessionSummary(id, customTitle = "[archived] test")
        assertEquals(id, codex.nativeId)
        assertEquals(id, claude.nativeId)
        assertFalse(claude.isCodex)
        assertTrue(codex.isCodex)
        assertFalse(codex.archivedInAir)
        assertTrue(claude.archivedInAir)
        assertEquals("[archived] test", codex.title)
        assertEquals("test", claude.title)
        assertFalse(CodexIds.isCodex("$key;echo"))
        assertFalse(CodexIds.validUuid("../$id"))
        assertThrows(IllegalArgumentException::class.java) { CodexIds.key("not-an-id") }
    }

    @Test fun projectRoots() {
        assertTrue(CodexPaths.belongs("/src/example", "/src/example/sub"))
        assertFalse(CodexPaths.belongs("/src/example", "/src/example2"))
        assertFalse(CodexPaths.belongs("/src/example", "/src/Example"))
        assertTrue(CodexPaths.belongs("C:/Dev/Foo", """\\?\C:\dev\foo\sub"""))
        assertTrue(CodexPaths.belongs("//Server/share", """\\?\UNC\server\share\src"""))
        val local = ClaudePaths(Path.of("/mock/claude"))
        val custom = Path.of("custom").toAbsolutePath()
        val env = mapOf("CODEX_HOME" to custom.toString())
        assertEquals(custom, CodexPaths.home(local, env))
        val root = Path.of("wsl")
        assertEquals(root.resolve("home/user/.codex"),
            CodexPaths.home(ClaudePaths.forWsl("Debian", root, "/home/user"), env))
        assertEquals("codex", CodexPaths.command(null, wsl = true))
        assertEquals("/custom/cli", CodexPaths.command("/custom/cli", wsl = false))
    }

    @Test fun searchesOnlyVisibleHistory() {
        val file = Files.createTempFile("session", ".jsonl")
        try {
            Files.writeString(file, """
                {"type":"response_item","payload":{"type":"message","role":"developer","content":[{"type":"input_text","text":"hidden configuration"}]}}
                {"type":"response_item","payload":{"type":"reasoning","encrypted_content":"private"}}
                {"type":"event_msg","payload":{"type":"user_message","message":"Как дела?"}}
                {"type":"event_msg","payload":{"type":"agent_message","message":"Отлично!"}}
            """.trimIndent())
            assertFalse(CodexSearch.fileContains(file, key, "configuration"))
            assertFalse(CodexSearch.fileContains(file, key, "private"))
            assertTrue(CodexSearch.fileContains(file, key, "дела"))
            assertTrue(CodexSearch.fileContains(file, key, "отлично"))
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun approvingInChatDoesNotReplayAnOldFinishFromDisk() {
        val tracker = CodexTransitions()
        val finished = LiveState(key, LiveStatus.IDLE, 0, 100, turnEnded = true)
        val waiting = LiveState(key, LiveStatus.WAITING_PERMISSION, 300, 300)
        val stored = mapOf(key to finished)
        tracker.update(stored, 200)
        val requests = mapOf(key to waiting)
        assertEquals(waiting, tracker.update(stored, 300, requests).single().after)
        assertTrue(tracker.update(stored, 310, requests).isEmpty())
        assertTrue(tracker.update(stored, 320).isEmpty())
        assertEquals(1, tracker.update(mapOf(key to finished.copy(updatedAt = 330)), 330).size)
    }

    @Test fun liveNotificationsAndFirstScan() {
        val tracker = CodexTransitions()
        val idle = LiveState(key, LiveStatus.IDLE, 0, 100, turnEnded = true)
        fun poll(state: LiveState) = tracker.update(mapOf(key to state), 100_000)
        assertTrue(poll(idle).isEmpty())
        val working = idle.copy(status = LiveStatus.WORKING, updatedAt = 90_000, turnEnded = false)
        assertEquals(1, poll(working).size)
        val finished = idle.copy(updatedAt = 95_000)
        assertEquals(1, poll(finished).size)
        assertTrue(poll(finished).isEmpty())
        assertEquals(1, poll(idle.copy(updatedAt = 96_000)).size)
        tracker.clear()
        assertTrue(poll(finished).isEmpty())
        assertTrue(tracker.update(emptyMap(), 100_000).isEmpty())
        assertTrue(poll(idle).isEmpty())
        tracker.clear()
        assertTrue(tracker.update(emptyMap(), 100_000).isEmpty())
        assertTrue(poll(finished).isEmpty())
        assertEquals(1, poll(finished.copy(updatedAt = 101_000)).size)
    }
}
