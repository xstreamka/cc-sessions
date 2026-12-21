package dev.xstreamka.ccsessions.core

import com.google.gson.JsonObject
import dev.xstreamka.ccsessions.ide.parseTranscriptForView
import dev.xstreamka.ccsessions.ide.restoreCandidates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class CodexTranscriptViewTest {
    private val uuid = "12345678-0000-4000-8000-000000000001"
    private val key = CodexIds.key(uuid)
    private val other = CodexIds.key("abcdef12-0000-4000-8000-000000000002")
    private val viewer = TranscriptHtml()
    private val options = TranscriptHtml.Options(dark = true)

    @Test fun claudeViewKeepsTheTranscriptPathForChatActions() {
        val path = Path.of("projects", "-sample", "$uuid.jsonl")
        val transcript = parseTranscriptForView(uuid, emptySequence(), 0, null, path)
        assertEquals(path, transcript.summary.file)
    }

    @Test
    fun codexUsesIndexedNameAndFileButDisplaysNativeIds() {
        val source = SessionSummary(
            id = key, customTitle = "Example thread", cwd = "/sample/app", model = "example-model",
            file = Path.of("sessions", "2026", "01", "01", "rollout-example-$uuid.jsonl"),
            forkedFrom = other, prompts = 1, assistantMessages = 1,
        )
        val lines = sequenceOf(
            """{"type":"event_msg","payload":{"type":"user_message","message":"Example prompt"}}""",
            """{"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Example reply"}]}}""",
            """{"type":"assistant","message":{"role":"assistant","content":"wrong parser"}}""",
        )
        val t = parseTranscriptForView(key, lines, 512L, source)
        assertEquals(source.file, t.summary.file)
        assertEquals(key, t.summary.id)
        val html = viewer.document(t, options)
        val md = MarkdownExport.export(t)
        for (result in listOf(html, md)) {
            for (part in listOf("Example thread", "/sample/app", "example-model", uuid, "Example prompt", "Example reply")) {
                assertTrue(part, result.contains(part))
            }
            assertFalse(result.contains("wrong parser"))
            assertFalse(result.contains("Claude"))
            assertFalse(result.contains("codex-"))
        }
        assertTrue(html.contains("<div class=\"who\">Codex "))
        assertTrue(html.contains("abcdef12"))
        assertTrue(md.contains("### 🤖 Codex"))
        assertTrue(viewer.header(t.summary, options.copy(alias = "Alias & <test>")).contains("<h1>Alias &amp; &lt;test&gt;</h1>"))
        assertTrue(MarkdownExport.export(t, "Alias").startsWith("# Alias\n"))
    }

    @Test
    fun noInternalPrefixInEmptyTitle() {
        val t = Transcript(emptyList(), SessionSummary(key))
        val title = I18n.msg("session.empty", uuid.take(8))
        assertTrue(viewer.header(t.summary, options).contains("<h1>$title</h1>"))
        assertTrue(MarkdownExport.export(t).startsWith("# $title\n"))
    }

    @Test
    fun codexToolsDoNotAcquireClaudeActions() {
        val input = JsonObject().apply {
            addProperty("file_path", "/sample/path.kt")
            addProperty("url", "https://example.invalid/path")
            addProperty("command", "example-command")
            addProperty("old_string", "before")
            addProperty("new_string", "after")
        }
        val items = listOf("Read", "Edit", "WebFetch", "Bash").map { name ->
            TItem.ToolCall(null, name, name, input, ToolResult("sample output\n```\n<script>test</script>", false, null))
        }
        val t = Transcript(items, SessionSummary(key))
        val html = viewer.items(t)
        assertTrue(html.contains("/sample/path.kt"))
        assertTrue(html.contains("example-command"))
        assertTrue(html.contains("&lt;script&gt;test&lt;/script&gt;"))
        for (pattern in listOf("data-file=", "href=", "<script>", "class=\"cmd\"", "class=\"diff\"")) {
            assertFalse(pattern, html.contains(pattern))
        }
        val md = MarkdownExport.export(t)
        assertTrue(md.contains("sample output"))
        assertFalse(md.contains("```diff"))
        assertFalse(md.contains("$ example-command"))
        assertTrue(md.contains("\n````\nsample output\n```\n<script>test</script>\n````\n"))
        assertFalse(MarkdownExport.export(t, o = MarkdownExport.Options(includeToolOutput = false)).contains("sample output"))
    }

    @Test
    fun unclosedCodexMessageCannotExposeToolImageOrSwallowNextReply() {
        val image = "![pixel](https://example.invalid/pixel.png)"
        for (marker in listOf("```", "~~~")) {
            val body = "$marker\nunfinished"
            val fence = if (marker == "```") "````" else "```"
            for (message in listOf(TItem.UserPrompt(null, body), TItem.AssistantText(null, body, null))) {
                val tool = TItem.ToolCall(null, "call", "sample", JsonObject(), ToolResult(image, false, null))
                val t = Transcript(listOf(message, tool, TItem.AssistantText(null, "Next reply", null)), SessionSummary(key))
                val md = MarkdownExport.export(t)
                // Каждая граница стоит в первой колонке. Картинка целиком внутри собственного блока.
                assertTrue(md.endsWith(
                    "\n\n$fence\n$body\n$fence\n\n- 🔧 `sample`\n\n" +
                        "```\n{}\n```\n\n```\n$image\n```\n\n### 🤖 Codex\n\nNext reply\n\n"
                ))
            }
        }
    }

    @Test
    fun codexToolFenceIsLongerThanEmbeddedMarkersEvenWhenClipped() {
        val image = "![pixel](https://example.invalid/pixel.png)"
        val output = "`````\n$image\n~~~\nlast line"
        val tool = TItem.ToolCall(null, "call", "sample", JsonObject(), ToolResult(output, false, null))
        val t = Transcript(listOf(tool), SessionSummary(key, model = "example\r\n~~~"))
        val md = MarkdownExport.export(t, "Title\n```", MarkdownExport.Options(maxOutputLines = 3))
        assertTrue(md.startsWith("# Title ```\n"))
        assertFalse(md.contains("example\r\n~~~"))
        val more = I18n.msg("export.moreLines", 1)
        assertTrue(md.endsWith("\n\n``````\n`````\n$image\n~~~\n$more\n``````\n\n"))
    }

    @Test
    fun codexContentDoesNotOpenLocalResourcesOrShowThinking() {
        val t = Transcript(listOf(
            TItem.UserPrompt(null, "See `src/sample.kt:3`"),
            TItem.AssistantText(null, "`/sample/test.txt` <img src='file:///sample'> ![x](file:///sample) [go](command:test)", null),
            TItem.Thinking(null, "hidden reasoning"),
        ), SessionSummary(key))
        val html = viewer.items(t)
        val md = MarkdownExport.export(t, o = MarkdownExport.Options(includeThinking = true))
        assertTrue(html.contains("<code>src/sample.kt:3</code>"))
        assertFalse(html.contains("data-file="))
        assertFalse(html.contains("href="))
        assertFalse(md.contains("![x]("))
        assertFalse(md.contains("[go]("))
        for (result in listOf(html, md)) {
            assertFalse(result.contains("<img"))
            assertFalse(result.contains("hidden reasoning"))
        }
    }

    @Test
    fun sameUuidWithoutPrefixKeepsClaudeRendering() {
        val lines = sequenceOf(
            """{"type":"event_msg","payload":{"type":"agent_message","message":"wrong parser"}}""",
            """{"type":"assistant","message":{"id":"m1","role":"assistant","content":"See `src/example.kt:7`"}}""",
        )
        val t = parseTranscriptForView(uuid, lines, 42L, null)
        assertEquals(42L, t.summary.sizeBytes)
        val html = viewer.items(t)
        assertTrue(html.contains("<div class=\"who\">Claude "))
        assertTrue(html.contains("data-file=\"src/example.kt\" data-line=\"7\""))
        assertFalse(html.contains("wrong parser"))
        assertTrue(MarkdownExport.export(t).contains("### 🤖 Claude"))
    }

    @Test
    fun restoreDefersDisabledAndUnavailableSourcesBeforeDroppingMissingTabs() {
        val ids = listOf(other, uuid, key)
        val noLookup: (String) -> Boolean = { error("Unexpected lookup: $it") }
        assertEquals(listOf(uuid), restoreCandidates(ids, false, { true }, noLookup))
        assertEquals(listOf(uuid), restoreCandidates(ids, true, { it == uuid }, noLookup))
        assertEquals(emptyList<String>(), restoreCandidates(listOf("codex-invalid"), true, { true }, noLookup))
        val candidates = restoreCandidates(ids, true, { true }) {
            assertTrue(CodexIds.isCodex(it))
            it == key
        }
        assertEquals(listOf(uuid, key), candidates)
        val sessions = TabsRestore.sessions(candidates, { it == key }, { false }, { false })
        val transcripts = TabsRestore.transcripts(candidates) { it == key }
        for (plan in listOf(sessions, transcripts)) {
            assertEquals(listOf(key), plan.restore)
            assertEquals(listOf(uuid), plan.drop)
            assertEquals(listOf(other, key), OpenTabsList.removedAll(ids, plan.drop))
        }
        assertEquals(listOf(other, key), restoreCandidates(ids, true, CodexIds::isCodex) { true })
    }
}
