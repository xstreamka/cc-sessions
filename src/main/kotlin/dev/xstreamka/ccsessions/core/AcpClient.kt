package dev.xstreamka.ccsessions.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal class AcpSessionInUseException(agent: ChatAgent = ChatAgent.CODEX) :
    IOException(agent.message("chat.acp.sessionInUse"))

internal sealed interface FormReply {
    data class Accept(val content: JsonObject) : FormReply
    data object Decline : FormReply
    data object Cancel : FormReply
}

/** Один процесс ACP. Обновления и ответы обрабатываются в порядке поступления из stdout. */
internal class AcpClient(
    private val process: Process,
    private val onUpdate: (String, JsonObject) -> Unit,
    private val onPermission: (JsonObject, (String?) -> Unit) -> Unit,
    private val onExit: (String) -> Unit,
    private val onUsage: (String, JsonObject) -> Unit = { _, _ -> },
    private val agent: ChatAgent = ChatAgent.CODEX,
    private val onQuestion: (String, JsonObject, (FormReply) -> Unit) -> Unit = { _, _, reply -> reply(FormReply.Cancel) },
    private val onWithdraw: (String) -> Unit = {},
    // Поток остановки может завершаться уже после выгрузки сервиса настроек IDE.
    private val closedMessage: String = agent.message("chat.acp.closed"),
) : AutoCloseable {
    private val lock = Any()
    @Volatile var closed = false
        private set
    private var nextId = 0L
    private val pending = mutableMapOf<Long, CompletableFuture<JsonObject>>()
    private val writer = Executors.newSingleThreadExecutor {
        Thread(it, "CC Sessions ACP stdin").apply { isDaemon = true }
    }
    private val timer = ScheduledThreadPoolExecutor(1) {
        Thread(it, "CC Sessions ACP timer").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    // Обход дерева и остановка потомков выполняются последовательно, отдельно от таймаутов RPC.
    private val monitor = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "CC Sessions ACP processes").apply { isDaemon = true }
    }
    private val children = linkedMapOf<ProcessHandle, Instant>()

    private val stderr = thread(start = false, isDaemon = true, name = "CC Sessions ACP stderr") {
        // Диагностика адаптера может содержать данные чата. Ничего не сохраняем.
        try {
            process.errorStream.transferTo(OutputStream.nullOutputStream())
        } catch (_: IOException) {
            if (!closed && process.isAlive) stop(agent.message("chat.acp.readFailed"))
        }
    }

    private val reader = thread(start = false, isDaemon = true, name = "CC Sessions ACP stdout") {
        try {
            readMessages()
        } catch (_: Exception) {
            if (!closed) stop(agent.message("chat.acp.readFailed"))
        }
    }

    init {
        monitor.scheduleWithFixedDelay(::rememberChildren, 0, 500, TimeUnit.MILLISECONDS)
        stderr.start()
        reader.start()
        // Сначала даём прочитать последние ответы. Потомок мог оставить канал открытым.
        process.onExit().thenRunAsync({
            if (!closed) stop(exitReason())
        }, CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS))
    }

    fun request(method: String, params: JsonObject, timeoutSeconds: Long = 60L): CompletableFuture<JsonObject> {
        val message = call(method, params)
        return synchronized(lock) {
            if (closed) return@synchronized null
            val future = CompletableFuture<JsonObject>()
            val id = ++nextId
            message.addProperty("id", id)
            pending[id] = future
            val timeout = if (timeoutSeconds > 0) timer.schedule({
                future.completeExceptionally(TimeoutException(agent.message("chat.acp.timeout")))
            }, timeoutSeconds, TimeUnit.SECONDS) else null
            future.whenComplete { _, _ ->
                timeout?.cancel(false)
                synchronized(lock) { pending.remove(id) }
            }
            enqueue(message, future)
            future
        } ?: CompletableFuture.failedFuture(IOException(closedMessage))
    }

    fun notify(method: String, params: JsonObject) = enqueue(call(method, params))

    private fun call(method: String, params: JsonObject) = envelope().apply {
        addProperty("method", method)
        add("params", params.deepCopy())
    }

    private fun envelope() = JsonObject().apply { addProperty("jsonrpc", "2.0") }

    /** Проверка состояния и постановка в общую очередь атомарны относительно close(). */
    private fun enqueue(message: JsonObject, future: CompletableFuture<JsonObject>? = null) {
        synchronized(lock) {
            if (!closed) writer.execute { writeMessage(message, future) }
        }
    }

    private fun writeMessage(message: JsonObject, future: CompletableFuture<JsonObject>?) {
        if (closed || future?.isDone == true) return
        try {
            val bytes = gson.toJson(message).toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_LINE_BYTES) {
                val reason = agent.message("chat.acp.tooLarge")
                if (future != null) future.completeExceptionally(IOException(reason)) else stop(reason)
                return
            }
            if (closed || future?.isDone == true) return
            process.outputStream.run {
                write(bytes)
                write('\n'.code)
                flush()
            }
        } catch (_: Exception) {
            if (!closed) stop(agent.message("chat.acp.writeFailed"))
        }
    }

    private fun readMessages() {
        // Ограничиваем байты до декодирования, даже если адаптер так и не прислал перевод строки.
        val input = process.inputStream
        val buffer = ByteArray(8192)
        var line = ByteArrayOutputStream()
        while (!closed) {
            val count = input.read(buffer)
            if (closed) return
            if (count < 0) {
                if (!closed && line.size() != 0) receive(line.toString(Charsets.UTF_8))
                return stop(exitReason())
            }
            var start = 0
            for (end in 0..count) {
                if (end != count && buffer[end] != '\n'.code.toByte()) continue
                val size = end - start
                if (line.size() + size > MAX_LINE_BYTES) return stop(agent.message("chat.acp.tooLarge"))
                line.write(buffer, start, size)
                if (end == count) break
                if (closed) return
                receive(line.toString(Charsets.UTF_8))
                // После большого ответа не держим весь буфер до конца сессии.
                if (line.size() > buffer.size) line = ByteArrayOutputStream() else line.reset()
                start = end + 1
            }
        }
    }

    private fun receive(line: String) {
        if (line.isBlank()) return
        val message = parseObject(line)
        if (message == null || message.string("jsonrpc") != "2.0") return stop(agent.message("chat.acp.invalid"))
        val id = message.get("id")
        val method = message.string("method")
        val params = message.obj("params")
        when {
            method == null -> response(id, message)
            id == null -> {
                if (params == null) return
                when (method) {
                    "$/cancel_request" -> params.get("requestId")?.let { onWithdraw(it.toString()) }
                    "session/update" -> onUpdate(params.string("sessionId") ?: return, params.obj("update") ?: return)
                    "auth/status_update", "_auth/status_update", "quota/status_update" -> onUsage(method, params)
                }
            }
            method == "elicitation/create" -> question(id, params)
            method == "session/request_permission" -> permission(id, params)
            else -> enqueue(envelope().apply {
                add("id", id)
                add("error", JsonObject().apply {
                    addProperty("code", -32601)
                    addProperty("message", "Method not found")
                })
            })
        }
    }

    private fun response(id: JsonElement?, message: JsonObject) {
        // Идентификаторы встречных запросов и строки вроде "1" не относятся к нашим числовым id.
        if (id == null || !id.isJsonPrimitive || !id.asJsonPrimitive.isNumber) return
        val key = id.asString.toLongOrNull() ?: return
        val future = synchronized(lock) { if (closed) null else pending.remove(key) } ?: return
        val error = message.obj("error")
        val result = message.obj("result")
        if (result != null && !message.has("error")) {
            future.complete(result)
        } else {
            val code = error?.str("code")?.toIntOrNull()
            if (code == -32600 && error.getAsJsonPrimitive("code").isNumber &&
                error.obj("data")?.string("reason") == "thread_active_writer"
            ) {
                future.completeExceptionally(AcpSessionInUseException(agent))
                return
            }
            val reason = when (code) {
                null -> agent.message("chat.acp.invalid")
                -32000 -> agent.message("chat.acp.auth")
                -32002 -> agent.message("chat.acp.notFound")
                -32800 -> agent.message("chat.acp.cancelled")
                else -> agent.message("chat.acp.rpcError", code.toString())
            }
            future.completeExceptionally(IOException(reason))
        }
    }

    /** Ответ на форму адресуется исходному RPC, отдельно от очереди промптов и разрешений. */
    private fun question(id: JsonElement, params: JsonObject?) {
        val answered = AtomicBoolean()
        fun reply(response: FormReply) {
            if (!answered.compareAndSet(false, true) || closed) return
            enqueue(envelope().apply {
                add("id", id)
                add("result", JsonObject().apply {
                    when (response) {
                        is FormReply.Accept -> {
                            addProperty("action", "accept")
                            add("content", response.content)
                        }
                        FormReply.Decline -> addProperty("action", "decline")
                        FormReply.Cancel -> addProperty("action", "cancel")
                    }
                })
            })
        }
        if (params?.string("mode") != "form" || !id.isJsonPrimitive || id.asJsonPrimitive.isBoolean) {
            enqueue(envelope().apply {
                add("id", id)
                add("error", JsonObject().apply {
                    addProperty("code", -32602)
                    addProperty("message", "Invalid elicitation parameters")
                })
            })
            return
        }
        // JSON-представление различает строку "1" и число 1, даже при одновременных запросах.
        onQuestion(id.toString(), params, ::reply)
    }

    private fun permission(id: JsonElement, params: JsonObject?) {
        // Фиксируем варианты до передачи изменяемого объекта контроллеру.
        val options = params?.arr("options")?.mapNotNull { option ->
            if (option.isJsonObject) option.asJsonObject.string("optionId") else null
        }.orEmpty().toSet()
        val answered = AtomicBoolean()
        fun reply(choice: String?) {
            if (!answered.compareAndSet(false, true) || closed) return
            val outcome = JsonObject()
            if (!choice.isNullOrBlank() && choice in options) {
                outcome.addProperty("outcome", "selected")
                outcome.addProperty("optionId", choice)
            } else {
                outcome.addProperty("outcome", "cancelled")
            }
            enqueue(envelope().apply {
                add("id", id)
                add("result", JsonObject().apply { add("outcome", outcome) })
            })
        }
        try {
            if (params == null) reply(null) else onPermission(params, ::reply)
        } catch (_: Exception) {
            reply(null)
        }
    }

    private fun JsonObject.string(key: String) =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun exitReason(): String = try {
        agent.message("chat.acp.exit", process.exitValue().toString())
    } catch (_: IllegalThreadStateException) {
        agent.message("chat.acp.disconnected")
    }

    override fun close() = stop(null)

    private fun stop(reason: String?) {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        // Ни завершение процесса, ни пользовательские обработчики future не должны блокировать EDT.
        thread(isDaemon = true, name = "CC Sessions ACP stop") {
            writer.shutdownNow()
            timer.shutdownNow()
            reader.interrupt()
            stderr.interrupt()
            // shutdown отменяет периодический обход, но оставляет в очереди последнюю очистку.
            monitor.execute(::terminate)
            monitor.shutdown()
            val remaining = synchronized(lock) { pending.values.toList().also { pending.clear() } }
            val failure = IOException(reason ?: closedMessage)
            remaining.forEach { it.completeExceptionally(failure) }
            if (reason != null) runCatching { onExit(reason) }
        }
    }

    private fun ProcessHandle.startedAt(): Instant? = runCatching {
        if (isAlive) info().startInstant().orElse(null) else null
    }.getOrNull()

    private fun rememberChildren() {
        children.keys.removeIf { !runCatching { it.isAlive }.getOrDefault(false) }
        if (!process.isAlive) return
        val snapshot = runCatching { process.descendants().use { it.toList() } }.getOrNull() ?: return
        if (!process.isAlive) return
        for (child in snapshot) {
            if (child !in children) child.startedAt()?.let { children[child] = it }
        }
    }

    private fun terminate() {
        rememberChildren()
        // После выхода родителя не ищем процессы по PID. Сверяем исходный дескриптор и время запуска.
        for ((child, start) in children.entries.toList().asReversed()) {
            if (child.startedAt() == start) runCatching { child.destroyForcibly() }
        }
        children.clear()
        if (process.isAlive) runCatching { process.destroyForcibly() }
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    private companion object {
        const val MAX_LINE_BYTES = 32 * 1024 * 1024
        // JSON-RPC допускает явный null, в том числе в id встречного запроса.
        val gson = compactGson.newBuilder().serializeNulls().create()
    }
}
