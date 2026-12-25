package dev.xstreamka.ccsessions.ide

import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTab
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabBuilder
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager
import com.intellij.ui.content.ContentManager
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.Topic
import dev.xstreamka.ccsessions.core.ChatAgent
import dev.xstreamka.ccsessions.core.CodexCommand
import dev.xstreamka.ccsessions.core.CodexIds
import dev.xstreamka.ccsessions.core.LiveState
import dev.xstreamka.ccsessions.core.PendingCodexTabs
import dev.xstreamka.ccsessions.core.SessionHandoff
import dev.xstreamka.ccsessions.core.Shell
import dev.xstreamka.ccsessions.core.SessionSummary
import dev.xstreamka.ccsessions.core.WslPaths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import org.jetbrains.plugins.terminal.TerminalProjectOptionsProvider
import org.jetbrains.plugins.terminal.view.shellIntegration.TerminalCommandExecutionListener
import org.jetbrains.plugins.terminal.view.shellIntegration.TerminalCommandFinishedEvent
import org.jetbrains.plugins.terminal.view.shellIntegration.TerminalCommandStartedEvent
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Запускает Claude Code и Codex во вкладках встроенного терминала (Reworked Terminal API, 2025.3+)
 * и помнит, какая вкладка принадлежит какой сессии, чтобы не открыть одну сессию дважды.
 * По настройке вкладка переносится в область редактора — как штатное действие терминала «Move to Editor».
 */
@Service(Service.Level.PROJECT)
class TerminalLauncher(private val project: Project) : Disposable.Parent {
    private val terminalCallbacks = Job()
    private val tabs = ConcurrentHashMap<String, TerminalToolWindowTab>()
    /** Вкладки, перенесённые в редактор: сессия → её файл в редакторе. */
    private val editorFiles = ConcurrentHashMap<String, VirtualFile>()
    /** Какой сессии вкладка принадлежит сейчас: после `/clear` или `/resume` claude в той же вкладке ведёт уже другую сессию. */
    private val tabSessions = ConcurrentHashMap<TerminalToolWindowTab, AtomicReference<String>>()

    init {
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(LiveStatusListener.TOPIC, LiveStatusListener { states, _ -> followClear(states) })
        project.messageBus.connect(this).subscribe(SessionsListener.TOPIC, object : SessionsListener {
            override fun sessionsChanged(sessions: List<SessionSummary>) = followCodex(sessions)
        })
    }

    override fun beforeTreeDispose() {
        // Дочерние слушатели Codex при dispose завершают done. Выгрузка не должна считаться закрытием вкладки.
        terminalCallbacks.cancel()
    }

    override fun dispose() {
        pendingCodex.removeIf { it.launcher === this }
    }

    /**
     * `/clear` или `/resume` во вкладке: claude тот же, сессия другая — вкладка (выделение в списке, восстановление после
     * перезапуска IDE) переходит к новой сессии. Вызывается на EDT при каждом обновлении live-статусов.
     */
    private fun followClear(states: Map<String, LiveState>) {
        if (tabs.isEmpty() || project.isDisposed) return
        var changed = false
        for ((oldId, tab) in tabs.entries.toList()) {
            if (CodexIds.isCodex(oldId) || !isAlive(tab)) continue
            val newId = SessionHandoff.successor(oldId, states, tabs.keys) ?: continue
            if (CodexIds.isCodex(newId) || CodexChats.find(project, newId) != null) continue
            if (!tabs.remove(oldId, tab)) continue
            tabs[newId] = tab
            editorFiles.remove(oldId)?.let { editorFiles[newId] = it }
            tabSessions[tab]?.set(newId)
            CcOpenTabs.getIfAlive(project)?.sessionReplaced(oldId, newId)
            thisLogger().info("terminal tab moved to session $newId after /clear or /resume in $oldId")
            changed = true
        }
        if (changed) tabsChanged()
    }

    fun hasOpenTab(sessionId: String): Boolean =
        tabs[sessionId]?.let(::isAlive) == true || CodexChats.find(project, sessionId) != null

