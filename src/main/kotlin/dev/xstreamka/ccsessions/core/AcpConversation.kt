package dev.xstreamka.ccsessions.core

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** Состояние одной сессии ACP v1. Контроллер передаёт события последовательно. */
internal class AcpConversation(private val agent: ChatAgent = ChatAgent.CODEX) {
    private val history = ArrayList<ChatItem>()
    private val messages = HashMap<Pair<Boolean, String>, Int>()
    private val tools = HashMap<String, Int>()
    private val restrictedOutputs = HashSet<String>()
    private val suffixes = HashMap<Int, StringBuilder>()
    private var anonymousRole: Boolean? = null
    private var turnStart = 0
    private var echo: Echo? = null
    private var delayedImages: Echo? = null
    private val pictured = linkedSetOf<Int>()
    private var thumbnailBytes = 0
    private val originals = linkedSetOf<ChatThumbnail>()

    companion object {
        // Читается в потоке ACP до захвата блокировки контроллера.
        fun preview(update: JsonObject): ChatThumbnail? {
            if (update.string("sessionUpdate") != "user_message_chunk" || !update.visibleToUser()) return null
            val block = update.obj("content") ?: return null
            if (block.string("type") != "image" || !block.visibleToUser()) return null
            return ChatImageEncoder.replay(block.string("mimeType"), block.string("data"))
        }

        private val placeholder = ChatThumbnail(null)
        private const val MAX_IMAGES = 16
        private const val MAX_PICTURED_ROWS = 64
        private const val MAX_TOTAL_BYTES = 4 * 1024 * 1024
        private const val MAX_ORIGINAL_BYTES = 48 * 1024 * 1024
    }

    private var currentConfig = ChatConfig()
    private var currentTitle: String? = null
    val config: ChatConfig get() = currentConfig
    val title: String? get() = currentTitle

    fun items(): List<ChatItem> {
        // Между снимками может прийти много фрагментов одной длинной реплики.
        for ((index, suffix) in suffixes) {
            val message = history[index] as ChatItem.Message
            history[index] = message.copy(text = message.text + suffix)
        }
        suffixes.clear()
        return history.toList()
    }

    val size get() = history.size

    fun confirmSteering(from: Int, text: String, images: List<ChatThumbnail>) {
        // Начало эха может опередить подтверждение, а конец и картинки прийти позже.
        for (index in from until history.size) {
            val item = history[index] as? ChatItem.Message ?: continue
            if (!item.user || item.questionReply || item.images.size > images.size) continue
            val prefix = item.text + suffixes[index]?.toString().orEmpty()
            if (!text.startsWith(prefix)) continue
            suffixes.remove(index)
            history[index] = item.copy(text = text)
            for (image in images.drop(item.images.size)) addImage(index, image)
            anonymousRole = null
            val early = Echo(text, images, index).apply {
                id = messages.entries.firstOrNull { it.value == index }?.key?.second
                confirmed = true
                matched = prefix.length
                received = item.images.size
            }
            echo = early.takeUnless { it.complete }
            return
        }
        userPrompt(text, images, newTurn = false)
    }

    /** Ответ на форму не начинает ход и не заменяет ожидаемое эхо обычного сообщения. */
    fun questionReply(text: String) {
        anonymousRole = null
        history.add(ChatItem.Message(true, text, questionReply = true))
    }

    fun userPrompt(text: String, images: List<ChatThumbnail> = emptyList(), newTurn: Boolean = true) {
        endEcho()
        anonymousRole = null
        history.add(ChatItem.Message(true, text))
        if (newTurn) turnStart = history.size
        for (image in images.take(MAX_IMAGES)) addImage(history.lastIndex, image)
        delayedImages = null
        echo = Echo(text, images)
    }

    /** Адаптер отклонил запрос ещё до ответа. Не оставляем в истории неотправленные картинки. */
    fun rejectImages(first: ChatThumbnail): Boolean {
        // Служебное уведомление ещё не означает, что адаптер принял запрос.
        val index = history.indexOfLast { it !is ChatItem.Notice && (it !is ChatItem.Message || !it.questionReply) }
        val message = history.getOrNull(index) as? ChatItem.Message ?: return false
        if (!message.user || message.images.firstOrNull() !== first) return false
        // Эти же объекты возвращаются в черновик. Исключаем их из очереди без сброса.
        originals.removeAll(message.images)
        echo = null
        delayedImages = null
        messages.values.removeIf { it == index }
        pictured.remove(index)
        thumbnailBytes -= message.images.sumOf { it.png?.size ?: 0 }
        suffixes.remove(index)
        history.removeAt(index)
        anonymousRole = null
        return true
    }

