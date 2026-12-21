package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.util.concurrency.AppExecutorUtil
import dev.xstreamka.ccsessions.core.LiveState
import dev.xstreamka.ccsessions.core.LiveStatus
import dev.xstreamka.ccsessions.core.CodexIds
import dev.xstreamka.ccsessions.core.CodexTransitions
import dev.xstreamka.ccsessions.core.LiveTracker
import dev.xstreamka.ccsessions.core.LiveTransition
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Следит за ~/.claude/cc-sessions/events (их пишет cc-sessions-hook) и рассылает live-статусы.
 * Один на приложение: файлы событий общие для всех проектов и IDE.
 */
@Service(Service.Level.APP)
class LiveStatusService : Disposable {
    // трекер на каждый корень Claude (локальный и WSL-дистрибутивы), ключ — каталог событий
    private val trackers = LinkedHashMap<Path, LiveTracker>()
    private val polledOnce = HashSet<Path>()
    private val lock = Any()
    private val codex = CodexTransitions()
    private val activity = java.util.concurrent.ConcurrentHashMap<String, LiveState>()
    private var displayedActivity = emptyMap<String, LiveState>()

    internal fun chatActivity(id: String, state: LiveState?) {
        if (state == null) activity.remove(id) else activity[id] = state
    }
    @Volatile private var states: Map<String, LiveState> = emptyMap()
    private var future: ScheduledFuture<*>? = null
    private var ticks = 0L
    @Volatile private var started = false

    fun ensureStarted() {
        if (started) return
        synchronized(lock) {
            if (started) return
            started = true
            // первый проход — без уведомлений о «переходах» из прошлого
            safePoll(initial = true)
            future = AppExecutorUtil.getAppScheduledExecutorService()
                .scheduleWithFixedDelay({ safePoll(initial = false) }, 1, 1, TimeUnit.SECONDS)
        }
    }

    // Восстановление вкладок может начаться между окончанием индексации и ближайшим опросом.
    fun state(sessionId: String): LiveState? = if (CodexIds.isCodex(sessionId)) {
        if (CcSettings.get().codexEnabled) activity[sessionId] ?: CodexCatalog.state(sessionId) else null
    } else activity[sessionId] ?: states[sessionId]
    fun all(): Map<String, LiveState> = states

    private fun safePoll(initial: Boolean) {
        try {
            var newTracker = false
            val transitions = synchronized(lock) {
                val settings = CcSettings.get()
                if (!settings.claudeEnabled) {
                    trackers.clear()
                    polledOnce.clear()
                } else for (cp in CcData.allPaths()) {
                    val dir = cp.eventsDir
                    if (!trackers.containsKey(dir)) trackers[dir] = LiveTracker(dir)
                }
                val housekeeping = ticks++ % 600 == 0L
                val t = ArrayList<LiveTransition>()
                val merged = LinkedHashMap<String, LiveState>()
                for ((dir, tracker) in trackers) {
                    try {
                        if (housekeeping) tracker.housekeeping()
                        val tr = tracker.poll()
                        // первый опрос трекера — без «переходов» из прошлого, берём только снимок
                        if (!polledOnce.add(dir)) t.addAll(tr) else newTracker = true
                        merged.putAll(tracker.snapshot())
                    } catch (e: Exception) {
                        if (e is ControlFlowException || e is CancellationException) throw e
                        thisLogger().debug("live poll failed: $dir", e)
                        // сбойный корень не должен обнулять уже известные статусы
                        merged.putAll(runCatching { tracker.snapshot() }.getOrDefault(emptyMap()))
                    }
                }
                val overlays = activity.filterKeys(CcSettings.Companion::enabled)
                if (overlays != displayedActivity) newTracker = true
                if (settings.codexEnabled) {
                    val stored = CodexCatalog.states()
                    t.addAll(codex.update(stored, System.currentTimeMillis(), overlays.filterKeys(CodexIds::isCodex)))
                    merged.putAll(stored)
                } else codex.clear()
                // Запрос ACP может опередить хук или прийти без него. Показываем его один раз.
                if (settings.claudeEnabled) {
                    t.removeAll { it.after.status == LiveStatus.WAITING_PERMISSION &&
                        !CodexIds.isCodex(it.after.sessionId) &&
                        displayedActivity[it.after.sessionId]?.status == LiveStatus.WAITING_PERMISSION }
                    for ((id, overlay) in overlays) {
                        if (CodexIds.isCodex(id)) continue
                        val before = displayedActivity[id] ?: merged[id]
                        if (before?.status != overlay.status && (overlay.status != LiveStatus.IDLE || id in displayedActivity)) {
                            t.add(LiveTransition(before, overlay))
                        }
                    }
                }
                displayedActivity = overlays
                merged.putAll(overlays)
                if (merged.keys != states.keys) newTracker = true
                states = merged
                t
            }
            // newTracker: у только что добавленного (WSL) трекера первый опрос тихий — публикуем снимок без переходов
            if (transitions.isNotEmpty() || initial || newTracker) {
                val snapshot = states
                val publish = if (initial) emptyList() else transitions // при newTracker переходов нет — список пуст
                ApplicationManager.getApplication().invokeLater {
                    ApplicationManager.getApplication().messageBus.syncPublisher(LiveStatusListener.TOPIC).liveChanged(snapshot, publish)
                }
            } else if (ticks % 30 == 0L) {
                // раз в 30 с перерисовываем, чтобы «зависшие» сессии стали STALE
                val snapshot = states
                ApplicationManager.getApplication().invokeLater {
                    ApplicationManager.getApplication().messageBus.syncPublisher(LiveStatusListener.TOPIC).liveChanged(snapshot, emptyList())
                }
            }
        } catch (e: Exception) {
            thisLogger().debug("live poll failed", e)
        }
    }

    override fun dispose() {
        future?.cancel(false)
    }

    companion object {
        fun get(): LiveStatusService = service()
    }
}
