package dev.xstreamka.ccsessions.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal data class ChatLaunch(val process: Process, val cwd: String)

/**
 * Один адаптер на вкладку. Работа с процессом асинхронна. Снимки, ответы JSON-RPC и действия
 * пользователя сериализуем под одним монитором. [changed] только ставит перерисовку в очередь.
 */
internal class CodexChatSession(
    private val pool: ScheduledExecutorService,
    private val launch: () -> ChatLaunch,
    private val original: String?,
    private val fork: Boolean,
    private val choices: ChatChoiceStore? = null,
    private val agent: ChatAgent = ChatAgent.CODEX,
    private val changed: () -> Unit,
) : AutoCloseable {
    init { require(original == null || CodexIds.validUuid(original)) }

    @Volatile var sessionId: String? = original.takeUnless { fork }
        private set
    @Volatile var cwd: String? = null
        private set
    private var conversation = AcpConversation(agent)
    private var phase = ChatPhase.CONNECTING
    private var client: AcpClient? = null
    private var usage: CodexUsageMonitor? = null
    private var error: String? = null
    private var sessionInUse = false
    private var supportsImages = false
    private var imagePromptRejected = false
    private var showCommands = false
    private var generation = 0L
    private var turn = 0L
    private var serial = 0L
    private var disposed = false

    private class Decision(val view: ChatPermission, val reply: (String?) -> Unit)
    private val decisions = ArrayDeque<Decision>()
    private class Question(val view: ChatQuestion, val reply: (FormReply) -> Unit)
    private val questions = linkedMapOf<String, Question>()

    // Если агент остановился ради ответа, этот вопрос важнее предыдущих фоновых.
    private val question get() = questions.values.firstOrNull { !it.view.async } ?: questions.values.firstOrNull()
    private val awaitingInput get() = decisions.isNotEmpty() || question?.view?.async == false

    @Synchronized fun state() = ChatState(
        conversation.items(), phase, conversation.config, decisions.firstOrNull()?.view, error,
        usage?.state, sessionInUse, imagePromptRejected, showCommands,
        queue.map { it.view }, steeringSupported, sending?.id, paused && queue.isNotEmpty(), turn, question?.view,
        questions.values.mapTo(mutableSetOf()) { it.view.id },
    )

    // Только представление истории. Команды продолжают выполняться, запросов к ACP нет.
    @Synchronized fun setCommandsVisible(visible: Boolean) {
        val id = sessionId ?: return
        if (disposed || visible == showCommands) return
        showCommands = visible
        choices?.update(agent.preferenceKey(id)) { it.copy(showCommands = visible) }
        changed()
    }

    @Synchronized fun refreshUsage() { usage?.refresh() }
    @Synchronized fun title(): String? = conversation.title
    @Synchronized fun heldByAnotherClient() = sessionInUse
    @Synchronized fun busy() = phase == ChatPhase.RUNNING || phase == ChatPhase.STOPPING || awaitingInput

    @Synchronized fun start() {
        if (disposed || generation != 0L && phase != ChatPhase.FAILED) return
        val attempt = ++generation
        phase = ChatPhase.CONNECTING
        sessionInUse = false
        error = null
        imagePromptRejected = false
        changed()
        pool.execute {
            try {
                val closedMessage = agent.message("chat.acp.closed")
                val (process, cwd) = launch()
                synchronized(this) {
                    val connection = AcpClient(
                        process,
                        closedMessage = closedMessage,
                        onUpdate = { id, update ->
                            if (id == sessionId) {
                                val thumbnail = AcpConversation.preview(update)
                                current(attempt) {
                                    conversation.update(update, thumbnail)
                                    changed()
                                }
                            }
                        },
                        onPermission = { request, reply -> permission(attempt, request, reply) },
                        onQuestion = { key, request, reply -> ask(attempt, key, request, reply) },
                        onWithdraw = { key ->
                            current(attempt) {
                                questions.remove(key)?.let {
                                    it.reply(FormReply.Cancel)
                                    changed()
                                }
                            }
                        },
                        onExit = { reason -> current(attempt) { fail(reason) } },
                        agent = agent,
                        onUsage = { method, params -> current(attempt) { usage?.update(method, params) } },
                    )
                    if (disposed || generation != attempt) {
                        connection.close()
                        return@execute
                    }
                    this.cwd = cwd
                    conversation = AcpConversation(agent)
                    client = connection
                    connect(connection, cwd, attempt)
                }
            } catch (e: Exception) {
                current(attempt) { fail(reason(e)) }
            }
        }
    }

    private fun connect(acp: AcpClient, cwd: String, attempt: Long) {
        val init = JsonObject().apply {
            addProperty("protocolVersion", 1)
            add("clientCapabilities", JsonObject().apply {
                add("session", JsonObject().apply { add("notices", JsonObject()) })
                add("elicitation", JsonObject().apply { add("form", JsonObject()) })
                if (agent == ChatAgent.CLAUDE) {
                    // Поддерживаем проверку занятости файла перед загрузкой и перед ходом.
                    val guard = JsonObject().apply {
                        addProperty("version", 1)
                        add("capabilities", JsonArray().apply { add("sessionWriterGuard") })
                    }
                    add("_meta", JsonObject().apply { add("jetbrains", JsonObject().apply { add("air", guard) }) })
                }
            })
            add("clientInfo", JsonObject().apply {
                addProperty("name", "cc-sessions")
                addProperty("title", "CC Sessions")
                addProperty("version", "1")
            })
        }
        fun params(id: String?) = JsonObject().apply {
            addProperty("cwd", cwd)
            add("mcpServers", JsonArray())
            if (id != null) addProperty("sessionId", id)
        }
        fun ready(result: JsonObject) {
            conversation.configure(result)
            phase = ChatPhase.READY
            changed()
            usage?.refresh()
        }
        fun load(id: String) {
            val request = params(id)
            choices?.read(agent.preferenceKey(id))?.let { saved ->
                showCommands = saved.showCommands
                // ACP применяет параметры по порядку. Модель определяет доступные усилия и скорость.
                val options = JsonArray()
                fun option(key: String, value: String?) {
                    if (value == null) return
                    options.add(JsonObject().apply {
                        addProperty("configId", key)
                        addProperty("value", value)
                    })
                }
                option("model", saved.model)
                option(agent.effortId, saved.effort)
                option(agent.speedId, if (saved.speed == "fast") agent.fastValue else saved.speed)
                if (options.size() > 0) request.add("configOptions", options)
            }
            setup(acp.request("session/load", request), attempt, ::ready)
        }
        setup(acp.request("initialize", init), attempt) { hello ->
            check(hello.long("protocolVersion") == 1L) { I18n.msg("chat.protocol") }
            steeringSupported = hello.obj("_meta")?.obj("steering")?.bool("supported") == true
            val caps = hello.obj("agentCapabilities")
            supportsImages = caps?.obj("promptCapabilities")?.bool("image") == true
            if (caps?.obj("auth") != null || caps?.obj("quota") != null || caps?.obj("_meta")?.has("authStatus") == true) {
                usage = CodexUsageMonitor(acp, caps, pool, changed, agent)
            }
            val id = sessionId
            when {
                (id != null || fork) && caps?.bool("loadSession") != true -> error(agent.message("chat.noLoad"))
                id != null -> load(id)
                else -> {
                    val method = if (fork) "session/fork" else "session/new"
                    setup(acp.request(method, params(original)), attempt) { created ->
                        val assigned = created.str("sessionId")
                        check(assigned != null && CodexIds.validUuid(assigned) && assigned != original) {
                            agent.message("chat.invalidId")
                        }
                        sessionId = assigned
                        // Историю ответвления получаем через load.
                        if (fork) load(assigned) else ready(created)
                    }
                }
            }
        }
    }

    private fun setup(request: CompletableFuture<JsonObject>, attempt: Long, ok: (JsonObject) -> Unit) {
        request.whenComplete { result, ex ->
            current(attempt) {
                if (ex != null) {
                    val cause = if (ex is CompletionException) ex.cause else ex
                    sessionInUse = cause is AcpSessionInUseException && (sessionId != null || original != null)
                    fail(reason(ex))
                } else try { ok(result) } catch (e: Exception) { fail(reason(e)) }
            }
        }
    }

    private class Prompt(val id: Long, val text: String, val images: List<ChatImage>) {
        val size = text.length * 2L + images.sumOf { it.data.length.toLong() }
        var view = QueuedPrompt(id, SessionSummary.oneLine(text.take(512), 180), images.size)
        fun uncertain() { view = view.copy(uncertain = true) }
        val previews get() = images.map { it.thumbnail }
    }

    private val queue = mutableListOf<Prompt>()
    private var paused = false
    private var steeringSupported = false
    private var steering: Prompt? = null
    private var priority: Prompt? = null
    // Ответ на session/prompt может обогнать подтверждение _session/steering.
    private var deferredFinish: (() -> Unit)? = null
    private val sending get() = steering ?: priority

    private fun valid(text: String, images: List<ChatImage>): Boolean {
        if (text.isBlank() && images.isEmpty()) return false
        if (images.isEmpty()) return true
        error = when {
            !supportsImages -> agent.message("chat.image.unsupported")
            images.sumOf { it.data.length.toLong() } > ChatImage.MAX_BASE64 -> I18n.msg("chat.image.tooLarge")
            else -> return true
        }
        changed()
        return false
    }

    @Synchronized fun send(text: String, images: List<ChatImage> = emptyList()): Boolean {
        if (!canSubmit() || !valid(text, images)) return false
        startTurn(Prompt(++serial, text, images.toList()), queued = false)
        return true
    }

    @Synchronized fun enqueue(
        text: String, images: List<ChatImage> = emptyList(), urgent: Boolean = false, expectedTurn: Long? = null,
    ): Boolean {
        if (disposed || client?.closed != false || (phase != ChatPhase.RUNNING && phase != ChatPhase.READY)) return false
        if (urgent && (!matchesTurn(expectedTurn) || sending != null || awaitingInput)) return false
        if (!valid(text, images)) return false
        val prompt = Prompt(++serial, text, images.toList())
        if (queue.size >= 32 || prompt.size + queue.sumOf { it.size } > 48L * 1024 * 1024) {
            error = I18n.msg("chat.queue.full")
            changed()
            return false
        }
        queue.add(prompt)
        when {
            urgent -> promote(prompt)
            // Пока EDT показывал кнопку очереди, предыдущий ход уже мог закончиться.
            phase == ChatPhase.READY && !paused && error == null -> dispatch(prompt)
            else -> {
                if (phase == ChatPhase.READY) paused = true
                changed()
            }
        }
        return true
    }

    @Synchronized fun removeQueued(id: Long) {
        if (disposed || sending?.id == id || !queue.removeIf { it.id == id }) return
        if (queue.isEmpty()) paused = false
        changed()
    }

    // Клик на старом снимке панели не должен останавливать уже следующий ход.
    private fun matchesTurn(expected: Long?) = expected == null || turn == expected

    @Synchronized fun sendQueued(id: Long, expectedTurn: Long? = null) {
        if (!matchesTurn(expectedTurn) || disposed || client?.closed != false || sending != null || awaitingInput) return
        val prompt = queue.find { it.id == id } ?: return
        if (phase != ChatPhase.RUNNING && !canSubmit()) return
        if (!valid(prompt.text, prompt.images)) return
        // Только явный выбор из списка возобновляет отложенные сообщения.
        paused = false
        promote(prompt)
    }

    private fun promote(prompt: Prompt) {
        error = null
        when {
            phase == ChatPhase.READY -> dispatch(prompt)
            steeringSupported -> steer(prompt)
            else -> {
                // На старом адаптере пользователь явно выбрал остановку и отправку.
                priority = prompt
                cancelTurn()
            }
        }
    }

    private fun dispatch(prompt: Prompt) {
        if (client?.closed != false || !valid(prompt.text, prompt.images)) {
            paused = true
            return
        }
        queue.remove(prompt)
        startTurn(prompt, queued = true)
    }

    private fun params(prompt: Prompt) = sessionParams().apply {
        add("prompt", JsonArray().apply {
            if (prompt.text.isNotBlank()) {
                add(JsonObject().apply { addProperty("type", "text"); addProperty("text", prompt.text) })
            }
            for (image in prompt.images) add(JsonObject().apply {
                addProperty("type", "image")
                addProperty("mimeType", "image/png")
                addProperty("data", image.data)
            })
        })
    }

    private fun steer(prompt: Prompt) {
        val attempt = generation
        val request = params(prompt).apply {
            // Если ход успел закончиться, следующий session/prompt отправляет только наш контроллер.
            add("_meta", JsonObject().apply {
                add("steering", JsonObject().apply { addProperty("idleBehavior", "promptRequired") })
            })
        }
        val before = conversation.size
        steering = prompt
        changed()
        checkNotNull(client).request("_session/steering", request).whenComplete { result, ex ->
            current(attempt) {
                steering = null
                when (result?.str("outcome")) {
                    "injected" -> {
                        queue.remove(prompt)
                        conversation.confirmSteering(before, prompt.text.ifBlank { "" }, prompt.previews)
                    }
                    "promptRequired" -> if (phase == ChatPhase.RUNNING) priority = prompt
                    else -> {
                        paused = true
                        if (ex == null || ex is java.util.concurrent.TimeoutException || client?.closed != false) {
                            prompt.uncertain()
                        }
                        error = I18n.msg(if (prompt.view.uncertain) "chat.queue.uncertain" else "chat.queue.refused")
                    }
                }
                val finish = deferredFinish
                deferredFinish = null
                if (finish != null) finish() else changed()
            }
        }
    }

    private fun startTurn(prompt: Prompt, queued: Boolean) {
        val acp = checkNotNull(client)
        val attempt = generation
        turn++
        phase = ChatPhase.RUNNING
        error = null
        imagePromptRejected = false
        conversation.userPrompt(prompt.text.ifBlank { "" }, prompt.previews)
        changed()
        acp.request("session/prompt", params(prompt), 0).whenComplete { result, ex ->
            current(attempt) {
                val finish = { finishTurn(prompt, queued, result?.str("stopReason"), ex) }
                if (steering != null && !acp.closed) deferredFinish = finish else finish()
            }
        }
    }

    private fun finishTurn(prompt: Prompt, queued: Boolean, stopReason: String?, ex: Throwable?) {
        val stopping = phase == ChatPhase.STOPPING
        val cancelled = stopping || stopReason == "cancelled"
        if (cancelled) conversation.cancelPendingTools()
        if (queued && ex != null && client?.closed == true) {
            // До разрыва агент мог принять запрос. Повторять его можно лишь по явному выбору.
            prompt.uncertain()
            queue.add(0, prompt)
        } else if (!stopping && client?.closed == false && ex != null && prompt.images.isNotEmpty() &&
            conversation.rejectImages(prompt.images.first().thumbnail)) {
            // Черновик в редакторе принадлежит только прямой отправке.
            if (queued) queue.add(0, prompt) else imagePromptRejected = true
        }
        if (ex is AcpSessionInUseException || ex?.cause is AcpSessionInUseException) {
            sessionInUse = true
            conversation.cancelPendingTools()
            fail(reason(ex))
            return
        }
        cancelDecisions()
        // Вопросы Codex с delivery=async принимают ответ и после завершения хода.
        cancelQuestions(keepAsync = !cancelled && ex == null && stopReason == "end_turn")
        phase = ChatPhase.READY
        val next = priority
        priority = null
        val ended = ex == null && (stopReason == "end_turn" || stopping && stopReason == "cancelled")
        error = when {
            ex != null && (!stopping || next != null) -> reason(ex)
            stopReason in listOf("max_tokens", "max_turn_requests", "refusal") -> agent.message("chat.stopped", stopReason!!)
            else -> error.takeIf { paused }
        }
        val completed = ended && client?.closed == false && (!stopping || next != null)
        val candidate = next ?: queue.firstOrNull()
        when {
            candidate == null -> paused = false
            !completed || next == null && candidate.view.uncertain -> paused = true
            next != null || !paused -> return dispatch(candidate)
        }
        changed()
    }

    @Synchronized fun configure(id: String, value: String) {
        val acp = client ?: return
        if (!canSubmit()) return
        val config = conversation.config
        val selector = listOfNotNull(config.model, config.effort, config.speed).find { it.id == id } ?: return
        if (selector == config.speed && value != "fast" && value != "off") return
        if (value == selector.current || selector.options.none { it.value == value }) return
        val attempt = generation
        phase = ChatPhase.CONFIGURING
        error = null
        changed()
        val params = sessionParams().apply {
            addProperty("configId", id)
            addProperty("value", if (selector === config.speed && value == "fast") agent.fastValue else value)
        }
        acp.request("session/set_config_option", params).whenComplete { result, ex ->
            current(attempt) {
                if (ex == null) {
                    conversation.configure(result)
                    // Не запоминаем значения из профиля и неподтверждённый выбор из интерфейса.
                    val confirmed = conversation.config
                    val key = agent.preferenceKey(checkNotNull(sessionId))
                    when {
                        selector === config.model && confirmed.model?.current == value ->
                            choices?.update(key) { it.copy(model = value) }
                        selector === config.effort && confirmed.effort?.current == value ->
                            choices?.update(key) { it.copy(effort = value) }
                        selector === config.speed && confirmed.speed?.current == value ->
                            choices?.update(key) { it.copy(speed = value) }
                    }
                } else error = reason(ex)
                phase = ChatPhase.READY
                changed()
            }
        }
    }

    @Synchronized private fun ask(
        attempt: Long, key: String, request: JsonObject, reply: (FormReply) -> Unit,
    ) {
        val sid = request.get("sessionId")
        if (disposed || generation != attempt || sessionId == null ||
            sid == null || !sid.isJsonPrimitive || !sid.asJsonPrimitive.isString || sid.asString != sessionId ||
            phase == ChatPhase.CONNECTING || phase == ChatPhase.STOPPING || phase == ChatPhase.FAILED) {
            return reply(FormReply.Cancel)
        }
        if (key in questions) return // Повторный кадр не должен отвечать за пользователя.
        val form = if (questions.size < 16) ChatQuestion.parse(++serial, request) else null
        if (form == null) {
            reply(FormReply.Cancel)
            error = I18n.msg("chat.question.unsupported")
            changed()
            return
        }
        if (!form.async && phase != ChatPhase.RUNNING) return reply(FormReply.Cancel)
        questions[key] = Question(form, reply)
        changed()
    }

    @Synchronized fun answerQuestion(id: Long, answers: Map<String, List<String>>?): Boolean {
        val pending = question ?: return false
        if (disposed || client?.closed != false || decisions.isNotEmpty() || pending.view.id != id) return false
        val content = if (answers == null) null else pending.view.content(answers) ?: return false
        questions.values.remove(pending)
        pending.reply(if (content == null) FormReply.Decline else FormReply.Accept(content))
        if (content != null && pending.view.async && agent == ChatAgent.CODEX) {
            // ACP v1 не возвращает эхо ответа на фоновый вопрос. Второй промпт не отправляем.
            val text = pending.view.fields.flatMap { field ->
                answers?.get(field.key).orEmpty().filterNot { it == "None of the above" && field.options.isNotEmpty() }
                    .map { value -> field.options.find { it.value == value }?.label ?: value }
            }.joinToString("\n")
            if (text.isNotBlank()) conversation.questionReply(text)
        }
        changed()
        return true
    }

    private fun cancelQuestions(keepAsync: Boolean = false) {
        questions.values.removeIf {
            if (keepAsync && it.view.async) false
            else { it.reply(FormReply.Cancel); true }
        }
    }

    @Synchronized private fun permission(attempt: Long, params: JsonObject, reply: (String?) -> Unit) {
        if (disposed || generation != attempt || phase != ChatPhase.RUNNING || params.str("sessionId") != sessionId) {
            reply(null)
            return
        }
        val view = conversation.permission(params, (++serial).toString())
        if (view.options.isEmpty()) return reply(null)
        decisions.addLast(Decision(view, reply))
        changed()
    }

    @Synchronized fun answer(id: String, option: String?) {
        val d = decisions.firstOrNull() ?: return
        if (d.view.id != id || phase != ChatPhase.RUNNING) return
        decisions.removeFirst()
        d.reply(option?.takeIf { value -> d.view.options.any { it.value == value } })
        changed()
    }

    @Synchronized fun stop(expectedTurn: Long? = null) {
        if (phase != ChatPhase.RUNNING || !matchesTurn(expectedTurn)) return
        priority = null
        paused = queue.isNotEmpty()
        cancelTurn()
    }

    private fun cancelTurn() {
        val acp = client ?: return
        if (phase != ChatPhase.RUNNING) return
        val attempt = generation
        val cancelled = turn
        phase = ChatPhase.STOPPING
        cancelDecisions()
        cancelQuestions()
        changed()
        // Завершённый ход ждёт только ответа на уточнение, у которого свой таймаут.
        if (deferredFinish != null) return
        acp.notify("session/cancel", sessionParams())
        pool.schedule({
            current(attempt) {
                if (phase == ChatPhase.STOPPING && turn == cancelled && deferredFinish == null) fail(agent.message("chat.cancelTimeout"))
            }
        }, 12, TimeUnit.SECONDS)
    }

    private fun sessionParams() = JsonObject().apply { addProperty("sessionId", checkNotNull(sessionId)) }
    private fun canSubmit() = phase == ChatPhase.READY && decisions.isEmpty() && !disposed && client?.closed == false
    private fun cancelDecisions() {
        while (decisions.isNotEmpty()) decisions.removeFirst().reply(null)
    }

    private fun current(attempt: Long, action: () -> Unit) = synchronized(this) {
        if (!disposed && attempt == generation) action()
    }

    private fun reason(ex: Throwable): String {
        val cause = if (ex is CompletionException) ex.cause ?: ex else ex
        return cause.message?.takeIf(String::isNotBlank)?.take(900) ?: cause.javaClass.simpleName
    }

    private fun fail(reason: String) {
        if (phase == ChatPhase.STOPPING) conversation.cancelPendingTools()
        phase = ChatPhase.FAILED
        error = reason
        disconnect()
        changed()
    }

    private fun disconnect() {
        generation++
        steering?.uncertain()
        steering = null
        priority = null
        deferredFinish = null
        paused = queue.isNotEmpty()
        usage?.close()
        usage = null
        cancelDecisions()
        questions.clear()
        client?.close()
        client = null
    }

    @Synchronized override fun close() {
        if (disposed) return
        disposed = true
        queue.clear()
        if (phase == ChatPhase.RUNNING) client?.notify("session/cancel", sessionParams())
        disconnect()
    }
}
