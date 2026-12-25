package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.util.IconLoader
import com.intellij.testFramework.ApplicationRule
import com.intellij.ui.icons.CachedImageIcon
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class PluginUnloadTest {
    @get:Rule val app = ApplicationRule()

    private val descriptor = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/resources/META-INF/plugin.xml")).documentElement

    @Test fun installationUsesPlatformRestartFlow() {
        assertEquals("true", descriptor.getAttribute("require-restart"))
    }

    @Test fun toolWindowUsesSameDetachedIconBeforeAndAfterOpening() {
        val window = descriptor.getElementsByTagName("toolWindow").item(0) as Element
        val icon = IconLoader.findIcon(window.getAttribute("icon"), CcIcons::class.java.classLoader)
        assertSame(CcIcons.ToolWindow, icon)
        assertTrue(icon is CachedImageIcon)
        // В кеше отключённых иконок IDE должен оставаться только URL, без пары путь + загрузчик.
        assertNull((icon as CachedImageIcon).getCoords())
        assertTrue(icon.url.toString().endsWith("/icons/ccSessions.svg"))
        // В headless-режиме до активации загрузчик возвращает заглушку 1×1 без обращения к кешу.
        val inactive = IconLoader.getDisabledIcon(icon) === icon
        if (inactive) IconLoader.activate()
        try {
            val disabled = IconLoader.getDisabledIcon(icon)
            assertNotSame(icon, disabled)
            assertTrue(icon.iconWidth > 1)
            assertEquals(icon.iconWidth, disabled.iconWidth)
            assertSame(disabled, IconLoader.getDisabledIcon(icon))
        } finally {
            if (inactive) IconLoader.deactivate()
        }
    }
}
