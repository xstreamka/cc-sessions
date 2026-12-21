package dev.xstreamka.ccsessions.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.time.Instant

object CodexParser {
    fun parse(id: String, lines: Sequence<String>): Transcript {
        val items = ArrayList<TItem>()
        val acc = CodexAccumulator(id, items)
        for (line in lines) {
            parseObject(line)?.let(acc::accept)
            if (acc.subagent || acc.idMismatch) return Transcript(emptyList(), SessionSummary(id))
        }
        return Transcript(items, acc.summary)
    }
}

/** Один разбор для просмотра и индекса. Только просмотр хранит реплики и связывает результаты с вызовами. */
internal class CodexAccumulator(id: String, private val items: MutableList<TItem>? = null) {
    var summary = SessionSummary(id)
        private set
    var live: LiveState? = null
        private set
    var subagent = false
        private set
    var idMismatch = false
        private set

    // В индексе сохраняем только идентификаторы вызовов текущего хода, без аргументов и результатов.
    private val calls = HashMap<String, TItem.ToolCall?>()
    private val running = linkedMapOf<String, String?>()
    private val waiting = linkedMapOf<String?, String?>()
    private val copies = MessageCopies()

    fun accept(row: JsonObject) {
        if (subagent || idMismatch) return
        val p = row.obj("payload") ?: return
        val ts = Lines.timestamp(row) ?: Lines.timestamp(p) ?: p.long("completed_at_ms")?.let(Instant::ofEpochMilli)
        if (ts != null) {
            summary = summary.copy(
                createdAt = summary.createdAt ?: ts,
                updatedAt = summary.updatedAt?.let { maxOf(it, ts) } ?: ts,
            )
        }
        when (row.str("type")) {
            "session_meta" -> {
                subagent = p.get("parent_thread_id")?.isJsonNull == false ||
                    p.get("source")?.toString()?.contains("subagent", ignoreCase = true) == true
                idMismatch = p.get("id")?.isJsonNull == false &&
                    !p.str("id").equals(CodexIds.native(summary.id), ignoreCase = true)
                if (subagent || idMismatch) return
                summary = summary.copy(
                    createdAt = Lines.timestamp(p) ?: summary.createdAt,
                    cwd = p.str("cwd") ?: summary.cwd,
                    entrypoint = p.str("source"),
                    version = p.str("cli_version"),
                    gitBranch = p.obj("git")?.str("branch"),
                    model = p.str("model") ?: summary.model,
                )
            }
            "turn_context" -> summary = summary.copy(
                cwd = p.str("cwd") ?: summary.cwd,
                model = p.str("model") ?: summary.model,
            )
            "token_usage_record" -> {
                summary = summary.copy(model = p.str("model") ?: summary.model)
                tokens(p.obj("thread_token_usage"), p.obj("usage"))
            }
            "event_msg" -> event(p, ts)
            "response_item" -> when (p.kind()) {
                "message", "agentmessage", "usermessage" -> message(p, ts, "response")
                "functioncall", "customtoolcall" -> call(p, ts)
                "functioncalloutput", "customtoolcalloutput" -> result(p, ts)
            }
        }
    }

    private fun event(p: JsonObject, ts: Instant?) {
        when (p.kind()) {
            "taskstarted", "turnstarted" -> {
                copies.reset()
                calls.clear()
                running.clear()
                waiting.clear()
                transition(LiveStatus.WORKING, ts)
            }
            "taskcomplete", "turncomplete" -> {
                transition(LiveStatus.IDLE, ts, ended = true, message = p.str("last_agent_message"))
            }
            "turnaborted", "taskaborted", "turninterrupted", "taskinterrupted", "turncancelled", "taskcancelled" -> {
                transition(LiveStatus.IDLE, ts)
                items?.add(TItem.Note(ts, NoteKind.INTERRUPT, I18n.msg("note.interrupted")))
            }
            "error", "turnfailed", "taskfailed" -> {
                val error = p.str("message") ?: p.str("error") ?: p.obj("error")?.str("message")
                transition(LiveStatus.ERROR, ts, error = error)
                items?.add(TItem.Note(ts, NoteKind.ERROR, I18n.msg("note.apiError"), error.orEmpty()))
            }
            "execapprovalrequest", "applypatchapprovalrequest", "requestpermissions", "permissionrequest",
            "requestapproval", "approvalrequest", "elicitationrequest" -> {
                val id = p.callId() ?: running.keys.singleOrNull()
                val name = p.str("tool_name") ?: id?.let { running[it] } ?: live?.tool
                waiting[id] = name
                transition(LiveStatus.WAITING_PERMISSION, ts, tool = name)
            }
            "execcommandbegin", "patchapplybegin", "mcptoolcallbegin" ->
                toolStarted(p.callId(), p.str("name"), ts)
            "execcommandend", "patchapplyend", "mcptoolcallend" -> toolFinished(p.callId(), ts)
            "usermessage", "agentmessage" -> message(p, ts, "event")
            "itemcompleted", "itemstarted" -> {
                val item = p.obj("item") ?: return
                val completed = p.kind() == "itemcompleted"
                when (item.kind()) {
                    "usermessage", "agentmessage", "message" -> if (completed) message(item, ts, "item")
                    "commandexecution", "filechange", "mcptoolcall", "dynamictoolcall", "websearch" -> {
                        val id = item.callId() ?: p.callId() ?: item.str("id")
                        val name = item.str("tool") ?: item.str("name") ?: item.str("type") ?: return
                        if (completed) {
                            completedTool(id ?: "codex-item-${summary.toolCalls}", name, item, ts)
                            toolFinished(id, ts)
                        } else toolStarted(id, name, ts)
                    }
                }
            }
            "tokencount" -> p.obj("info")?.let { tokens(it.obj("total_token_usage"), it.obj("last_token_usage")) }
        }
    }

