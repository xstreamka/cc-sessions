package dev.xstreamka.ccsessions.ide

import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.LightVirtualFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import javax.swing.SwingUtilities

class EditorFileLinkTest {
    @get:Rule val app = ApplicationRule()

    @Test fun cachedFilesUsePlatformClassAndCannotBeClaimedByNextInstance() = SwingUtilities.invokeAndWait {
        val link = EditorFileLink<Any>("cc.sessions.test")
        val owner = Any()
        val file = link.create("Initial", owner)
        assertSame(LightVirtualFile::class.java, file.javaClass)
        assertSame(owner, link.find(file))
        assertFalse(file.isWritable)
        file.updateTabName("Renamed")
        assertEquals("Renamed", file.name)
        assertFalse(file.isWritable)
        assertSame(owner, link.find(file))
        assertNull(EditorFileLink<Any>("cc.sessions.test").find(file))
        assertNull(link.find(LightVirtualFile("Renamed")))
    }

    @Test fun transcriptLookupKeepsSessionAndDoesNotMatchChat() = SwingUtilities.invokeAndWait {
        val tab = TranscriptVirtualFile("example", "Sample")
        assertSame(tab, TranscriptVirtualFile.from(tab.editorFile))
        assertEquals("example", TranscriptVirtualFile.from(tab.editorFile)?.sessionId)
        assertNull(CodexChatFile.from(tab.editorFile))
        assertTrue(TranscriptEditorProvider().accept(com.intellij.openapi.project.ProjectManager.getInstance().defaultProject, tab.editorFile))
    }
}