    fun update(update: JsonObject, thumbnail: ChatThumbnail? = null) {
        when (update.string("sessionUpdate")) {
            "user_message_chunk" -> message(update, true, thumbnail)
            "agent_message_chunk" -> message(update, false)
            "notice" -> {
                if (!update.visibleToUser()) return
                val title = update.nonBlank("title") ?: return
                val severity = when (update.string("severity")) {
                    "warning" -> ChatSeverity.WARNING
                    "error" -> ChatSeverity.ERROR
                    else -> ChatSeverity.INFO
                }
                notice(ChatItem.Notice(severity, title, update.nonBlank("description")))
            }
            "tool_call", "tool_call_update" -> tool(update)
            "config_option_update" -> configure(update)
            "session_info_update" -> {
                if (update.get("title")?.isJsonNull == true) currentTitle = null
                else update.string("title")?.let { currentTitle = it.takeIf(String::isNotBlank) }
            }
        }
    }

    private fun notice(item: ChatItem.Notice) {
        anonymousRole = null
        history.add(item)
    }

    private fun message(update: JsonObject, user: Boolean, thumbnail: ChatThumbnail? = null) {
        val content = update.obj("content") ?: return
        if (!update.visibleToUser() || !content.visibleToUser()) return
        val image = if (user && content.string("type") == "image") {
            thumbnail?.bounded() ?: placeholder
        } else null
        val text = if (image != null) "" else content.visibleText()?.takeIf(String::isNotEmpty) ?: return
        val id = update.nonBlank("messageId")
        // В старом формате адаптер присылает предупреждение целиком без messageId.
        if (!user && id == null && text.endsWith("\n\n") &&
            (text.startsWith("Warning: ") || text.startsWith("Config warning: "))) {
            notice(ChatItem.Notice(ChatSeverity.WARNING, text.trimEnd()))
            return
        }
        // Адаптер может прислать часть вложений уже после начала ответа.
        if (id != null && image != null && delayedImages?.accept(id, text, image) == true) return
        val pending = echo
        if (user && pending != null && pending.accept(id, text, image)) {
            if (pending.complete) endEcho()
            return
        }
        endEcho(textMismatch = user && text.isNotEmpty() && pending?.id == id)
        appendMessage(user, id, text, image)
    }

    // ACP может вернуть только часть вложений или прислать их раньше текста.
    private inner class Echo(val text: String, sent: List<ChatThumbnail>, val index: Int = history.lastIndex) {
        val count = sent.size
        private val expected = sent.take(MAX_IMAGES)
        private var available = remainingOriginalBytes()
        var id: String? = null
        var confirmed = false
        var matched = 0
        var received = 0
        val images = mutableListOf<ChatThumbnail>()
        val complete get() = matched == text.length && received == count

        fun accept(messageId: String?, part: String, image: ChatThumbnail?): Boolean {
            if ((matched > 0 || received > 0) && messageId != id) return false
            if (image != null) {
                if (received >= count) return false
                val sent = expected.getOrNull(received)
                val png = sent?.png
                if (png != null && image.png != null && !png.contentEquals(image.png)) return false
                received++
                // До совпадения текста это может быть другая реплика. Не вытесняем черновик.
                if (this === echo && sent != null && (matched == 0 || matched < text.length)) {
                    val source = image.original
                    val original = sent.original
                    images += when {
                        source == null -> image
                        source.data == original?.data -> ChatThumbnail(image.png, original)
                        source.data.length > available -> ChatThumbnail(image.png)
                        else -> image.also { available -= source.data.length }
                    }
                }
            } else {
                if (!text.startsWith(part, matched)) return false
                matched += part.length
            }
            id = messageId
            return true
        }
    }

