package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.Disposable
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import dev.xstreamka.ccsessions.core.ChatAgent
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
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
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
    onCommands: (Boolean) -> Unit = {},
    agent: ChatAgent = ChatAgent.CODEX,
    private val onEnqueue: (String, List<ChatImage>, Boolean) -> Boolean = { _, _, _ -> false },
    private val onSendQueued: (Long) -> Unit = {},
    private val onRemoveQueued: (Long) -> Unit = {},
    private val onQuestion: (Long, Map<String, List<String>>?) -> Boolean = { _, _ -> false },
) : JPanel(BorderLayout()), Disposable {
    private val history = CodexChatHistory(onCommands, agent)
    private val conversation = JPanel(BorderLayout()).apply { add(history, BorderLayout.CENTER) }
    private var question: ChatQuestionPanel? = null
    private val pausedQuestions = mutableMapOf<Long, ChatQuestionPanel>()
    private val accountBar = CodexUsageBar(onRefreshUsage).apply { isVisible = false }
    private val input = ChatInput().styled().apply {
        rows = 2
        font = JBFont.label().biggerOn(CHAT_FONT_DELTA.toFloat())
        border = JBUI.Borders.empty(5, 6)
    }
    private val attachments = ChatAttachments(input, ::updateControls)
    val preferredFocus: JComponent get() = input

    private val status = JBLabel(CcBundle.message("chat.panel.connecting"))
    private val model = Selector(CcBundle.message("chat.panel.model"))
    private val effort = Selector(CcBundle.message("chat.panel.effort"))
    private val fast = JBCheckBox(CcBundle.message("chat.panel.fast")).apply {
        isVisible = false
        toolTipText = CcBundle.message(if (agent == ChatAgent.CLAUDE) "chat.panel.fast.hint.claude" else "chat.panel.fast.hint")
    }
    private val send = JButton(CcBundle.message("chat.panel.send"))
    private val force = JButton().apply { isDefaultCapable = false }
    private val queue = ChatQueuePanel(
        onSend = { id -> if (canSendQueued && state.queue.any { it.id == id }) onSendQueued(id) },
        onRemove = { id -> if (!disposed && state.sendingId != id && state.queue.any { it.id == id }) onRemoveQueued(id) },
    )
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
    private val noticeTitle = JBLabel().apply { font = JBFont.label().asBold() }
    private val notice = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
        border = JBUI.Borders.empty(3, 5, 4, 5)
        detailsScroll.border = JBUI.Borders.empty()
        details.font = JBFont.label()
        add(noticeTitle, BorderLayout.NORTH)
        add(detailsScroll, BorderLayout.CENTER)
        add(actionScroll, BorderLayout.SOUTH)
        isVisible = false
    }

    private var state = ChatState()
    val shownTurn: Long get() = state.turnId
    private var shownUsage: CodexUsage? = null
    private var pending = false
    private var restoreDraft: (() -> Unit)? = null
    private var answered = false
    private var ignorePressUntil = 0L
    private var disposed = false
    private val blockingQuestion get() = state.question?.async == false
    private val ready get() = state.phase == ChatPhase.READY && state.permission == null && !blockingQuestion && !pending && !disposed
    private val running get() = state.phase == ChatPhase.RUNNING
    private val canQueue get() = running && !pending && !disposed
    private val canSendQueued get() = (ready || canQueue && state.permission == null && !blockingQuestion) && state.sendingId == null

    init {
        Disposer.register(this, history)
        add(accountBar, BorderLayout.NORTH)
        add(conversation, BorderLayout.CENTER)
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 0, JBUI.scale(3))).apply {
            isOpaque = false
            add(send)
            add(force)
            add(stop)
        }
        val toolbar = object : JPanel(BorderLayout(JBUI.scale(4), 0)) {
            private val singleLine = buttons.layout as FlowLayout
            private val wrapped = WrapLayout(FlowLayout.RIGHT, 0, JBUI.scale(3))

            override fun doLayout() {
                // На узкой вкладке переносим действия под настройки, сохраняя выравнивание справа.
                val borderLayout = layout as BorderLayout
                val below = running && width < singleLine.preferredLayoutSize(buttons).width + JBUI.scale(210)
                val position = if (below) BorderLayout.SOUTH else BorderLayout.EAST
                if (borderLayout.getConstraints(buttons) != position) {
                    borderLayout.removeLayoutComponent(buttons)
                    borderLayout.addLayoutComponent(buttons, position)
                    buttons.layout = if (below) wrapped else singleLine
                    revalidate()
                }
                super.doLayout()
            }
        }.apply {
            isOpaque = false
            add(wrappingRow().apply {
                isOpaque = false
                (layout as FlowLayout).hgap = JBUI.scale(6)
                add(model)
                add(effort)
                add(fast)
                add(status)
            }, BorderLayout.CENTER)
            add(buttons, BorderLayout.EAST)
        }
        val composer = object : JPanel(VerticalLayout(4)) {
            override fun paintComponent(g: Graphics) {
                val copy = g.create() as Graphics2D
                try {
                    copy.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    val arc = JBUI.scale(20)
                    copy.color = input.background
                    copy.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                    copy.color = if (input.hasFocus()) JBColor(0x3977D3, 0x5684C6) else JBColor.border()
                    copy.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                } finally {
                    copy.dispose()
                }
            }
        }.apply {
            isOpaque = false
            border = JBUI.Borders.empty(6, 8, 5, 10)
            add(attachments)
            add(JBScrollPane(input).apply { border = JBUI.Borders.empty() })
            add(toolbar)
        }
        input.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) = composer.repaint()
            override fun focusLost(e: FocusEvent) = composer.repaint()
        })
        add(JPanel(VerticalLayout(5)).apply {
            border = JBUI.Borders.empty(4, 12, 10, 12)
            add(notice)
            add(queue)
            add(composer)
        }, BorderLayout.SOUTH)

        status.font = JBFont.small()
        status.border = JBUI.Borders.emptyLeft(8)
        fast.isOpaque = false
        send.toolTipText = CcBundle.message("chat.panel.keys")
        input.emptyText.text = CcBundle.message(if (agent == ChatAgent.CLAUDE) "chat.panel.prompt.claude" else "chat.panel.prompt")
        input.toolTipText = CcBundle.message("chat.panel.keys")
        input.accessibleContext.accessibleName = input.emptyText.text
        input.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK), DefaultEditorKit.insertBreakAction)
        input.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "send")
        input.actionMap.put("send", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = submit()
        })
        input.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                val rows = input.lineCount.coerceIn(2, 6)
                if (input.rows != rows) input.rows = rows
                updateDraftControls()
            }
        })
        restore.addActionListener {
            if (canRestore) {
                restoreRejectedDraft()
                showNotice()
                input.requestFocusInWindow()
            }
        }
        fast.addActionListener {
            val speed = state.config.speed ?: return@addActionListener
            if (!ready) return@addActionListener
            val next = if (fast.isSelected) "fast" else "off"
            // Состояние галочки определяет ответ адаптера, в том числе при отказе.
            fast.isSelected = speed.current == "fast"
            request { onConfigure(speed.id, next) }
        }
        send.addActionListener { submit() }
        force.addActionListener { submit(urgent = true) }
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
        history.render(state.items, state.phase == ChatPhase.CONNECTING, state.showCommands)
        if (state.phase != ChatPhase.RUNNING && state.phase != ChatPhase.STOPPING) {
            if (!state.imagePromptRejected) restoreDraft = null
            else if (canRestore && !this.state.imagePromptRejected) restoreRejectedDraft()
        }
        // При стриминге не трогаем списки, прокрутку деталей и фокус.
        val old = this.state
        val controls = state.copy(items = emptyList(), usage = null)
        // Контроллер может объединить быстрый запрос и ответ в один READY или FAILED.
        // При остановке, напротив, очередной фрагмент RUNNING не должен разблокировать кнопку.
        val stopping = pending && old.turnId == state.turnId && old.phase == ChatPhase.RUNNING && state.phase == ChatPhase.RUNNING
        if (controls == old && (!pending || stopping)) return
        // Между нажатием и отпусканием мыши очередь могла начать новый ход.
        if (old.turnId != controls.turnId) {
            stop.model.isArmed = false
            force.model.isArmed = false
            queue.disarm()
        }
        this.state = controls
        pending = stopping
        if (old.permission?.id != state.permission?.id) answered = false
        if (old.permission != state.permission || old.error != state.error ||
            old.phase != state.phase || state.phase == ChatPhase.FAILED) showNotice()
        // Фоновый запрос могут отозвать, пока поверх него открыт блокирующий вопрос.
        pausedQuestions.keys.retainAll(state.pendingQuestionIds)
        if (question?.id != state.question?.id) {
            question?.let {
                it.setAnswerEnabled(false)
                conversation.remove(it)
                if (old.question?.async == true && blockingQuestion && it.id in state.pendingQuestionIds) {
                    pausedQuestions[it.id] = it
                }
            }
            question = state.question?.let { form ->
                pausedQuestions.remove(form.id) ?: ChatQuestionPanel(form, ::AnswerButton) { answers ->
                    guardNextPress()
                    onQuestion(form.id, answers)
                }
            }?.also { conversation.add(it, BorderLayout.SOUTH) }
            conversation.revalidate()
            conversation.repaint()
        }
        question?.isVisible = state.permission == null && state.phase != ChatPhase.FAILED
        model.sync(state.config.model)
        effort.sync(state.config.effort)
        fast.isVisible = state.config.speed != null
        fast.isSelected = state.config.speed?.current == "fast"
        status.text = when {
            state.phase == ChatPhase.FAILED -> CcBundle.message("chat.panel.failed")
            state.phase == ChatPhase.STOPPING -> CcBundle.message("chat.panel.stopping")
            state.permission != null -> CcBundle.message("chat.panel.permission")
            blockingQuestion -> CcBundle.message("chat.panel.question")
            state.phase == ChatPhase.RUNNING -> CcBundle.message("chat.panel.running")
            state.phase == ChatPhase.CONNECTING -> CcBundle.message("chat.panel.connecting")
            state.phase == ChatPhase.CONFIGURING -> CcBundle.message("chat.panel.configuring")
            else -> CcBundle.message("chat.panel.ready")
        }
        status.icon = DotIcon(when {
            state.phase == ChatPhase.FAILED -> CcIcons.ERROR
            state.permission != null || blockingQuestion -> CcIcons.WAITING
            state.phase == ChatPhase.READY -> CcIcons.READY
            else -> CcIcons.WORKING
        })
        status.foreground = if (state.phase == ChatPhase.FAILED) JBUI.CurrentTheme.Label.errorForeground()
            else JBColor(0x575F6C, 0xB4BAC5)
        stop.isVisible = running || state.phase == ChatPhase.STOPPING
        send.isVisible = state.phase != ChatPhase.STOPPING
        send.text = CcBundle.message(if (running) "chat.queue.add" else "chat.panel.send")
        send.toolTipText = CcBundle.message(if (running) "chat.queue.keys" else "chat.panel.keys")
        input.toolTipText = send.toolTipText
        force.text = CcBundle.message(if (state.steeringSupported) "chat.queue.now" else "chat.queue.stopAndSend")
        force.toolTipText = CcBundle.message(if (state.steeringSupported) "chat.queue.now.hint" else "chat.queue.stopAndSend.hint")
        queue.render(controls)
        updateControls()
    }

    private val hasDraft get() = attachments.hasImages || input.text.isNotBlank()
    private val canSend get() = (ready || canQueue) && attachments.complete && hasDraft

    private val canRestore get() = restoreDraft != null && input.text.isEmpty() && !attachments.hasImages

    private fun restoreRejectedDraft() {
        val restore = restoreDraft
        restoreDraft = null
        restore?.invoke()
    }

    private fun updateDraftControls() {
        restore.isEnabled = canRestore
        send.isEnabled = canSend
        force.isVisible = running && hasDraft
        force.isEnabled = force.isVisible && canSendQueued && attachments.complete
    }

    private fun updateControls() {
        updateDraftControls()
        queue.setSendingEnabled(canSendQueued)
        question?.let { it.setAnswerEnabled(it.isVisible && !disposed && !pending && state.phase != ChatPhase.STOPPING) }
        model.isEnabled = ready
        effort.isEnabled = ready
        fast.isEnabled = ready && fast.isVisible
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

    private fun submit(urgent: Boolean = false) {
        if (!canSend || urgent && (!running || !canSendQueued)) return
        val text = input.text
        if (running) {
            // enqueue синхронно обновляет панель. Даже при RUNNING это не запрос остановки.
            if (onEnqueue(text, attachments.images, urgent)) {
                // Черновик исходного запроса с картинками всё ещё может понадобиться при отказе.
                if (attachments.hasImages) attachments.takeDraft(text)
                if (input.text == text) input.text = ""
            }
            input.requestFocusInWindow()
            return
        }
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
        noticeTitle.text = CcBundle.message(if (permission != null) "chat.panel.permission" else "chat.notice.error")
        noticeTitle.foreground = if (permission != null) JBColor(0x945305, 0xF2B861) else JBUI.CurrentTheme.Label.errorForeground()
        noticeTitle.isVisible = permission != null || state.error != null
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
            guardNextPress()
            updateControls()
            onAnswer(permission.id, value)
        }
    }

    // Синхронный ответ может сразу подставить новую кнопку под тем же указателем.
    private fun guardNextPress() {
        ignorePressUntil = System.currentTimeMillis() + (toolkit.getDesktopProperty("awt.multiClickInterval") as? Int ?: 500)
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
            val available = (parent?.width ?: 0) - JBUI.scale(8)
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
        question?.let {
            it.setAnswerEnabled(false)
            conversation.remove(it)
        }
        question = null
        pausedQuestions.clear()
        restoreDraft = null
        attachments.dispose()
    }
}
