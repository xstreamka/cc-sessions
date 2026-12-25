package dev.xstreamka.ccsessions.ide

import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.ButtonGroup
import javax.swing.Icon
import javax.swing.JPanel

/** Две независимые группы. Выбор сохраняется в настройках и применяется во всех окнах IDE. */
internal class SessionFilters(
    private val settings: CcSettings,
    private val changed: () -> Unit,
) : JPanel(BorderLayout()) {
    private val providers = FilterBar(
        "provider", mapOf("all" to null, "claude" to CcIcons.Claude, "codex" to CcIcons.Codex),
    ) { settings.state.providerFilter = it }
    private val sessions = FilterBar(
        "session", mapOf("all" to null, "active" to null, "completed" to null),
    ) { settings.state.sessionFilter = it }

    init {
        add(providers, BorderLayout.NORTH)
        add(sessions, BorderLayout.CENTER)
        sync()
    }

    val filtered get() = providers.selected != "all" || sessions.selected != "all"

    fun sync() {
        val state = settings.state
        // При единственном источнике не применяем скрытый фильтр, но запоминаем его выбор.
        providers.isVisible = state.claudeEnabled && state.codexEnabled
        providers.select(state.providerFilter.takeIf { providers.isVisible })
        sessions.select(state.sessionFilter)
    }

    fun accepts(row: SessionRow): Boolean {
        val state = settings.state
        val providerMatches = if (row.summary.isCodex) {
            state.codexEnabled && providers.selected != "claude"
        } else {
            state.claudeEnabled && providers.selected != "codex"
        }
        if (!providerMatches) return false
        // «Завершить» ставит метку архива. Статус работающего процесса на неё не влияет.
        return when (sessions.selected) {
            "active" -> !row.archived
            "completed" -> row.archived
            else -> true
        }
    }

    private inner class FilterBar(
        prefix: String, icons: Map<String, Icon?>, save: (String) -> Unit,
    ) : JPanel(GridLayout(1, 0, JBUI.scale(2), 0)) {
        var selected = "all"
            private set
        private val group = ButtonGroup()
        private val buttons = icons.mapValues { (id, icon) ->
            ProviderFilterButton(CcBundle.message("panel.$prefix.$id"), icon).apply {
                margin = JBUI.insets(2, 4)
                iconTextGap = JBUI.scale(4)
                addActionListener {
                    if (selected == id) return@addActionListener
                    selected = id
                    save(id)
                    changed()
                }
                group.add(this)
                this@FilterBar.add(this)
            }
        }

        init {
            border = JBUI.Borders.emptyTop(4)
        }

        override fun doLayout() {
            super.doLayout()
            // Если длинная подпись не помещается, отдадим ей свободное место кнопки «Все».
            val last = buttons["completed"] ?: return
            val first = buttons.getValue("all")
            val middle = buttons.getValue("active")
            // UI кнопки добавляет к insets собственные отступы для рамки и текста.
            fun labelWidth(button: ProviderFilterButton) =
                button.getFontMetrics(button.font).stringWidth(button.text) + JBUI.scale(22)
            val extra = minOf(labelWidth(last) - last.width, first.width - labelWidth(first))
            if (extra <= 0) return
            first.setSize(first.width - extra, first.height)
            middle.setLocation(middle.x - extra, middle.y)
            last.setBounds(last.x - extra, last.y, last.width + extra, last.height)
        }

        fun select(id: String?) {
            selected = id?.takeIf { it in buttons } ?: "all"
            buttons.getValue(selected).isSelected = true
        }
    }
}