    private fun endEcho(textMismatch: Boolean = false) {
        val pending = echo ?: return
        echo = null
        if (!pending.confirmed && (pending.matched in 1 until pending.text.length ||
            (textMismatch && pending.matched == 0 && pending.images.isNotEmpty()))) {
            // При расхождении возвращаем совпавший префикс другой реплики.
            appendMessage(true, pending.id, pending.text.take(pending.matched))
            for (image in pending.images) appendMessage(true, pending.id, "", image)
        } else {
            pending.images.clear()
            pending.id?.let {
                messages[true to it] = pending.index
                if (pending.received < pending.count) delayedImages = pending
            }
        }
    }

    private fun appendMessage(user: Boolean, id: String?, text: String, image: ChatThumbnail? = null) {
        // Без messageId склеиваем только соседние фрагменты той же роли.
        val index = if (id != null) messages[user to id] else history.lastIndex.takeIf { anonymousRole == user }
        anonymousRole = if (id == null) user else null
        if (index == null) {
            if (id != null) messages[user to id] = history.size
            history.add(ChatItem.Message(user, text))
        } else if (text.isNotEmpty()) {
            suffixes.getOrPut(index) { StringBuilder() }.append(text)
        }
        if (image != null) addImage(index ?: history.lastIndex, image)
    }

    private fun ChatThumbnail.bounded() =
        if ((png?.size ?: 0) <= ChatThumbnail.MAX_PNG_BYTES) this else placeholder

    // При совпадении картинки и расхождении текста две реплики разделяют один оригинал.
    private fun remainingOriginalBytes() =
        MAX_ORIGINAL_BYTES - originals.mapNotNull { it.original }.distinct().sumOf { it.data.length }

    private fun keepOriginal(image: ChatThumbnail) {
        if (!image.hasOriginal || !originals.add(image)) return
        var available = remainingOriginalBytes()
        while (available < 0) {
            val oldest = originals.first()
            originals.remove(oldest)
            val released = oldest.original
            oldest.dropOriginal()
            if (released != null && originals.none { it.original === released }) available += released.data.length
        }
    }

    // В старых репликах оставляем заглушки, не меняя уже выданные снимки.
    private fun addImage(index: Int, image: ChatThumbnail) {
        val message = history[index] as ChatItem.Message
        if (message.images.size >= MAX_IMAGES) return
        val preview = image.bounded()
        keepOriginal(preview)
        history[index] = message.copy(images = message.images + preview)
        thumbnailBytes += preview.png?.size ?: 0
        pictured.remove(index)
        pictured.add(index)
        while (pictured.size > MAX_PICTURED_ROWS || thumbnailBytes > MAX_TOTAL_BYTES) {
            val oldest = pictured.first()
            pictured.remove(oldest)
            val old = history[oldest] as ChatItem.Message
            for (item in old.images) if (originals.remove(item)) item.dropOriginal()
            thumbnailBytes -= old.images.sumOf { it.png?.size ?: 0 }
            history[oldest] = old.copy(images = listOf(placeholder))
        }
    }

    fun configure(result: JsonObject) {
        // Ответы и уведомления содержат полный список. У новой модели могут исчезнуть настройки усилия и скорости.
        val options = result.arr("configOptions") ?: return
        var model: ChatSelector? = null
        var effort: ChatSelector? = null
        var speed: ChatSelector? = null
        for (element in options) {
            if (!element.isJsonObject) continue
            val option = element.asJsonObject
            if (option.string("type") != "select") continue
            val id = option.nonBlank("id") ?: continue
            if (id == "mode") continue
            if (id == agent.speedId) {
                val selector = option.selector(id) ?: continue
                val values = selector.options.map { it.value }
                if (selector.current !in values || agent.fastValue !in values || "off" !in values) continue
                // Для обеих панелей используем off/fast. В Claude на проводе это off/on.
                fun normalized(value: String) = if (value == agent.fastValue) "fast" else value
                speed = selector.copy(current = normalized(selector.current),
                    options = selector.options.map { it.copy(value = normalized(it.value)) })
                continue
            }
            when (option.nonBlank("category") ?: id) {
                "model" -> model = option.selector(id) ?: model
                "thought_level", "reasoning_effort", "effort" -> effort = option.selector(id) ?: effort
            }
        }
        currentConfig = ChatConfig(model, effort, speed)
    }

    private fun JsonObject.selector(id: String): ChatSelector? {
        val current = nonBlank("currentValue") ?: return null
        val choices = objects("options").flatMap { option ->
            if (option.has("options")) option.objects("options") else listOf(option)
        }.mapNotNull { option ->
            val value = option.nonBlank("value") ?: return@mapNotNull null
            ChatOption(value, option.nonBlank("name") ?: value)
        }.distinctBy { it.value }
        return if (choices.isEmpty()) null else ChatSelector(id, current, choices)
    }

