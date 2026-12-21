package dev.xstreamka.ccsessions.ide

import com.intellij.util.xmlb.XmlSerializer
import dev.xstreamka.ccsessions.core.ChatChoices
import dev.xstreamka.ccsessions.core.CodexIds
import dev.xstreamka.ccsessions.core.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexChatPreferencesTest {
    private val first = "019abcd0-1234-7123-8123-123456789abc"
    private val second = "019abcd0-1234-7123-8123-123456789def"
    private val store = CodexChatPreferences()

    private fun restored(): CodexChatPreferences {
        val xml = XmlSerializer.serialize(store.getState())
        val state = XmlSerializer.deserialize(xml, CodexChatPreferences.S::class.java)
        return CodexChatPreferences().apply { loadState(state) }
    }

    @Test fun sdkFilterKeepsOurClaudeChatsAfterRestartEvenWithoutOtherPreferences() {
        val chat = SessionSummary(first, entrypoint = "sdk-ts", prompts = 1)
        val external = chat.copy(id = second)
        val direct = chat.copy(entrypoint = "cli")
        store.update(first) { ChatChoices(effort = "high") } // Настройки Codex с тем же UUID.
        assertTrue(store.passesSdkFilter(direct, true))
        assertTrue(store.passesSdkFilter(external, false))
        assertEquals(false, store.passesSdkFilter(chat, true))

        store.rememberClaudeChat(first)
        store.rememberClaudeChat(first)
        val loaded = restored()
        assertTrue(loaded.passesSdkFilter(chat, true))
        assertEquals(false, loaded.passesSdkFilter(external, true))
        assertEquals(2, loaded.getState().chats.size)

        loaded.update("claude:$first") { it.copy(showCommands = true) }
        loaded.update("claude:$first") { it.copy(showCommands = false) }
        assertTrue(loaded.passesSdkFilter(chat, true))
        loaded.forget("claude:$first")
        assertEquals(false, loaded.passesSdkFilter(chat, true))
        assertEquals("high", loaded.read(first).effort)
    }

    @Test fun previousClaudePreferencesIdentifyTheChatButNotOtherSdkSessions() {
        val summary = SessionSummary(first, entrypoint = "sdk-ts")
        store.update("claude:$first") { ChatChoices(model = "opus") }
        val loaded = restored()
        loaded.rememberClaudeChat(first)
        assertTrue(loaded.passesSdkFilter(summary, true))
        assertEquals("opus", loaded.read("claude:$first").model)
        loaded.rememberClaudeChat("invalid")
        assertEquals(1, loaded.getState().chats.size)
    }

    @Test fun sameUuidAcrossAgentsHasIndependentChoices() {
        val claude = "claude:$first"
        store.update(claude) { ChatChoices("opus", "high", "fast", true) }
        store.update(first) { ChatChoices("codex-model", "low", "off") }
        val loaded = restored()
        assertEquals(ChatChoices("opus", "high", "fast", true), loaded.read(claude))
        loaded.forget(claude)
        assertEquals(ChatChoices(), loaded.read(claude))
        assertEquals(ChatChoices("codex-model", "low", "off"), loaded.read(first))
    }

    @Test fun commandVisibilityIsOptInForOneChatAndSurvivesRestart() {
        assertEquals(false, store.read(first).showCommands)
        store.update(first) { it.copy(showCommands = true) }
        store.update(first) { it.copy(effort = "high") }
        val loaded = restored()
        assertTrue(loaded.read(first).showCommands)
        assertEquals(false, loaded.read(second).showCommands)
        loaded.update(first) { it.copy(showCommands = false) }
        assertEquals(ChatChoices(effort = "high"), loaded.read(first))
        store.update(second) { it.copy(showCommands = true) }
        assertTrue(restored().read(second).showCommands)
        store.forget(second)
        assertEquals(ChatChoices(), restored().read(second))
    }

    @Test fun xmlRoundTripKeepsExplicitOffAndSeparatesChats() {
        assertEquals(ChatChoices(), store.read(first))
        store.update(first) { ChatChoices(model = "gpt-5", speed = "fast") }
        store.update(second) { it.copy(speed = "fast") }
        store.update(first) { it.copy(effort = "high") }
        store.update(first) { it.copy(speed = "off") }

        val loaded = restored()
        assertEquals(ChatChoices("gpt-5", "high", "off"), loaded.read(first))
        assertEquals(ChatChoices(speed = "fast"), loaded.read(second))
    }

    @Test fun forgetAndClearingLastChoiceRemoveEntries() {
        store.update(first) { it.copy(speed = "off") }
        store.update(second) { it.copy(effort = "low") }
        store.forget(first)

        val loaded = restored()
        assertEquals(ChatChoices(), loaded.read(first))
        assertEquals(ChatChoices(effort = "low"), loaded.read(second))
        loaded.update(second) { it.copy(effort = null) }
        assertTrue(loaded.getState().chats.isEmpty())
    }

    @Test fun snapshotsAreIndependentInBothDirections() {
        store.update(first) { it.copy(model = "original") }
        val snapshot = store.getState()
        store.update(first) { it.copy(model = "new") }
        assertEquals("original", snapshot.chats.single().model)

        val loaded = CodexChatPreferences()
        loaded.loadState(snapshot)
        snapshot.chats.single().model = "edited"
        snapshot.chats.clear()
        assertEquals("original", loaded.read(first).model)
        assertEquals("new", store.read(first).model)
    }

    @Test fun updateRejectsInvalidIdsAndFiltersEachField() {
        store.update(CodexIds.key(first)) { ChatChoices(speed = "fast") }
        store.update("invalid") { ChatChoices(model = "gpt-5") }
        store.update(second) { ChatChoices(" ", "a".repeat(1024), "auto") }
        assertTrue(store.getState().chats.isEmpty())

        store.update(first) { ChatChoices("bad\nmodel", "high", "FAST") }
        assertEquals(ChatChoices(effort = "high"), store.read(first))
    }

    @Test fun loadReplacesOldChoicesAndValidatesStoredValues() {
        store.update(first) { ChatChoices("gpt-5", "low", "fast") }
        store.update(second) { ChatChoices(speed = "off") }
        val snapshot = store.getState()
        snapshot.chats.single { it.id == first }.apply {
            effort = "bad\u007fvalue"
            speed = "unknown"
        }
        snapshot.chats.single { it.id == second }.id = CodexIds.key(second)

        store.loadState(snapshot)
        assertEquals(ChatChoices(model = "gpt-5"), store.read(first))
        assertEquals(ChatChoices(), store.read(second))
        assertEquals(first, store.getState().chats.single().id)
    }
}
