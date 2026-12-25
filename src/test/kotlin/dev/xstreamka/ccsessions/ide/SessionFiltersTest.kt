package dev.xstreamka.ccsessions.ide

import com.intellij.testFramework.ApplicationRule
import dev.xstreamka.ccsessions.core.CodexIds
import dev.xstreamka.ccsessions.core.I18n
import dev.xstreamka.ccsessions.core.LiveState
import dev.xstreamka.ccsessions.core.LiveStatus
import dev.xstreamka.ccsessions.core.SessionMeta
import dev.xstreamka.ccsessions.core.SessionSummary
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.util.Locale
import javax.swing.SwingUtilities

class SessionFiltersTest {
    @get:Rule val app = ApplicationRule()

    private val claude = SessionSummary("00000000-0000-4000-8000-000000000001")
    private val codex = SessionSummary(CodexIds.key(claude.id))
    private val keys = listOf(
        "provider.all", "provider.claude", "provider.codex",
        "session.all", "session.active", "session.completed",
    )

    private fun onEdt(test: (CcSettings) -> Unit) = SwingUtilities.invokeAndWait {
        val original = I18n.localeProvider
        try {
            CcLanguage.install()
            I18n.localeProvider = { Locale.of("ru") }
            test(CcSettings())
        } finally {
            I18n.localeProvider = original
        }
    }

    private fun Component.visibleButtons(): List<ProviderFilterButton> = when {
        !isVisible -> emptyList()
        this is ProviderFilterButton -> listOf(this)
        this is Container -> components.flatMap { it.visibleButtons() }
        else -> emptyList()
    }

    private fun SessionFilters.assertState(provider: String?, status: String) {
        val visible = if (provider == null) keys.drop(3) else keys
        val buttons = visibleButtons()
        assertEquals(visible.map { CcBundle.message("panel.$it") }, buttons.map { it.text })
        val selected = visible.filterIndexed { i, _ -> buttons[i].isSelected }
        assertEquals(listOfNotNull(provider?.let { "provider.$it" }, "session.$status"), selected)
        assertEquals((provider != null && provider != "all") || status != "all", filtered)
    }

    @Test fun defaultsAndInvalidSettingsFallBackIndependently() = onEdt { service ->
        val settings = service.state
        val filters = SessionFilters(service) { fail("Unexpected change during sync") }
        val row = SessionRow(codex, SessionMeta(archived = true), null)
        filters.assertState("all", "all")
        assertTrue(filters.accepts(row))

        settings.providerFilter = "unknown"
        settings.sessionFilter = "active"
        filters.sync()
        filters.assertState("all", "active")
        assertFalse(filters.accepts(row))
        assertTrue(filters.accepts(row.copy(meta = SessionMeta())))

        settings.providerFilter = "claude"
        settings.sessionFilter = "unknown"
        filters.sync()
        filters.assertState("claude", "all")
        assertFalse(filters.accepts(row))
        assertTrue(filters.accepts(row.copy(summary = claude)))

        settings.providerFilter = "unknown"
        filters.sync()
        filters.assertState("all", "all")
        assertTrue(filters.accepts(row))
    }

    @Test fun reloadedSettingsAreUsedByExistingButtons() = onEdt { service ->
        val filters = SessionFilters(service) {}
        service.loadState(CcSettings.S().apply {
            providerFilter = "codex"
            sessionFilter = "completed"
        })
        filters.sync()
        filters.assertState("codex", "completed")
        filters.visibleButtons()[keys.indexOf("session.active")].doClick(0)
        assertEquals("active", service.state.sessionFilter)
        assertEquals("codex", service.state.providerFilter)
    }