    /** При отмене хода адаптер может не прислать отдельный результат каждой команды. */
    fun cancelPendingTools() {
        for (index in turnStart until history.size) {
            val tool = history[index] as? ChatItem.Tool ?: continue
            if (tool.status == "pending" || tool.status == "in_progress") {
                history[index] = tool.copy(status = "cancelled")
            }
        }
    }

    private fun tool(update: JsonObject) {
        val id = update.nonBlank("toolCallId") ?: return
        endEcho()
        anonymousRole = null
        val index = tools[id]
        val previous = index?.let { history[it] as ChatItem.Tool }
        val content = update.toolContent()
        // Даже после замены content старый скрытый блок может вернуться в rawOutput без аннотаций.
        if (content?.restricted == true) restrictedOutputs.add(id)
        val status = when (val value = update.string("status")) {
            "pending", "in_progress", "completed", "failed" -> value
            "cancelled", "canceled" -> "cancelled"
            else -> previous?.status ?: "pending"
        }
        // content заменяется целиком. В частности, завершение правки часто передаёт только статус.
        val item = ChatItem.Tool(
            id = id,
            title = update.toolTitle(previous) ?: id,
            status = status,
            text = content?.text ?: (if (id in restrictedOutputs) null else update.raw("rawOutput"))
                ?: update.raw("rawInput")
                ?: if (content == null) previous?.text.orEmpty() else "",
            diffs = content?.diffs ?: previous?.diffs.orEmpty(),
        )
        if (index == null) {
            tools[id] = history.size
            history.add(item)
        } else if (item != previous) {
            history[index] = item
        }
    }

    fun permission(params: JsonObject, id: String): ChatPermission {
        val call = params.obj("toolCall")?.takeIf { it.visibleToUser() } ?: JsonObject()
        val previous = call.nonBlank("toolCallId")?.let { tools[it] }?.let { history[it] as ChatItem.Tool }
        val prompt = params.obj("_meta")?.obj("permission_prompt")?.takeIf { it.visibleToUser() }
        val action = call.toolTitle(previous)
        val title = prompt?.nonBlank("title") ?: action ?: I18n.msg(if (agent == ChatAgent.CLAUDE) "notify.live.permission" else "notify.codex.permission")
        val content = call.toolContent()
        // Для уже объявленного инструмента запрос может содержать лишь его id и пути.
        val details = buildList {
            prompt?.nonBlank("description")?.let { add(it) }
            if (action != null && action != title) add(action)
            val input = call.raw("rawInput")
            input?.let { add(it) }
            content?.text?.let { add(it) }
            if (input == null && content == null) previous?.text?.takeIf(String::isNotBlank)?.let { add(it) }
            call.objects("locations").filter { it.visibleToUser() }.mapNotNullTo(this) { it.nonBlank("path") }
            val edits = content?.diffs ?: previous?.diffs.orEmpty()
            edits.mapTo(this) { it.path }
            // Claude может передать содержимое записи только в diff, без текста в rawInput.
            if (agent == ChatAgent.CLAUDE && edits.isNotEmpty()) add(writePreview(edits))
        }
        val options = params.objects("options").mapNotNull {
            val optionId = it.nonBlank("optionId") ?: return@mapNotNull null
            val name = it.nonBlank("name") ?: return@mapNotNull null
            ChatOption(optionId, name)
        }.distinctBy { it.value }
        return ChatPermission(id, title, details.distinct().joinToString("\n"), options)
    }

