package dev.xstreamka.ccsessions.ide

import com.intellij.ide.BrowserUtil
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.xstreamka.ccsessions.core.ChatAgent
import dev.xstreamka.ccsessions.core.ChatHtml
import dev.xstreamka.ccsessions.core.ChatItem
import dev.xstreamka.ccsessions.core.jsonString
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.network.CefRequest
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Font
import java.util.concurrent.Future
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.Timer
import javax.swing.text.DefaultCaret
import javax.swing.text.PlainDocument

// Текст переписки и ввода крупнее подписей IDE. Значение задано до масштабирования интерфейса.
internal const val CHAT_FONT_DELTA = 2

/** Состояние очереди и компоненты принадлежат EDT. Разметку готовит один фоновый поток за раз. */
internal class CodexChatHistory(
    private val onCommands: (Boolean) -> Unit,
    private val agent: ChatAgent = ChatAgent.CODEX,
) : JPanel(CardLayout()), Disposable {
    private val cards get() = layout as CardLayout
    private val loader = CodexChatLoader(agent)
    private var connecting = true
    private var showCommands = false
    private var attempt = 0L
    private val app = ApplicationManager.getApplication()
    private var browser: JBCefBrowser? = null
    private var ready = false
    private var items: List<ChatItem> = emptyList()
    private var shown: ChatHtml.Page? = null
    private var dirty = false
    private var job: Future<*>? = null
    private val timer = Timer(80) { flush() }.apply { isRepeats = false }
    // Если браузер не смог выполнить скрипт, всё равно показываем переписку.
    private val firstPageTimeout = Timer(10_000) {
        if (!closed && !connecting && browser != null && loader.isVisible) useSwing()
    }.apply { isRepeats = false }
    @Volatile private var closed = false

    private val fallback by lazy {
        JBTextArea().apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            margin = JBUI.insets(12)
            font = Font(EditorColorsManager.getInstance().globalScheme.editorFontName, Font.PLAIN, JBFont.label().biggerOn(CHAT_FONT_DELTA.toFloat()).size)
            (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
        }
    }
    private val scroll by lazy { JBScrollPane(fallback) }
    private val commandButton by lazy {
        JButton().apply {
            isVisible = false
            addActionListener { if (!closed) onCommands(!showCommands) }
        }
    }

    init {
        CcLanguage.install()
        add(loader, LOADING)
        app.messageBus.connect(this).apply {
            subscribe(LafManagerListener.TOPIC, LafManagerListener { schedule() })
            subscribe(CcLanguageListener.TOPIC, CcLanguageListener {
                loader.refreshText()
                schedule()
            })
        }
        app.invokeLater { if (!closed) initializeHistory() }
    }

    private fun initializeHistory() {
        try {
            if (JBCefApp.isSupported()) createBrowser() else useSwing()
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            useSwing()
        } catch (_: LinkageError) {
            useSwing()
        }
    }

    private fun createBrowser() {
        val view = JBCefBrowser()
        browser = view
        Disposer.register(this, view)
        val events = JBCefJSQuery.create(view as JBCefBrowserBase)
        Disposer.register(view, events)
        events.addHandler { id: String ->
            app.invokeLater {
                if (!closed && browser === view) {
                    when (id) {
                        "ready:$attempt" -> if (!connecting) revealHistory()
                        "commands:show", "commands:hide" -> if (!connecting) onCommands(id == "commands:show")
                        else -> shown?.image(id)?.let { ChatImageViewer.open(this, it) }
                    }
                }
            }
            null
        }
        val bridge = "window.ccChatEvent = function(id) { ${events.inject("id")} };\n"
        val client = view.jbCefClient
        client.addRequestHandler(object : CefRequestHandlerAdapter() {
            private fun external(url: String, userGesture: Boolean, redirect: Boolean): Boolean {
                if (!closed && ChatHtml.canBrowse(url, userGesture, redirect)) {
                    app.invokeLater { if (!closed && browser === view) BrowserUtil.browse(url) }
                }
                return true
            }

            override fun onBeforeBrowse(
                b: CefBrowser, frame: CefFrame, request: CefRequest, userGesture: Boolean, isRedirect: Boolean,
            ): Boolean {
                if (closed || !frame.isMain) return true
                val url = request.url ?: return true
                if (url == PAGE_URL && !isRedirect) return false
                return external(url, userGesture, isRedirect)
            }

            override fun onOpenURLFromTab(b: CefBrowser, frame: CefFrame, url: String, userGesture: Boolean) =
                !frame.isMain || external(url, userGesture, redirect = false)
        }, view.cefBrowser)
        client.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onBeforePopup(b: CefBrowser, frame: CefFrame, url: String?, name: String?) = true
        }, view.cefBrowser)
        client.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(b: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                // У стартовой about:blank тоже бывает onLoadEnd. Ждём именно наш документ.
                if (frame.isMain && frame.url == PAGE_URL) app.invokeLater {
                    if (closed || browser !== view) return@invokeLater
                    shown = null
                    ready = true
                    schedule()
                }
            }

            override fun onLoadError(
                b: CefBrowser, frame: CefFrame, errorCode: CefLoadHandler.ErrorCode, errorText: String?, failedUrl: String?,
            ) {
                if (frame.isMain && failedUrl == PAGE_URL) app.invokeLater {
                    if (!closed && browser === view) useSwing()
                }
            }
        }, view.cefBrowser)
        add(view.component, HISTORY)
        val dark = !JBColor.isBright()
        app.executeOnPooledThread {
            val html = try {
                fun resource(name: String) = checkNotNull(javaClass.getResource("/chat/$name")).readText()
                ChatHtml.document(resource("history.css"), bridge + resource("history.js"), dark)
            } catch (e: Exception) {
                if (e is ControlFlowException) throw e
                null
            }
            app.invokeLater {
                if (closed || browser !== view || view.isDisposed) return@invokeLater
                if (html == null) useSwing() else view.loadHTML(html, PAGE_URL)
            }
        }
    }

    private fun revealHistory() {
        firstPageTimeout.stop()
        if (loader.isVisible) cards.show(this, HISTORY)
    }

    private fun useSwing() {
        firstPageTimeout.stop()
        val old = browser
        browser = null
        if (old != null) {
            remove(old.component)
            Disposer.dispose(old)
        }
        add(JPanel(BorderLayout()).apply {
            add(commandButton, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
        }, HISTORY)
        revalidate()
        repaint()
        ready = true
        shown = null
        schedule()
    }

    fun render(items: List<ChatItem>, connecting: Boolean, showCommands: Boolean) {
        if (closed) return
        this.items = items
        this.showCommands = showCommands
        if (connecting && !this.connecting) {
            attempt++
            firstPageTimeout.stop()
            cards.show(this, LOADING)
        }
        this.connecting = connecting
        schedule()
    }

    private fun schedule() {
        if (closed || connecting) return
        dirty = true
        // Не перезапускаем таймер на каждом токене, иначе непрерывный поток отложит показ до самого конца.
        if (ready && job == null && !timer.isRunning) timer.start()
    }

    private fun flush() {
        if (closed || connecting) return
        dirty = false
        val snapshot = items
        val expanded = showCommands
        val generation = attempt
        val onRendered = if (loader.isVisible) "window.ccChatEvent('ready:$generation');" else ""
        val previous = shown
        val view = browser
        val theme = if (view == null) "" else themeArguments()
        job = app.executeOnPooledThread {
            try {
                val page = ChatHtml.render(snapshot, previous, plain = view == null, showCommands = expanded, agent = agent)
                if (closed) return@executeOnPooledThread
                val update = if (view == null) {
                    val document = PlainDocument().apply { insertString(0, page.text(), null) }
                    val hasCommands = snapshot.any { it is ChatItem.Tool }
                    Runnable {
                        commandButton.isVisible = hasCommands
                        commandButton.text = CcBundle.message(if (expanded) "chat.commands.hideAll" else "chat.commands.showAll")
                        showText(document)
                    }
                } else {
                    val js = "window.ccHistory(${page.patch(previous)}, ${jsonString(page.language)}, $theme);$onRendered"
                    Runnable { if (!view.isDisposed) view.cefBrowser.executeJavaScript(js, PAGE_URL, 0) }
                }
                app.invokeLater {
                    if (closed || connecting || generation != attempt || expanded != showCommands ||
                        browser !== view || shown !== previous) return@invokeLater
                    update.run()
                    shown = page
                    // executeJavaScript ставит вызов в очередь. Ждём обновления DOM перед показом.
                    if (view == null) revealHistory()
                    else if (loader.isVisible && !firstPageTimeout.isRunning) firstPageTimeout.start()
                }
            } finally {
                app.invokeLater {
                    job = null
                    if (dirty) schedule()
                }
            }
        }
    }

    private fun themeArguments(): String {
        val label = JBFont.label()
        val scale = JBUIScale.scale(1f).takeIf { it > 0 } ?: 1f
        val size = (label.size2D / scale).toInt().coerceIn(10, 24)
        val mono = EditorColorsManager.getInstance().globalScheme.editorFontName
        return "${!JBColor.isBright()}, $size, ${jsonString(label.family)}, ${jsonString(mono)}, ${size + CHAT_FONT_DELTA}"
    }

    private fun showText(document: PlainDocument) {
        val bar = scroll.verticalScrollBar
        val y = bar.value
        val follow = fallback.document.length == 0 || y + bar.visibleAmount >= bar.maximum - 2
        fallback.document = document
        app.invokeLater {
            if (!closed && fallback.document === document) bar.value = if (follow) bar.maximum else y
        }
    }

    override fun dispose() {
        closed = true
        loader.stop()
        firstPageTimeout.stop()
        timer.stop()
        job?.cancel(true)
        items = emptyList()
        shown = null
    }

    private companion object {
        const val LOADING = "loading"
        const val HISTORY = "history"

        // loadHTML регистрирует этот адрес в памяти конкретного браузера.
        const val PAGE_URL = "file:///cc-sessions-chat.html"
    }
}
