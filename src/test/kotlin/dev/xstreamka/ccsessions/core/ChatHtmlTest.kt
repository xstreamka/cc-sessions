package dev.xstreamka.ccsessions.core

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class ChatHtmlTest {
    private fun html(vararg items: ChatItem) = ChatHtml.render(items.toList()).text()

    @Test fun noticesKeepTechnicalDetailsAndEscapeUntrustedText() {
        val warning = ChatItem.Notice(ChatSeverity.WARNING,
            "Warning: Codex could not update marketplace `demo`: timed out after 30s\nfatal: <img src=x>")
        val body = html(warning)
        assertTrue(I18n.msg("chat.notice.marketplaceTimeout", "demo") in body)
        assertTrue("notice warning" in body && "demo" in body && "<details" in body)
        assertTrue("timed out after 30s" in body && "&lt;img src=x&gt;" in body)
        assertFalse("<img " in body || "<article class=\"assistant\"" in body)
        assertTrue(warning.title in ChatHtml.render(listOf(warning), plain = true).text())
        val error = html(ChatItem.Notice(ChatSeverity.ERROR, "<fail>", "</pre><script>bad</script>"))
        assertTrue("notice error" in error && "&lt;fail&gt;" in error)
        assertFalse("<script>" in error)
        assertTrue("notice info" in html(ChatItem.Notice(ChatSeverity.INFO, "ok")))
        assertFalse("notice warning" in html(ChatItem.Message(true, "Warning: text")))
    }

    @Test fun resolvesOnlyVisibleUserImageButtonsOnThisPage() {
        val first = ChatThumbnail(byteArrayOf(1))
        val second = ChatThumbnail(byteArrayOf(2))
        val missing = ChatThumbnail(null)
        val message = ChatItem.Message(true, "photos", listOf(first, second, missing))
        val page = ChatHtml.render(listOf(message))
        val ids = Regex("""<button [^>]*data-image="([a-f0-9-]+)"""").findAll(page.text())
            .map { it.groupValues[1] }.toList()
        assertEquals(2, ids.distinct().size)
        assertSame(first, page.image(ids.first()))
        assertSame(second, page.image(ids.last()))
        assertNull(page.image("file:///tmp/other.png"))
        assertNull(page.image(missing.id))
        assertNull(ChatHtml.render(listOf(message.copy(user = false))).image(ids.first()))
        assertNull(ChatHtml.render(listOf(message), plain = true).image(ids.first()))
        assertSame(second, ChatHtml.render(listOf(message, ChatItem.Message(false, "ok")), page).image(ids.last()))
        assertNull(ChatHtml.render(emptyList(), page).image(ids.first()))
    }

    @Test
    fun rendersOnlyUserThumbnailsAsPngAndUsesLocalizedFallbacks() {
        val image = ChatThumbnail(byteArrayOf(1, 2, 3))
        val message = ChatItem.Message(true, "![x](file:///tmp/x) ![y](https://example.invalid/y) <img src=x>",
            listOf(image, ChatThumbnail(null)))
        val result = html(message)
        val label = I18n.msg("content.image")
        assertEquals(1, Regex("<img ").findAll(result).count())
        assertTrue("""src="data:image/png;base64,AQID"""" in result)
        assertTrue(">$label<" in result)
        assertFalse("href=\"file:" in result || "<img" in html(message.copy(user = false)))
        val plain = ChatHtml.render(listOf(message), plain = true).text()
        assertTrue(plain.endsWith("$label\n$label") && "AQID" !in plain)
        assertTrue("; img-src data:;" in ChatHtml.document("", ""))
    }

    @Test
    fun limitsImagesEvenInNewestRow() {
        val image = ChatThumbnail(ByteArray(120_000))
        val result = html(ChatItem.Message(true, "latest", List(100) { image }))
        assertTrue("latest" in result && result.length <= 1_500_000)
        assertTrue(I18n.msg("content.image") in result)
    }

    @Test
    fun separatesAuthorsAndRendersMarkdown() {
        val result = html(
            ChatItem.Message(true, "**Prompt**"),
            ChatItem.Message(false, "Reply with `inline`\n\n```kt\nval a = x < y\n```"),
        )
        assertTrue(result.indexOf("class=\"user\"") in 0 until result.indexOf("class=\"assistant\""))
        assertTrue("<b>Prompt</b>" in result)
        assertTrue("<code>inline</code>" in result)
        assertTrue("data-lang=\"kt\"" in result && "x &lt; y" in result)
    }

    @Test
    fun escapesAllSourcesAndReservesMarkdownPlaceholders() {
        val attack = "</summary><script>alert(1)</script><img src=x onerror='x'>\""
        val result = html(
            ChatItem.Message(true, attack),
            ChatItem.Message(false, "\u000099\u0000 \u0001123\u0001 `ok` $attack"),
            ChatItem.Tool(attack, attack, attack, attack, listOf(ChatDiff(attack, attack, "new"))),
        )
        assertFalse("<script" in result || "<img" in result || "\u0000" in result || "\u0001" in result)
        assertTrue("&lt;script&gt;" in result && "<code>ok</code>" in result)
        assertFalse("data-file=" in result || "href=" in result)
    }

    @Test
    fun allowsOnlyExplicitWebNavigation() {
        val web = "https://example.invalid/path?q=1&b=2"
        val unsafe = listOf("javascript:alert(1)", "file:///test", "data:text/html,test", "//test", "http:///path", "https://x\ny")
        val result = html(ChatItem.Message(false,
            "[x](javascript:alert(1)) [x](data:text/html,test) [x](file:///test) " +
                "[doc]($web) ![image](https://example.invalid/image)"))
        assertFalse("<img" in result || "href=\"javascript:" in result || "href=\"file:" in result || "href=\"data:" in result)
        assertTrue("href=\"https://example.invalid/path?q=1&amp;b=2\"" in result)
        for (url in unsafe) assertFalse(url, ChatHtml.canBrowse(url, userGesture = true, redirect = false))
        assertTrue(ChatHtml.canBrowse(web, true, false))
        assertTrue(ChatHtml.canBrowse("http://example.invalid", true, false))
        assertFalse(ChatHtml.canBrowse(web, false, false))
        assertFalse(ChatHtml.canBrowse(web, true, true))
    }

    @Test
    fun documentPermitsOnlyBundledScriptAndStyle() {
        val page = ChatHtml.document("body {}", "window.ready = true")
        assertTrue("Content-Security-Policy" in page && "default-src 'none'" in page)
        assertTrue("base-uri 'none'" in page && "form-action 'none'" in page)
        val nonce = Regex("script-src 'nonce-([^']+)'").find(page)!!.groupValues[1]
        assertTrue("<script nonce=\"$nonce\">window.ready = true</script>" in page)
        assertTrue("style-src 'nonce-$nonce'" in page && "<style nonce=\"$nonce\">body {}</style>" in page)
        assertFalse("unsafe-inline" in page || "unsafe-eval" in page || " src=" in page)
    }

    @Test
    fun toolsIncludePathsEscapedOutputAndCollapsedLineDiffInBothViews() {
        val same = "keep\n".repeat(12)
        val tool = ChatItem.Tool("a", "Edit", "completed", "<output>", listOf(
            ChatDiff("sample/path&file.kt", same + "old", same + "new"),
            ChatDiff("second.kt", "", "added"),
        ))
        val result = html(tool)
        assertTrue("<details" in result && "<summary" in result)
        assertTrue("sample/path&amp;file.kt" in result && "&lt;output&gt;" in result)
        assertTrue("class=\"del\">- old" in result && "class=\"add\">+ new" in result)
        assertTrue("class=\"skip\"" in result && "second.kt" in result)
        assertFalse("class=\"del\">- " in result.substringAfter("second.kt"))
        val text = ChatHtml.render(listOf(ChatItem.Message(true, "Hi"), tool), plain = true).text()
        for (part in listOf("Hi", "Edit", "<output>", "sample/path&file.kt", "- old", "+ new", "+ added")) {
            assertTrue(part, part in text)
        }
        assertFalse("<details" in text)
    }

    @Test
    fun patchReusesOnlyUnchangedRowsAndQuotesStreamedText() {
        val first = ChatItem.Tool("t", "Run", "in_progress", "out")
        val last = ChatItem.Message(false, "reply")
        val previous = ChatHtml.render(listOf(first, last))
        val next = ChatHtml.render(listOf(first, last.copy(text = "\"\\\n</script>\u2028"), first), previous)
        val patch = JsonParser.parseString(next.patch(previous)).asJsonArray
        assertEquals(3, patch.size())
        assertTrue(patch[0].asJsonArray[1].isJsonNull)
        assertTrue("&lt;/script&gt;" in patch[1].asJsonArray[1].asString)
        assertEquals(2, patch[2].asJsonArray[0].asInt)
        assertFalse(next.patch(null).contains(",null]"))
        assertEquals("[]", ChatHtml.render(emptyList()).patch(next))
    }

    @Test
    fun keepsOpaqueToolAndFileKeysAcrossReorderedUpdates() {
        val files = listOf(ChatDiff("one", "a", "b"), ChatDiff("two", "c", "d"), ChatDiff("one", "e", "f"))
        val tool = ChatItem.Tool("synthetic-secret", "Edit", "in_progress", "", files)
        fun keys(t: ChatItem.Tool): List<String> {
            val result = html(t)
            assertFalse(t.id in result)
            return Regex("""data-key="([a-z0-9:-]+)"""").findAll(result).map { it.groupValues[1] }.toList()
        }
        val initial = keys(tool)
        assertEquals(4, initial.toSet().size)
        val update = tool.copy(text = "output", diffs = listOf(files[1], files[0].copy(after = "new"), files[2]))
        assertEquals(listOf(initial[0], initial[2], initial[1], initial[3]), keys(update))
        assertEquals(listOf(initial[0], initial[3], initial[2], initial[1]), keys(tool.copy(diffs = files.reversed())))
        assertNotEquals(initial.first(), keys(tool.copy(id = "other-id")).first())

        val single = keys(tool.copy(diffs = listOf(files[0])))
        for (second in listOf(files[2], files[0].copy(after = "another"))) {
            val pair = tool.copy(diffs = listOf(files[0], second))
            val both = keys(pair)
            assertEquals(single, both.take(2))
            assertNotEquals(both[1], both[2])
            assertEquals(both, keys(pair.copy(diffs = listOf(files[0], second.copy(after = "updated")))))
        }
    }

    @Test
    fun alignedDiffWindowsDoNotInventEditsAtLineOrCharacterLimit() {
        for (width in listOf(4, 80)) {
            val original = (1..800).joinToString("\n") { it.toString().padStart(width, '0') }
            val inserted = "inserted\n$original"
            val tool = ChatItem.Tool("t", "Edit", "completed", "", listOf(
                ChatDiff("insert", original, inserted), ChatDiff("delete", inserted, original)
            ))
            val text = ChatHtml.render(listOf(tool), plain = true).text()
            assertTrue("insert  +1 -0" in text && "delete  +0 -1" in text)
            assertEquals(listOf("+ inserted", "- inserted"), text.lines().filter { it.startsWith("+ ") || it.startsWith("- ") })
            assertEquals(1, Regex("class=\"del\"").findAll(html(tool)).count())
            assertEquals(1, Regex("class=\"add\"").findAll(html(tool)).count())
        }
    }

    @Test
    fun omitsUnreliableStatsWhenNeitherWindowHasCommonTail() {
        val original = "line\n".repeat(900)
        val tool = ChatItem.Tool("t", "Edit", "completed", "", listOf(
            ChatDiff("many", original, "first\n" + original + "last")
        ))
        val result = html(tool)
        assertTrue("many" in result)
        assertFalse("class=\"minus\"" in result || "class=\"plus\"" in result)
    }

    @Test
    fun keepsWholeLinesInOrdinaryDiffsAndFindsChangesBeyondThePreviewLimit() {
        val prefix = "x".repeat(300)
        val large = "same\n".repeat(25_000)
        val tool = ChatItem.Tool("a", "Edit", "completed", "", listOf(
            ChatDiff("line", prefix + "old", prefix + "new"),
            ChatDiff("large", large + "old", large + "new"),
            ChatDiff("deleted", "gone\n", ""),
        ))
        val text = ChatHtml.render(listOf(tool), plain = true).text()
        assertTrue("- ${prefix}old" in text && "+ ${prefix}new" in text)
        assertTrue("- old\n+ new" in text)
        assertTrue("deleted  +0 -1\n- gone" in text)
    }

    @Test
    fun keepsStreamedUnicodeIntactAtOutputLimits() {
        val text = "a".repeat(17_999) + "😀" + "b".repeat(12_000) + "😀" + "c".repeat(5_999)
        val result = html(ChatItem.Tool("t", "Run", "completed", text))
        assertEquals(result, result.toByteArray().decodeToString())
        assertTrue("a".repeat(100) in result && "c".repeat(100) in result)
    }

    @Test
    fun longMarkdownSeparatorsAndNestedQuotesStayReadable() {
        val message = "-".repeat(2_000) + "\n" + "> ".repeat(64) + "text"
        assertTrue("text" in html(ChatItem.Message(false, message)))
    }

    @Test
    fun boundsLongOutputDiffAndHistoryWhileKeepingNewestMessage() {
        val large = "x\n".repeat(300_000)
        val tool = ChatItem.Tool("t", "tool", "failed", large + "END", List(100) {
            ChatDiff("file-$it", large + "old", large + "new")
        })
        val result = html(tool)
        assertTrue("END" in result && "file-0" in result)
        assertTrue("large tool: ${result.length}", result.length < 500_000)
        assertTrue(html(ChatItem.Message(false, ">".repeat(100_000))).length < 600_000)
        val items = List(10_000) { ChatItem.Message(false, "message-$it") }
        val page = ChatHtml.render(items).text()
        assertTrue("message-9999" in page && "message-0" !in page)
    }
}
