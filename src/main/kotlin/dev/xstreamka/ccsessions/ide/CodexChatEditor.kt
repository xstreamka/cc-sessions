package dev.xstreamka.ccsessions.ide

import com.intellij.ide.FileIconProvider
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import dev.xstreamka.ccsessions.core.ChatLaunch
import dev.xstreamka.ccsessions.core.ChatPermission
import dev.xstreamka.ccsessions.core.LiveState
import dev.xstreamka.ccsessions.core.LiveStatus
import dev.xstreamka.ccsessions.core.ChatPhase
import dev.xstreamka.ccsessions.core.CodexAcpLauncher
import dev.xstreamka.ccsessions.core.CodexChatSession
import dev.xstreamka.ccsessions.core.CodexIds
import dev.xstreamka.ccsessions.core.SessionSummary
import dev.xstreamka.ccsessions.core.WslPaths
import java.beans.PropertyChangeListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent

/** Один процесс на чат, в том числе когда пользователь делит редактор на два окна. */
@Service(Service.Level.PROJECT)
internal class CodexChats(private val project: Project) : Disposable {
    private val files = ConcurrentHashMap.newKeySet<CodexChatFile>()

    init {
        project.messageBus.connect(this).subscribe(SessionsListener.TOPIC, object : SessionsListener {
            override fun metaChanged() = files.forEach { it.updateTitle() }
            override fun sessionsChanged(sessions: List<SessionSummary>) = files.forEach { it.updateTitle() }
        })
    }

    fun find(id: String) = files.firstOrNull { it.sessionId == id }

    fun open(s: SessionSummary?, alias: String?, fork: Boolean, skip: (() -> Boolean)?) {
        ApplicationManager.getApplication().invokeLater({
            if (!CcSettings.get().codexEnabled || skip?.invoke() == true || CcOpenTabs.ifCreated(project)?.isClosing() == true) return@invokeLater
            if (s != null) {
                if (!s.isCodex || CodexSessionDeletion.inProgress(s.id)) return@invokeLater
                if (!fork && TerminalLauncher.get(project).focus(s.id)) return@invokeLater
            }
            val file = CodexChatFile(project, s, alias, fork)
            files.add(file)
            try {
                file.focus()
                changed()
            } catch (e: Throwable) {
                remove(file)
                throw e
            }
        }, project.disposed)
    }

    fun remove(file: CodexChatFile) {
        if (!files.remove(file)) return
        val id = file.sessionId
        file.clearApproval()
        file.session.close()
        if (!project.isDisposed) {
            if (id != null) CcOpenTabs.ifCreated(project)?.sessionClosed(id) {
                project.serviceIfCreated<TerminalLauncher>()?.hasOpenTab(id) == true
            }
            changed()
        }
    }

    fun changed() {
        if (!project.isDisposed) project.messageBus.syncPublisher(SessionTabsListener.TOPIC).tabsChanged()
    }

    override fun dispose() {
        files.forEach { it.clearApproval(); it.session.close() }
        files.clear()
    }

    companion object {
        fun get(project: Project): CodexChats = project.service()
        fun find(project: Project, id: String): CodexChatFile? =
            if (CodexIds.isCodex(id) && !project.isDisposed) project.serviceIfCreated<CodexChats>()?.find(id) else null
    }
}

