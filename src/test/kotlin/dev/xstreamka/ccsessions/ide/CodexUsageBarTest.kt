package dev.xstreamka.ccsessions.ide

import com.intellij.testFramework.ApplicationRule
import dev.xstreamka.ccsessions.core.CodexAccount
import dev.xstreamka.ccsessions.core.CodexLimit
import dev.xstreamka.ccsessions.core.CodexUsage
import dev.xstreamka.ccsessions.core.I18n
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.SwingUtilities
import javax.swing.plaf.basic.BasicHTML

class CodexUsageBarTest {
    @get:Rule val app = ApplicationRule()

    private fun all(c: Component): List<Component> = listOf(c) +
        if (c is Container) c.components.filter { it.isVisible }.flatMap(::all) else emptyList()

    private fun CodexUsageBar.text() = all(this).filterIsInstance<JLabel>().joinToString(" ") { it.text }

    private fun onEdt(test: () -> Unit) = SwingUtilities.invokeAndWait {
        val original = I18n.localeProvider
        try {
            CcLanguage.install()
            I18n.localeProvider = { Locale.of("ru") }
            test()
        } finally {
            I18n.localeProvider = original
        }
    }

    @Test fun resetCountdownIncludesLocalDateAndAdaptsToTheRemainingTime() = onEdt {
        val reset = Instant.parse("2026-12-26T22:02:00Z")
        val zone = ZoneId.of("Europe/Moscow")
        fun remaining(minutes: Long) = usageReset(reset, reset.minusSeconds(minutes * 60), zone)
        val date = reset.atZone(zone).format(DateTimeFormatter.ofPattern("d MMM, HH:mm", I18n.formatLocale()))
        assertEquals("· сброс через 2 дн. 20 часов ($date)", remaining(68 * 60))
        assertEquals("· сброс через 1 час 5 мин ($date)", remaining(65))
        assertEquals("· сброс через 23 часа ($date)", remaining(23 * 60))
        assertEquals("· сброс через 12 часов ($date)", remaining(12 * 60))
        assertEquals("· сброс через 10 мин ($date)", remaining(10))
        assertEquals("· сброс через 1 мин ($date)", usageReset(reset, reset.minusMillis(1), zone))
        assertNull(remaining(0))
        assertNull(remaining(-1))
        I18n.localeProvider = { Locale.ENGLISH }
        assertEquals("· resets in 2 d 20 h (Dec 27, 01:02)", remaining(68 * 60))
    }

    @Test fun onlyReportedLimitsAndLocalReset() = onEdt {
        val bar = CodexUsageBar {}
        val reset = LocalDate.now().plusDays(2).atTime(14, 15).atZone(ZoneId.systemDefault())
        val week = CodexLimit(10080, 48, reset.toInstant())
        bar.render(CodexUsage(CodexAccount("demo@example.invalid", "Plus"), listOf(week)))
        val date = reset.format(DateTimeFormatter.ofPattern("d MMM, HH:mm", I18n.formatLocale()))
        assertTrue(bar.text().contains("demo@example.invalid"))
        assertTrue(bar.text().contains("Plus"))
        assertTrue(bar.text().contains("Неделя · осталось 48 % · сброс через "))
        assertTrue(bar.text().contains("($date)"))
        assertFalse(bar.text().contains("5 ч"))

        bar.render(CodexUsage(limits = listOf(CodexLimit(300, 72, null), week.copy(resetsAt = Instant.EPOCH))))
        assertTrue(bar.text().contains("5 ч · осталось 72 %"))
        assertTrue(bar.text().contains("Неделя · ожидаем обновления"))
        assertFalse(bar.text().contains("48 %"))
        assertFalse(bar.text().contains("сброс"))
        assertFalse(bar.text().contains("demo"))
    }

    @Test fun meterShowsRemainingShareAndClearsOnExpiry() = onEdt {
        val bar = CodexUsageBar {}
        fun meter(remaining: Int, reset: Instant? = null): BufferedImage {
            bar.render(CodexUsage(limits = listOf(CodexLimit(300, remaining, reset))))
            val label = all(bar).filterIsInstance<JLabel>().single()
            val icon = requireNotNull(label.icon)
            assertTrue(icon.iconWidth > 3 * icon.iconHeight)
            val image = BufferedImage(icon.iconWidth, icon.iconHeight, BufferedImage.TYPE_INT_ARGB)
            val graphics = image.createGraphics()
            try {
                icon.paintIcon(label, graphics, 0, 0)
            } finally {
                graphics.dispose()
            }
            return image
        }
        fun BufferedImage.sample(percent: Int) = getRGB(width * percent / 100, height / 2)

        val half = meter(50)
        val track = half.sample(75)
        assertEquals(CcIcons.READY.rgb, half.sample(25))
        assertNotEquals(CcIcons.READY.rgb, track)
        assertEquals(CcIcons.READY.rgb, meter(100).sample(75))
        val low = meter(20)
        assertEquals(CcIcons.WAITING.rgb, low.sample(10))
        assertEquals(track, low.sample(30))
        assertNotEquals(track, meter(0).sample(50))
        assertEquals(track, meter(100, Instant.EPOCH).sample(25))
    }

