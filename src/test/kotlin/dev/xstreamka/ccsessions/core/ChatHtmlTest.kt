package dev.xstreamka.ccsessions.core

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class ChatHtmlTest {
    private fun html(vararg items: ChatItem, showCommands: Boolean = false) =
        ChatHtml.render(items.toList(), showCommands = showCommands).text()

    private fun withLocale(locale: Locale, block: () -> Unit) {
        val previous = I18n.localeProvider
        I18n.localeProvider = { locale }
        try {
            block()
        } finally {
            I18n.localeProvider = previous
        }
    }

    private fun command(status: String) = ChatItem.Tool("id", "Run", status, "out")

    @Test fun claudeAuthorInBothHistoriesRespectsLocaleAndPageCache() {
        val items = listOf(ChatItem.Message(true, "Hi"), ChatItem.Message(false, "Hello"))
        for ((locale, user) in listOf(Locale.ROOT to "You", Locale.forLanguageTag("ru") to "Вы")) {
            withLocale(locale) {
                for (plain in listOf(false, true)) {
                    val codex = ChatHtml.render(items, plain = plain)
                    val claude = ChatHtml.render(items, codex, plain, agent = ChatAgent.CLAUDE)
                    if (plain) {
                        assertEquals("$user\nHi\n\nClaude\nHello", claude.text())
                    } else {
                        assertTrue("""<article class="user"><header>$user</header>""" in claude.text())
                        assertTrue("""<article class="assistant"><header>Claude</header>""" in claude.text())
                    }
                    assertTrue("Claude" in claude.patch(codex))
                    val next = ChatHtml.render(items, claude, plain, agent = ChatAgent.CLAUDE)
                    assertSame(claude.rows[1], next.rows[1])
                    assertTrue("Codex" in ChatHtml.render(items, next, plain).patch(next))
                }
            }
        }
    }

    @Test fun everyRunHasOneSummaryInHistoryOrderAcrossToggles() {
        val items = listOf(command("running"), command("completed"), ChatItem.Message(false, "reply"),
            command("completed"), ChatItem.Notice(ChatSeverity.INFO, "notice"), command("failed"))
        for (plain in listOf(false, true)) {
            val hidden = ChatHtml.render(items, plain = plain)
            val shown = ChatHtml.render(items, hidden, plain, showCommands = true)
            val again = ChatHtml.render(items, shown, plain)
            for (page in listOf(hidden, shown, again)) {
                val keys = if (page === shown) listOf(-2, 0, 1, 2, -5, 3, 4, -7, 5) else listOf(-2, 2, -5, 4, -7)
                val patch = JsonParser.parseString(page.patch(null)).asJsonArray
                assertEquals(keys, patch.map { it.asJsonArray[0].asInt })
                assertEquals(page.text(), patch.joinToString("\n\n") { it.asJsonArray[1].asString })
                for (i in keys) assertEquals(items.getOrNull(i), page.rows.getValue(i).item)
            }
            assertSame(hidden.rows[2], shown.rows[2])
            assertSame(shown.rows[4], again.rows[4])
            assertEquals(hidden.text(), again.text())
            if (plain) {
                assertEquals("2 commands · 1 running", shown.rows.getValue(-2).body)
                assertFalse("Run ·" in hidden.text())
                assertTrue("Run ·" in shown.text())
            } else {
                assertEquals(3, Regex("""data-commands="show"""").findAll(hidden.text()).count())
                assertEquals(3, Regex("""data-commands="hide"""").findAll(shown.text()).count())
                assertEquals(4, Regex("""<details class="tool"""").findAll(shown.text()).count())
            }
        }
    }

    @Test fun collapsedCommandsNeverExposeToolFieldsOrRenderDiffs() {
        val secret = "PRIVATE</button><script>"
        val diffs = object : AbstractList<ChatDiff>() {
            override val size = 1
            override fun get(index: Int): ChatDiff = error("hidden diff accessed")
        }
        val tool = ChatItem.Tool(secret, secret, secret, secret.repeat(20_000), diffs)
        for (plain in listOf(false, true)) {
            val page = ChatHtml.render(listOf(tool), plain = plain)
            assertEquals(listOf(-2), page.rows.keys.toList())
            assertNull(page.rows.getValue(-2).item)
            assertTrue(page.text().length < 300)
            assertFalse("PRIVATE" in page.patch(null) || "details" in page.text() || "completed" in page.text())
            if (plain) assertEquals("1 command", page.text())
        }
    }

    @Test fun summariesTrackStatusAndReuseRowsDuringStreaming() {
        for (plain in listOf(false, true)) for (show in listOf(false, true)) {
            val first = command("completed")
            val pending = command("pending").copy(id = "second")
            val initial = ChatHtml.render(listOf(first, pending), plain = plain, showCommands = show)
            assertTrue("2 commands · 1 pending" in initial.text())
            if (!plain) assertTrue("commands running" in initial.text())
            val active = pending.copy(status = "in_progress")
            val running = ChatHtml.render(listOf(first, active), initial, plain, show)
            assertTrue("2 commands · 1 running" in running.text())
            val output = ChatHtml.render(listOf(first, active.copy(text = "stream")), running, plain, show)
            assertSame(running.rows[-2], output.rows[-2])
            if (show) {
                assertSame(initial.rows[0], output.rows[0])
                assertNotSame(running.rows[1], output.rows[1])
                assertTrue("stream" in output.patch(running))
            } else assertEquals("[[-2,null]]", output.patch(running))
            val failed = ChatHtml.render(listOf(first, pending.copy(status = "failed")), output, plain, show)
            assertTrue("1 error" in failed.patch(output))
            if (!plain) assertTrue("commands failed" in failed.text())
            val done = ChatHtml.render(listOf(first, pending.copy(status = "completed")), failed, plain, show)
            assertTrue("2 commands completed" in done.patch(failed))
            if (!plain) assertTrue("commands completed" in done.text())
            val appended = ChatHtml.render(listOf(first, first, command("canceled")), done, plain, show)
            assertTrue("1 cancelled" in appended.patch(done))
            if (!plain) assertTrue("commands cancelled" in appended.text())
        }
    }

    @Test fun localizedButtonIncludesProblemsEvenWhileRunning() = withLocale(Locale.forLanguageTag("ru")) {
        val items = listOf("completed", "failed", "in_progress", "cancelled").map(::command)
        val button = """<button type="button" class="commands running" data-commands="show" aria-expanded="false">""" +
            """<span class="count">4 команды · выполняется 1</span><span class="problems">1 ошибка · отменено 1</span>""" +
            """<span class="toggle">Показать</span></button>"""
        val hidden = ChatHtml.render(items)
        assertEquals(button, hidden.text())
        assertEquals(button.replace("show", "hide").replace("false", "true").replace("Показать", "Скрыть"),
            ChatHtml.render(items, hidden, showCommands = true).rows.getValue(-2).body)
        assertEquals("4 команды · выполняется 1 · 1 ошибка · отменено 1",
            ChatHtml.render(items, hidden, plain = true).text())
    }

    @Test fun commandAndErrorCountsUseLocalizedForms() {
        fun summary(n: Int, status: String) = ChatHtml.render(List(n) { command(status) }, plain = true).text()
        withLocale(Locale.forLanguageTag("ru")) {
            assertEquals("Выполняется 1 команда", summary(1, "running"))
            assertEquals("Выполняются 4 команды", summary(4, "in_progress"))
            assertEquals("Выполнены 4 команды", summary(4, "completed"))
            assertEquals("Выполнено 5 команд", summary(5, "completed"))
            assertEquals("Выполнена 21 команда", summary(21, "completed"))
            assertEquals("2 команды · 2 ошибки", summary(2, "failed"))
            assertEquals("11 команд · 11 ошибок", summary(11, "failed"))
            assertEquals("114 команд · 114 ошибок", summary(114, "failed"))
            assertEquals("21 команда · 21 ошибка", summary(21, "failed"))
            assertEquals("22 команды · 22 ошибки", summary(22, "failed"))
        }
        withLocale(Locale.ENGLISH) {
            assertEquals("1 command completed", summary(1, "completed"))
            assertEquals("1 command · 1 error", summary(1, "failed"))
            assertEquals("21 commands · 21 errors", summary(21, "failed"))
        }
    }

    @Test fun aSummaryNearTheTextLimitKeepsTheSameVisibilityAfterExpansion() {
        val history = listOf(command("in_progress"), command("failed"), command("pending")) + List(2) { ChatItem.Message(false, "x".repeat(60_000)) }
        val remaining = 160_000 - ChatHtml.render(history + ChatItem.Message(false, ""), plain = true).text().length
        val items = history + ChatItem.Message(false, "a".repeat(remaining))
        val hidden = ChatHtml.render(items, plain = true)
        val expanded = ChatHtml.render(items, hidden, plain = true, showCommands = true)
        assertEquals(-2 in hidden.rows, -2 in expanded.rows)
        assertTrue(expanded.text().length <= 160_000)
    }

    @Test fun summaryKeepsItsToggleEvenWhenTheLastSlotCannotFitADetail() {
        val history = listOf(command("completed")) + List(999) { ChatItem.Message(false, "x") }
        val visible = ChatHtml.render(history, showCommands = true)
        assertTrue("data-commands=\"hide\"" in visible.rows.getValue(-2).body)
        assertTrue(0 !in visible.rows)
    }

    @Test fun truncationKeepsTheSummaryBeforeTheNewestCommands() {
        for (plain in listOf(false, true)) {
            for (items in listOf(List(1_100) { command("completed") },
                List(80) { command("completed").copy(text = "x".repeat(24_000)) })) {
                val page = ChatHtml.render(items, plain = plain, showCommands = true)
                val keys = page.rows.keys.toList()
                assertEquals(listOf(-1, -2), keys.take(2))
                assertEquals(items.lastIndex, keys.last())
                assertTrue(keys.size <= 1_001)
                assertTrue(page.text().length <= if (plain) 160_000 else 1_500_000)
                val hidden = ChatHtml.render(items, page, plain)
                assertEquals(listOf(-2), hidden.rows.keys.toList())
                assertEquals(hidden.rows.getValue(-2).body, ChatHtml.render(items, plain = plain).text())
            }
        }
    }

    @Test fun truncationNoteFitsWhenExpandedCommandsFillTheTextBudget() {
        val tools = MutableList(8) { command("completed").copy(text = "x".repeat(19_900)) }
        val spare = 160_000 - ChatHtml.render(tools, plain = true, showCommands = true).text().length
        tools[0] = tools[0].copy(text = tools[0].text + "x".repeat(spare))
        val page = ChatHtml.render(listOf(ChatItem.Message(true, "earlier")) + tools,
            plain = true, showCommands = true)
        assertEquals(listOf(-1, -3), page.rows.keys.take(2))
        assertTrue(page.text().length <= 160_000)
        assertEquals("8 commands completed", page.rows.getValue(-3).body)
    }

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
            showCommands = true,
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

    @Test fun historyThemeIsAppliedBeforeTheFirstScriptRuns() {
        val dark = ChatHtml.document("", "", dark = true).substringBefore("<head>")
        val light = ChatHtml.document("", "", dark = false).substringBefore("<head>")
        assertTrue("class=\"dark\"" in dark)
        assertFalse("class=\"dark\"" in light)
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
        val result = html(tool, showCommands = true)
        assertTrue("<details" in result && "<summary" in result)
        assertTrue("sample/path&amp;file.kt" in result && "&lt;output&gt;" in result)
        assertTrue("class=\"del\">- old" in result && "class=\"add\">+ new" in result)
        assertTrue("class=\"skip\"" in result && "second.kt" in result)
        assertFalse("class=\"del\">- " in result.substringAfter("second.kt"))
        val text = ChatHtml.render(listOf(ChatItem.Message(true, "Hi"), tool), plain = true, showCommands = true).text()
        for (part in listOf("Hi", "Edit", "<output>", "sample/path&file.kt", "- old", "+ new", "+ added")) {
            assertTrue(part, part in text)
        }
        assertFalse("<details" in text)
    }

    @Test
    fun patchReusesOnlyUnchangedRowsAndQuotesStreamedText() {
        val first = ChatItem.Tool("t", "Run", "in_progress", "out")
        val last = ChatItem.Message(false, "reply")
        val previous = ChatHtml.render(listOf(first, last), showCommands = true)
        val next = ChatHtml.render(listOf(first, last.copy(text = "\"\\\n</script>\u2028"), first), previous, showCommands = true)
        val patch = JsonParser.parseString(next.patch(previous)).asJsonArray
        assertEquals(listOf(-2, 0, 1, -4, 2), patch.map { it.asJsonArray[0].asInt })
        assertTrue(patch[0].asJsonArray[1].isJsonNull)
        assertTrue(patch[1].asJsonArray[1].isJsonNull)
        assertTrue("&lt;/script&gt;" in patch[2].asJsonArray[1].asString)
        assertFalse(next.patch(null).contains(",null]"))
        assertEquals("[]", ChatHtml.render(emptyList()).patch(next))
    }

    @Test
    fun keepsOpaqueToolAndFileKeysAcrossReorderedUpdates() {
        val files = listOf(ChatDiff("one", "a", "b"), ChatDiff("two", "c", "d"), ChatDiff("one", "e", "f"))
        val tool = ChatItem.Tool("synthetic-secret", "Edit", "in_progress", "", files)
        fun keys(t: ChatItem.Tool): List<String> {
            val result = html(t, showCommands = true)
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
            val text = ChatHtml.render(listOf(tool), plain = true, showCommands = true).text()
            assertTrue("insert  +1 -0" in text && "delete  +0 -1" in text)
            assertEquals(listOf("+ inserted", "- inserted"), text.lines().filter { it.startsWith("+ ") || it.startsWith("- ") })
            assertEquals(1, Regex("class=\"del\"").findAll(html(tool, showCommands = true)).count())
            assertEquals(1, Regex("class=\"add\"").findAll(html(tool, showCommands = true)).count())
        }
    }

    @Test
    fun omitsUnreliableStatsWhenNeitherWindowHasCommonTail() {
        val original = "line\n".repeat(900)
        val tool = ChatItem.Tool("t", "Edit", "completed", "", listOf(
            ChatDiff("many", original, "first\n" + original + "last")
        ))
        val result = html(tool, showCommands = true)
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
        val text = ChatHtml.render(listOf(tool), plain = true, showCommands = true).text()
        assertTrue("- ${prefix}old" in text && "+ ${prefix}new" in text)
        assertTrue("- old\n+ new" in text)
        assertTrue("deleted  +0 -1\n- gone" in text)
    }

    @Test
    fun keepsStreamedUnicodeIntactAtOutputLimits() {
        val text = "a".repeat(17_999) + "😀" + "b".repeat(12_000) + "😀" + "c".repeat(5_999)
        val result = html(ChatItem.Tool("t", "Run", "completed", text), showCommands = true)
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
        val result = html(tool, showCommands = true)
        assertTrue("END" in result && "file-0" in result)
        assertTrue("large tool: ${result.length}", result.length < 500_000)
        assertTrue(html(ChatItem.Message(false, ">".repeat(100_000))).length < 600_000)
        val items = List(10_000) { ChatItem.Message(false, "message-$it") }
        val page = ChatHtml.render(items).text()
        assertTrue("message-9999" in page && "message-0" !in page)
    }
}