    /** Время завершения принадлежит событию хода. Записи статистики меняют только сводку. */
    private fun transition(
        status: LiveStatus, ts: Instant?, tool: String? = null, error: String? = null,
        ended: Boolean = false, message: String? = null,
    ) {
        if (status == LiveStatus.IDLE || status == LiveStatus.ERROR) {
            running.clear()
            waiting.clear()
        }
        if (waiting.isNotEmpty() && status != LiveStatus.WAITING_PERMISSION) return
        val prev = live
        val time = (ts ?: summary.updatedAt)?.toEpochMilli() ?: 0L
        live = LiveState(
            sessionId = summary.id, status = status,
            since = if (prev?.status == status) prev.since else time, updatedAt = time,
            cwd = summary.cwd, tool = tool, error = error?.take(PREVIEW),
            lastPrompt = summary.lastPrompt?.take(PREVIEW),
            lastMessage = message?.take(PREVIEW) ?: prev?.lastMessage,
            turnEnded = ended,
        )
    }

    private fun message(p: JsonObject, ts: Instant?, source: String) {
        val role = p.str("role") ?: when (p.kind()) {
            "usermessage" -> "user"
            "agentmessage" -> "assistant"
            else -> return
        }
        if (role != "user" && role != "assistant") return
        val user = role == "user"
        val body = p.get("content") ?: p.get("message") ?: p.get("text") ?: p.get("input")
        val text = textBlocks(body, user)
        val images = if (user) {
            val inline = body?.takeIf { it.isJsonArray }?.asJsonArray?.count {
                it.isJsonObject && it.asJsonObject.kind() in imageTypes
            } ?: 0
            maxOf(inline, (p.arr("images")?.size() ?: 0) + (p.arr("local_images")?.size() ?: 0))
        } else 0
        if (text.isBlank() && images == 0) return
        if (copies.duplicate(user, text, source)) return
        if (user) {
            items?.add(TItem.UserPrompt(ts, text, images))
            val prompt = text.ifBlank { I18n.msg("content.image") }
            val preview = if (items == null) prompt.take(PREVIEW) else prompt
            summary = summary.copy(
                prompts = summary.prompts + 1,
                firstPrompt = summary.firstPrompt ?: preview, lastPrompt = preview,
            )
            transition(LiveStatus.WORKING, ts)
        } else {
            summary = summary.copy(assistantMessages = summary.assistantMessages + 1, model = p.str("model") ?: summary.model)
            items?.add(TItem.AssistantText(ts, text, summary.model))
            transition(LiveStatus.WORKING, ts, message = text)
        }
    }

    private fun call(p: JsonObject, ts: Instant?) {
        val id = p.callId() ?: p.str("id") ?: return
        val name = p.str("name") ?: return
        if (!registerTool(id)) return
        toolStarted(id, name, ts)
        if (items == null) return
        val key = if (p.kind() == "customtoolcall") "input" else "arguments"
        val input = p.obj(key) ?: p.str(key)?.let { raw ->
            (if (key == "arguments") parseObject(raw) else null) ?: JsonObject().apply { addProperty(key, raw) }
        } ?: JsonObject()
        val call = TItem.ToolCall(ts, id, name, input)
        calls[id] = call
        items.add(call)
    }

    private fun registerTool(id: String): Boolean {
        if (calls.containsKey(id)) return false
        calls[id] = null
        summary = summary.copy(toolCalls = summary.toolCalls + 1)
        return true
    }

    /** Некоторые действия записываются только в item_completed. Если вызов уже есть, дополняем его результатом. */
    private fun completedTool(id: String, name: String, item: JsonObject, ts: Instant?) {
        val fresh = registerTool(id)
        if (items == null) return
        if (fresh) {
            val input = JsonObject()
            for (key in listOf("command", "cwd", "changes", "server", "arguments", "query", "action")) {
                item.get(key)?.let { input.add(key, it) }
            }
            val call = TItem.ToolCall(ts, id, name, input)
            calls[id] = call
            items.add(call)
        }
        val call = calls[id] ?: return
        if (call.result != null) return
        val result = item.get("aggregated_output") ?: item.get("aggregatedOutput") ?: item.get("output")
            ?: item.obj("result")?.get("content") ?: item.get("result") ?: item.obj("error")?.get("message")
        val failed = item.str("status")?.lowercase() in setOf("failed", "declined", "error") ||
            (item.long("exit_code") ?: item.long("exitCode") ?: 0L) != 0L || item.get("error")?.isJsonNull == false
        call.result = ToolResult(textBlocks(result).take(200_000), failed, null)
    }