    internal fun mayHaveCodexTab(session: SessionSummary): Boolean =
        hasOpenTab(session.id) || pendingCodex.couldOwn(session, workDirFor(session))

    /**
     * Сессии, чьи вкладки сейчас на виду: выбранные в редакторе (во всех его частях) и выбранные в видимом окне Terminal.
     * Только для вкладок, открытых плагином. Вызывать на EDT.
     */
    fun shownSessionIds(): Set<String> {
        val fem = FileEditorManager.getInstance(project)
        val selectedFiles = fem.selectedFiles.toSet()
        val terminalVisible = ToolWindowManager.getInstance(project).getToolWindow(TERMINAL_TOOL_WINDOW_ID)?.isVisible == true
        val result = selectedFiles.mapNotNullTo(HashSet()) { CodexChatFile.from(it)?.sessionId }
        for ((id, tab) in tabs) {
            if (!isAlive(tab)) continue
            val file = editorFiles[id]
            if (file != null && fem.isFileOpen(file)) {
                if (file in selectedFiles) result += id
                continue
            }
            // Вкладка в окне Terminal (в т.ч. если её вернули туда из редактора)
            val shown = try {
                val content = tab.content
                terminalVisible && content.manager?.isSelected(content) == true
            } catch (_: Throwable) {
                false
            }
            if (shown) result += id
        }
        return result
    }

