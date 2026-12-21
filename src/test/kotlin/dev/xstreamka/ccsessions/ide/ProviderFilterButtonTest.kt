package dev.xstreamka.ccsessions.ide

import com.intellij.testFramework.ApplicationRule
import com.intellij.util.ui.JBUI
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.awt.image.BufferedImage
import javax.swing.ButtonGroup
import javax.swing.JToggleButton
import javax.swing.SwingUtilities

class ProviderFilterButtonTest {
    @get:Rule val app = ApplicationRule()

    @Test fun highlightFollowsSelectionAndSurvivesUiUpdate() = SwingUtilities.invokeAndWait {
        val all = ProviderFilterButton("Все", null)
        val codex = ProviderFilterButton("Codex", CcIcons.Codex)
        ButtonGroup().apply {
            add(all)
            add(codex)
        }

        fun ProviderFilterButton.fill(): Int {
            // Оставляем свободное место между рамкой и содержимым.
            setSize(preferredSize.width + JBUI.scale(40), preferredSize.height)
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
            val graphics = image.createGraphics()
            try {
                paint(graphics)
            } finally {
                graphics.dispose()
            }
            return image.getRGB(JBUI.scale(12), height / 2)
        }

        val normal = all.fill()
        val normalCodex = codex.fill()
        all.isSelected = true
        assertNotEquals(normal, all.fill())
        assertEquals(JToggleButton("Все").preferredSize, all.preferredSize)

        codex.doClick(0)
        assertFalse(all.isSelected)
        assertEquals(normal, all.fill())
        assertNull(all.getClientProperty("JButton.borderColor"))
        val selected = codex.fill()
        assertNotEquals(normalCodex, selected)

        codex.updateUI()
        assertTrue(codex.isSelected)
        assertEquals(selected, codex.fill())
        assertEquals(JBUI.CurrentTheme.Focus.focusColor(), codex.getClientProperty("JButton.borderColor"))
    }
}