    private fun writePreview(edits: List<ChatDiff>): String = buildString {
        for (edit in edits) {
            if (length >= 24_000) {
                appendLine(I18n.msg("chat.history.clipped"))
                break
            }
            appendLine(edit.path.take(2048))
            val partial = edit.before.length > 10_000 || edit.after.length > 10_000
            var start = 0
            if (partial) {
                // На длинном общем префиксе показываем область первого изменения.
                val bound = minOf(edit.before.length, edit.after.length)
                while (start < bound && edit.before[start] == edit.after[start]) start++
                start = (start - 512).coerceAtLeast(0)
                appendLine(I18n.msg("chat.history.partialDiff"))
            }
            fun window(text: String) = text.substring(start, minOf(text.length, start + 10_000))
            val lines = LineDiff.diff(window(edit.before), window(edit.after), maxCells = 250_000)
            for (line in LineDiff.collapse(lines)) {
                if (length + line.text.length > 47_000) {
                    appendLine(I18n.msg("chat.history.clipped"))
                    return@buildString
                }
                val prefix = when (line.op) {
                    LineDiff.Op.ADD -> "+ "
                    LineDiff.Op.DEL -> "- "
                    LineDiff.Op.KEEP -> "  "
                    LineDiff.Op.SKIP -> "… "
                }
                append(prefix).appendLine(line.text)
            }
        }
    }

    private fun JsonObject.toolTitle(previous: ChatItem.Tool?) =
        nonBlank("title") ?: previous?.title ?: nonBlank("name") ?: nonBlank("kind")

    private data class ToolContent(val text: String?, val diffs: List<ChatDiff>, val restricted: Boolean)

    private fun JsonObject.toolContent(): ToolContent? {
        val parts = arr("content") ?: return null
        val texts = ArrayList<String>()
        val diffs = ArrayList<ChatDiff>()
        var restricted = false
        for (element in parts) {
            if (!element.isJsonObject) continue
            val part = element.forUser { restricted = true }?.asJsonObject ?: continue
            when (part.string("type")) {
                "content" -> part.obj("content")?.visibleText()?.let { texts.add(it) }
                "diff" -> {
                    val path = part.nonBlank("path") ?: continue
                    val after = part.string("newText") ?: continue
                    val before = part.string("oldText")
                    if (before == null && part.get("oldText")?.isJsonNull == false) continue
                    diffs.add(ChatDiff(path, before.orEmpty(), after))
                }
            }
        }
        if (!restricted && parts.size() > 0 && texts.isEmpty() && diffs.isEmpty()) return null
        return ToolContent(texts.joinToString("\n").takeIf(String::isNotEmpty), diffs, restricted)
    }

    private fun JsonObject.raw(key: String): String? {
        val value = get(key)?.takeUnless { it.isJsonNull }?.forUser() ?: return null
        val text = when {
            value.isJsonPrimitive -> value.asString
            // Команда и рабочий каталог должны читаться без экранирования JSON.
            key == "rawInput" && value.isJsonObject -> value.asJsonObject.entrySet().joinToString("\n") { (name, field) ->
                val data = if (field.isJsonPrimitive) field.asString else prettyGson.toJson(field)
                "$name = $data"
            }
            else -> prettyGson.toJson(value)
        }
        return text.takeIf(String::isNotBlank)
    }
}

private fun JsonObject.string(key: String) =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private fun JsonObject.nonBlank(key: String) = string(key)?.takeIf(String::isNotBlank)

private fun JsonObject.objects(key: String) =
    arr(key)?.mapNotNull { if (it.isJsonObject) it.asJsonObject else null }.orEmpty()

private fun JsonObject.visibleText() = if (string("type") == "text" && visibleToUser()) string("text") else null

private fun JsonObject.visibleToUser(): Boolean {
    val audience = obj("annotations")?.get("audience")?.takeUnless { it.isJsonNull } ?: return true
    return audience.isJsonArray && audience.asJsonArray.any { it.isJsonPrimitive && it.asString == "user" }
}

/** Убираем закрытые ветви до вывода произвольного JSON, не меняя исходное событие. */
private fun JsonElement.forUser(onHidden: () -> Unit = {}): JsonElement? {
    if (isJsonArray) {
        val result = JsonArray()
        for (item in asJsonArray) item.forUser(onHidden)?.let { result.add(it) }
        return result.takeIf { it.size() > 0 || asJsonArray.size() == 0 }
    }
    if (!isJsonObject) return this
    val obj = asJsonObject
    if (!obj.visibleToUser() || (obj.string("type") == "image" && obj.has("data"))) {
        onHidden()
        return null
    }
    val result = JsonObject()
    for ((key, field) in obj.entrySet()) {
        val visible = field.forUser(onHidden)
        if (visible != null) result.add(key, visible)
        else if (key == "content" && obj.string("type") == "content") return null
    }
    return result.takeIf { it.size() > 0 || obj.size() == 0 }
}
