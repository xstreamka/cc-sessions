package dev.xstreamka.ccsessions.ide

import com.google.gson.JsonParser
import com.intellij.ide.BrowserUtil
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.colors.EditorColorsManager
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
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.util.text.StringUtil
import com.intellij.notification.NotificationType
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBFont
import dev.xstreamka.ccsessions.core.CodexIds
import dev.xstreamka.ccsessions.core.CodexParser
import dev.xstreamka.ccsessions.core.LiveStatus
import dev.xstreamka.ccsessions.core.MarkdownExport
import dev.xstreamka.ccsessions.core.SessionMeta
import dev.xstreamka.ccsessions.core.SessionSummary
import dev.xstreamka.ccsessions.core.Transcript
import dev.xstreamka.ccsessions.core.TranscriptHtml
import dev.xstreamka.ccsessions.core.TranscriptParser
import dev.xstreamka.ccsessions.core.jsonString
import dev.xstreamka.ccsessions.core.transcriptTitle
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.network.CefRequest
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent
import javax.swing.JPanel

/** Для Codex сохраняем имя из session_index.jsonl и путь к rollout для действий на панели редактора. */
internal fun parseTranscriptForView(
    sessionId: String, lines: Sequence<String>, size: Long, source: SessionSummary?, path: Path? = source?.file,
): Transcript {
    if (!CodexIds.isCodex(sessionId)) {
        val result = TranscriptParser.parse(sessionId, lines, size)
        return result.copy(summary = result.summary.copy(file = path))
    }
    require(source != null && source.id == sessionId)
    return CodexParser.parse(sessionId, lines).copy(summary = source)
}

/** Виртуальный файл-«вкладка» транскрипта; один экземпляр на сессию, чтобы не открывать дубликаты. */
class TranscriptVirtualFile(val sessionId: String, title: String) :
    LightVirtualFile(tabName(sessionId, title)) {
    @Volatile private var updatedName: String? = null

    init {
        isWritable = false
    }

    // Вкладка доступна только для чтения. Меняем подпись, не переименовывая файл через VFS.
    override fun getName(): String = updatedName ?: super.getName()

    fun updateTitle(project: Project, title: String) {
        val next = tabName(sessionId, title)
        if (next == name) return
        updatedName = next
        FileEditorManager.getInstance(project).updateFilePresentation(this)
    }

    companion object {
        fun tabName(sessionId: String, title: String) = CcBundle.message(
            "transcript.tab.title", SessionSummary(sessionId).providerName, SessionSummary.oneLine(title, 40).replace('/', '∕'),
        )
    }
}

class TranscriptEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is TranscriptVirtualFile
    override fun acceptRequiresReadAction() = false
    override fun createEditor(project: Project, file: VirtualFile): FileEditor {
        CcLanguage.install()
        return TranscriptEditor(project, file as TranscriptVirtualFile)
    }
    override fun getEditorTypeId() = "cc-sessions-transcript"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR

    companion object {
        private val files = ConcurrentHashMap<String, TranscriptVirtualFile>()

        /** Только снимки в памяти. Вкладка может остаться открытой после отключения показа всех проектов. */
        internal fun indexedSummary(project: Project, sessionId: String): SessionSummary? =
            SessionsService.get(project).find(sessionId) ?: if (CodexIds.isCodex(sessionId)) CcData.codexSummary(sessionId) else null

        fun open(project: Project, sessionId: String) {
            if (!CcSettings.enabled(sessionId)) return
            val s = indexedSummary(project, sessionId)
            val alias = SessionsService.get(project).meta[sessionId]?.alias
            val title = s?.transcriptTitle(alias) ?: alias ?: CodexIds.native(sessionId).take(8)
            val file = files.compute(sessionId) { _, old -> if (old != null && old.isValid) old else TranscriptVirtualFile(sessionId, title) }!!
            if (CodexIds.isCodex(sessionId)) file.updateTitle(project, title)
            OpenFileDescriptor(project, file).navigate(true)
        }

        /** Для Codex разрешён только файл из индекса. Пути из live-событий и имя файла Claude здесь не подходят. */
        internal fun codexSource(project: Project, sessionId: String): SessionSummary? =
            indexedSummary(project, sessionId)?.takeIf { s ->
                s.file?.let { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(it) } == true
            }

        /**
         * Файл транскрипта сессии [sessionId]: из индекса проекта, по live-статусу или в каталогах всех проектов
         * (сессия из другого проекта). Общий для вкладки транскрипта и восстановления ([CcRestore]); id может прийти
         * из workspace проекта — разделители путей и ведущую точку в нём не допускаем.
         */
        fun transcriptFile(project: Project, sessionId: String): Path? {
            if (CodexIds.isCodex(sessionId)) return codexSource(project, sessionId)?.file
            if (sessionId.isBlank() || sessionId.any { it == '/' || it == '\\' } || sessionId.startsWith(".")) return null
            SessionsService.get(project).find(sessionId)?.file?.takeIf(Files::isRegularFile)?.let { return it }
            LiveStatusService.get().state(sessionId)?.transcriptPath
                ?.let { p -> runCatching { Paths.get(CcData.pathsFor(project).toHost(p)) }.getOrNull() }
                ?.takeIf { it.fileName?.toString() == "$sessionId.jsonl" && Files.isRegularFile(it) }
                ?.let { return it }
            return CcData.allPaths().asSequence().flatMap { r ->
                // Недоступный корень WSL пропускаем, а не роняем поиск
                try {
                    r.allProjectDirs()
                } catch (e: Exception) {
                    if (e is ControlFlowException) throw e
                    logger<TranscriptEditor>().debug("cannot list project dirs of ${r.configDir}", e)
                    emptyList()
                }
            }.map { it.resolve("$sessionId.jsonl") }.firstOrNull(Files::isRegularFile)
        }

        /** Закрыть вкладку транскрипта сессии, если она открыта (вызывать на EDT). */
        fun close(project: Project, sessionId: String) {
            val file = files[sessionId] ?: return
            val fem = FileEditorManager.getInstance(project)
            if (fem.isFileOpen(file)) fem.closeFile(file)
        }
    }
}

