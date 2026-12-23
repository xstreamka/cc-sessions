package dev.xstreamka.ccsessions.ide

import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import dev.xstreamka.ccsessions.core.ChatQuestion
import dev.xstreamka.ccsessions.core.QuestionChoice
import dev.xstreamka.ccsessions.core.QuestionField
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JToggleButton
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent

private val defaultMaxLength = QuestionField("", "").length.last

/** Один экземпляр на запрос. Пока ждём разрешение, прячем форму вместе с её черновиком. */
internal class ChatQuestionPanel(
    private val form: ChatQuestion,
    button: (String) -> JButton,
    private val answer: (Map<String, List<String>>?) -> Boolean,
) : JPanel(BorderLayout(0, JBUI.scale(3))) {
    val id get() = form.id
    private val rows = object : JPanel(VerticalLayout(3)) {
        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply { width = 0 }
    }
    private val readers = linkedMapOf<String, () -> List<String>>()
    private val submit = button(CcBundle.message("chat.question.submit"))
    private val skip = button(CcBundle.message("chat.question.skip"))
    private var enabledForAnswer = false
    private var sent = false

    init {
        border = JBUI.Borders.compound(
            JBUI.Borders.empty(4, 12, 0, 12),
            JBUI.Borders.customLine(JBColor.border(), 1),
            JBUI.Borders.empty(7, 9, 3, 5),
        )
        val (fields, notes) = form.fields.partition { it.noteFor == null }
        if (form.message.isNotBlank() && fields.singleOrNull()?.title?.trim() != form.message.trim()) {
            rows.add(plain(form.message, bold = true))
        }
        for ((index, field) in fields.withIndex()) {
            val title = field.title.ifBlank { form.message }
            val heading = if (fields.size > 1 && field.required) "$title *" else title
            rows.add(plain(heading, bold = true).apply {
                if (index > 0) border = JBUI.Borders.emptyTop(6)
            })
            if (field.description.isNotBlank()) rows.add(plain(field.description, muted = true))
            if (field.options.isEmpty()) rows.add(editor(field, title))
            else addChoices(field, notes.find { it.noteFor == field.key })
        }

        rows.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = this@ChatQuestionPanel.revalidate()
        })
        add(JBScrollPane(rows).apply {
            border = JBUI.Borders.empty()
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBar.unitIncrement = JBUI.scale(22)
        }, BorderLayout.CENTER)
        add(JPanel(WrapLayout(FlowLayout.RIGHT, JBUI.scale(4), JBUI.scale(2))).apply {
            for (action in listOf(skip, submit)) {
                action.isDefaultCapable = false
                action.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "none")
                action.addActionListener { respond(action === skip) }
                add(action)
            }
        }, BorderLayout.SOUTH)
        validateAnswer()
    }

    override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
        // Высота родителя уже не включает очередь и редактор сообщения.
        val available = parent?.height?.takeIf { it > 0 } ?: JBUI.scale(480)
        height = minOf(height, JBUI.scale(320), maxOf(JBUI.scale(136), available * 2 / 3), available)
    }

    private fun addChoices(field: QuestionField, note: QuestionField?) {
        val group = if (field.multiple) null else ButtonGroup()
        if (field.multiple) {
            val hint = field.itemCount.hint(field.options.size)?.let { CcBundle.message("chat.question.itemCount", it) }
                ?: CcBundle.message("chat.question.multiple")
            rows.add(plain(hint, muted = true))
        }
        val choices = field.options.mapNotNull { option ->
            // У Claude такой же текст может быть обычным вариантом.
            if (note?.codexNote == true && option.value == "None of the above") return@mapNotNull null
            addOption(option, group) to option.value
        }
        readers[field.key] = { choices.mapNotNull { (toggle, value) -> value.takeIf { toggle.isSelected } } }
        if (note == null) return

        val custom = CcBundle.message("chat.question.custom")
        // Радиокнопка позволяет снять прежний выбор. Сам текст можно добавить и к выбранному варианту.
        val own = group?.let {
            JRadioButton().apply {
                getAccessibleContext().accessibleName = custom
                it.add(this)
            }
        }
        rows.add(JPanel(BorderLayout()).apply {
            if (own != null) add(own, BorderLayout.WEST)
            add(editor(note, custom) {
                if (group?.selection == null) own?.isSelected = true
            }, BorderLayout.CENTER)
        })
    }

    private fun addOption(option: QuestionChoice, group: ButtonGroup?): JToggleButton {
        val toggle = if (group == null) JCheckBox() else JRadioButton().also(group::add)
        toggle.verticalAlignment = SwingConstants.TOP
        toggle.accessibleContext.accessibleName = option.label
        toggle.accessibleContext.accessibleDescription = option.description
        toggle.addItemListener { validateAnswer() }
        val click = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && e.clickCount == 1) toggle.doClick(0)
            }
        }
        val labels = JPanel(VerticalLayout(1)).apply {
            add(plain(option.label).apply { addMouseListener(click) })
            if (option.description.isNotBlank()) {
                add(plain(option.description, muted = true).apply { addMouseListener(click) })
            }
        }
        rows.add(JPanel(BorderLayout()).apply {
            add(toggle, BorderLayout.WEST)
            add(labels, BorderLayout.CENTER)
        })
        return toggle
    }

    private fun plain(value: String, bold: Boolean = false, muted: Boolean = false) = JTextArea(value).apply {
        isEditable = false
        isFocusable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = null
        cursor = Cursor.getDefaultCursor()
        font = when {
            bold -> JBFont.label().biggerOn(CHAT_FONT_DELTA.toFloat()).asBold()
            muted -> JBFont.small()
            else -> JBFont.label()
        }
        foreground = if (muted) JBColor(0x575F6C, 0xB4BAC5) else JBColor.foreground()
    }

    private fun IntRange.hint(limit: Int): String? = when {
        first == last -> first.toString()
        first > 1 && last < limit -> "$first–$last"
        first > 1 -> "≥ $first"
        last < limit -> "≤ $last"
        else -> null
    }

    private fun editor(field: QuestionField, label: String, onInput: () -> Unit = {}): JScrollPane {
        field.length.hint(defaultMaxLength)?.let { rows.add(plain(CcBundle.message("chat.question.length", it), muted = true)) }
        val input = JBTextArea(if (field.noteFor == null) 2 else 1, 0).apply {
            lineWrap = true
            wrapStyleWord = true
            border = JBUI.Borders.empty(4, 6)
            if (field.noteFor != null) emptyText.text = label
        }
        input.font = JBFont.label().biggerOn(CHAT_FONT_DELTA.toFloat())
        input.accessibleContext.accessibleName = label
        readers[field.key] = {
            val text = input.text
            if (text.isBlank()) emptyList() else listOf(text)
        }
        input.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (e.document.length > 0) onInput()
                validateAnswer()
            }
        })
        return JBScrollPane(input).apply { horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER }
    }

    fun setAnswerEnabled(enabled: Boolean) {
        if (enabledForAnswer == enabled) return
        enabledForAnswer = enabled
        validateAnswer()
    }

    private fun validAnswers(): Map<String, List<String>>? {
        val answers = readers.mapValues { it.value() }.filterValues { it.isNotEmpty() }
        return answers.takeIf { it.isNotEmpty() && form.content(it) != null }
    }

    private fun validateAnswer() {
        skip.isEnabled = enabledForAnswer && !sent
        submit.isEnabled = skip.isEnabled && validAnswers() != null
    }

    private fun respond(cancel: Boolean) {
        if (!enabledForAnswer || sent) return
        val answers = if (cancel) null else (validAnswers() ?: return)
        // Контроллер может синхронно показать следующий вопрос в том же месте.
        sent = true
        validateAnswer()
        if (!answer(answers)) {
            sent = false
            validateAnswer()
        }
    }
}
