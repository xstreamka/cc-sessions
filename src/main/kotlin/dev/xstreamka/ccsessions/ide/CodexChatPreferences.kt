package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import dev.xstreamka.ccsessions.core.ChatChoiceStore
import dev.xstreamka.ccsessions.core.ChatChoices
import dev.xstreamka.ccsessions.core.CodexIds

@Service(Service.Level.APP)
@State(
    name = "CcSessionsCodexChatPreferences",
    storages = [Storage("cc-sessions-chat.xml", roamingType = RoamingType.DISABLED)],
)
internal class CodexChatPreferences : ChatChoiceStore, PersistentStateComponent<CodexChatPreferences.S> {
    class S {
        var chats: MutableList<Entry> = ArrayList()
    }

    class Entry(
        var id: String = "",
        var model: String? = null,
        var effort: String? = null,
        var speed: String? = null,
        var showCommands: Boolean = false,
    )

    private val choices = mutableMapOf<String, ChatChoices>()

    @Synchronized
    override fun read(id: String): ChatChoices = choices[id] ?: ChatChoices()

    @Synchronized
    override fun update(id: String, change: (ChatChoices) -> ChatChoices) {
        if (!CodexIds.validUuid(id)) return
        val selected = change(read(id))
        val clean = ChatChoices(
            model = selected.model?.takeIf { validOption(it, 256) },
            effort = selected.effort?.takeIf { validOption(it, 64) },
            speed = selected.speed?.takeIf { it == "fast" || it == "off" },
            showCommands = selected.showCommands,
        )
        if (clean == ChatChoices()) choices.remove(id) else choices[id] = clean
    }

    private fun validOption(value: String, limit: Int): Boolean =
        value.length <= limit && value.isNotBlank() &&
            value.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

    @Synchronized
    fun forget(id: String) {
        choices.remove(id)
    }

    @Synchronized
    override fun getState(): S = S().also { state ->
        choices.mapTo(state.chats) { (id, choice) -> Entry(id, choice.model, choice.effort, choice.speed, choice.showCommands) }
    }

    @Synchronized
    override fun loadState(state: S) {
        choices.clear()
        for (chat in state.chats) {
            update(chat.id) { ChatChoices(chat.model, chat.effort, chat.speed, chat.showCommands) }
        }
    }
}