class TranscriptEditor(
    private val project: Project,
    private val file: TranscriptVirtualFile,
) : UserDataHolderBase(), FileEditor {

    private val sessionId = file.sessionId
    private val isCodex = CodexIds.isCodex(sessionId)
    private val renderer = TranscriptHtml()
    private val root = object : JPanel(BorderLayout()), UiDataProvider {
        override fun uiDataSnapshot(sink: DataSink) {
            val svc = SessionsService.get(project)
            if (!CcSettings.enabled(sessionId)) return
            val s = lastTranscript?.summary ?: TranscriptEditorProvider.indexedSummary(project, sessionId) ?: return
            sink[SessionRow.KEY] = SessionRow(s, svc.meta[sessionId] ?: SessionMeta(), LiveStatusService.get().state(sessionId))
        }
    }
    private val browser: JBCefBrowser? = if (JBCefApp.isSupported()) JBCefBrowser() else null
    private val query: JBCefJSQuery? = if (isCodex) null else browser?.let { JBCefJSQuery.create(it as JBCefBrowserBase) }
    private val fallback = JBTextArea().apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
    private val loading = AtomicBoolean(false)
    private val pending = AtomicBoolean(false)
    private val pendingFull = AtomicBoolean(false)
    @Volatile private var loaded = false
    @Volatile private var lastTranscript: Transcript? = null
    private var lastSize = -1L

    init {
        val group = DefaultActionGroup(
            SessionActions.Resume(closeTranscript = true),
            SessionActions.Fork(),
            Separator.getInstance(),
            SessionActions.Rename(),
            SessionActions.ToggleFavorite(),
            SessionActions.ExportMarkdown(),
            SessionActions.OpenRawJsonl(),
        )
        val toolbar = ActionManager.getInstance().createActionToolbar("CcTranscriptToolbar", group, true)
        toolbar.targetComponent = root
        root.add(toolbar.component, BorderLayout.NORTH)

        if (browser != null) {
            Disposer.register(this, browser)
            if (query != null) {
                Disposer.register(this, query)
                query.addHandler { payload: String -> openFileFromJs(payload); null }
                browser.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
                    override fun onLoadEnd(b: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                        if (frame.isMain) b.executeJavaScript(bridgeJs(), b.url, 0)
                    }
                }, browser.cefBrowser)
            }
            browser.jbCefClient.addRequestHandler(object : CefRequestHandlerAdapter() {
                override fun onBeforeBrowse(b: CefBrowser, frame: CefFrame, request: CefRequest, userGesture: Boolean, isRedirect: Boolean): Boolean {
                    val url = request.url ?: return false
                    if (userGesture && (url.startsWith("http://") || url.startsWith("https://"))) {
                        BrowserUtil.browse(url)
                        return true
                    }
                    return false
                }
            }, browser.cefBrowser)
            root.add(browser.component, BorderLayout.CENTER)
        } else {
            root.add(JBScrollPane(fallback), BorderLayout.CENTER)
        }

        val conn = project.messageBus.connect(this)
        conn.subscribe(SessionsListener.TOPIC, object : SessionsListener {
            override fun sessionUpdated(summary: SessionSummary) {
                if (summary.id == sessionId) reload(full = false)
            }

            override fun metaChanged() {
                if (isCodex) {
                    updateTabTitle()
                    if (browser == null) reload(full = true)
                }
                updateHeader()
            }
        })
        ApplicationManager.getApplication().messageBus.connect(this).apply {
            subscribe(LiveStatusListener.TOPIC, LiveStatusListener { states, _ ->
                // Сессия другого проекта не попадает в sessionUpdated текущего проекта.
                if (isCodex && CcSettings.enabled(sessionId)) {
                    val current = TranscriptEditorProvider.indexedSummary(project, sessionId)
                    if (current != null && current != lastTranscript?.summary) reload(full = false)
                }
                if (states.containsKey(sessionId) || isCodex) updateHeader()
            })
            subscribe(LafManagerListener.TOPIC, LafManagerListener { reload(full = true) })
            subscribe(CcLanguageListener.TOPIC, CcLanguageListener { reload(full = true) })
        }
        reload(full = true)
    }

    private fun reload(full: Boolean) {
        if (project.isDisposed || !CcSettings.enabled(sessionId)) return
        if (!loading.compareAndSet(false, true)) {
            if (full) pendingFull.set(true)
            pending.set(true) // догоним после текущей загрузки
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val source = if (isCodex) {
                    TranscriptEditorProvider.codexSource(project, sessionId) ?: return@executeOnPooledThread
                } else null
                val path = source?.file ?: TranscriptEditorProvider.transcriptFile(project, sessionId) ?: return@executeOnPooledThread
                val size = Files.size(path)
                if (!full && size == lastSize && (source == null || source == lastTranscript?.summary)) return@executeOnPooledThread
                val reader = if (isCodex) Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).bufferedReader()
                    else Files.newBufferedReader(path)
                val t = reader.useLines { parseTranscriptForView(sessionId, it, size, source, path) }
                lastSize = size
                lastTranscript = t
                if (isCodex) ApplicationManager.getApplication().invokeLater({ updateTabTitle() }, project.disposed)
                val opts = options()
                if (browser == null) {
                    val md = MarkdownExport.export(t, meta().alias)
                    ApplicationManager.getApplication().invokeLater { fallback.text = md }
                    return@executeOnPooledThread
                }
                if (full || !loaded) {
                    val document = renderer.document(t, opts)
                    val html = if (query == null) document else document.replace("</head>", "<script>${bridgeJs()}</script></head>")
                    ApplicationManager.getApplication().invokeLater {
                        if (!browser.isDisposed) browser.loadHTML(html)
                        loaded = true
                    }
                } else {
                    val js = "window.ccUpdate && window.ccUpdate(${jsonString(renderer.header(t.summary, opts))}, ${jsonString(renderer.items(t))});"
                    browser.cefBrowser.executeJavaScript(js, browser.cefBrowser.url, 0)
                }
            } catch (e: Exception) {
                thisLogger().warn("cannot render transcript $sessionId", e)
            } finally {
                loading.set(false)
                if (pending.getAndSet(false) && !project.isDisposed) reload(full = pendingFull.getAndSet(false))
            }
        }
    }

    private fun updateTabTitle() {
        val s = lastTranscript?.summary ?: return
        file.updateTitle(project, s.transcriptTitle(meta().alias))
    }

    private fun updateHeader() {
        val t = lastTranscript ?: return
        val b = browser ?: return
        if (!loaded) return
        val js = "window.ccHeader && window.ccHeader(${jsonString(renderer.header(t.summary, options()))});"
        b.cefBrowser.executeJavaScript(js, b.cefBrowser.url, 0)
    }

    private fun meta(): SessionMeta = SessionsService.get(project).meta[sessionId] ?: SessionMeta()

    private fun options(): TranscriptHtml.Options {
        val scale = JBUIScale.scale(1f).takeIf { it > 0 } ?: 1f
        val css = javaClass.getResource("/viewer/viewer.css")?.readText().orEmpty()
        val js = javaClass.getResource("/viewer/viewer.js")?.readText().orEmpty()
        val editorFont = EditorColorsManager.getInstance().globalScheme.editorFontName
        val live = LiveStatusService.get().state(sessionId)?.takeIf { it.effectiveStatus() != LiveStatus.ENDED }?.describe()
        return TranscriptHtml.Options(
            dark = !JBColor.isBright(),
            css = css,
            js = js,
            alias = meta().alias,
            live = live,
            fontFamily = "'" + JBFont.label().family + "', system-ui, sans-serif",
            monoFamily = "'$editorFont', 'JetBrains Mono', monospace",
            fontSize = (JBFont.label().size2D / scale).toInt().coerceIn(10, 24),
        )
    }

    private fun bridgeJs(): String {
        val q = query ?: return ""
        return "window.ccBridge = function(p) { ${q.inject("p")} };"
    }

    /** Клик по пути файла в транскрипте → открыть в редакторе IDE. */
    private fun openFileFromJs(payload: String) {
        try {
            val o = JsonParser.parseString(payload).asJsonObject
            val raw = o.get("file")?.asString ?: return
            val line = o.get("line")?.asString?.toIntOrNull()
            // Корень — по файлу сессии (в режиме «все проекты» она может быть из другого окружения)
            val paths = lastTranscript?.summary?.file?.let(CcData::pathsOfFile) ?: CcData.pathsFor(project)
            val path = if (paths.isWsl) {
                // Пути в транскрипте — Linux-пути дистрибутива; cwd из сессии в форме Claude, basePath уже путь IDE
                val cwdHost = lastTranscript?.summary?.cwd?.let(paths::toHost) ?: project.basePath
                when {
                    raw.startsWith("~/") -> Paths.get(paths.toHost(paths.wsl!!.home.trimEnd('/') + "/" + raw.removePrefix("~/")))
                    raw.startsWith("/") -> Paths.get(paths.toHost(raw))
                    Paths.get(raw).isAbsolute -> Paths.get(raw) // путь Windows — как есть
                    cwdHost != null -> Paths.get(cwdHost).resolve(raw)
                    else -> return
                }.normalize()
            } else {
                val cwd = lastTranscript?.summary?.cwd ?: project.basePath
                when {
                    raw.startsWith("~/") -> Paths.get(System.getProperty("user.home"), raw.removePrefix("~/"))
                    Paths.get(raw).isAbsolute -> Paths.get(raw)
                    cwd != null -> Paths.get(cwd).resolve(raw)
                    else -> return
                }.normalize()
            }
            ApplicationManager.getApplication().invokeLater {
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                if (vf == null) {
                    CcData.notify(project, CcBundle.message("notify.fileNotFound"), StringUtil.escapeXmlEntities(path.toString()), NotificationType.WARNING)
                    return@invokeLater
                }
                OpenFileDescriptor(project, vf, ((line ?: 1) - 1).coerceAtLeast(0), 0).navigate(true)
            }
        } catch (e: Exception) {
            thisLogger().debug(e)
        }
    }

    override fun getComponent(): JComponent = root
    override fun getPreferredFocusedComponent(): JComponent? = browser?.component ?: fallback
    override fun getName() = CcBundle.message("transcript.editor.name")
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}
}
