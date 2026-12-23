package dev.xstreamka.ccsessions.core

/** В историю чата попадают только видимые сообщения и результаты работы инструментов. */
internal sealed interface ChatItem {
    data class Message(
        val user: Boolean, val text: String, val images: List<ChatThumbnail> = emptyList(),
        val questionReply: Boolean = false,
    ) : ChatItem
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

/** Снимок для панели. Полный текст и вложения ожидающих сообщений остаются в контроллере. */
internal data class QueuedPrompt(val id: Long, val preview: String, val imageCount: Int, val uncertain: Boolean = false)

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
    val queue: List<QueuedPrompt> = emptyList(),
    val steeringSupported: Boolean = false,
    val sendingId: Long? = null,
    val queuePaused: Boolean = false,
    val turnId: Long = 0,
    val question: ChatQuestion? = null,
    val pendingQuestionIds: Set<Long> = emptySet(),
)

/** Для сессий без хуков отслеживаем ход по ACP. Подтверждение всегда видно сразу. */
internal fun ChatState.liveOverlay(withoutHooks: Boolean): LiveStatus? = when {
    permission != null -> LiveStatus.WAITING_PERMISSION
    !withoutHooks || sessionInUse -> null
    phase == ChatPhase.RUNNING || phase == ChatPhase.STOPPING -> LiveStatus.WORKING
    phase == ChatPhase.READY -> if (error == null) LiveStatus.IDLE else LiveStatus.ERROR
    else -> null
}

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

/** Агент выбирается при создании вкладки. UUID адаптера не содержит имени агента. */
internal enum class ChatAgent(val label: String) {
    CODEX("Codex"), CLAUDE("Claude");

    val effortId get() = if (this == CLAUDE) "effort" else "reasoning_effort"
    val speedId get() = if (this == CLAUDE) "fast" else "fast-mode"
    val fastValue get() = if (this == CLAUDE) "on" else "fast"

    fun message(key: String, vararg args: Any?) =
        I18n.msg(if (this == CLAUDE) "$key.claude" else key, *args)

    fun sessionKey(uuid: String): String = if (this == CODEX) CodexIds.key(uuid) else uuid
    fun preferenceKey(uuid: String): String = if (this == CODEX) uuid else "claude:$uuid"

    companion object {
        fun forId(id: String): ChatAgent = if (CodexIds.isCodex(id)) CODEX else CLAUDE
    }
}
