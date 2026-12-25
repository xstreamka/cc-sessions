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
import com.intellij.util.concurrency.AppExecutorUtil
import dev.xstreamka.ccsessions.core.ChatAgent
import dev.xstreamka.ccsessions.core.ChatItem
import dev.xstreamka.ccsessions.core.ChatLaunch
import dev.xstreamka.ccsessions.core.ChatState
import dev.xstreamka.ccsessions.core.liveOverlay
import dev.xstreamka.ccsessions.core.LiveState
import dev.xstreamka.ccsessions.core.LiveStatus
import dev.xstreamka.ccsessions.core.ChatPhase
import dev.xstreamka.ccsessions.core.CodexAcpLauncher
import dev.xstreamka.ccsessions.core.CodexChatSession
import dev.xstreamka.ccsessions.core.CodexIds
import dev.xstreamka.ccsessions.core.SessionMeta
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

    fun open(
        s: SessionSummary?, alias: String?, fork: Boolean, skip: (() -> Boolean)?,
        agent: ChatAgent = s?.let { ChatAgent.forId(it.id) } ?: ChatAgent.CODEX,
    ) {
        ApplicationManager.getApplication().invokeLater({
            if (!agent.enabled() || skip?.invoke() == true || CcOpenTabs.ifCreated(project)?.isClosing() == true) return@invokeLater
            if (s != null) {
                if (agent != ChatAgent.forId(s.id) || !CodexIds.validUuid(s.nativeId) || SessionActions.deleting(s.id)) return@invokeLater
                if (!fork && TerminalLauncher.get(project).focus(s.id)) return@invokeLater
            }
            val file = CodexChatFile(project, s, alias, fork, agent)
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
        file.clearActivity()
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
        files.forEach { it.clearActivity(); it.session.close() }
        files.clear()
    }

    companion object {
        fun get(project: Project): CodexChats = project.service()
        fun find(project: Project, id: String): CodexChatFile? =
            if (!project.isDisposed) project.serviceIfCreated<CodexChats>()?.find(id) else null
    }
}

private fun ChatAgent.enabled(): Boolean = when (this) {
    ChatAgent.CODEX -> CcSettings.get().codexEnabled
    ChatAgent.CLAUDE -> CcSettings.get().claudeEnabled
}

internal class CodexChatFile(
    val project: Project,
    private val source: SessionSummary?,
    alias: String?,
    private val fork: Boolean,
    val agent: ChatAgent,
) {
    private val panels = mutableSetOf<CodexChatPanel>()
    private val scheduled = AtomicBoolean()
    private val pool = AppExecutorUtil.getAppScheduledExecutorService()
    private var started = false
    private var recorded: String? = null
    private var activity: LiveStatus? = null
    private var approval: String? = null
    @Volatile private var withoutHooks = false
    val editorFile = link.create(tabTitle(agent, alias ?: source?.title), this)

    private val preferences = service<CodexChatPreferences>()
    val session = CodexChatSession(
        pool, ::startAdapter, source?.nativeId, fork, preferences, agent, ::scheduleRender,
    )
    val sessionId: String? get() = session.sessionId?.let(agent::sessionKey)

    fun focus() = OpenFileDescriptor(project, editorFile).navigate(true)

    /** Все обращения к диску и запуск адаптера выполняются вне EDT. */
    private fun startAdapter(): ChatLaunch {
        check(!project.isDisposed && agent.enabled()) { agent.message("chat.disabled") }
        check(TrustedProjects.isProjectTrusted(project)) { CcBundle.message("chat.untrusted") }
        val base = checkNotNull(project.basePath) { agent.message("chat.noDirectory") }
        val paths = if (source == null) {
            CcData.pathsFor(project).also {
                check(it.isWsl || WslPaths.parse(base) == null) { agent.message("chat.noDirectory") }
            }
        } else checkNotNull(source.file?.let(CcData::pathsOfFile)) { agent.message("chat.noDirectory") }
        val cwd = source?.cwd?.takeIf { it.isNotBlank() } ?: paths.toClaude(base)
        val st = CcSettings.get()
        val projectRoot = if (paths.wsl?.distro.equals(WslPaths.parse(base)?.distro, ignoreCase = true)) {
            paths.toClaude(base)
        } else cwd
        val builder = CodexAcpLauncher.builder(
            PathManager.getSystemDir(),
            if (agent == ChatAgent.CLAUDE) st.claudeAdapter.orEmpty() else st.codexAdapter.orEmpty(),
            if (agent == ChatAgent.CLAUDE) st.claudeCommand.orEmpty() else st.codexCommand.orEmpty(),
            paths, cwd, projectRoot = projectRoot, agent = agent,
        )
        withoutHooks = agent == ChatAgent.CLAUDE && !HookInstaller.isInstalled(paths)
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
            if (panels.isEmpty() && !FileEditorManager.getInstance(project).isFileOpen(editorFile)) {
                project.serviceIfCreated<CodexChats>()?.remove(this)
            }
        }, project.disposed)
    }

    fun close(): Boolean {
        val manager = FileEditorManager.getInstance(project)
        if (manager.isFileOpen(editorFile)) manager.closeFile(editorFile)
        if (manager.isFileOpen(editorFile)) return false
        project.serviceIfCreated<CodexChats>()?.remove(this)
        return true
    }

    fun openTranscript() {
        val id = sessionId ?: source?.id ?: return
        if (!project.isDisposed) TranscriptEditorProvider.open(project, id)
    }

    /** На ошибке даём явный выход в терминал. Повторный запуск агента только по выбору пользователя. */
    fun useTerminal() {
        if (session.busy() || session.heldByAnotherClient() || project.isDisposed || !agent.enabled()) return
        val active = sessionId?.let { id ->
            val known = if (agent == ChatAgent.CLAUDE) SessionsService.get(project).find(id) else CcData.codexSummary(id)
            known ?: source?.copy(id = id) ?: SessionSummary(id, cwd = session.cwd)
        }
        if (!close()) return
        val launcher = TerminalLauncher.get(project)
        when {
            active != null -> launcher.resume(active, SessionsService.get(project).meta[active.id]?.alias, chat = false)
            source == null && agent == ChatAgent.CLAUDE -> launcher.newSession(null, chat = false)
            source == null -> launcher.newCodexSession(chat = false)
            fork -> launcher.fork(source, null, chat = false)
            else -> launcher.resume(source, null, chat = false)
        }
    }

    private fun updateActivity(id: String, state: ChatState) {
        val status = state.liveOverlay(withoutHooks) ?: return clearActivity()
        if (activity == status && approval == state.permission?.id) return
        val now = System.currentTimeMillis()
        val message = if (status == LiveStatus.IDLE && activity?.active == true) {
            (state.items.lastOrNull() as? ChatItem.Message)?.takeUnless { it.user }?.text?.take(240)
        } else null
        activity = status
        approval = state.permission?.id
        LiveStatusService.get().chatActivity(id, LiveState(id, status, now, now,
            cwd = session.cwd, tool = state.permission?.let { SessionSummary.oneLine(it.title, 120) },
            lastMessage = message, error = state.error))
    }

    fun clearActivity() {
        if (activity == null) return
        activity = null
        approval = null
        sessionId?.let { ApplicationManager.getApplication().serviceIfCreated<LiveStatusService>()?.chatActivity(it, null) }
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
                    if (agent == ChatAgent.CLAUDE) preferences.rememberClaudeChat(id)
                    CcOpenTabs.getIfAlive(project)?.sessionOpened(id, chat = true)
                    CodexChats.get(project).changed()
                    val service = SessionsService.get(project)
                    if (agent == ChatAgent.CLAUDE && !fork && source != null) {
                        val row = SessionRow(source, service.meta[id] ?: SessionMeta(), null)
                        if (row.archived) SessionActions.unarchive(project, row)
                    }
                    service.requestRefresh()
                }
                if (id != null) updateActivity(id, state)
                updateTitle()
                panels.forEach { it.render(state) }
            }, project.disposed)
        }, 35, TimeUnit.MILLISECONDS)
    }

    fun updateTitle() {
        val id = sessionId ?: return
        val service = SessionsService.get(project)
        val next = tabTitle(agent, service.meta[id]?.alias ?: service.find(id)?.title ?: session.title() ?: source?.title)
        if (next != editorFile.name) {
            editorFile.updateTabName(next)
            FileEditorManager.getInstance(project).updateFilePresentation(editorFile)
        }
    }

    companion object {
        private val link = EditorFileLink<CodexChatFile>("cc.sessions.chat")
        fun from(file: VirtualFile) = link.find(file)?.takeIf { it.editorFile === file }

        private fun tabTitle(agent: ChatAgent, title: String?) = "${agent.label} · " + SessionSummary.oneLine(
            title?.takeIf { it.isNotBlank() } ?: CcBundle.message("chat.new"), 40,
        ).replace('/', '∕')
    }
}

