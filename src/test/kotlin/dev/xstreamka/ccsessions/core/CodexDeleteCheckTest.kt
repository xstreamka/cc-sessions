package dev.xstreamka.ccsessions.core

import dev.xstreamka.ccsessions.ide.checkCodexDeletion
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.nio.file.Path
import java.time.Instant

class CodexDeleteCheckTest {
    private val id = CodexIds.key("abcdef12-0000-4000-8000-000000000002")
    private val selected = SessionSummary(id, file = Path.of("selected.jsonl"), sizeBytes = 25, updatedAt = Instant.EPOCH)

    @Test fun onlyConfirmedTranscriptCanBeDeleted() {
        checkCodexDeletion(selected, selected, null)
        for (different in listOf(
            null, selected.copy(file = Path.of("other.jsonl")), selected.copy(sizeBytes = 40),
            selected.copy(updatedAt = Instant.ofEpochSecond(1)), selected.copy(id = selected.nativeId),
        )) {
            assertThrows(IllegalStateException::class.java) { checkCodexDeletion(selected, different, null) }
        }
        val claude = selected.copy(id = selected.nativeId)
        assertThrows(IllegalStateException::class.java) { checkCodexDeletion(claude, claude, null) }
    }

    @Test fun quietToolIsNotProofOfExit() {
        val state = LiveState(id, LiveStatus.TOOL, 1, 1)
        assertTrue(state.effectiveStatus() == LiveStatus.STALE)
        assertThrows(IllegalStateException::class.java) { checkCodexDeletion(selected, selected, state) }
    }

    @Test fun protectCandidatesWhileTheirTerminalIsAmbiguous() {
        val pending = PendingCodexTabs<String>()
        val start = Instant.now()
        val s = selected.copy(entrypoint = "cli", cwd = "/project", createdAt = start)
        val other = CodexIds.key("abcdef12-0000-4000-8000-000000000003")
        pending.add("a", "/project", start, setOf(other))
        pending.add("b", "/project", start, setOf(other))
        assertTrue(pending.couldOwn(s, s.cwd))
        assertFalse(pending.couldOwn(s, "/other"))
        assertFalse(pending.couldOwn(s.copy(id = other), s.cwd))
        assertFalse(pending.couldOwn(s.copy(entrypoint = "vscode"), s.cwd))
        assertFalse(pending.couldOwn(s.copy(createdAt = start.minusSeconds(1)), s.cwd))
        assertTrue(pending.match(listOf(s), emptySet(), start) { it.cwd }.isEmpty())
        assertTrue(pending.couldOwn(s, s.cwd))
        pending.expire(start.plusSeconds(121))
        assertTrue(pending.isEmpty())
        assertTrue(pending.couldOwn(s, s.cwd))
        pending.removeIf { it == "a" }
        assertTrue(pending.couldOwn(s, s.cwd))
        assertFalse(pending.couldOwn(s.copy(id = other), s.cwd))
        pending.removeIf { true }
        assertFalse(pending.couldOwn(s, s.cwd))
    }

    @Test fun refusesNewActivityEvenIfTheRowWasIdle() {
        val now = System.currentTimeMillis()
        val state = LiveState(id, LiveStatus.IDLE, now, now)
        checkCodexDeletion(selected, selected, state)
        for (status in LiveStatus.entries.filter { it.active }) {
            assertThrows(IllegalStateException::class.java) {
                checkCodexDeletion(selected, selected, state.copy(status = status))
            }
        }
    }
}
