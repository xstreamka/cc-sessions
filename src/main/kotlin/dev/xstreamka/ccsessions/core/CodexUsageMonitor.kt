package dev.xstreamka.ccsessions.core

import com.google.gson.JsonObject
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Подписка в рамках текущего соединения с адаптером. Не читаем файлы авторизации,
 * не записываем данные аккаунта в историю и не ждём загрузки лимитов для отправки сообщений.
 */
internal class CodexUsageMonitor(
    private val client: AcpClient,
    caps: JsonObject?,
    private val pool: ScheduledExecutorService,
    private val changed: () -> Unit,
    private val agent: ChatAgent = ChatAgent.CODEX,
) : AutoCloseable {
    private val auth = caps?.obj("auth")?.obj("status") != null
    private val quota = caps?.obj("quota") != null
    private var closed = false
    private var authVersion = 0L
    private var quotaVersion = 0L
    private var pending = 0
    private var signedOut = false
    private var refreshAgain = false
    private var authFailed = false
    private var quotaFailed = false
    private var resetTask: ScheduledFuture<*>? = null
    private var scheduledFor: Instant? = null

    @Volatile var state = CodexUsage(canRefresh = auth || quota)
        private set

    @Synchronized fun refresh() = load(includeAccount = true)

    private fun load(includeAccount: Boolean) {
        if (closed || pending != 0 || !state.canRefresh) return
        val beforeAuth = authVersion
        val beforeQuota = quotaVersion
        val readAuth = auth && includeAccount
        pending = listOf(readAuth, quota).count { it }
        if (pending == 0) return
        state = state.copy(loading = true)
        changed()
        if (readAuth) read("auth/status", { beforeAuth == authVersion }) { account(it, legacy = false) }
        if (quota) read("quota/status", { beforeQuota == quotaVersion && !signedOut }, ::limits)
    }

    /** Если за время запроса получено более новое уведомление, запоздалый ответ не применяем. */
    private fun read(method: String, valid: () -> Boolean, apply: (JsonObject) -> Unit) {
        client.request(method, JsonObject(), 15).whenComplete { result, error ->
            synchronized(this) {
                if (closed) return@whenComplete
                if (valid()) {
                    if (error == null) apply(result)
                    else if (method == "auth/status") authFailed = true
                    else {
                        quotaFailed = true
                        scheduleReset()
                    }
                }
                if (--pending == 0) {
                    state = state.copy(loading = false, failed = quotaFailed, accountFailed = authFailed)
                    if (refreshAgain) {
                        refreshAgain = false
                        if (!signedOut) load(includeAccount = false)
                    }
                }
                changed()
            }
        }
    }

    @Synchronized fun update(method: String, params: JsonObject) {
        if (closed) return
        when (method) {
            "auth/status_update", "_auth/status_update" -> {
                // Старое уведомление Claude содержит даже отклонённую учётную запись.
                // При наличии auth/status доверяем только стандартному ответу и его обновлениям.
                if (agent == ChatAgent.CLAUDE && auth && method == "_auth/status_update") return
                authVersion++
                account(params, method.startsWith("_"), pushed = true)
            }
            "quota/status_update" -> {
                if (signedOut) return
                quotaVersion++
                limits(params)
            }
            else -> return
        }
        state = state.copy(failed = quotaFailed, accountFailed = authFailed)
        changed()
    }

    private fun account(params: JsonObject, legacy: Boolean, pushed: Boolean = false) {
        // При первом чтении Codex часто возвращает unknown, затем присылает auth/status_update.
        if (!legacy && params.str("state") == "unknown") return
        authFailed = false
        val next = if (legacy) CodexUsageParser.legacyAccount(params, agent) else CodexUsageParser.account(params, agent)
        val old = state.account
        val logout = if (legacy) params.obj("authStatus")?.str("kind") == "none"
            else params.str("state") == "unauthenticated"
        // Первый адрес может прийти уже после анонимного запроса квоты. В этом случае
        // сверяем лимиты заново, чтобы не связать старый ответ с новым аккаунтом.
        val firstIdentity = old == null && next != null && (state.limits.isNotEmpty() || pushed && pending != 0)
        val switched = firstIdentity || logout != signedOut || (old != null && (old.identity != next?.identity ||
            old.plan?.removePrefix("ChatGPT ") != next?.plan?.removePrefix("ChatGPT ")))
        signedOut = logout
        state = state.copy(account = next)
        if (switched) {
            quotaVersion++
            quotaFailed = false
            resetTask?.cancel(false)
            scheduledFor = null
            state = state.copy(limits = emptyList())
            if (quota && !signedOut) {
                if (pending == 0) load(includeAccount = false) else refreshAgain = true
            }
        }
    }

    private fun limits(params: JsonObject) {
        quotaFailed = false
        val windows = CodexUsageParser.limits(params, agent)
        val now = Instant.now()
        // Запрос мог начаться до сброса. Ответ за прошлый период не заменяет
        // обновление по таймеру, даже если пришёл чуть раньше самого таймера.
        val expired = windows.any { it.resetsAt?.let { at -> at <= now } == true }
        if (!expired) refreshAgain = false
        else if (pending > 0 && scheduledFor?.let { it <= now } == true) refreshAgain = true
        state = state.copy(limits = windows)
        scheduleReset()
    }

    private fun scheduleReset() {
        resetTask?.cancel(false)
        scheduledFor = null
        val now = Instant.now()
        val next = state.limits.mapNotNull { it.resetsAt }.filter { it > now }.minOrNull() ?: return
        if (!quota) return
        scheduledFor = next
        val delay = Duration.between(now, next).seconds + 1
        resetTask = pool.schedule({
            synchronized(this) {
                if (!closed && scheduledFor == next) {
                    scheduledFor = null
                    if (pending == 0) load(includeAccount = false) else refreshAgain = true
                }
            }
        }, delay, TimeUnit.SECONDS)
    }

    @Synchronized override fun close() {
        closed = true
        resetTask?.cancel(false)
        state = CodexUsage()
    }
}
