package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
import dev.xstreamka.ccsessions.core.SessionIndex
import dev.xstreamka.ccsessions.core.SessionMeta
import dev.xstreamka.ccsessions.core.SessionSummary
import dev.xstreamka.ccsessions.core.WslPaths
import java.time.Instant
import java.util.concurrent.CancellationException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Индекс сессий проекта. Раз в 2 секунды проверяет каталоги транскриптов
 * (дешево: только размер/mtime файлов) и дочитывает изменившиеся.
 */
@Service(Service.Level.PROJECT)
class SessionsService(private val project: Project) : Disposable {
    private val index = SessionIndex()
    private val scanning = AtomicBoolean(false)
    // принудительное обновление, запрошенное во время идущего скана, не теряется
    private val pendingForce = AtomicBoolean(false)
    private var future: ScheduledFuture<*>? = null
    /** Первый скан закончился (успешно или нет) — после него [sessions] и [meta] заполнены. */
    private val firstScan = CountDownLatch(1)
    @Volatile var sessions: List<SessionSummary> = emptyList()
        private set
    @Volatile var meta: Map<String, SessionMeta> = emptyMap()
        private set
    private var lastSummaries: Map<String, SessionSummary> = emptyMap()
    private var lastClaude = emptyList<SessionSummary>()
    private var lastCodex = emptyList<SessionSummary>()
    private var lastMetaStamp = -1L

    init {
        // Смена языка плагина: в кешированных сводках остались тексты старого языка — перечитываем транскрипты
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(CcLanguageListener.TOPIC, CcLanguageListener {
                index.clear()
                requestRefresh()
            })
    }

    fun ensureStarted() {
        if (future != null) return
        synchronized(this) {
            if (future != null) return
            future = AppExecutorUtil.getAppScheduledExecutorService()
                .scheduleWithFixedDelay({ refreshNow(false) }, 0, 2, TimeUnit.SECONDS)
        }
    }

    fun requestRefresh() {
        AppExecutorUtil.getAppExecutorService().execute { refreshNow(true) }
    }

    fun projectDirs(): List<Path> {
        val base = project.basePath ?: return emptyList()
        if (CcSettings.get().showAllProjects) return CcData.allPaths().flatMap { r ->
            // Недоступный корень WSL не должен ломать список остальных
            try {
                r.allProjectDirs()
            } catch (e: Exception) {
                if (e is ControlFlowException) throw e
                thisLogger().debug("cannot list project dirs of ${r.configDir}", e)
                emptyList()
            }
        }
        val p = CcData.pathsFor(project)
        return p.findProjectDirs(p.toClaude(base))
    }

    fun find(id: String): SessionSummary? = sessions.firstOrNull { it.id == id }

    /** Ждать окончания первого скана (не на EDT). false — не дождались за [timeoutMs]. */
    fun awaitFirstScan(timeoutMs: Long): Boolean = firstScan.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun updateMeta(id: String, f: (SessionMeta) -> SessionMeta) {
        AppExecutorUtil.getAppExecutorService().execute {
            try {
                CcData.meta.update(id, f)
            } catch (e: Exception) {
                thisLogger().warn("cannot save meta", e)
            }
            refreshNow(true)
        }
    }

    private fun refreshNow(force: Boolean) {
        if (project.isDisposed) return
        if (!scanning.compareAndSet(false, true)) {
            if (force) {
                pendingForce.set(true)
                // скан мог завершиться между проверкой и установкой флага
                if (!scanning.get()) rerunPendingForce()
            }
            return
        }
        try {
            val settings = CcSettings.get()
            lastClaude = if (!settings.claudeEnabled) emptyList() else scan("Claude", lastClaude) {
                index.scan(projectDirs())
            }
            lastCodex = if (!settings.codexEnabled) emptyList() else scan("Codex", lastCodex) {
                val base = project.basePath
                if (settings.showAllProjects) CodexCatalog.sessions(CcData.allPaths(), null)
                else if (base == null) emptyList()
                else {
                    val paths = CcData.pathsFor(project)
                    if (!paths.isWsl && WslPaths.parse(base) != null) emptyList()
                    else CodexCatalog.sessions(listOf(paths), base)
                }
            }
            val list = (lastClaude + lastCodex).sortedByDescending { it.updatedAt ?: Instant.EPOCH }
            val metaFile = CcData.paths.metaFile
            val stamp = try { java.nio.file.Files.getLastModifiedTime(metaFile).toMillis() } catch (_: Exception) { 0L }
            val metaChanged = stamp != lastMetaStamp
            if (metaChanged) {
                meta = CcData.meta.all()
                lastMetaStamp = stamp
            }
            val summaries = list.associateBy { it.id }
            val changedIds = summaries.filter { (id, summary) -> lastSummaries[id] != summary }.keys
            val listChanged = force || metaChanged || summaries.keys != lastSummaries.keys || changedIds.isNotEmpty()
            lastSummaries = summaries
            sessions = list
            if (!listChanged) return
            ApplicationManager.getApplication().invokeLater({
                val pub = project.messageBus.syncPublisher(SessionsListener.TOPIC)
                pub.sessionsChanged(list)
                if (metaChanged) pub.metaChanged()
                list.filter { it.id in changedIds }.forEach { pub.sessionUpdated(it) }
            }, { project.isDisposed })
        } catch (e: Exception) {
            if (e is ControlFlowException || e is CancellationException) throw e
            thisLogger().debug("scan failed", e)
        } finally {
            scanning.set(false)
            firstScan.countDown()
            rerunPendingForce()
        }
    }

    // Ошибка чтения одного источника не прерывает обновление второго.
    private inline fun scan(
        source: String, previous: List<SessionSummary>, block: () -> List<SessionSummary>,
    ): List<SessionSummary> = try {
        block()
    } catch (e: Exception) {
        if (e is ControlFlowException || e is CancellationException) throw e
        thisLogger().debug("cannot scan $source sessions", e)
        previous
    }

    private fun rerunPendingForce() {
        if (pendingForce.getAndSet(false)) {
            AppExecutorUtil.getAppExecutorService().execute { refreshNow(true) }
        }
    }

    override fun dispose() {
        future?.cancel(false)
    }

    companion object {
        fun get(project: Project): SessionsService = project.service()
    }
}
