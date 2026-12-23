package dev.xstreamka.ccsessions.ide

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import dev.xstreamka.ccsessions.core.ChatPhase
import dev.xstreamka.ccsessions.core.ChatState
import dev.xstreamka.ccsessions.core.QueuedPrompt
import dev.xstreamka.ccsessions.core.SessionSummary
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JScrollPane

/** В панели храним только превью. При перестановке сообщений действия остаются привязаны к id. */
internal class ChatQueuePanel(
    private val onSend: (Long) -> Unit,
    private val onRemove: (Long) -> Unit,
) : JPanel(BorderLayout(0, JBUI.scale(2))) {
    private val title = JBLabel().apply { font = JBFont.small().asBold() }
    private val rows = object : JPanel(VerticalLayout(2)) {
        // Ширину задаёт viewport, даже если в сообщении одна длинная строка.
        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply { width = 0 }
    }
    private var prompts = emptyList<QueuedPrompt>()

    init {
        isVisible = false
        border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.emptyTop(4))
        add(title, BorderLayout.NORTH)
        add(object : JBScrollPane(rows) {
            init {
                border = JBUI.Borders.empty()
                horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            }

            override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
                height = minOf(height, JBUI.scale(112))
            }
        }, BorderLayout.CENTER)
    }

    fun render(state: ChatState) {
        if (prompts != state.queue) {
            prompts = state.queue
            rows.removeAll()
            for (prompt in prompts) rows.add(Row(prompt))
            rows.revalidate()
            rows.repaint()
        }
        isVisible = prompts.isNotEmpty()
        if (!isVisible) return
        title.text = if (state.queuePaused) CcBundle.message("chat.queue.paused")
            else CcBundle.message("chat.queue.title", prompts.size)
        title.toolTipText = if (state.queuePaused) CcBundle.message("chat.queue.resume") else null
        for (row in rows.components) (row as Row).render(state)
    }

    fun disarm() {
        for (row in rows.components) (row as Row).send.model.isArmed = false
    }

    fun setSendingEnabled(enabled: Boolean) {
        for (row in rows.components) (row as Row).send.isEnabled = enabled
    }

    private inner class Row(val prompt: QueuedPrompt) : JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(3), 0)) {
        val send = JButton().apply {
            isDefaultCapable = false
            addActionListener { onSend(prompt.id) }
        }
        private val remove = JButton("×").apply {
            isDefaultCapable = false
            toolTipText = CcBundle.message("chat.queue.remove")
            accessibleContext.accessibleName = toolTipText
            addActionListener { onRemove(prompt.id) }
        }

        init {
            isOpaque = false
            val warning = if (prompt.uncertain) CcBundle.message("chat.queue.unconfirmed") else ""
            val preview = SessionSummary.oneLine(prompt.preview, 120)
            val images = if (prompt.imageCount > 0) CcBundle.message("chat.queue.images", prompt.imageCount) else ""
            add(object : JBLabel() {
                init {
                    putClientProperty("html.disable", true)
                    text = listOf(warning, images, preview).filter { it.isNotBlank() }.joinToString(" · ")
                    font = JBFont.small()
                }

                // При нехватке места оставляем превью отдельную строку, кнопки переносит WrapLayout.
                override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
                    val available = this@Row.width - 2 * (this@Row.layout as FlowLayout).hgap
                    if (available > 0) {
                        val space = available - send.preferredSize.width - remove.preferredSize.width - JBUI.scale(6)
                        val minimum = JBUI.scale(100) + getFontMetrics(font).stringWidth(warning)
                        width = if (space >= minimum) space else available
                    }
                }

                override fun getMinimumSize(): Dimension = preferredSize
            })
            add(send)
            add(remove)
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) = this@ChatQueuePanel.revalidate()
            })
        }

        fun render(state: ChatState) {
            val sending = state.sendingId == prompt.id
            val running = state.phase == ChatPhase.RUNNING
            val interrupt = running && !state.steeringSupported
            send.text = CcBundle.message(when {
                sending -> "chat.queue.sending"
                interrupt -> "chat.queue.stopAndSend"
                else -> "chat.queue.sendNow"
            })
            send.toolTipText = when {
                sending -> send.text
                interrupt -> CcBundle.message("chat.queue.stopAndSend.hint")
                running -> CcBundle.message("chat.queue.now.hint")
                state.queuePaused -> CcBundle.message("chat.queue.resume")
                else -> send.text
            }
            send.accessibleContext.accessibleName = send.text
            remove.isEnabled = !sending
        }
    }
}
