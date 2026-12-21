package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.Disposable
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import dev.xstreamka.ccsessions.core.ChatImage
import dev.xstreamka.ccsessions.core.ChatOption
import dev.xstreamka.ccsessions.core.ChatPermission
import dev.xstreamka.ccsessions.core.ChatPhase
import dev.xstreamka.ccsessions.core.ChatSelector
import dev.xstreamka.ccsessions.core.ChatState
import dev.xstreamka.ccsessions.core.CodexUsage
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.ListCellRenderer
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.text.DefaultEditorKit

/** Все изменения состояния и вызовы контроллера выполняются на EDT. */
internal class CodexChatPanel(
    private val onSend: (String, List<ChatImage>) -> Boolean,
    private val onStop: () -> Unit,
    private val onConfigure: (String, String) -> Unit,
    private val onAnswer: (String, String?) -> Unit,
    private val onRetry: () -> Unit,
    private val onTerminal: () -> Unit,
    onRefreshUsage: () -> Unit = {},
    private val onTranscript: () -> Unit = {},
) : JPanel(BorderLayout()), Disposable {
    private val history = CodexChatHistory()
    private val accountBar = CodexUsageBar(onRefreshUsage).apply { isVisible = false }
    private val input = ChatInput().styled()
    private val attachments = ChatAttachments(input, ::updateControls)
    val preferredFocus: JComponent get() = input

    private val status = JBLabel(CcBundle.message("chat.panel.connecting"))
    private val model = Selector(CcBundle.message("chat.panel.model"))
    private val effort = Selector(CcBundle.message("chat.panel.effort"))
    private val send = JButton(CcBundle.message("chat.panel.send"))
    private val stop = JButton(CcBundle.message("chat.panel.stop")).apply { isVisible = false }
    private val restore = JButton(CcBundle.message("chat.image.restore"))
    private val details = JBTextArea(4, 0).styled().apply { isEditable = false }
    private val detailsScroll = JBScrollPane(details)
    private val actions = wrappingRow()
    private val actionScroll = object : JBScrollPane(actions) {
        init {
            border = JBUI.Borders.empty()
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        }

        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
            height = minOf(height, JBUI.scale(148))
        }
    }
    private val notice = JPanel(BorderLayout()).apply {
        add(detailsScroll, BorderLayout.CENTER)
        add(actionScroll, BorderLayout.SOUTH)
        isVisible = false
    }

    private var state = ChatState()
    private var shownUsage: CodexUsage? = null
    private var pending = false
    private var restoreDraft: (() -> Unit)? = null
    private var answered = false
    private var ignorePressUntil = 0L
    private var disposed = false
    private val ready get() = state.phase == ChatPhase.READY && state.permission == null && !pending && !disposed

    init {
        Disposer.register(this, history)
        add(accountBar, BorderLayout.NORTH)
        add(history, BorderLayout.CENTER)
        val toolbar = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            add(wrappingRow().apply { add(model); add(effort); add(status) }, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 0, JBUI.scale(3))).apply {
                add(send)
                add(stop)
            }, BorderLayout.EAST)
        }
        add(JPanel(VerticalLayout(5)).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(8, 10, 5, 10))
            add(notice)
            add(attachments)
            add(JBScrollPane(input))
            add(toolbar)
        }, BorderLayout.SOUTH)

        input.emptyText.text = CcBundle.message("chat.panel.prompt")
        input.toolTipText = CcBundle.message("chat.panel.keys")
        input.accessibleContext.accessibleName = input.emptyText.text
        input.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK), DefaultEditorKit.insertBreakAction)
        input.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "send")
        input.actionMap.put("send", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = submit()
        })
        input.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                send.isEnabled = canSend
                restore.isEnabled = canRestore
            }
        })
        restore.addActionListener {
            if (canRestore) {
                restoreRejectedDraft()
                showNotice()
                input.requestFocusInWindow()
            }
        }
        send.addActionListener { submit() }
        stop.addActionListener { request(onStop) }
        updateControls()
    }

    fun render(state: ChatState) {
        check(SwingUtilities.isEventDispatchThread())
        if (disposed) return
        // Во время потока токенов панель аккаунта не перестраиваем.
        if (shownUsage != state.usage) {
            shownUsage = state.usage
            accountBar.isVisible = state.usage != null
            accountBar.render(state.usage ?: CodexUsage())
        }
        history.render(state.items)
        if (state.phase != ChatPhase.RUNNING && state.phase != ChatPhase.STOPPING) {
            if (!state.imagePromptRejected) restoreDraft = null
            else if (canRestore && !this.state.imagePromptRejected) restoreRejectedDraft()
        }
        // При стриминге не трогаем списки, прокрутку деталей и фокус.
        val old = this.state
        val controls = state.copy(items = emptyList(), usage = null)
        // Контроллер может объединить быстрый запрос и ответ в один READY или FAILED.
        // При остановке, напротив, очередной фрагмент RUNNING не должен разблокировать кнопку.
        val stopping = pending && old.phase == ChatPhase.RUNNING && state.phase == ChatPhase.RUNNING
        if (controls == old && (!pending || stopping)) return
        this.state = controls
        pending = stopping
        if (old.permission?.id != state.permission?.id) answered = false
        if (old.permission != state.permission || old.error != state.error ||
            old.phase != state.phase || state.phase == ChatPhase.FAILED) showNotice()
        model.sync(state.config.model)
        effort.sync(state.config.effort)
        status.text = when {
            state.phase == ChatPhase.FAILED -> CcBundle.message("chat.panel.failed")
            state.phase == ChatPhase.STOPPING -> CcBundle.message("chat.panel.stopping")
            state.permission != null -> CcBundle.message("chat.panel.permission")
            state.phase == ChatPhase.RUNNING -> CcBundle.message("chat.panel.running")
            state.phase == ChatPhase.CONNECTING -> CcBundle.message("chat.panel.connecting")
            state.phase == ChatPhase.CONFIGURING -> CcBundle.message("chat.panel.configuring")
            else -> CcBundle.message("chat.panel.ready")
        }
        status.foreground = if (state.phase == ChatPhase.FAILED) JBUI.CurrentTheme.Label.errorForeground()
            else JBUI.CurrentTheme.Label.foreground()
        stop.isVisible = state.phase == ChatPhase.RUNNING || state.phase == ChatPhase.STOPPING
        send.isVisible = !stop.isVisible
        updateControls()
    }

    private val canSend get() = ready && attachments.complete && (attachments.hasImages || input.text.isNotBlank())

    private val canRestore get() = restoreDraft != null && input.text.isEmpty() && !attachments.hasImages

    private fun restoreRejectedDraft() {
        val restore = restoreDraft
        restoreDraft = null
        restore?.invoke()
    }

    private fun updateControls() {
        restore.isEnabled = canRestore
        send.isEnabled = canSend
        model.isEnabled = ready
        effort.isEnabled = ready
        stop.isEnabled = !disposed && !pending && state.phase == ChatPhase.RUNNING
        if (state.permission != null && state.phase != ChatPhase.FAILED) {
            val enabled = !disposed && !pending && !answered && state.phase != ChatPhase.STOPPING
            actions.components.forEach { it.isEnabled = enabled }
        }
    }

    // Блокируем повторный клик до ответа контроллера, в том числе при промежуточных обновлениях истории.
    private fun request(action: () -> Unit) {
        if (disposed || pending) return
        pending = true
        updateControls()
        action()
    }

    private fun submit() {
        val text = input.text
        if (!canSend) return
        request {
            if (onSend(text, attachments.images)) {
                if (attachments.hasImages) {
                    // Синхронный ответ мог прийти уже внутри onSend.
                    if (!pending && state.imagePromptRejected) return@request
                    restoreDraft = attachments.takeDraft(text)
                    if (!pending && state.phase != ChatPhase.RUNNING) restoreDraft = null
                }
                if (input.text == text) input.text = ""
            } else {
                pending = false
                updateControls()
            }
            input.requestFocusInWindow()
        }
    }

    private fun showNotice() {
        val failed = state.phase == ChatPhase.FAILED
        val permission = state.permission?.takeUnless { failed }
        actions.removeAll()
        details.rows = if (permission == null) 2 else 4
        details.text = if (permission == null) state.error.orEmpty()
            else listOf(permission.title, permission.detail).filter { it.isNotBlank() }.joinToString("\n\n")
        details.caretPosition = 0
        detailsScroll.isVisible = details.text.isNotBlank()
        when {
            failed -> {
                actions.add(JButton(CcBundle.message("chat.panel.retry")).apply {
                    addActionListener {
                        isEnabled = false
                        request(onRetry)
                    }
                })
                // Занятую сессию нельзя продолжить и в терминале. Транскрипт доступен для чтения.
                if (state.sessionInUse) {
                    actions.add(JButton(CcBundle.message("cc.action.openTranscript")).apply {
                        addActionListener { if (!disposed) onTranscript() }
                    })
                } else {
                    actions.add(JButton(CcBundle.message("chat.panel.terminal")).apply {
                        addActionListener {
                            isEnabled = false
                            if (!disposed) onTerminal()
                        }
                    })
                }
            }
            state.imagePromptRejected && restoreDraft != null -> actions.add(restore)
            permission != null -> {
                for (option in permission.options) actions.add(answerButton(permission, option.label, option.value))
                actions.add(answerButton(permission, CcBundle.message("chat.panel.cancel"), null))
            }
        }
        actionScroll.isVisible = actions.componentCount > 0
        actionScroll.viewport.viewPosition = Point()
        notice.isVisible = actionScroll.isVisible || detailsScroll.isVisible
        notice.revalidate()
        notice.repaint()
    }

    private fun answerButton(permission: ChatPermission, label: String, value: String?) = AnswerButton(label).apply {
        isDefaultCapable = false
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "none")
        addActionListener {
            if (disposed || answered || pending || permission != state.permission) return@addActionListener
            answered = true
            // Синхронный ответ может сразу подставить новую кнопку под тем же указателем.
            ignorePressUntil = System.currentTimeMillis() + (toolkit.getDesktopProperty("awt.multiClickInterval") as? Int ?: 500)
            updateControls()
            onAnswer(permission.id, value)
        }
    }

    private inner class AnswerButton(label: String) : JButton() {
        private val caption = JTextArea(label).apply {
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = null
        }
        private var paintingBackground = false

        init {
            putClientProperty("html.disable", true)
            text = label
        }

        override fun processMouseEvent(e: MouseEvent) {
            if (e.id == MouseEvent.MOUSE_PRESSED && (e.clickCount > 1 || e.`when` < ignorePressUntil)) return
            super.processMouseEvent(e)
        }

        override fun getMinimumSize(): Dimension = preferredSize

        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
            val available = actions.width - JBUI.scale(8)
            if ((available <= 0 || width <= available) && caption.lineCount == 1) return@apply
            if (available > 0) width = minOf(width, available)
            caption.font = font
            caption.setSize((width - insets.left - insets.right).coerceAtLeast(1), Short.MAX_VALUE.toInt())
            height = maxOf(height, caption.preferredSize.height + insets.top + insets.bottom)
        }

        // Сохраняем исходный текст кнопки для доступности. Длинную подпись рисуем как обычный текст
        // без HTML и без дочернего компонента, который перехватывал бы нажатия кнопки.
        override fun getText(): String? = if (paintingBackground) "" else super.getText()

        override fun paintComponent(g: Graphics) {
            if (width >= super.getPreferredSize().width && caption.lineCount == 1) return super.paintComponent(g)
            paintingBackground = true
            try { super.paintComponent(g) } finally { paintingBackground = false }
            val pad = insets
            caption.foreground = if (isEnabled) foreground else JBUI.CurrentTheme.Label.disabledForeground()
            caption.setSize(width - pad.left - pad.right, height - pad.top - pad.bottom)
            val copy = g.create(pad.left, pad.top, caption.width, caption.height)
            try { caption.paint(copy) } finally { copy.dispose() }
        }
    }

    private inner class Selector(name: String) : ComboBox<ChatOption>() {
        private var selector: ChatSelector? = null

        init {
            isVisible = false
            toolTipText = name
            getAccessibleContext().accessibleName = name
            val plain = DefaultListCellRenderer().apply { putClientProperty("html.disable", true) }
            renderer = ListCellRenderer<ChatOption> { list, option, index, selected, focused ->
                val label = option?.label ?: selector?.current ?: name
                plain.getListCellRendererComponent(list, label, index, selected, focused)
            }
            addActionListener {
                val current = selector ?: return@addActionListener
                val option = selectedItem as? ChatOption ?: return@addActionListener
                if (isEnabled && ready && current.current != option.value) {
                    request { onConfigure(current.id, option.value) }
                }
            }
        }

        fun sync(next: ChatSelector?) {
            val options = next?.options.orEmpty()
            val current = options.find { it.value == next?.current }
            if (selector == next && selectedItem == current) return
            // Ставим реальный выбор до подключения модели, чтобы Swing не отправил первый вариант.
            isEnabled = false
            selector = next
            model = DefaultComboBoxModel(options.toTypedArray()).apply { selectedItem = current }
            isVisible = options.isNotEmpty()
        }

        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
            width = minOf(width, JBUI.scale(190))
        }
    }

    private fun wrappingRow(): JPanel = object : JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(4), JBUI.scale(3))) {
        init {
            // После переноса на новую строку меняется высота нижней панели.
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) {
                    if (parent is JViewport) notice.revalidate() else revalidate()
                }
            })
        }

        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
            // В области прокрутки ширину задаёт viewport, высоту — число строк.
            if (parent is JViewport) width = 0
        }

        override fun doLayout() {
            super.doLayout()
            val available = (width - JBUI.scale(8)).coerceAtLeast(0)
            for (c in components) if (c.width > available) c.setSize(available, c.height)
        }
    }

    private fun JBTextArea.styled() = apply {
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty(5, 7)
    }

    override fun dispose() {
        disposed = true
        restoreDraft = null
        attachments.dispose()
    }
}
