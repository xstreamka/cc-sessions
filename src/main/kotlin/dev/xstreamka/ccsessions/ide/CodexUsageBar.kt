package dev.xstreamka.ccsessions.ide

import com.intellij.icons.AllIcons
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import dev.xstreamka.ccsessions.core.CodexUsage
import dev.xstreamka.ccsessions.core.I18n
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

internal class CodexUsageBar(onRefresh: () -> Unit) : JPanel(BorderLayout()) {
    private val details = JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(8), JBUI.scale(2))).apply {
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
        isEnabled = false
        addActionListener { onRefresh() }
    }
    private var current = CodexUsage()
    private val expiry = Timer(0) { render(current) }.apply { isRepeats = false }

    init {
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(2, 2, 2, 8))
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
        usage.account?.identity?.takeIf { it.isNotBlank() }?.let { details.add(label(it, 180)) }
        usage.account?.plan?.takeIf { it.isNotBlank() }?.let {
            details.add(label(it, 100).apply { font = font.deriveFont(Font.BOLD) })
        }

        val now = Instant.now()
        for (limit in usage.limits) {
            val expired = limit.resetsAt?.let { it <= now } == true
            val period = period(limit.minutes)
            val text = if (expired) CcBundle.message("chat.usage.pending", period)
                else CcBundle.message("chat.usage.remaining", period, limit.remaining.toString())
            val color = when {
                expired -> CcIcons.MUTED
                limit.remaining == 0 -> CcIcons.ERROR
                limit.remaining <= 20 -> CcIcons.WAITING
                else -> CcIcons.READY
            }
            val summary = label(text).apply { icon = DotIcon(color) }
            if (!expired && limit.resetsAt != null) {
                val reset = CcBundle.message("chat.usage.reset", localTime(limit.resetsAt, now))
                details.add(withReset(summary, label(reset)))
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

    // Переносим период целиком. Если он шире всей строки, размещаем сброс под остатком.
    private fun withReset(summary: JLabel, reset: JLabel) = object : JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)) {
        init {
            isOpaque = false
            reset.border = JBUI.Borders.emptyLeft(3)
            add(summary)
            add(reset)
        }

        // WrapLayout берёт максимум из обоих размеров, а FlowLayout суммирует ширины даже при переносе.
        override fun getMinimumSize(): Dimension = preferredSize

        override fun getPreferredSize(): Dimension {
            val full = super.getPreferredSize()
            val available = details.width - 2 * (details.layout as FlowLayout).hgap
            if (available <= 0 || full.width <= available) return full
            val first = summary.preferredSize
            val second = reset.preferredSize
            return Dimension(maxOf(first.width, second.width), first.height + second.height)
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
