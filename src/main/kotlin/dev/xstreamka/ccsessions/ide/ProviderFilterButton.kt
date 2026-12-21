package dev.xstreamka.ccsessions.ide

import com.intellij.ui.ColorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import javax.swing.Icon
import javax.swing.JToggleButton

internal class ProviderFilterButton(text: String, icon: Icon?) : JToggleButton(text, icon) {
    init {
        addItemListener { updateHighlight() }
    }

    override fun updateUI() {
        super.updateUI()
        // После смены темы заново смешиваем цвета для уже выбранной кнопки.
        if (isSelected) updateHighlight()
    }

    private fun updateHighlight() {
        // Штатный UI JetBrains сам рисует заливку, рамку и фокус с учётом масштаба.
        val accent = if (isSelected) JBUI.CurrentTheme.Focus.focusColor() else null
        putClientProperty("JButton.backgroundColor", accent?.let {
            ColorUtil.mix(UIUtil.getPanelBackground(), it, 0.12)
        })
        putClientProperty("JButton.borderColor", accent)
        putClientProperty("JButton.textColor", if (isSelected) JBUI.CurrentTheme.Button.buttonForeground() else null)
    }
}
