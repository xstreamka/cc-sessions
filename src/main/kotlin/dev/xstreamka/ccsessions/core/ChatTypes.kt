package dev.xstreamka.ccsessions.core

/** В историю чата попадают только видимые сообщения и результаты работы инструментов. */
internal sealed interface ChatItem {
    data class Message(val user: Boolean, val text: String, val images: List<ChatThumbnail> = emptyList()) : ChatItem
    data class Notice(val severity: ChatSeverity, val title: String, val description: String? = null) : ChatItem
    data class Tool(
        val id: String, val title: String, val status: String, val text: String,
        val diffs: List<ChatDiff> = emptyList(),
    ) : ChatItem
}
internal enum class ChatSeverity { INFO, WARNING, ERROR }
internal data class ChatDiff(val path: String, val before: String, val after: String)
internal data class ChatOption(val value: String, val label: String)
internal data class ChatSelector(val id: String, val current: String, val options: List<ChatOption>)
internal data class ChatConfig(
    val model: ChatSelector? = null,
    val effort: ChatSelector? = null,
    val speed: ChatSelector? = null,
)
internal data class ChatPermission(val id: String, val title: String, val detail: String, val options: List<ChatOption>)
internal enum class ChatPhase { CONNECTING, READY, RUNNING, STOPPING, CONFIGURING, FAILED }
internal data class ChatState(
    val items: List<ChatItem> = emptyList(),
    val phase: ChatPhase = ChatPhase.CONNECTING,
    val config: ChatConfig = ChatConfig(),
    val permission: ChatPermission? = null,
    val error: String? = null,
    val usage: CodexUsage? = null,
    val sessionInUse: Boolean = false,
    val imagePromptRejected: Boolean = false,
    val showCommands: Boolean = false,
)

/** Только параметры, явно выбранные пользователем в этом чате. */
internal data class ChatChoices(
    val model: String? = null,
    val effort: String? = null,
    val speed: String? = null,
    val showCommands: Boolean = false,
)

internal interface ChatChoiceStore {
    fun read(id: String): ChatChoices
    fun update(id: String, change: (ChatChoices) -> ChatChoices)
}
