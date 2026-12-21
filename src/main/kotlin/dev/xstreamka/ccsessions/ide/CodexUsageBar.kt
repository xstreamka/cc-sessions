package dev.xstreamka.ccsessions.ide

import com.intellij.icons.AllIcons
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import dev.xstreamka.ccsessions.core.CodexUsage
import dev.xstreamka.ccsessions.core.I18n
import java.awt.AlphaComposite
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.roundToInt

internal class CodexUsageBar(onRefresh: () -> Unit) : JPanel(BorderLayout()) {
    private val details = JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(14), JBUI.scale(4))).apply {
        isOpaque = false
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                // После переноса строк меняется высота панели над историей.
                revalidate()
            }
        })
    }
    private val refresh = JButton(AllIcons.Actions.Refresh).apply {
        border = JBUI.Borders.empty(3)
        preferredSize = JBUI.size(24)
        isEnabled = false
        addActionListener { onRefresh() }
    }
    private var current = CodexUsage()
    private val expiry = Timer(0) { render(current) }.apply { isRepeats = false }

    init {
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(3, 0, 3, 8))
        add(details, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.CENTER, 0, 0)).apply {
            isOpaque = false
            add(refresh)
        }, BorderLayout.EAST)
    }

    override fun addNotify() {
        super.addNotify()
        render(current)
    }

    override fun removeNotify() {
        expiry.stop()
        super.removeNotify()
    }

    fun render(usage: CodexUsage) {
        check(SwingUtilities.isEventDispatchThread())
        current = usage
        refresh.isEnabled = usage.canRefresh && !usage.loading
        refresh.toolTipText = CcBundle.message("chat.usage.refresh")
        refresh.accessibleContext.accessibleName = refresh.toolTipText

        details.removeAll()
        val identity = usage.account?.identity?.takeIf { it.isNotBlank() }?.let { label(it, 180) }
        val plan = usage.account?.plan?.takeIf { it.isNotBlank() }?.let {
            label(it, 100).apply { font = font.deriveFont(Font.BOLD) }
        }
        when {
            identity != null && plan != null -> details.add(group(identity, plan, 5))
            identity != null -> details.add(identity)
            plan != null -> details.add(plan)
        }

        val now = Instant.now()
        for (limit in usage.limits) {
            val expired = limit.resetsAt?.let { it <= now } == true
            val period = period(limit.minutes)
            val text = if (expired) CcBundle.message("chat.usage.pending", period)
                else CcBundle.message("chat.usage.remaining", period, limit.remaining.toString())
            val summary = label(text).apply {
                icon = RemainingIcon(if (expired) null else limit.remaining)
                horizontalTextPosition = SwingConstants.LEADING
                iconTextGap = JBUI.scale(5)
            }
            if (!expired && limit.resetsAt != null) {
                val reset = CcBundle.message("chat.usage.reset", localTime(limit.resetsAt, now))
                val time = label(reset).apply { foreground = JBColor(0x656B76, 0xA8ADBD) }
                details.add(group(summary, time, 4))
            } else {
                details.add(summary)
            }
        }
        val status = when {
            usage.loading -> CcBundle.message("chat.usage.loading")
            usage.failed -> CcBundle.message("chat.usage.failed")
            usage.accountFailed -> CcBundle.message("chat.usage.accountFailed")
            usage.limits.isEmpty() -> CcBundle.message("chat.usage.unavailable")
            else -> null
        }
        if (status != null) details.add(label(status).apply {
            foreground = JBUI.CurrentTheme.Label.disabledForeground()
        })
        revalidate()
        repaint()

        // В момент сброса меняем только подпись. Запросами управляет контроллер.
        expiry.stop()
        if (!isDisplayable) return
        val next = usage.limits.mapNotNull { it.resetsAt }.filter { it > now }.minOrNull() ?: return
        val delay = Duration.between(now, next).coerceAtMost(Duration.ofMillis(Int.MAX_VALUE.toLong()))
        expiry.initialDelay = delay.toMillis().coerceAtLeast(1).toInt()
        expiry.start()
    }

    // Переносим группу целиком, разделяем подписи только если им тесно даже на отдельной строке.
    private fun group(primary: JLabel, secondary: JLabel, gap: Int) = object : JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)) {
        init {
            isOpaque = false
            secondary.border = JBUI.Borders.emptyLeft(gap)
            add(primary)
            add(secondary)
        }

        // WrapLayout берёт максимум из обоих размеров, а FlowLayout суммирует ширины даже при переносе.
        override fun getMinimumSize(): Dimension = preferredSize

        override fun getPreferredSize(): Dimension {
            val full = super.getPreferredSize()
            val available = details.width - 2 * (details.layout as FlowLayout).hgap
            if (available <= 0 || full.width <= available) return full
            val first = primary.preferredSize
            val second = secondary.preferredSize
            return Dimension(maxOf(first.width, second.width), first.height + second.height)
        }
    }

    private class RemainingIcon(private val remaining: Int?) : Icon {
        override fun getIconWidth() = JBUI.scale(28)
        override fun getIconHeight() = JBUI.scale(5)

        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val graphics = g.create() as Graphics2D
            try {
                graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val height = iconHeight
                // Нулевой остаток отмечаем красным фоном, не рисуя ложного заполнения.
                if (remaining == 0) {
                    graphics.color = CcIcons.ERROR
                    graphics.composite = AlphaComposite.SrcOver.derive(0.35f)
                } else {
                    graphics.color = track
                }
                graphics.fillRoundRect(x, y, iconWidth, height, height, height)
                if (remaining == null || remaining <= 0) return

                val filled = (iconWidth * remaining / 100.0).roundToInt().coerceIn(1, iconWidth)
                graphics.color = if (remaining <= 20) CcIcons.WAITING else CcIcons.READY
                graphics.fillRoundRect(x, y, filled, height, height, height)
            } finally {
                graphics.dispose()
            }
        }

        private companion object {
            val track = JBColor(0xD5D8DE, 0x4C5058)
        }
    }

    private fun label(value: String, maxWidth: Int? = null) = object : JLabel() {
        init {
            // До установки текста из ACP отключаем HTML, в том числе загрузку картинок.
            putClientProperty("html.disable", true)
            font = JBUI.Fonts.smallFont()
            text = value
            // Swing обрабатывает HTML в подсказках независимо от настроек самой метки.
            if (maxWidth != null && '<' !in value && '>' !in value) toolTipText = value
        }

        override fun getMinimumSize(): Dimension = preferredSize

        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
            if (maxWidth != null) width = minOf(width, JBUI.scale(maxWidth))
        }
    }

    private fun period(minutes: Long) = when {
        minutes == 10080L -> CcBundle.message("chat.usage.week")
        minutes % 1440 == 0L -> CcBundle.message("chat.usage.days", (minutes / 1440).toString())
        minutes % 60 == 0L -> CcBundle.message("chat.usage.hours", (minutes / 60).toString())
        else -> CcBundle.message("chat.usage.minutes", minutes.toString())
    }

    private fun localTime(reset: Instant, now: Instant): String {
        val zone = ZoneId.systemDefault()
        val local = reset.atZone(zone)
        val pattern = if (local.toLocalDate() == now.atZone(zone).toLocalDate()) "HH:mm"
            else CcBundle.message("chat.usage.date")
        return local.format(DateTimeFormatter.ofPattern(pattern, I18n.formatLocale()))
    }
}