    private fun result(p: JsonObject, ts: Instant?) {
        val id = p.callId() ?: return
        toolFinished(id, ts)
        val call = calls[id] ?: return
        val output = p.obj("output")
        val text = textBlocks(output?.get("content") ?: output?.get("text") ?: output?.get("output") ?: p.get("output"))
        val failed = p.bool("is_error") || p.str("status") == "failed" || output?.bool("is_error") == true ||
            (output?.long("exit_code") ?: 0L) != 0L
        call.result = ToolResult(text.take(200_000), failed, null)
    }

    private fun toolStarted(id: String?, name: String?, ts: Instant?) {
        val tool = name ?: id?.let { running[it] } ?: live?.tool
        if (id != null) running[id] = tool
        transition(LiveStatus.TOOL, ts, tool = tool)
    }

    private fun toolFinished(id: String?, ts: Instant?) {
        if (id != null) running.remove(id)
        if (waiting.isNotEmpty()) {
            // События без call_id не снимают адресное ожидание другого вызова.
            if (id in waiting) waiting.remove(id)
            else if (null in waiting && running.isEmpty()) waiting.remove(null)
            else return
            if (waiting.isNotEmpty()) {
                transition(LiveStatus.WAITING_PERMISSION, ts, tool = waiting.values.last())
                return
            }
        }
        if (live?.status == LiveStatus.TOOL || live?.status == LiveStatus.WAITING_PERMISSION) {
            if (running.isEmpty()) transition(LiveStatus.WORKING, ts)
            else transition(LiveStatus.TOOL, ts, tool = running.values.last())
        }
    }

    private fun tokens(total: JsonObject?, last: JsonObject?) {
        // Оба формата пишут накопительный итог. Кэш уже входит в input_tokens у Codex.
        fun usage(o: JsonObject): Usage {
            val input = o.long("input_tokens") ?: 0
            val read = o.long("cached_input_tokens") ?: 0
            val write = o.long("cache_write_input_tokens") ?: 0
            return Usage((input - read - write).coerceAtLeast(0), o.long("output_tokens") ?: 0, read, write)
        }
        summary = summary.copy(
            usage = total?.let(::usage) ?: last?.let { summary.usage + usage(it) } ?: summary.usage,
            lastContext = last?.long("input_tokens") ?: summary.lastContext,
        )
    }

    private companion object {
        const val PREVIEW = 512
        val imageTypes = setOf("image", "inputimage", "localimage")
    }
}

/** Одна реплика бывает записана в разных форматах и в любом порядке, в том числе по разные стороны offset. */
private class MessageCopies {
    private var lastUser = false
    private var lastHash = 0
    private var length = 0
    private val sources = HashSet<String>()

    fun reset() = sources.clear()

    fun duplicate(user: Boolean, text: String, source: String): Boolean {
        if (user != lastUser || text.hashCode() != lastHash || text.length != length || source in sources) {
            reset()
            lastUser = user
            lastHash = text.hashCode()
            length = text.length
        }
        sources.add(source)
        return sources.size > 1
    }
}

// Десктоп использует UserMessage, userMessage и user_message в разных версиях журнала.
private fun JsonObject.kind() = str("type")?.replace("_", "")?.lowercase()
private fun JsonObject.callId() = str("call_id") ?: str("callId")

private fun textBlocks(body: JsonElement?, user: Boolean = false): String {
    if (body == null || body.isJsonNull) return ""
    fun visible(s: String) = if (user) userText(s) else s
    if (body.isJsonPrimitive) return visible(body.asString)
    if (!body.isJsonArray) return ""
    return body.asJsonArray.mapNotNull { block ->
        if (!block.isJsonObject) return@mapNotNull null
        val b = block.asJsonObject
        when (b.kind()) {
            "text", "inputtext", "outputtext" -> b.str("text")?.let(::visible)?.takeIf { it.isNotBlank() }
            else -> null
        }
    }.joinToString("\n")
}

private val hiddenTags = listOf(
    "environment_context", "user_instructions", "instructions", "permissions", "app-context",
    "skills_instructions", "collaboration_mode", "subagent_notification", "turn_aborted", "skill",
)

/** Служебные блоки могут предшествовать настоящему промпту в том же сообщении. */
private fun userText(raw: String): String {
    var text = raw.trimStart()
    while (true) {
        val tag = when {
            text.startsWith("# AGENTS.md instructions", ignoreCase = true) -> "instructions"
            text.startsWith('<') -> hiddenTags.firstOrNull {
                text.startsWith("<$it>", ignoreCase = true) || text.startsWith("<$it ", ignoreCase = true)
            } ?: return text
            else -> return text
        }
        val close = "</$tag>"
        val end = text.indexOf(close, ignoreCase = true)
        if (end < 0) return ""
        text = text.substring(end + close.length).trimStart()
    }
}
