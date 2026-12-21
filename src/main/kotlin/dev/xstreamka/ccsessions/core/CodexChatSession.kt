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

    @Synchronized fun state() = ChatState(
        conversation.items(), phase, conversation.config, decisions.firstOrNull()?.view, error,
        usage?.state, sessionInUse, imagePromptRejected, showCommands,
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
    @Synchronized fun busy() = phase == ChatPhase.RUNNING || phase == ChatPhase.STOPPING || decisions.isNotEmpty()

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
                val (process, cwd) = launch()
                synchronized(this) {
                    val connection = AcpClient(
                        process,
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

    @Synchronized fun send(text: String, images: List<ChatImage> = emptyList()): Boolean {
        val acp = client ?: return false
        if (!canSubmit() || text.isBlank() && images.isEmpty()) return false
        if (images.isNotEmpty()) {
            val rejection = when {
                !supportsImages -> agent.message("chat.image.unsupported")
                images.sumOf { it.data.length.toLong() } > ChatImage.MAX_BASE64 -> I18n.msg("chat.image.tooLarge")
                else -> null
            }
            if (rejection != null) {
                error = rejection
                changed()
                return false
            }
        }
        val attempt = generation
        turn++
        val params = sessionParams().apply {
            add("prompt", JsonArray().apply {
                if (text.isNotBlank()) {
                    add(JsonObject().apply { addProperty("type", "text"); addProperty("text", text) })
                }
                for (image in images) add(JsonObject().apply {
                    addProperty("type", "image")
                    addProperty("mimeType", "image/png")
                    addProperty("data", image.data)
                })
            })
        }
        phase = ChatPhase.RUNNING
        error = null
        imagePromptRejected = false
        val previews = images.map { it.thumbnail }
        conversation.userPrompt(text.ifBlank { "" }, previews)
        changed()
        acp.request("session/prompt", params, 0).whenComplete { result, ex ->
            current(attempt) {
                val stopping = phase == ChatPhase.STOPPING
                val cancelled = stopping || result?.str("stopReason") == "cancelled"
                if (cancelled) conversation.cancelPendingTools()
                // При обрыве связи запрос уже мог дойти до адаптера.
                if (!stopping && !acp.closed && ex != null && previews.isNotEmpty()) {
                    imagePromptRejected = conversation.rejectImages(previews.first())
                }
                // При конфликте записи адаптер завершает свою сессию. Следующий ход требует переподключения.
                if (ex is AcpSessionInUseException || ex?.cause is AcpSessionInUseException) {
                    sessionInUse = true
                    conversation.cancelPendingTools()
                    fail(reason(ex))
                    return@current
                }
                cancelDecisions()
                phase = ChatPhase.READY
                error = when {
                    cancelled -> null
                    ex != null -> reason(ex)
                    result?.str("stopReason") in listOf("max_tokens", "max_turn_requests", "refusal") ->
                        agent.message("chat.stopped", result.str("stopReason"))
                    else -> null
                }
                changed()
            }
        }
        return true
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

    @Synchronized fun stop() {
        val acp = client ?: return
        if (phase != ChatPhase.RUNNING) return
        val attempt = generation
        val cancelled = turn
        phase = ChatPhase.STOPPING
        cancelDecisions()
        acp.notify("session/cancel", sessionParams())
        changed()
        pool.schedule({
            current(attempt) {
                if (phase == ChatPhase.STOPPING && turn == cancelled) fail(agent.message("chat.cancelTimeout"))
            }
        }, 12, TimeUnit.SECONDS)
    }

    private fun sessionParams() = JsonObject().apply { addProperty("sessionId", checkNotNull(sessionId)) }
    private fun canSubmit() = phase == ChatPhase.READY && decisions.isEmpty() && !disposed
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
        usage?.close()
        usage = null
        cancelDecisions()
        client?.close()
        client = null
    }

    @Synchronized override fun close() {
        if (disposed) return
        disposed = true
        if (phase == ChatPhase.RUNNING) client?.notify("session/cancel", sessionParams())
        disconnect()
    }
}