    @Test fun accountAndPeriodsShareOneRowWhenSpacePermits() = onEdt {
        val bar = CodexUsageBar {}
        val reset = Instant.now().plusSeconds(3600)
        bar.render(CodexUsage(CodexAccount("demo@example.invalid", "Plus"),
            listOf(CodexLimit(300, 72, reset), CodexLimit(10080, 48, reset))))
        val labels = all(bar).filterIsInstance<JLabel>()
        val (account, plan, first, time, week) = labels
        assertTrue(plan.font.isBold)
        assertNotEquals(first.foreground, time.foreground)

        val wide = bar.preferredSize
        fun layout(width: Int) {
            bar.setSize(width, wide.height * 4)
            all(bar).filterIsInstance<Container>().forEach { it.doLayout() }
        }
        fun JLabel.rect() = SwingUtilities.convertRectangle(parent, bounds, bar)
        fun oneRow() = labels.all { account.rect().centerY in it.rect().minY..it.rect().maxY }

        layout(wide.width + 20)
        assertTrue(oneRow())
        val planGap = plan.rect().x + plan.insets.left - account.rect().maxX
        assertTrue(first.rect().x - plan.rect().maxX > planGap)
        layout(week.rect().x)
        assertTrue(week.rect().y >= first.rect().maxY)
        layout(wide.width + 20)
        assertTrue(oneRow())
    }

    @Test fun accountIsPlainText() = onEdt {
        val bar = CodexUsageBar {}
        val address = "long-synthetic-account-address@example.invalid"
        bar.render(CodexUsage(account = CodexAccount(address, null)))
        val account = all(bar).filterIsInstance<JLabel>().first { it.text == address }
        assertEquals(address, account.toolTipText)

        val identity = "<html><b>demo</b>"
        val plan = "<html><i>test</i>"
        bar.render(CodexUsage(account = CodexAccount(identity, plan)))
        assertTrue(bar.text().contains(identity))
        assertTrue(bar.text().contains(plan))
        for (label in all(bar).filterIsInstance<JLabel>()) {
            assertNull(label.getClientProperty(BasicHTML.propertyKey))
            assertNull(label.toolTipText)
        }
    }

    @Test fun narrowBarWrapsResetBelowItsLimit() = onEdt {
        val bar = CodexUsageBar {}
        val reset = LocalDate.now().plusDays(2).atStartOfDay(ZoneId.systemDefault()).toInstant()
        bar.render(CodexUsage(limits = listOf(CodexLimit(10080, 48, reset))))
        val labels = all(bar).filterIsInstance<JLabel>()
        val period = labels.first { it.text.contains("Неделя") }
        val time = labels.first { it.text.contains("сброс") }
        val wide = bar.preferredSize
        bar.setSize(wide.width - period.preferredSize.width / 2, wide.height * 3)
        all(bar).filterIsInstance<Container>().forEach { it.doLayout() }
        val first = SwingUtilities.convertRectangle(period.parent, period.bounds, bar)
        val second = SwingUtilities.convertRectangle(time.parent, time.bounds, bar)
        assertTrue("bar="+bar.size+" before="+wide+" group="+time.parent.bounds+" parent="+time.parent.parent.bounds+" labels="+first+" "+second, second.y >= first.y + first.height)
        assertTrue(bar.bounds.contains(first))
        assertTrue(bar.bounds.contains(second))
        assertTrue(bar.preferredSize.height >= second.y + second.height)
    }

    @Test fun refreshAndStatusFollowState() = onEdt {
        var requests = 0
        val bar = CodexUsageBar { requests++ }
        bar.render(CodexUsage())
        val refresh = all(bar).filterIsInstance<JButton>().single()
        assertNotNull(refresh.icon)
        assertFalse(refresh.isEnabled)
        assertTrue(bar.text().contains("недоступны"))
        assertFalse(bar.text().contains("%"))

        bar.render(CodexUsage(canRefresh = true, loading = true))
        assertFalse(refresh.isEnabled)
        assertTrue(bar.text().contains("Обновляем"))
        refresh.doClick(0)
        assertEquals(0, requests)

        bar.render(CodexUsage(canRefresh = true, failed = true, limits = listOf(CodexLimit(300, 0, null))))
        assertTrue(bar.text().contains("Не удалось"))
        assertTrue(bar.text().contains("осталось 0 %"))
        assertTrue(refresh.isEnabled)
        refresh.doClick(0)
        assertEquals(1, requests)
    }
}
