package dev.xstreamka.ccsessions.ide

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.xstreamka.ccsessions.core.ChatAgent
import java.awt.BasicStroke
import java.awt.Component
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagLayout
import java.awt.RenderingHints
import java.awt.event.HierarchyEvent
import java.awt.geom.Arc2D
import java.awt.geom.Ellipse2D
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.Timer

/** Видна уже при запуске JCEF. Перерисовываем только индикатор и только в открытой вкладке. */
internal class CodexChatLoader(private val agent: ChatAgent = ChatAgent.CODEX) : JPanel(GridBagLayout()) {
    private val label = JBLabel().apply {
        icon = Spinner(this, agent)
        horizontalTextPosition = SwingConstants.CENTER
        verticalTextPosition = SwingConstants.BOTTOM
        iconTextGap = JBUI.scale(12)
        font = JBFont.label().asBold()
        foreground = JBColor(0x505966, 0xC0C7D3)
    }
    private var stopped = false
    private val timer = Timer(33) { label.repaint() }

    init {
        background = JBColor(0xFFFFFF, 0x1E1F22)
        add(label)
        refreshText()
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                if (!stopped && isShowing) timer.start() else timer.stop()
            }
        }
    }

    fun stop() {
        stopped = true
        timer.stop()
    }

    fun refreshText() {
        label.text = CcBundle.message(if (agent == ChatAgent.CLAUDE) "chat.panel.loading.claude" else "chat.panel.loading")
    }

    private class Spinner(owner: Component, agent: ChatAgent = ChatAgent.CODEX) : Icon {
        private val logo = IconUtil.scale(if (agent == ChatAgent.CLAUDE) CcIcons.Claude else CcIcons.Codex, owner, 2f)
        private val track = JBColor(0xE2EAF7, 0x303A49)
        private val accent = JBColor(0x2764CF, 0x79B5FF)
        private val tail = JBColor(0xA6BDF0, 0x475D9C)

        override fun getIconWidth() = JBUI.scale(76)
        override fun getIconHeight() = iconWidth

        override fun paintIcon(c: Component, g: Graphics, x: Int, y: Int) {
            val p = g.create() as Graphics2D
            try {
                p.translate(x + iconWidth / 2.0, y + iconHeight / 2.0)
                p.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                logo.paintIcon(c, p, -logo.iconWidth / 2, -logo.iconHeight / 2)
                p.scale(iconWidth / 76.0, iconHeight / 76.0)
                p.stroke = BasicStroke(3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                p.color = track
                p.draw(Ellipse2D.Double(-33.0, -33.0, 66.0, 66.0))
                val phase = (System.nanoTime() % 1_300_000_000L) / 1_300_000_000.0
                p.rotate(phase * 2 * Math.PI)
                p.paint = GradientPaint(-29f, -16f, tail, 29f, -16f, accent)
                p.draw(Arc2D.Double(-33.0, -33.0, 66.0, 66.0, 150.0, -120.0, Arc2D.OPEN))
            } finally {
                p.dispose()
            }
        }
    }
}