internal class CodexChatFile(
    val project: Project,
    private val source: SessionSummary?,
    alias: String?,
    private val fork: Boolean,
) : LightVirtualFile(tabTitle(alias ?: source?.title)) {
    private val panels = mutableSetOf<CodexChatPanel>()
    private val scheduled = AtomicBoolean()
    private val pool = AppExecutorUtil.getAppScheduledExecutorService()
    private var started = false
    private var recorded: String? = null
    private var approval: String? = null
    @Volatile private var caption: String? = null

    val session = CodexChatSession(
        pool, ::startAdapter, source?.nativeId, fork, service<CodexChatPreferences>(), ::scheduleRender,
    )
    val sessionId: String? get() = session.sessionId?.let(CodexIds::key)

    init { isWritable = false }

    override fun getName() = caption ?: super.getName()
    fun focus() = OpenFileDescriptor(project, this).navigate(true)

    /** Все обращения к диску и запуск адаптера выполняются вне EDT. */
    private fun startAdapter(): ChatLaunch {
        check(!project.isDisposed && CcSettings.get().codexEnabled) { CcBundle.message("chat.disabled") }
        check(TrustedProjects.isProjectTrusted(project)) { CcBundle.message("chat.untrusted") }
        val base = checkNotNull(project.basePath) { CcBundle.message("chat.noDirectory") }
        val paths = if (source == null) {
            CcData.pathsFor(project).also {
                check(it.isWsl || WslPaths.parse(base) == null) { CcBundle.message("chat.noDirectory") }
            }
        } else checkNotNull(source.file?.let(CcData::pathsOfFile)) { CcBundle.message("chat.noDirectory") }
        val cwd = source?.cwd?.takeIf { it.isNotBlank() } ?: paths.toClaude(base)
        val st = CcSettings.get()
        val projectRoot = if (paths.wsl?.distro.equals(WslPaths.parse(base)?.distro, ignoreCase = true)) {
            paths.toClaude(base)
        } else cwd
        val builder = CodexAcpLauncher.builder(
            PathManager.getSystemDir(), st.codexAdapter.orEmpty(), st.codexCommand.orEmpty(), paths, cwd,
            projectRoot = projectRoot,
        )
        return ChatLaunch(builder.start(), cwd)
    }

    fun attach(panel: CodexChatPanel) {
        panels.add(panel)
        panel.render(session.state())
        if (!started) {
            started = true
            session.start()
        }
    }

    fun detach(panel: CodexChatPanel) {
        panels.remove(panel)
        // При переносе редактора в другую группу сначала закрывается прежнее представление.
        ApplicationManager.getApplication().invokeLater({
            if (panels.isEmpty() && !FileEditorManager.getInstance(project).isFileOpen(this)) {
                project.serviceIfCreated<CodexChats>()?.remove(this)
            }
        }, project.disposed)
    }

    fun close(): Boolean {
        val manager = FileEditorManager.getInstance(project)
        if (manager.isFileOpen(this)) manager.closeFile(this)
        if (manager.isFileOpen(this)) return false
        project.serviceIfCreated<CodexChats>()?.remove(this)
        return true
    }

    fun openTranscript() {
        val id = sessionId ?: source?.id ?: return
        if (!project.isDisposed) TranscriptEditorProvider.open(project, id)
    }

    /** На ошибке даём явный выход в терминал. Повторный запуск агента только по выбору пользователя. */
    fun useTerminal() {
        if (session.busy() || project.isDisposed || !CcSettings.get().codexEnabled) return
        val active = sessionId?.let { id ->
            CcData.codexSummary(id) ?: source?.copy(id = id) ?: SessionSummary(id, cwd = session.cwd)
        }
        if (!close()) return
        val launcher = TerminalLauncher.get(project)
        when {
            active != null -> launcher.resume(active, SessionsService.get(project).meta[active.id]?.alias, chat = false)
            source == null -> launcher.newCodexSession(chat = false)
            fork -> launcher.fork(source, null, chat = false)
            else -> launcher.resume(source, null, chat = false)
        }
    }

    /** В журнале CLI запрос разрешения может появиться с задержкой или отсутствовать. */
    private fun showApproval(id: String, request: ChatPermission?) {
        if (approval == request?.id) return
        if (request == null) return clearApproval()
        approval = request.id
        val now = System.currentTimeMillis()
        val cwd = source?.cwd ?: project.basePath?.let { CcData.pathsFor(project).toClaude(it) }
        LiveStatusService.get().chatApproval(id, LiveState(id, LiveStatus.WAITING_PERMISSION, now, now,
            cwd = cwd, tool = SessionSummary.oneLine(request.title, 120)))
    }

    fun clearApproval() {
        if (approval == null) return
        approval = null
        sessionId?.let { ApplicationManager.getApplication().serviceIfCreated<LiveStatusService>()?.chatApproval(it, null) }
    }

    private fun scheduleRender() {
        if (project.isDisposed || !scheduled.compareAndSet(false, true)) return
        pool.schedule({
            ApplicationManager.getApplication().invokeLater({
                scheduled.set(false)
                if (panels.isEmpty()) return@invokeLater
                val state = session.state()
                val id = sessionId
                if (id != null && id != recorded && state.phase != ChatPhase.CONNECTING && state.phase != ChatPhase.FAILED) {
                    recorded = id
                    CcOpenTabs.getIfAlive(project)?.sessionOpened(id, chat = true)
                    CodexChats.get(project).changed()
                    SessionsService.get(project).requestRefresh()
                }
                if (id != null) showApproval(id, state.permission)
                updateTitle()
                panels.forEach { it.render(state) }
            }, project.disposed)
        }, 35, TimeUnit.MILLISECONDS)
    }

    fun updateTitle() {
        val id = sessionId ?: return
        val service = SessionsService.get(project)
        val next = tabTitle(service.meta[id]?.alias ?: service.find(id)?.title ?: session.title() ?: source?.title)
        if (next != name) {
            caption = next
            FileEditorManager.getInstance(project).updateFilePresentation(this)
        }
    }

    companion object {
        private fun tabTitle(title: String?) = "Codex · " + SessionSummary.oneLine(
            title?.takeIf { it.isNotBlank() } ?: CcBundle.message("chat.new"), 40,
        ).replace('/', '∕')
    }
}

class CodexChatIconProvider : FileIconProvider, DumbAware {
    override fun getIcon(file: VirtualFile, flags: Int, project: Project?) =
        if (file is CodexChatFile) CcIcons.Codex else null
}

class CodexChatEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is CodexChatFile && file.project === project
    override fun acceptRequiresReadAction() = false
    override fun getEditorTypeId() = "cc-sessions-codex-chat"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = CodexChatEditor(file as CodexChatFile)
}

private class CodexChatEditor(private val file: CodexChatFile) : UserDataHolderBase(), FileEditor {
    private val chat = file.session
    private val panel: CodexChatPanel = CodexChatPanel(
        onSend = { text, images -> chat.send(text, images).also { sync() } },
        onStop = { chat.stop(); sync() },
        onConfigure = { key, value -> chat.configure(key, value); sync() },
        onAnswer = { id, choice -> chat.answer(id, choice); sync() },
        onRetry = { chat.start(); sync() },
        onTerminal = file::useTerminal,
        onRefreshUsage = chat::refreshUsage,
        onTranscript = file::openTranscript,
        onCommands = chat::setCommandsVisible,
    )
    private fun sync() = panel.render(chat.state())
    init {
        Disposer.register(this, panel)
        file.attach(panel)
    }
    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent = panel.preferredFocus
    override fun getName() = "Codex"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() = file.detach(panel)
}
