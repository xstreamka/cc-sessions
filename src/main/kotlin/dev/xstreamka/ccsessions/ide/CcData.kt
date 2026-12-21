package dev.xstreamka.ccsessions.ide

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.util.messages.Topic
import dev.xstreamka.ccsessions.core.ClaudePaths
import dev.xstreamka.ccsessions.core.CodexPaths
import dev.xstreamka.ccsessions.core.LiveState
import dev.xstreamka.ccsessions.core.LiveTransition
import dev.xstreamka.ccsessions.core.MetaStore
import dev.xstreamka.ccsessions.core.SessionSummary
import dev.xstreamka.ccsessions.core.WslPaths
import dev.xstreamka.ccsessions.core.uncRoot
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/** Общие объекты плагина. */
object CcData {
    init {
        CcLanguage.install() // локаль плагина — раньше любого текста
    }

    val paths: ClaudePaths by lazy { ClaudePaths.detect() }
    val meta: MetaStore by lazy { MetaStore(paths.metaFile) }

    private val log = logger<CcData>()

    /** Найденные корни WSL по дистрибутивам (ключ — имя в нижнем регистре). Не найденные не кешируем. */
    private val wslRoots = ConcurrentHashMap<String, ClaudePaths>()

    /** Время (мс) последней неудачной попытки найти home — ключ «дистрибутив + путь проекта»; повторяем не чаще раза в минуту. */
    private val wslMisses = ConcurrentHashMap<String, Long>()

    /** Дистрибутивы, по которым уже было предупреждение WARN — дальше промахи пишем в debug (одна строка на дистрибутив за запуск IDE). */
    private val wslWarned = ConcurrentHashMap.newKeySet<String>()

    private const val WSL_RETRY_MS = 60_000L

    /** Пути Claude для проекта: внутри WSL-дистрибутива, если проект оттуда, иначе локальные [paths]. */
    fun pathsFor(project: Project): ClaudePaths = pathsForHostPath(project.basePath)

    /**
     * Пути Claude для пути проекта в IDE. Первое обращение к дистрибутиву читает UNC (на EDT не вызывать
     * впервые — прогрев делает CcStartup); дальше результат из кеша.
     */
    fun pathsForHostPath(path: String?): ClaudePaths {
        val loc = WslPaths.parse(path ?: return paths) ?: return paths
        val key = loc.distro.lowercase()
        wslRoots[key]?.let { return it }
        // На EDT UNC не трогаем (остановленный дистрибутив запустится, медленный UNC подвесит UI) — ищут фоновые вызовы
        if (ApplicationManager.getApplication()?.isDispatchThread == true) return paths
        val now = System.currentTimeMillis()
        val missKey = key + "|" + loc.linuxPath
        val miss = wslMisses[missKey]
        if (miss != null && now - miss < WSL_RETRY_MS) return paths
        var failure: String? = null
        val found = try {
            val root = Paths.get(loc.uncRoot())
            WslPaths.findHome(root, loc.linuxPath)?.let { ClaudePaths.forWsl(loc.distro, root, it) }
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            log.debug("WSL home lookup failed for ${loc.distro}", e)
            failure = e.message ?: e.javaClass.simpleName
            null
        }
        if (found == null) {
            wslMisses[missKey] = now
            val msg = "WSL: cannot find Claude home for project $path (distro ${loc.distro}); using local data" + (failure?.let { ": $it" } ?: "")
            if (wslWarned.add(key)) log.warn(msg) else log.debug(msg)
            return paths
        }
        wslMisses.remove(missKey)
        val prev = wslRoots.putIfAbsent(key, found)
        if (prev != null) return prev
        log.info("WSL: distro ${loc.distro}, home ${found.wsl?.home}, Claude config ${found.configDir}")
        return found
    }

    /** Локальные пути и все найденные корни WSL. */
    fun allPaths(): List<ClaudePaths> = listOf(paths) + wslRoots.values

    /** Корень, в каталоге данных ([ClaudePaths.configDir]) которого лежит [file]. */
    fun pathsOfFile(file: Path): ClaudePaths? = CodexCatalog.pathsOfFile(file)
        ?: allPaths().firstOrNull { file.startsWith(it.configDir) }

    fun codexSummary(id: String): SessionSummary? = CodexCatalog.summary(id)

    fun codexCommand(wsl: Boolean = false): String = CodexPaths.command(CcSettings.get().codexCommand, wsl)

    const val NOTIFICATION_GROUP = "CC Sessions"

    fun notify(project: Project?, title: String, content: String, type: NotificationType = NotificationType.INFORMATION) {
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(title, content, type)
            .notify(project)
    }
}

/** Изменения live-статуса (уровень приложения). */
fun interface LiveStatusListener {
    fun liveChanged(states: Map<String, LiveState>, transitions: List<LiveTransition>)

    companion object {
        @JvmField
        val TOPIC: Topic<LiveStatusListener> = Topic.create("CC Sessions live status", LiveStatusListener::class.java)
    }
}

/** Изменения списка сессий проекта. */
interface SessionsListener {
    fun sessionsChanged(sessions: List<SessionSummary>) {}
    fun sessionUpdated(summary: SessionSummary) {}
    fun metaChanged() {}

    companion object {
        @JvmField
        @Topic.ProjectLevel
        val TOPIC: Topic<SessionsListener> = Topic.create("CC Sessions list", SessionsListener::class.java)
    }
}