class CodexChatIconProvider : FileIconProvider, DumbAware {
    override fun getIcon(file: VirtualFile, flags: Int, project: Project?) =
        CodexChatFile.from(file)?.let { if (it.agent == ChatAgent.CLAUDE) CcIcons.Claude else CcIcons.Codex }
}

class CodexChatEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = CodexChatFile.from(file)?.project === project
    override fun acceptRequiresReadAction() = false
    override fun getEditorTypeId() = "cc-sessions-codex-chat"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = CodexChatEditor(requireNotNull(CodexChatFile.from(file)))
}

private class CodexChatEditor(private val file: CodexChatFile) : UserDataHolderBase(), FileEditor {
    private val chat = file.session
    private val panel: CodexChatPanel = CodexChatPanel(
        onSend = { text, images -> chat.send(text, images).also { sync() } },
        onStop = { chat.stop(shownTurn()); sync() },
        onConfigure = { key, value -> chat.configure(key, value); sync() },
        onAnswer = { id, choice -> chat.answer(id, choice); sync() },
        onRetry = { chat.start(); sync() },
        onTerminal = file::useTerminal,
        onRefreshUsage = chat::refreshUsage,
        onTranscript = file::openTranscript,
        onCommands = chat::setCommandsVisible,
        agent = file.agent,
        onEnqueue = { text, images, urgent -> chat.enqueue(text, images, urgent, shownTurn()).also { sync() } },
        onSendQueued = { id -> chat.sendQueued(id, shownTurn()); sync() },
        onRemoveQueued = { id -> chat.removeQueued(id); sync() },
        onQuestion = { id, answers -> chat.answerQuestion(id, answers).also { sync() } },
    )
    private fun shownTurn(): Long = panel.shownTurn
    private fun sync() = panel.render(chat.state())
    init {
        Disposer.register(this, panel)
        file.attach(panel)
    }
    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent = panel.preferredFocus
    override fun getName() = file.agent.label
    override fun getFile(): VirtualFile = file.editorFile
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() = file.detach(panel)
}