    @Test fun clicksPersistBothSelectionsAndNotifyOnlyOnChange() = onEdt { service ->
        val settings = service.state
        var changes = 0
        val filters = SessionFilters(service) { changes++ }
        val idle = SessionRow(claude, SessionMeta(), LiveState(claude.id, LiveStatus.IDLE, 0, 0))
        val unmarked = SessionRow(codex, SessionMeta(), null)
        val air = idle.copy(summary = claude.copy(customTitle = "[archived] Task"))
        val archived = unmarked.copy(meta = SessionMeta(archived = true))
        val rows = arrayOf(idle, unmarked, air, archived)
        filters.assertState("all", "all")

        fun click(key: String, provider: String, status: String, vararg expected: SessionRow) {
            val button = filters.visibleButtons()[keys.indexOf(key)]
            val before = changes
            button.doClick(0)
            assertEquals(key, before + 1, changes)
            assertEquals(provider, settings.providerFilter)
            assertEquals(status, settings.sessionFilter)
            filters.assertState(provider, status)
            filters.sync()
            button.doClick(0)
            assertEquals(key, before + 1, changes)
            filters.assertState(provider, status)
            assertEquals("$provider/$status", expected.toList(), rows.filter(filters::accepts))
        }

        click("provider.claude", "claude", "all", idle, air)
        click("session.active", "claude", "active", idle)
        click("provider.codex", "codex", "active", unmarked)
        click("provider.all", "all", "active", idle, unmarked)
        click("session.completed", "all", "completed", air, archived)
        click("provider.claude", "claude", "completed", air)
        click("provider.codex", "codex", "completed", archived)
        SessionFilters(service) { fail() }.assertState("codex", "completed")
        click("session.all", "codex", "all", unmarked, archived)
        click("provider.all", "all", "all", *rows)
    }

    @Test fun unarchivingRequiresClearingBothArchiveMarkers() = onEdt { service ->
        val settings = service.state
        settings.sessionFilter = "completed"
        val filters = SessionFilters(service) { fail() }
        val air = claude.copy(customTitle = "[archived] Task")
        val now = System.currentTimeMillis()
        val both = SessionRow(air, SessionMeta(archived = true), LiveState(air.id, LiveStatus.WORKING, now, now))
        val pluginOnly = both.copy(summary = claude)
        val airOnly = both.copy(meta = SessionMeta())
        val restored = airOnly.copy(summary = claude)
        val codexTitle = SessionRow(codex.copy(customTitle = air.customTitle), SessionMeta(), null)
        val rows = listOf(both, pluginOnly, airOnly, restored, codexTitle)
        assertEquals(listOf(both, pluginOnly, airOnly), rows.filter(filters::accepts))

        settings.sessionFilter = "active"
        filters.sync()
        filters.assertState("all", "active")
        assertEquals(listOf(restored, codexTitle), rows.filter(filters::accepts))
    }

    @Test fun singleAgentHidesProviderButKeepsStatusAndSavedChoice() = onEdt { service ->
        val settings = service.state
        for (onlyCodex in listOf(false, true)) {
            settings.claudeEnabled = !onlyCodex
            settings.codexEnabled = onlyCodex
            val saved = if (onlyCodex) "claude" else "codex"
            settings.providerFilter = saved
            settings.sessionFilter = "all"
            val filters = SessionFilters(service) { fail() }
            val row = SessionRow(if (onlyCodex) codex else claude, SessionMeta(), null)
            filters.assertState(null, "all")
            assertTrue(filters.accepts(row))
            assertFalse(filters.accepts(row.copy(summary = if (onlyCodex) claude else codex)))

            settings.sessionFilter = "completed"
            filters.sync()
            filters.assertState(null, "completed")
            assertFalse(filters.accepts(row))
            val archived = row.copy(meta = SessionMeta(archived = true))
            assertTrue(filters.accepts(archived))
            assertEquals(saved, settings.providerFilter)

            settings.claudeEnabled = true
            settings.codexEnabled = true
            filters.sync()
            filters.assertState(saved, "completed")
            assertFalse(filters.accepts(archived))
        }
    }
}