    /** Менеджеры содержимого окна Terminal, в которых лежат вкладки плагина, — чтобы следить за переключением вкладок. */
    fun tabContentManagers(): Set<ContentManager> = tabs.values.mapNotNullTo(HashSet()) {
        try {
            it.content.manager
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Продолжить сессию. Если вкладка уже открыта нами — просто показать её.
     * [skip] (восстановление, см. [CcRestore]) проверяется на EDT непосредственно перед созданием вкладки:
     * true — вкладку не создаём.
     */
    fun resume(
        s: SessionSummary, alias: String?, skip: (() -> Boolean)? = null, chat: Boolean = CcSettings.chatFor(s),
    ) {
        if (focus(s.id)) return
        // До выполнения invokeLater сессию могли открыть в другом окне IDE или начать удалять.
        val skipResume = { skip?.invoke() == true || SessionActions.deleting(s.id) || focusInOtherProject(s.id) }
        if (s.isCodex || s.id.startsWith("codex-")) {
            if (s.isCodex && chat) return CodexChats.get(project).open(s, alias, fork = false, skipResume)
            return launchCodex(s, alias, skip = skipResume)
        }
        val st = CcSettings.get()
        if (!st.claudeEnabled) return
        if (chat) return CodexChats.get(project).open(s, alias, fork = false, skipResume)
        val cmd = Shell.claude(st.claudeCommand.orEmpty(), st.resumeArgs.orEmpty(), listOf("--resume", s.id))
        launch(s.id, workDirFor(s), tabTitle(alias ?: s.title), cmd, skipResume)
    }

    /** Ответвить сессию: новая копия с новым ID, оригинал не меняется. */
    fun fork(s: SessionSummary, alias: String?, chat: Boolean = CcSettings.chatFor(s)) {
        if (s.isCodex && chat) return CodexChats.get(project).open(s, alias, fork = true, skip = null)
        if (s.isCodex || s.id.startsWith("codex-")) return launchCodex(s, alias, fork = true)
        val st = CcSettings.get()
        if (!st.claudeEnabled) return
        val skipFork = { SessionActions.deleting(s.id) }
        if (chat) return CodexChats.get(project).open(s, alias, fork = true, skipFork)
        val cmd = Shell.claude(st.claudeCommand.orEmpty(), st.resumeArgs.orEmpty(), listOf("--resume", s.id, "--fork-session"))
        launch(null, workDirFor(s), tabTitle("⑂ " + (alias ?: s.title)), cmd, skipFork)
    }

    /** Для терминала задаём ID сразу, в чате его выдаёт адаптер. */
    fun newSession(name: String?, chat: Boolean = CcSettings.get().claudeChat) {
        val st = CcSettings.get()
        if (!st.claudeEnabled) return
        if (chat) return CodexChats.get(project).open(
            null, name?.trim()?.takeIf { it.isNotEmpty() }, fork = false, skip = null, agent = ChatAgent.CLAUDE,
        )
        val id = UUID.randomUUID().toString()
        val args = mutableListOf("--session-id", id)
        if (!name.isNullOrBlank()) args += listOf("-n", name.trim())
        val cmd = Shell.claude(st.claudeCommand.orEmpty(), st.newSessionArgs.orEmpty(), args)
        launch(id, project.basePath, tabTitle(name?.takeIf { it.isNotBlank() } ?: CcBundle.message("terminal.newSession")), cmd)
    }

    fun newCodexSession(chat: Boolean = CcSettings.get().codexChat) {
        if (chat) CodexChats.get(project).open(null, null, fork = false, skip = null)
        else launchCodex(null, null)
    }

    /** Для копирования используем ту же оболочку и тот же путь, что при запуске в IDE. */
    fun codexResumeCommand(s: SessionSummary): String = codexCommand(s, fork = false)

    private fun codexCommand(s: SessionSummary?, fork: Boolean): String {
        val file = s?.file
        val wsl = if (file == null) WslPaths.parse(project.basePath.orEmpty()) != null
            else CcData.pathsOfFile(file)?.isWsl == true
        val command = CcData.codexCommand(wsl)
        val terminal = codexTerminal(wsl, command)
        return when {
            s == null -> CodexCommand.new(command, terminal)
            fork -> CodexCommand.fork(command, s.id, terminal)
            else -> CodexCommand.resume(command, s.id, terminal)
        }
    }

    private fun launchCodex(s: SessionSummary?, alias: String?, fork: Boolean = false, skip: (() -> Boolean)? = null) {
        if (!CcSettings.get().codexEnabled) return
        val cmd = try {
            codexCommand(s, fork)
        } catch (_: IllegalArgumentException) {
            CcData.notify(project, CcBundle.message("notify.terminalFailed.title"),
                CcBundle.message("notify.codex.invalidCommand"), NotificationType.WARNING)
            return
        }
        val name = alias ?: s?.title ?: CcBundle.message("terminal.newSession")
        val title = tabTitle(if (fork) "⑂ $name" else name, "Codex")
        // Даже уже поставленный в очередь запуск не должен пересекаться с удалением.
        val skipLaunch = { skip?.invoke() == true || (s != null && CodexSessionDeletion.inProgress(s.id)) }
        launch(if (fork) null else s?.id, s?.let(::workDirFor) ?: project.basePath, title, cmd, skipLaunch, codex = true)
    }

    private fun codexTerminal(wsl: Boolean, command: String): CodexCommand.Terminal {
        if (wsl || !SystemInfo.isWindows || command == "codex") return CodexCommand.Terminal.POSIX
        val shell = TerminalProjectOptionsProvider.getInstance(project).shellPath
            .trimStart().removePrefix("\"").substringBefore('"').substringBefore(" /")
            .substringAfterLast('\\').substringAfterLast('/').substringBefore(' ').lowercase().removeSuffix(".exe")
        return when (shell) {
            "cmd" -> CodexCommand.Terminal.CMD
            "wsl", "bash", "sh", "zsh", "fish" -> CodexCommand.Terminal.POSIX
            else -> CodexCommand.Terminal.POWERSHELL
        }
    }

    /** Выполнить [text] (например, «/rename имя») во вкладке сессии, открытой плагином. false — такой вкладки нет. */
    fun sendToSession(sessionId: String, text: String): Boolean {
        val tab = tabs[sessionId]?.takeIf(::isAlive) ?: return false
        return try {
            tab.view.createSendTextBuilder().shouldExecute().send(text)
            true
        } catch (e: Throwable) {
            if (e is ControlFlowException || e is ProcessCanceledException) throw e
            thisLogger().warn("cannot send text to terminal tab", e)
            false
        }
    }

    internal fun focusInOtherProject(sessionId: String): Boolean {
        for (other in ProjectManager.getInstance().openProjects) {
            if (other === project || other.isDisposed) continue
            if (other.serviceIfCreated<TerminalLauncher>()?.focus(sessionId) == true) {
                val key = if (CodexIds.isCodex(sessionId)) "chat.otherProject" else "chat.claude.otherProject"
                CcData.notify(project, "CC Sessions", CcBundle.message(key))
                return true
            }
        }
        return false
    }

    fun focus(sessionId: String): Boolean {
        CodexChats.find(project, sessionId)?.let { file ->
            ApplicationManager.getApplication().invokeLater({
                if (CodexChats.find(project, sessionId) === file) file.focus()
            }, project.disposed)
            return true
        }
        val tab = tabs[sessionId]?.takeIf(::isAlive) ?: return false
        ApplicationManager.getApplication().invokeLater {
            // Вкладка в редакторе — переключаемся на неё; если её вернули в окно Terminal, идём туда
            val file = editorFiles[sessionId]
            val fem = FileEditorManager.getInstance(project)
            if (file != null && fem.isFileOpen(file)) {
                OpenFileDescriptor(project, file).navigate(true)
                return@invokeLater
            }
            val tw = ToolWindowManager.getInstance(project).getToolWindow(TERMINAL_TOOL_WINDOW_ID) ?: return@invokeLater
            tw.activate {
                tab.content.manager?.setSelectedContent(tab.content, true)
            }
        }
        return true
    }

    /**
     * Закрыть вкладку терминала сессии, если её открыл плагин и она ещё жива (в редакторе или в окне Terminal).
     * [afterClosed] вызывается, когда вкладки уже нет: сразу, если закрывать нечего, иначе — после завершения
     * вкладки и паузы [PROCESS_EXIT_GRACE_MS], чтобы claude успел дописать транскрипт и выйти.
     * Вызывается ровно один раз; если вкладка так и не завершилась — через [CLOSE_TIMEOUT_MS].
     */
    fun close(sessionId: String, afterClosed: () -> Unit = {}) {
        CodexChats.find(project, sessionId)?.let { file ->
            if (file.close()) afterClosed()
            return
        }
        ApplicationManager.getApplication().invokeLater({
            if (!terminalCallbacks.isActive) return@invokeLater
            val done = TerminalCallback(terminalCallbacks, afterClosed)
            try {
                val tab = tabs[sessionId]
                val file = editorFiles[sessionId]
                if (tab == null || !isAlive(tab)) {
                    tab?.let { tabs.remove(sessionId, it) }
                    file?.let { editorFiles.remove(sessionId, it) }
                    done.run()
                    return@invokeLater
                }
                done.afterClose(
                    tab.view.coroutineScope.coroutineContext.job, AppExecutorUtil.getAppScheduledExecutorService(),
                    PROCESS_EXIT_GRACE_MS, CLOSE_TIMEOUT_MS,
                )
                val fem = FileEditorManager.getInstance(project)
                if (file != null && fem.isFileOpen(file)) fem.closeFile(file)
                else TerminalToolWindowTabsManager.getInstance(project).closeTab(tab)
                // Записи убираем только после успешного закрытия: иначе живая вкладка «потеряется» и Resume запустит второй процесс
                tabs.remove(sessionId, tab)
                if (file != null) editorFiles.remove(sessionId, file)
            } catch (e: Throwable) {
                if (e is ControlFlowException || e is ProcessCanceledException) throw e
                thisLogger().warn("cannot close terminal tab", e)
                done.run()
            }
        }, project.disposed)
    }

    private fun launch(
        sessionId: String?, workDir: String?, title: String, command: String,
        skip: (() -> Boolean)? = null, codex: Boolean = false,
    ) {
        ApplicationManager.getApplication().invokeLater {
            if (!terminalCallbacks.isActive || project.isDisposed || skip?.invoke() == true) return@invokeLater
            val settings = CcSettings.get()
            if (!(if (codex) settings.codexEnabled else settings.claudeEnabled)) return@invokeLater
            if (sessionId != null && focus(sessionId)) return@invokeLater
            var registered = false
            try {
                val dir = workDir?.takeIf { Files.isDirectory(Paths.get(it)) } ?: project.basePath
                val inEditor = settings.openInEditor
                val manager = TerminalToolWindowTabsManager.getInstance(project)
                val builder = manager.createTabBuilder()
                    .workingDirectory(dir)
                    .tabName(title)
                    .requestFocus(!inEditor)
                val tab = withoutPlatformRestore(builder).createTab()
                val watch = codex && sessionId == null && !dir.isNullOrBlank()
                val existing = if (watch) SessionsService.get(project).sessions.mapTo(HashSet()) { it.id } else emptySet()
                val started = if (watch) Instant.ofEpochMilli(System.currentTimeMillis()) else null
                val execution = if (codex) watchCodexCommand(tab, command) else null
                tab.view.createSendTextBuilder().shouldExecute().send(command)
                val file = if (inEditor) moveToEditor(manager, tab) else null
                if (sessionId != null) {
                    registered = register(sessionId, tab, file, execution?.done)
                } else if (started != null && dir != null && execution != null) {
                    val done = execution.done
                    val confirmed = execution.confirmed
                    val waiting = CodexTab(this, tab, file, done)
                    val deadline = pendingCodex.add(waiting, dir, started, existing) { confirmed.isCompleted }
                    // Таймер ограничивает только поиск ID без подтверждения запуска от оболочки.
                    if (!confirmed.isCompleted) {
                        val timeout = AppExecutorUtil.getAppScheduledExecutorService().schedule(
                            { pendingCodex.expire(deadline) },
                            deadline.toEpochMilli() - System.currentTimeMillis(), TimeUnit.MILLISECONDS,
                        )
                        confirmed.invokeOnCompletion { timeout.cancel(false) }
                        done.invokeOnCompletion { timeout.cancel(false) }
                    }
                    done.invokeOnCompletion { pendingCodex.removeIf { it === waiting } }
                }
                if (file == null) ToolWindowManager.getInstance(project).getToolWindow(TERMINAL_TOOL_WINDOW_ID)?.activate(null)
            } catch (e: Throwable) {
                // API терминала экспериментальное — если что-то пошло не так, не теряем команду
                thisLogger().warn("cannot open terminal tab", e)
                CopyPasteManager.getInstance().setContents(StringSelection(command))
                CcData.notify(
                    project, CcBundle.message("notify.terminalFailed.title"),
                    CcBundle.message("notify.terminalFailed.content", StringUtil.escapeXmlEntities(command)), NotificationType.WARNING,
                )
            }
            // Запоминаем для восстановления после перезапуска IDE — вне try выше: сбой учёта не означает, что вкладка
            // не открылась, и не должен выдавать ошибку терминала (вкладка открыта, команда отправлена)
            if (registered && sessionId != null) remember(sessionId)
        }
    }

    /** При ошибке запуска shell остаётся открытым. Дальнейшие запуски Codex к этой вкладке не относятся. */
    private fun watchCodexCommand(tab: TerminalToolWindowTab, command: String): CodexCommandWatch {
        val scope = tab.view.coroutineScope
        val execution = CodexCommandWatch(command, scope.coroutineContext.job)
        val done = execution.done
        val listener = Disposer.newDisposable("CC Sessions: Codex launch")
        Disposer.register(this, listener)
        Disposer.register(listener) { done.complete(Unit) }
        val hook = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val shell = try {
                tab.view.shellIntegrationDeferred.await()
            } catch (e: Exception) {
                if (e is ControlFlowException || e is java.util.concurrent.CancellationException) throw e
                thisLogger().debug("No terminal shell integration", e)
                return@launch
            }
            fun attach() {
                if (!done.isCompleted && !project.isDisposed) {
                    shell.addCommandExecutionListener(listener, object : TerminalCommandExecutionListener {
                        override fun commandStarted(event: TerminalCommandStartedEvent) {
                            execution.started(event.commandBlock.executedCommand)
                        }

                        override fun commandFinished(event: TerminalCommandFinishedEvent) {
                            execution.finished(event.commandBlock.executedCommand)
                        }
                    })
                }
            }
            val app = ApplicationManager.getApplication()
            if (app.isDispatchThread) attach() else app.invokeLater { attach() }
        }
        done.invokeOnCompletion {
            hook.cancel()
            if (terminalCallbacks.isActive) ApplicationManager.getApplication().invokeLater { Disposer.dispose(listener) }
        }
        return execution
    }

    /** Список приходит на EDT. Одну и ту же папку могут одновременно видеть несколько проектов. */
    private fun followCodex(sessions: List<SessionSummary>) {
        if (project.isDisposed || pendingCodex.isEmpty() || !CcSettings.get().codexEnabled) return
        val taken = ProjectManager.getInstance().openProjects.filterNot { it.isDisposed }
            .flatMapTo(HashSet()) { it.serviceIfCreated<TerminalLauncher>()?.tabs?.keys.orEmpty() }
        for ((waiting, id) in pendingCodex.match(sessions, taken, Instant.now(), ::workDirFor)) {
            val owner = waiting.launcher
            if (owner.project.isDisposed || !owner.isAlive(waiting.tab) || owner.hasOpenTab(id)) continue
            if (owner.register(id, waiting.tab, waiting.file, waiting.done)) owner.remember(id)
        }
    }

    private fun register(sessionId: String, tab: TerminalToolWindowTab, file: VirtualFile?, commandDone: Job?): Boolean {
        tabs[sessionId] = tab
        if (file != null) editorFiles[sessionId] = file
        val current = AtomicReference(sessionId)
        tabSessions[tab] = current
        // Для Codex дочерний Job завершается и при выходе команды, и при отмене scope вкладки.
        val lifetime = commandDone ?: tab.view.coroutineScope.coroutineContext.job
        TerminalCallback(terminalCallbacks) {
            if (!tabSessions.remove(tab, current)) return@TerminalCallback
            // Сессия вкладки на момент закрытия — после /clear или /resume уже не та, с которой её открывали
            val id = current.get()
            tabs.remove(id, tab)
            if (file != null) editorFiles.remove(id, file)
            tabsChanged()
            // Вкладку закрыли, пока проект открыт, — больше не восстанавливаем; при закрытии проекта/IDE запись остаётся.
            // Есть другая живая вкладка той же сессии (или её успели открыть снова) — запись тоже остаётся.
            if (tabs[id] == null) {
                CcOpenTabs.ifCreated(project)?.sessionClosed(id) { hasOpenTab(id) }
            }
        }.onCompletion(lifetime)
        // Если команда уже вышла, invokeOnCompletion синхронно снял регистрацию.
        if (commandDone != null && tabSessions[tab] !== current) return false
        tabsChanged()
        return true
    }

    private fun remember(sessionId: String) {
        try {
            CcOpenTabs.getIfAlive(project)?.sessionOpened(sessionId)
        } catch (e: Throwable) {
            if (e is ControlFlowException || e is ProcessCanceledException) throw e
            thisLogger().warn("cannot remember open terminal tab", e)
        }
    }

    /**
     * Переносит вкладку из окна Terminal в редактор так же, как штатное «Move to Editor».
     * Если не получилось — возвращаем вкладку в окно Terminal, сессия не теряется.
     */
    private fun moveToEditor(manager: TerminalToolWindowTabsManager, tab: TerminalToolWindowTab): VirtualFile? {
        // TerminalViewVirtualFile в Kotlin объявлен internal (в байткоде public) — создаём через рефлексию.
        // Файл создаём до detachTab: если класса не стало, вкладка просто остаётся в окне Terminal.
        val file = try {
            Class.forName(TERMINAL_VIEW_FILE_CLASS, true, TerminalToolWindowTab::class.java.classLoader)
                .getConstructor(TerminalToolWindowTab::class.java)
                .newInstance(tab) as VirtualFile
        } catch (e: Throwable) {
            thisLogger().warn("terminal-in-editor API is unavailable, keeping the tab in the tool window", e)
            return null
        }
        manager.detachTab(tab)
        return try {
            file.putUserData(FileEditorManagerKeys.CLOSING_TO_REOPEN, true)
            try {
                OpenFileDescriptor(project, file).navigate(true)
            } finally {
                file.putUserData(FileEditorManagerKeys.CLOSING_TO_REOPEN, null)
            }
            file
        } catch (e: Throwable) {
            thisLogger().warn("cannot move terminal tab to editor, keeping it in the tool window", e)
            manager.attachTab(tab)
            null
        }
    }

    /**
     * Вкладки сессий после перезапуска возвращает сам плагин (claude --resume, см. [CcRestore]), поэтому платформа
     * не должна восстанавливать их ещё раз — пустым shell с тем же именем. `restoreOnProjectReopen` есть с 2026.3 (263);
     * вызываем через рефлексию, на 262 метода нет — вкладка создаётся как раньше.
     */
    private fun withoutPlatformRestore(builder: TerminalToolWindowTabBuilder): TerminalToolWindowTabBuilder = try {
        TerminalToolWindowTabBuilder::class.java
            .getMethod("restoreOnProjectReopen", Boolean::class.javaPrimitiveType)
            .invoke(builder, false) as? TerminalToolWindowTabBuilder ?: builder
    } catch (e: Exception) {
        thisLogger().debug("restoreOnProjectReopen is unavailable", e)
        builder
    }

    private fun tabsChanged() {
        if (!project.isDisposed) project.messageBus.syncPublisher(SessionTabsListener.TOPIC).tabsChanged()
    }

    private fun isAlive(tab: TerminalToolWindowTab): Boolean = try {
        tab.view.coroutineScope.isActive
    } catch (_: Throwable) {
        false
    }

    private fun workDirFor(s: SessionSummary): String? {
        // Корень — по файлу сессии: в режиме «все проекты» она может лежать в другом окружении (WSL)
        val root = s.file?.let(CcData::pathsOfFile) ?: CcData.pathsFor(project)
        return s.cwd?.let { root.toHost(it) } ?: project.basePath
    }

    private fun tabTitle(t: String, provider: String = "Claude") = "$provider · " + SessionSummary.oneLine(t, 32)

    private class CodexTab(val launcher: TerminalLauncher, val tab: TerminalToolWindowTab, val file: VirtualFile?, val done: Job)

    companion object {
        private val pendingCodex = PendingCodexTabs<CodexTab>()
        const val TERMINAL_TOOL_WINDOW_ID = "Terminal"
        private const val PROCESS_EXIT_GRACE_MS = 1500L
        private const val CLOSE_TIMEOUT_MS = 15_000L
        private const val TERMINAL_VIEW_FILE_CLASS = "com.intellij.terminal.frontend.editor.TerminalViewVirtualFile"
        fun get(project: Project): TerminalLauncher = project.service()
    }
}

/** События могут прийти ещё до регистрации вкладки. Учитываем только отправленную команду. */
internal class CodexCommandWatch(private val command: String, tab: Job) {
    val confirmed = CompletableDeferred<Unit>()
    val done = CompletableDeferred<Unit>(tab)

    fun started(text: String?) {
        if (text?.trim() == command) confirmed.complete(Unit)
    }

    fun finished(text: String?) {
        if (text?.trim() == command) done.complete(Unit)
    }
}

/** Вкладки сессий, открытые плагином, появились или закрылись. Может прийти не на EDT. */
fun interface SessionTabsListener {
    fun tabsChanged()

    companion object {
        @JvmField
        @Topic.ProjectLevel
        val TOPIC: Topic<SessionTabsListener> = Topic.create("CC Sessions terminal tabs", SessionTabsListener::class.java)
    }
}
