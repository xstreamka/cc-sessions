package dev.xstreamka.ccsessions.core

import com.google.gson.JsonObject
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpConversationTest {
    private val chat = AcpConversation()

    private fun json(raw: String) = requireNotNull(parseObject(raw))
    private fun update(raw: String) = chat.update(json(raw))

    private fun chunk(role: String, text: String, id: String? = null) {
        chat.update(JsonObject().apply {
            addProperty("sessionUpdate", role + "_message_chunk")
            if (id != null) addProperty("messageId", id)
            add("content", JsonObject().apply {
                addProperty("type", "text")
                addProperty("text", text)
            })
        })
    }

    @Test fun largeClaudeApprovalKeepsTheChangeVisibleAndMarksPartialPreview() {
        val common = "x".repeat(55_000)
        val request = json("""{"toolCall":{"title":"Write","content":[
          {"type":"diff","path":"demo.txt","oldText":"${common}BEFORE","newText":"${common}AFTER"}
        ]}}""")
        val detail = AcpConversation(ChatAgent.CLAUDE).permission(request, "req").detail
        assertTrue("BEFORE" in detail && "AFTER" in detail)
        assertTrue(I18n.msg("chat.history.partialDiff") in detail)
        assertTrue(detail.length < 50_000)
    }

    @Test fun claudeApprovalShowsTheProposedWriteWhenItIsOnlyInTheDiff() {
        val request = json("""{"toolCall":{"title":"Write","rawInput":{"file_path":"demo.txt"},"content":[
          {"type":"diff","path":"demo.txt","oldText":"BEFORE","newText":"AFTER"},
          {"type":"diff","path":"hidden","newText":"omitted","annotations":{"audience":["assistant"]}}
        ]}}""")
        val detail = AcpConversation(ChatAgent.CLAUDE).permission(request, "req").detail
        for (expected in listOf("demo.txt", "BEFORE", "AFTER")) assertTrue(expected in detail)
        assertFalse("omitted" in detail)
    }

    @Test fun noticesAreSeparateFromPromptsAndAnswers() {
        chunk("agent", "Before")
        update("""{"sessionUpdate":"notice","severity":"warning","title":"Cannot update","description":"timeout"}""")
        chunk("agent", "After")
        chunk("agent", "Warning: timeout\n\n")
        chunk("agent", "Config warning: test\n\n")
        chunk("agent", "Warning: normal reply", "named")
        chunk("user", "Warning: prompt")
        update("""{"sessionUpdate":"notice","severity":"error","title":"hidden","annotations":{"audience":["assistant"]}}""")
        update("""{"sessionUpdate":"notice","severity":"error","title":"Failed"}""")
        update("""{"sessionUpdate":"notice","severity":"new","title":"Update"}""")
        assertEquals(listOf(
            ChatItem.Message(false, "Before"),
            ChatItem.Notice(ChatSeverity.WARNING, "Cannot update", "timeout"),
            ChatItem.Message(false, "After"),
            ChatItem.Notice(ChatSeverity.WARNING, "Warning: timeout"),
            ChatItem.Notice(ChatSeverity.WARNING, "Config warning: test"),
            ChatItem.Message(false, "Warning: normal reply"),
            ChatItem.Message(true, "Warning: prompt"),
            ChatItem.Notice(ChatSeverity.ERROR, "Failed"),
            ChatItem.Notice(ChatSeverity.INFO, "Update"),
        ), chat.items())
    }

    @Test fun streamedReplyStartingWithWarningRemainsOneMessage() {
        chunk("agent", "Warning: ")
        chunk("agent", "example")
        assertEquals(listOf(ChatItem.Message(false, "Warning: example")), chat.items())
    }

    @Test fun noticeBetweenSubmissionAndEchoKeepsTheOriginalImageRow() {
        val image = ChatThumbnail(byteArrayOf(1))
        chat.userPrompt("caption", listOf(image))
        update("""{"sessionUpdate":"notice","severity":"warning","title":"timeout"}""")
        chunk("user", "caption", "echo")
        image("echo", image)
        assertEquals(2, chat.items().size)
        assertTrue(chat.rejectImages(image))
        assertTrue(chat.items().single() is ChatItem.Notice)
    }

    private val thumb = ChatThumbnail(byteArrayOf(1, 2))

    private fun image(id: String? = null, preview: ChatThumbnail? = thumb) {
        val event = json("""{"sessionUpdate":"user_message_chunk","content":{"type":"image","data":"ignored"}}""")
        if (id != null) event.addProperty("messageId", id)
        chat.update(event, preview)
    }

    // Дополняем PNG после IEND, чтобы проверить лимит base64 без большого растра.
    private fun picture(mib: Int = 0): ChatThumbnail {
        val out = ByteArrayOutputStream()
        MemoryCacheImageOutputStream(out).use {
            ImageIO.write(BufferedImage(320, 1, BufferedImage.TYPE_INT_RGB), "png", it)
        }
        val data = Base64.getEncoder().withoutPadding().encodeToString(out.toByteArray())
        return ChatImageEncoder.replay("image/png", data.padEnd(mib * 1024 * 1024, 'A'))
    }

    @Test fun originalsShareOneBudgetAcrossPromptsAndReplayButNotEchoes() {
        val oldest = picture(24)
        image("old", oldest)
        val sent = picture(24)
        chat.userPrompt("sent", listOf(sent))
        image("echo", picture(24))
        chunk("user", "sent", "echo")
        assertTrue(oldest.hasOriginal)
        assertTrue(sent.hasOriginal)
        val latest = picture()
        image("next", latest)
        assertFalse(oldest.hasOriginal)
        assertEquals(160, ChatImageEncoder.open(oldest)?.width)
        assertEquals(320, ChatImageEncoder.open(sent)?.width)
        assertTrue(latest.hasOriginal)
        assertEquals(3, chat.items().size)
    }

    @Test fun oneOriginalSharedByDifferentMessagesCountsOnlyOnce() {
        val sent = picture(25)
        chat.userPrompt("sent", listOf(sent))
        image("another", ChatThumbnail(sent.png, sent.original))
        chunk("user", "other", "another")
        val pictures = chat.items().map { (it as ChatItem.Message).images.single() }
        assertEquals(2, pictures.size)
        assertTrue(pictures.all { it.hasOriginal })
        assertSame(pictures.first().original, pictures.last().original)
        image("next", picture(25))
        assertTrue(pictures.none { it.hasOriginal })
    }

    @Test fun reencodedEchoCannotEvictDraftBeforeRejection() {
        val draft = picture(25)
        chat.userPrompt("retry", listOf(draft))
        image("echo", picture(24))
        assertTrue(chat.rejectImages(draft))
        assertTrue(draft.hasOriginal)
    }

    @Test fun rejectedDraftIsNoLongerSubjectToHistoryEviction() {
        val draft = picture()
        chat.userPrompt("retry", listOf(draft))
        assertTrue(chat.rejectImages(draft))
        image("one", picture(24))
        image("two", picture(24))
        assertEquals(320, ChatImageEncoder.open(draft)?.width)
        chat.userPrompt("retry", listOf(draft))
        assertSame(draft, (chat.items().last() as ChatItem.Message).images.single())
        assertTrue(draft.hasOriginal)
    }

    @Test fun droppingThumbnailRowAlsoReleasesItsOriginal() {
        val old = picture()
        image("old", old)
        repeat(64) { image(it.toString()) }
        assertFalse(old.hasOriginal)
        assertNull((chat.items().first() as ChatItem.Message).images.single().png)
    }

    @Test
    fun replayJoinsImagesByRoleAndIdWithoutChangingSnapshots() {
        image("a")
        val first = chat.items()
        chunk("agent", "answer", "a")
        chunk("user", "B", "b")
        image("b")
        chunk("user", "A", "a")
        image("a", null)
        image()
        chunk("user", "C")
        assertEquals(ChatItem.Message(true, "", listOf(thumb)), first.single())
        val items = chat.items().map { it as ChatItem.Message }
        assertEquals(listOf("A", "answer", "B", "C"), items.map { it.text })
        assertEquals(listOf(thumb.png, null), items.first().images.map { it.png })
        assertEquals(listOf(0, 1, 1), items.drop(1).map { it.images.size })
    }

    @Test
    fun ignoresHiddenAndNonUserImages() {
        val hidden = """"annotations":{"audience":["assistant"]}"""
        chat.update(json("""{"sessionUpdate":"user_message_chunk",$hidden,"content":{"type":"image"}}"""), thumb)
        chat.update(json("""{"sessionUpdate":"user_message_chunk","content":{"type":"image",$hidden}}"""), thumb)
        chat.update(json("""{"sessionUpdate":"agent_message_chunk","content":{"type":"image"}}"""), thumb)
        assertTrue(chat.items().isEmpty())
    }

    @Test
    fun promptEchoMayStartOrEndWithImagesAndOmitParts() {
        for (anonymous in listOf(true, false)) {
            for (order in listOf("iiab", "aibi", "abii", "ab", "ii")) {
                val id = if (anonymous) null else order
                chat.userPrompt("ab", listOf(thumb, thumb))
                val before = chat.items()
                for (part in order) {
                    if (part == 'i') image(id, null) else chunk("user", part.toString(), id)
                }
                chunk("agent", "ok")
                assertEquals(before + ChatItem.Message(false, "ok"), chat.items())
            }
        }
        chat.userPrompt("", listOf(thumb))
        val before = chat.items()
        chunk("user", "", "pic")
        image("pic")
        image("other")
        assertEquals(before + ChatItem.Message(true, "", listOf(thumb)), chat.items())
    }

    @Test
    fun mismatchedTextAfterAnImageKeepsTheOtherMessage() {
        chat.userPrompt("sent", listOf(thumb))
        val other = ChatThumbnail(byteArrayOf(3))
        image("new", other)
        chunk("user", "different", "new")
        assertEquals(listOf(
            ChatItem.Message(true, "sent", listOf(thumb)),
            ChatItem.Message(true, "different", listOf(other)),
        ), chat.items())
    }

    @Test fun delayedImageEchoDoesNotDuplicateTheAttachment() {
        chat.userPrompt("sent", listOf(thumb))
        chunk("user", "sent", "echo")
        chunk("agent", "answer")
        image("echo")
        assertEquals(1, (chat.items().first() as ChatItem.Message).images.size)
    }

    @Test fun distinctImageAfterPictureOnlyPromptIsNotAnEcho() {
        chat.userPrompt("", listOf(thumb))
        val other = ChatThumbnail(byteArrayOf(3))
        image("new", other)
        chunk("user", "caption", "new")
        assertEquals(ChatItem.Message(true, "caption", listOf(other)), chat.items().last())
    }

    @Test fun toolImageBytesDoNotAppearAsText() {
        val picture = """{"type":"image","mimeType":"image/png","data":"test-raw-picture"}"""
        update("""{"sessionUpdate":"tool_call","toolCallId":"a","content":[{"type":"content","content":$picture}],"rawOutput":$picture}""")
        assertTrue("test-raw-picture" !in chat.items().toString())
    }

    @Test
    fun boundsStoredThumbnailsAndKeepsRecentPictures() {
        repeat(1500) { image(it.toString()) }
        val items = chat.items().map { it as ChatItem.Message }
        assertTrue(items.sumOf { it.images.count { image -> image.png != null } } <= 1000)
        assertEquals(listOf(thumb), items.last().images)
    }

    @Test
    fun replayKeepsRepeatedPromptsAndAdjacentRepliesSeparate() {
        chunk("user", "Ещё", "u1")
        chunk("user", "Е", "u2")
        chunk("user", "щё", "u2")
        chunk("agent", "Раз", "a")
        chunk("agent", "Два", "b")
        chunk("agent", "!", "a")
        assertEquals(listOf(
            ChatItem.Message(true, "Ещё"), ChatItem.Message(true, "Ещё"),
            ChatItem.Message(false, "Раз!"), ChatItem.Message(false, "Два"),
        ), chat.items())
    }

    @Test
    fun streamingPreservesWhitespaceAndPreviousSnapshots() {
        chunk("user", "Вопрос", "1")
        chunk("agent", "**А**", "1")
        val first = chat.items()
        chunk("agent", "\n  ", "1")
        update("""{"sessionUpdate":"agent_thought_chunk","messageId":"1","content":{"type":"text","text":"скрыто"}}""")
        chunk("agent", "<b>", "1")
        assertEquals(ChatItem.Message(false, "**А**"), first.last())
        assertEquals(ChatItem.Message(false, "**А**\n  <b>"), chat.items().last())
        assertSame(first.first(), chat.items().first())
        assertEquals(2, chat.items().size)
    }

    @Test
    fun anonymousStreamStopsAtToolsRolesAndExplicitIds() {
        chunk("agent", "да")
        chunk("agent", "да")
        update("""{"sessionUpdate":"tool_call","toolCallId":"t","title":"Чтение"}""")
        chunk("agent", "после")
        chunk("agent", "отдельно", "next")
        chunk("agent", "без id")
        chunk("user", "вопрос")
        assertEquals(listOf("дада", "после", "отдельно", "без id", "вопрос"),
            chat.items().filterIsInstance<ChatItem.Message>().map { it.text })
    }

    @Test
    fun onlyOneEchoPerSendEvenWhenSplitOrRepeated() {
        chat.userPrompt("Ещё")
        val sent = chat.items()
        chunk("user", "Е", "echo")
        assertEquals(sent, chat.items())
        chunk("user", "щё", "echo")
        assertSame(sent.single(), chat.items().single())
        chunk("user", "Ещё", "another")
        chat.userPrompt("Ещё")
        chunk("user", "Ещё")
        assertEquals(List(3) { ChatItem.Message(true, "Ещё") }, chat.items())
        assertEquals(1, sent.size)
    }

    @Test
    fun similarPromptIsNotAnEchoAndLaterRepetitionSurvives() {
        chat.userPrompt("abcd")
        chunk("user", "ab", "u")
        chunk("user", "X", "u")
        chat.userPrompt("abcd")
        chunk("agent", "ok")
        chunk("user", "abcd")
        assertEquals(listOf("abcd", "abX", "abcd", "ok", "abcd"),
            chat.items().map { (it as ChatItem.Message).text })
    }

    private val model = """{"type":"select","category":"model","id":"model","currentValue":"b",
        "options":[{"group":"g","name":"G","options":[{"name":"Alpha","value":"a"}]},
                   {"group":"h","name":"H","options":[{"name":"Beta","value":"b"}]}]}"""
    private val mode = """{"type":"select","category":"mode","id":"mode","currentValue":"ask",
        "options":[{"name":"Ask","value":"ask"}]}"""

    private val standard = """{"value":"off","name":"Standard"}"""
    private val fast = """{"value":"fast","name":"Fast"}"""
    private val ultra = """{"value":"ultrafast","name":"Ultra Fast"}"""

    @Test
    fun fastModeTracksTheReportedSelectionAndDisappearsWithTheOption() {
        chat.configure(json("""{"configOptions":[$model,{"id":"fast-mode","type":"select","category":"speed",
            "currentValue":"off","options":[$standard,$fast]}]}"""))
        assertEquals(ChatSelector("fast-mode", "off", listOf(ChatOption("off", "Standard"), ChatOption("fast", "Fast"))),
            chat.config.speed)
        assertEquals("b", chat.config.model?.current)

        update("""{"sessionUpdate":"config_option_update","configOptions":[{"id":"fast-mode","type":"select",
            "currentValue":"ultrafast","options":[null,$standard,{"value":false},$fast,$ultra]}]}""")
        assertEquals("ultrafast", chat.config.speed?.current)
        assertEquals(listOf("off", "fast", "ultrafast"), chat.config.speed?.options?.map { it.value })

        update("""{"sessionUpdate":"config_option_update","configOptions":[$model]}""")
        assertNull(chat.config.speed)
    }

    @Test
    fun fastModeRequiresTheExactSelectIdBothChoicesAndAListedCurrentValue() {
        for (option in listOf(
            """{"id":"other","type":"select","category":"speed","currentValue":"off","options":[$standard,$fast]}""",
            """{"id":"fast-mode","type":"boolean","currentValue":"off","options":[$standard,$fast]}""",
            """{"id":"fast-mode","type":"select","currentValue":"off","options":[$standard,$ultra]}""",
            """{"id":"fast-mode","type":"select","currentValue":"fast","options":[$fast,$ultra]}""",
            """{"id":"fast-mode","type":"select","currentValue":"ultrafast","options":[$standard,$fast]}""",
            """{"id":"fast-mode","type":"select","currentValue":false,"options":[$standard,$fast]}""",
            """{"id":"fast-mode","type":"select","currentValue":"off","options":{}}""",
        )) {
            chat.configure(json("""{"configOptions":[$model,$option]}"""))
            assertNull(option, chat.config.speed)
            assertEquals("b", chat.config.model?.current)
        }
    }

    @Test
    fun modelAndEffortComeFromFullSelectListsOnly() {
        chat.configure(json("""{"configOptions":[$mode,$model,
            {"type":"select","category":"thought_level","id":"reasoning_effort","currentValue":"high",
             "options":[{"value":"low","name":"Low"},{"value":"high","name":"High"}]}]}"""))
        val selected = ChatSelector("model", "b", listOf(ChatOption("a", "Alpha"), ChatOption("b", "Beta")))
        assertEquals(ChatConfig(selected, ChatSelector("reasoning_effort", "high",
            listOf(ChatOption("low", "Low"), ChatOption("high", "High")))), chat.config)

        update("""{"sessionUpdate":"config_option_update","configOptions":[$mode,$model]}""")
        assertEquals(ChatConfig(model = selected), chat.config)
        chat.configure(json("""{"configOptions":[$mode,{"id":"model","type":"boolean","currentValue":true}]}"""))
        assertEquals(ChatConfig(), chat.config)
    }

    @Test
    fun selectorIdsAndProviderSpecificValuesSurviveConfigChanges() {
        chat.configure(json("""{"configOptions":[
            {"type":"select","category":"model","id":"provider","currentValue":"a","options":[{"value":"a","name":"A"}]},
            {"type":"select","id":"effort","currentValue":"max","options":[{"value":"max","name":"Max"}]}]}"""))
        assertEquals("provider", chat.config.model?.id)
        assertEquals(ChatSelector("effort", "max", listOf(ChatOption("max", "Max"))), chat.config.effort)
        chat.configure(json("""{"configOptions":[{"type":"select","id":"reasoning_effort","currentValue":"low",
            "options":[{"value":"low","name":"Low"}]}]}"""))
        assertNull(chat.config.model)
        assertEquals("low", chat.config.effort?.current)
    }

    @Test
    fun sessionTitleChangesOnlyWhenSupplied() {
        update("""{"sessionUpdate":"session_info_update","title":"Сеанс"}""")
        update("""{"sessionUpdate":"session_info_update","updatedAt":"2026-01-01T10:00:00Z"}""")
        assertEquals("Сеанс", chat.title)
        update("""{"sessionUpdate":"session_info_update","title":null}""")
        assertNull(chat.title)
    }

    @Test
    fun toolUpdatesKeepPositionDiffsAndUnchangedItems() {
        update("""{"sessionUpdate":"tool_call","toolCallId":"edit","title":"Правка","status":"in_progress",
            "content":[{"type":"diff","path":"a","oldText":"old\n","newText":"new\n"},
                       {"type":"diff","path":"b","oldText":null,"newText":"created"},
                       {"type":"diff","path":"c","oldText":"removed","newText":""}]}""")
        update("""{"sessionUpdate":"tool_call","toolCallId":"second","title":"Чтение"}""")
        val before = chat.items()
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"edit","status":"completed","title":"Готово"}""")
        val after = chat.items()
        val diffs = listOf(ChatDiff("a", "old\n", "new\n"), ChatDiff("b", "", "created"), ChatDiff("c", "removed", ""))
        assertEquals(ChatItem.Tool("edit", "Правка", "in_progress", "", diffs), before.first())
        assertEquals(ChatItem.Tool("edit", "Готово", "completed", "", diffs), after.first())
        assertSame(before[1], after[1])
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"edit","status":"completed"}""")
        assertSame(after.first(), chat.items().first())
    }

    @Test
    fun structuredContentReplacesEarlierOutputAndWinsOverRawFallback() {
        update("""{"sessionUpdate":"tool_call","toolCallId":"t","title":"Выполнение",
            "rawInput":{"command":"echo demo","cwd":"/sample"},"content":[{"type":"terminal","terminalId":"t"}]}""")
        assertTrue((chat.items().single() as ChatItem.Tool).text.contains("echo demo"))
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"t","rawOutput":"черновик"}""")
        assertEquals("черновик", (chat.items().single() as ChatItem.Tool).text)
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"completed","rawOutput":{"exit_code":0},
            "content":[{"type":"content","content":{"type":"text","text":"demo"}},
                       {"type":"content","content":{"type":"text","text":"done"}}]}""")
        assertEquals(ChatItem.Tool("t", "Выполнение", "completed", "demo\ndone"), chat.items().single())
    }

    @Test
    fun firstReportMayBeAnUpdateAndNewContentReplacesThePreviousDiff() {
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"x","title":"Правка","status":"pending",
            "content":[{"type":"diff","path":"a","newText":"new"}]}""")
        val tool = chat.items().single() as ChatItem.Tool
        assertEquals(listOf(ChatDiff("a", "", "new")), tool.diffs)
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"x","status":"failed",
            "content":[{"type":"content","content":{"type":"text","text":"ошибка"}}]}""")
        assertEquals(ChatItem.Tool("x", "Правка", "failed", "ошибка"), chat.items().single())
    }

    @Test
    fun permissionDescribesCommandAndPreservesOnlyAgentChoices() {
        val request = json("""{"toolCall":{"toolCallId":"cmd","title":"Запуск",
            "rawInput":{"command":"echo demo","cwd":"/sample"},
            "content":[{"type":"content","content":{"type":"text","text":"Доступ к сети"}}]},
            "_meta":{"permission_prompt":{"title":"Выполнить?","description":"Проверка"}},
            "options":[{"optionId":"yes:42","kind":"allow_once","name":"Разрешить"},
                       {"optionId":"stop","kind":"reject_once","name":"Отклонить"},
                       null,{"name":"Без id"},{"optionId":false,"name":"Ошибка"}]}""")
        val permission = chat.permission(request, "req")
        assertEquals("req", permission.id)
        assertEquals("Выполнить?", permission.title)
        assertTrue(permission.detail.contains("Проверка"))
        assertTrue(permission.detail.contains("echo demo"))
        assertTrue(permission.detail.contains("/sample"))
        assertTrue(permission.detail.contains("Доступ к сети"))
        assertEquals(listOf(ChatOption("yes:42", "Разрешить"), ChatOption("stop", "Отклонить")), permission.options)
        assertTrue(chat.items().isEmpty())
    }

    @Test
    fun sparsePermissionUsesKnownCallAndAffectedPaths() {
        update("""{"sessionUpdate":"tool_call","toolCallId":"f","title":"Правка",
            "content":[{"type":"diff","path":"demo.txt","oldText":"A","newText":"B"}]}""")
        val before = chat.items().single()
        val permission = chat.permission(json("""{"toolCall":{"toolCallId":"f",
            "locations":[{"path":"other.txt"}]},"options":[]}"""), "request")
        assertEquals("Правка", permission.title)
        assertTrue(permission.detail.contains("demo.txt"))
        assertTrue(permission.detail.contains("other.txt"))
        assertTrue(permission.options.isEmpty())
        assertSame(before, chat.items().single())
    }

    @Test
    fun malformedUpdatesDoNotInventItemsOrPermissionChoices() {
        update("""{"sessionUpdate":"tool_call","toolCallId":false,"title":"?"}""")
        update("""{"sessionUpdate":"tool_call_update","toolCallId":" "}""")
        update("""{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":true}}""")
        update("""{"sessionUpdate":"agent_message_chunk","content":{"type":"image","data":"ignored"}}""")
        update("""{"sessionUpdate":"agent_message_chunk","content":[]}""")
        update("""{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"скрыто"}}""")
        update("""{"sessionUpdate":"unknown","title":"?"}""")
        assertTrue(chat.items().isEmpty())
        assertNull(chat.title)
        chat.configure(json("""{"configOptions":[null,false,$model,{"id":"effort","type":"select",
            "currentValue":"x","options":[1,{},{"value":false}]}]}"""))
        update("""{"sessionUpdate":"config_option_update","configOptions":{}}""")
        assertEquals("b", chat.config.model?.current)
        assertNull(chat.config.effort)
        val permission = chat.permission(json("""{"toolCall":[],"options":[null,{"optionId":{}},5]}"""), "r")
        assertTrue(permission.options.isEmpty())
        assertTrue(permission.title.isNotBlank())
    }

    @Test
    fun malformedPartsDoNotHideValidToolContent() {
        update("""{"sessionUpdate":"tool_call","toolCallId":"x","title":"Данные","content":[
            null,[],{"type":"diff","path":"bad","newText":[]},{"type":"diff","newText":"x"},
            {"type":"content","content":{"type":"text","text":"ok"}}]}""")
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"x","content":{},"title":[],"status":true}""")
        assertEquals(ChatItem.Tool("x", "Данные", "pending", "ok"), chat.items().single())
    }

    @Test
    fun assistantOnlyContentIsNotShownInRepliesOrTools() {
        val hidden = """{"type":"text","text":"скрыто","annotations":{"audience":["assistant"]}}"""
        val visible = """{"type":"text","text":"ответ","annotations":{"audience":["assistant","user"]}}"""
        update("""{"sessionUpdate":"agent_message_chunk","content":$hidden}""")
        update("""{"sessionUpdate":"agent_message_chunk","content":$visible}""")
        update("""{"sessionUpdate":"tool_call","toolCallId":"t","title":"Тест","content":[
            {"type":"content","content":$hidden},{"type":"content","content":$visible}]}""")
        assertEquals(listOf(ChatItem.Message(false, "ответ"), ChatItem.Tool("t", "Тест", "pending", "ответ")), chat.items())
    }

    @Test
    fun hiddenContentCannotReappearThroughRawOutputOrPermissionHistory() {
        update("""{"sessionUpdate":"tool_call","toolCallId":"t","title":"Тест","content":[
            {"type":"content","content":{"type":"text","text":"скрыто","annotations":{"audience":["assistant"]}}}],
            "rawOutput":"скрыто"}""")
        assertEquals("", (chat.items().single() as ChatItem.Tool).text)
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"t","rawOutput":{"result":"скрыто"}}""")
        assertEquals("", (chat.items().single() as ChatItem.Tool).text)
        val permission = chat.permission(json("""{"toolCall":{"toolCallId":"t"}}"""), "r")
        assertEquals("", permission.detail)
    }

    @Test
    fun rawOutputStaysRestrictedAfterEmptyAndVisibleContentForTheSameCall() {
        update("""{"sessionUpdate":"tool_call","toolCallId":"t","title":"Тест","content":[
            {"type":"content","content":{"type":"text","text":"скрыто","annotations":{"audience":["assistant"]}}}]}""")
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"t","content":[]}""")
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"t","rawOutput":"скрыто"}""")
        assertEquals("", (chat.items().single() as ChatItem.Tool).text)

        update("""{"sessionUpdate":"tool_call_update","toolCallId":"t","content":[
            {"type":"content","content":{"type":"text","text":"видно","annotations":{"audience":["user"]}}}]}""")
        assertEquals("видно", (chat.items().single() as ChatItem.Tool).text)
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"completed","rawOutput":"скрыто"}""")
        update("""{"sessionUpdate":"tool_call","toolCallId":"other","title":"Другой","rawOutput":"результат"}""")
        assertEquals(listOf("видно", "результат"), chat.items().map { (it as ChatItem.Tool).text })
    }

    @Test
    fun nestedAudienceAppliesToRawOutputAndPermissionInputWithoutHidingVisibleSiblings() {
        val blocks = """[{"annotations":{"audience":["assistant"]},"content":{"type":"text","text":"скрыто"}},
            {"content":{"type":"text","text":"скрыто","annotations":{"audience":[]}}},
            {"content":{"type":"text","text":"видно","annotations":{"audience":["user"]}}}]"""
        update("""{"sessionUpdate":"tool_call","toolCallId":"t","title":"Тест","rawOutput":{"result":{"content":$blocks}}}""")
        val permission = chat.permission(json("""{"toolCall":{"toolCallId":"t",
            "rawInput":{"command":"echo demo","args":[{"content":$blocks}]}}}"""), "r")
        for (text in listOf((chat.items().single() as ChatItem.Tool).text, permission.detail)) {
            assertTrue(text.contains("видно"))
            assertTrue("скрыто" !in text)
        }
        assertTrue(permission.detail.contains("echo demo"))
    }

    @Test
    fun permissionSkipsHiddenWrappersDiffsLocationsAndPromptDetails() {
        val restricted = """"annotations":{"audience":["assistant"]}"""
        val request = json("""{"_meta":{"permission_prompt":{$restricted,"description":"скрыто"}},
            "toolCall":{"toolCallId":"t","title":"Тест","content":[
                {"type":"content",$restricted,"content":{"type":"text","text":"скрыто"}},
                {"type":"diff",$restricted,"path":"скрыто","newText":"скрыто"},
                {"type":"content","content":{"type":"text","text":"видно"}}],
                "locations":[{$restricted,"path":"скрыто"},{"path":"demo.txt"}]}}""")
        assertEquals("видно\ndemo.txt", chat.permission(request, "r").detail)
    }

    @Test
    fun brokenDiffCannotEraseKnownChangesButExplicitEmptyListCan() {
        update("""{"sessionUpdate":"tool_call","toolCallId":"f","title":"Правка",
            "content":[{"type":"diff","path":"a","newText":"ok"}]}""")
        val original = chat.items().single()
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"f",
            "content":[false,{"type":"diff","path":"a","oldText":{},"newText":"?"}]}""")
        assertSame(original, chat.items().single())
        update("""{"sessionUpdate":"tool_call_update","toolCallId":"f","content":[]}""")
        assertTrue((chat.items().single() as ChatItem.Tool).diffs.isEmpty())
    }

    @Test
    fun commandInPermissionIsReadableEvenWithQuotesAndLineBreaks() {
        val permission = chat.permission(json("""{"toolCall":{"toolCallId":"cmd","title":"Запуск",
            "rawInput":{"command":"echo \"test\"\necho end","cwd":"/sample"}},"options":[]}"""), "r")
        assertEquals("Запуск", permission.title)
        assertTrue(permission.detail.contains("echo \"test\"\necho end"))
        assertTrue(permission.detail.contains("/sample"))
    }
}
