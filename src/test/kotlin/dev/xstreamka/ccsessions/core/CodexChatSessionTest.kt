package dev.xstreamka.ccsessions.core

import com.google.gson.JsonObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CodexChatSessionTest {
    private val id = "01911111-2222-7333-8444-555555555555"
    private val pool = Executors.newScheduledThreadPool(2)
    private val fake = Agent()
    private lateinit var chat: CodexChatSession

    @After fun cleanup() {
        if (::chat.isInitialized) chat.close()
        fake.destroy()
        pool.shutdownNow()
    }

    private fun start(
        existing: String? = null,
        fork: Boolean = false,
        images: Boolean = false,
        agent: ChatAgent = ChatAgent.CODEX,
        steering: Boolean = false,
    ) {
        chat = CodexChatSession(pool, { ChatLaunch(fake, "/mock") }, existing, fork, agent = agent) {}
        chat.start()
        val init = fake.read("initialize")
        assertEquals(1L, init.obj("params")!!.long("protocolVersion"))
        val capabilities = init.obj("params")!!.obj("clientCapabilities")!!
        assertNotNull(capabilities.obj("session")!!.obj("notices"))
        val elicitation = checkNotNull(capabilities.obj("elicitation"))
        assertEquals(JsonObject(), elicitation.obj("form"))
        assertFalse(elicitation.has("url"))
        val meta = if (steering) ""","_meta":{"steering":{"supported":true}}""" else ""
        fake.reply(init, """{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"promptCapabilities":{"image":$images},"sessionCapabilities":{"fork":{}}}$meta}""")
    }

    private fun until(f: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (!f() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue("Unexpected state: ${chat.state().phase} ${chat.state().error}", f())
    }

    private fun startTurn(
        agent: ChatAgent = ChatAgent.CODEX,
        steering: Boolean = false,
        images: Boolean = false,
    ): JsonObject {
        start(images = images, agent = agent, steering = steering)
        fake.reply(fake.read("session/new"), """{"sessionId":"$id"}""")
        until { chat.state().phase == ChatPhase.READY }
        assertEquals(steering, chat.state().steeringSupported)
        assertTrue(chat.send("main"))
        return fake.readPrompt("main")
    }

    private fun Agent.readPrompt(text: String, steering: Boolean = false, image: ChatImage? = null): JsonObject {
        val request = read(if (steering) "_session/steering" else "session/prompt")
        val params = request.obj("params")!!
        assertEquals(id, params.str("sessionId"))
        val blocks = params.arr("prompt")!!
        assertEquals(if (image == null) 1 else 2, blocks.size())
        assertEquals("text", blocks[0].asJsonObject.str("type"))
        assertEquals(text, blocks[0].asJsonObject.str("text"))
        if (image != null) {
            val block = blocks[1].asJsonObject
            assertEquals("image", block.str("type"))
            assertEquals("image/png", block.str("mimeType"))
            assertEquals(image.data, block.str("data"))
        }
        if (steering) assertEquals("promptRequired", params.obj("_meta")?.obj("steering")?.str("idleBehavior"))
        return request
    }

    private fun userTexts() = chat.state().items.filterIsInstance<ChatItem.Message>().filter { it.user }.map { it.text }

    @Test fun urgentDraftDoesNotResumePausedMessages() {
        val main = startTurn(steering = true)
        assertTrue(chat.enqueue("waiting"))
        chat.stop()
        fake.read("session/cancel")
        fake.reply(main, """{"stopReason":"cancelled"}""")
        fake.assertNoRequests()
        assertTrue(chat.send("separate"))
        val turn = fake.readPrompt("separate")
        assertTrue(chat.enqueue("urgent", urgent = true))
        fake.reply(fake.readPrompt("urgent", steering = true), """{"outcome":"injected"}""")
        fake.endTurn(turn)
        fake.assertNoRequests()
        assertTrue(chat.state().queuePaused)
        assertEquals("waiting", chat.state().queue.single().preview)
    }

    @Test fun staleButtonsCannotInterruptTheNextTurn() {
        val main = startTurn()
        val previous = chat.state().turnId
        assertTrue(chat.enqueue("first"))
        assertTrue(chat.enqueue("second"))
        fake.endTurn(main)
        val first = fake.readPrompt("first")
        chat.stop(previous)
        chat.sendQueued(chat.state().queue.single().id, previous)
        assertFalse(chat.enqueue("urgent", urgent = true, expectedTurn = previous))
        fake.assertNoRequests()
        fake.endTurn(first)
        fake.endTurn(fake.readPrompt("second"))
        fake.assertNoRequests()
    }

    @Test fun partialEchoSpanningSteeringConfirmationAppearsOnce() {
        val main = startTurn(steering = true)
        assertTrue(chat.enqueue("urgent", urgent = true))
        val steer = fake.readPrompt("urgent", steering = true)
        fun echo(part: String) = push("session/update", """{"sessionId":"$id","update":{"sessionUpdate":"user_message_chunk","messageId":"m","content":{"type":"text","text":"$part"}}}""")
        echo("urg")
        fake.reply(steer, """{"outcome":"injected"}""")
        echo("ent")
        fake.endTurn(main)
        fake.assertNoRequests()
        assertEquals(listOf("main", "urgent"), userTexts())
    }

    @Test fun queuedPromptsBecomeVisibleInOrderOnlyAfterEndTurn() {
        val main = startTurn(steering = true)
        assertFalse(chat.send("busy"))
        assertTrue(chat.enqueue("first"))
        assertTrue(chat.enqueue("second"))
        val state = chat.state()
        assertEquals(ChatPhase.RUNNING, state.phase)
        assertEquals(LiveStatus.WORKING, state.liveOverlay(true))
        assertFalse(state.queuePaused)
        assertNull(state.sendingId)
        assertEquals(listOf("first", "second"), state.queue.map { it.preview })
        assertEquals(listOf("main"), userTexts())
        fake.assertNoRequests()

        fake.endTurn(main)
        val first = fake.readPrompt("first")
        assertEquals(listOf(state.queue.last()), chat.state().queue)
        assertEquals(listOf("main", "first"), userTexts())
        fake.assertNoRequests()
        fake.endTurn(first)
        val second = fake.readPrompt("second")
        assertTrue(chat.state().queue.isEmpty())
        assertEquals(listOf("main", "first", "second"), userTexts())
        fake.endTurn(second)
        fake.assertNoRequests()
        assertEquals(ChatPhase.READY, chat.state().phase)
        assertEquals(LiveStatus.IDLE, chat.state().liveOverlay(true))
    }

    @Test fun queuedImagesAreSnapshottedAndRemovalUsesStableIdsEvenForIdenticalPreviews() {
        val main = startTurn(images = true)
        val image = ChatImage("YQ==", ChatThumbnail(null))
        val draft = mutableListOf(image)
        assertTrue(chat.enqueue("same", listOf(ChatImage("Yg==", ChatThumbnail(null)))))
        assertTrue(chat.enqueue("same", draft))
        draft.clear()
        val (removed, kept) = chat.state().queue
        assertNotEquals(removed.id, kept.id)
        assertEquals(1, kept.imageCount)
        assertFalse(chat.state().toString().contains(image.data))
        chat.removeQueued(removed.id)
        assertTrue(chat.enqueue("later"))
        val later = chat.state().queue.last()
        chat.removeQueued(removed.id)
        chat.sendQueued(removed.id)
        assertEquals(listOf(kept, later), chat.state().queue)
        chat.removeQueued(later.id)
        assertEquals(listOf(kept), chat.state().queue)
        fake.assertNoRequests()

        fake.endTurn(main)
        val request = fake.readPrompt("same", image = image)
        assertEquals(1, (chat.state().items.last() as ChatItem.Message).images.size)
        fake.endTurn(request)
        fake.assertNoRequests()
        assertTrue(chat.state().queue.isEmpty())
    }

    @Test fun enqueueStillAcceptsTheDraftIfTheTurnJustFinished() {
        val main = startTurn(steering = true)
        fake.endTurn(main)
        until { chat.state().phase == ChatPhase.READY }
        assertTrue(chat.enqueue("late"))
        fake.endTurn(fake.readPrompt("late"))
        fake.assertNoRequests()
        assertEquals(listOf("main", "late"), userTexts())
        assertTrue(chat.state().queue.isEmpty())
    }

    @Test fun stopPausesQueueAcrossOrdinarySendUntilExplicitResumeFromSecondItem() {
        val main = startTurn()
        assertTrue(chat.enqueue("first"))
        assertTrue(chat.enqueue("second"))
        val queued = chat.state().queue
        chat.stop()
        assertEquals(id, fake.read("session/cancel").obj("params")!!.str("sessionId"))
        assertEquals(ChatPhase.STOPPING, chat.state().phase)
        chat.sendQueued(queued.first().id)
        fake.assertNoRequests()
        fake.reply(main, """{"stopReason":"cancelled"}""")
        fake.assertNoRequests()
        assertEquals(ChatPhase.READY, chat.state().phase)
        assertTrue(chat.state().queuePaused)
        assertEquals(queued, chat.state().queue)

        assertTrue(chat.send("separate"))
        fake.endTurn(fake.readPrompt("separate"))
        fake.assertNoRequests()
        assertEquals(queued, chat.state().queue)
        assertTrue(chat.state().queuePaused)
        chat.sendQueued(queued.last().id)
        val second = fake.readPrompt("second")
        assertFalse(chat.state().queuePaused)
        assertEquals(listOf(queued.first()), chat.state().queue)
        fake.assertNoRequests()
        fake.endTurn(second)
        fake.endTurn(fake.readPrompt("first"))
        fake.assertNoRequests()
        assertTrue(chat.state().queue.isEmpty())
    }

    @Test fun codexInjectsSelectedPromptIntoRunningTurn() = checkInjection(ChatAgent.CODEX)

    @Test fun claudeInjectsSelectedPromptIntoRunningTurn() = checkInjection(ChatAgent.CLAUDE)

    private fun checkInjection(agent: ChatAgent) {
        val main = startTurn(agent, steering = true, images = true)
        val image = ChatImage("YQ==", ChatThumbnail(null))
        assertTrue(chat.enqueue("first"))
        assertTrue(chat.enqueue("second", listOf(image)))
        val queued = chat.state().queue
        fake.assertNoRequests()
        val selected = queued.last().id
        chat.sendQueued(selected)
        val steer = fake.readPrompt("second", steering = true, image = image)
        assertEquals(selected, chat.state().sendingId)
        assertEquals(listOf("main"), userTexts())
        assertFalse(chat.enqueue("busy", urgent = true))
        chat.removeQueued(selected)
        chat.sendQueued(queued.first().id)
        fake.assertNoRequests()
        assertEquals(selected, chat.state().sendingId)
        assertTrue(chat.state().queue.any { it.id == selected })

        fake.reply(steer, """{"outcome":"injected"}""")
        fake.assertNoRequests()
        assertEquals(ChatPhase.RUNNING, chat.state().phase)
        assertNull(chat.state().sendingId)
        assertEquals(listOf(queued.first()), chat.state().queue)
        assertEquals(listOf("main", "second"), userTexts())
        fake.endTurn(main)
        fake.endTurn(fake.readPrompt("first"))
        fake.assertNoRequests()
        assertEquals(listOf("main", "second", "first"), userTexts())
    }

    @Test fun urgentEchoBeforeInjectionConfirmationAppearsOnlyOnce() {
        val main = startTurn(steering = true)
        assertTrue(chat.enqueue("urgent", urgent = true))
        val steer = fake.readPrompt("urgent", steering = true)
        push("session/update", """{"sessionId":"$id","update":{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"urgent"}}}""")
        fake.reply(steer, """{"outcome":"injected"}""")
        fake.assertNoRequests()
        assertEquals(listOf("main", "urgent"), userTexts())
        fake.endTurn(main)
        fake.assertNoRequests()
        assertEquals(listOf("main", "urgent"), userTexts())
    }

    @Test fun endTurnBeforeSteeringReplyWaitsForPromptRequiredAndSendsExactlyOnce() {
        val main = startTurn(steering = true)
        assertTrue(chat.enqueue("later"))
        assertTrue(chat.enqueue("urgent", urgent = true))
        val steer = fake.readPrompt("urgent", steering = true)
        val sending = checkNotNull(chat.state().sendingId)
        fake.endTurn(main)
        fake.assertNoRequests()
        assertEquals(sending, chat.state().sendingId)
        assertFalse(chat.send("competing"))

        fake.reply(steer, """{"outcome":"promptRequired"}""")
        val priority = fake.readPrompt("urgent")
        assertNull(chat.state().sendingId)
        assertEquals(listOf("later"), chat.state().queue.map { it.preview })
        fake.assertNoRequests()
        fake.endTurn(priority)
        fake.endTurn(fake.readPrompt("later"))
        fake.assertNoRequests()
        assertEquals(listOf("main", "urgent", "later"), userTexts())
    }

    @Test fun lateInjectionConfirmationDrainsOnlyTheRemainingQueue() {
        val main = startTurn(steering = true)
        assertTrue(chat.enqueue("later"))
        assertTrue(chat.enqueue("urgent", urgent = true))
        val steer = fake.readPrompt("urgent", steering = true)
        fake.endTurn(main)
        fake.assertNoRequests()
        assertNotNull(chat.state().sendingId)
        assertEquals(listOf("main"), userTexts())

        fake.reply(steer, """{"outcome":"injected"}""")
        val later = fake.readPrompt("later")
        assertNull(chat.state().sendingId)
        assertTrue(chat.state().queue.isEmpty())
        assertEquals(listOf("main", "urgent", "later"), userTexts())
        fake.endTurn(later)
        fake.assertNoRequests()
    }

    @Test fun promptRequiredBeforeEndTurnCannotStartAConcurrentPrompt() {
        val main = startTurn(steering = true)
        assertTrue(chat.enqueue("urgent", urgent = true))
        val steer = fake.readPrompt("urgent", steering = true)
        fake.reply(steer, """{"outcome":"promptRequired"}""")
        fake.assertNoRequests()
        fake.endTurn(main)
        fake.endTurn(fake.readPrompt("urgent"))
        fake.assertNoRequests()
        assertEquals(listOf("main", "urgent"), userTexts())
    }

    @Test fun forceWithoutSteeringWaitsForCancelledTurnThenPrioritizesSelectedItem() {
        val main = startTurn()
        assertTrue(chat.enqueue("first"))
        assertTrue(chat.enqueue("second"))
        val queued = chat.state().queue
        fake.assertNoRequests()
        chat.sendQueued(queued.last().id)
        assertEquals(id, fake.read("session/cancel").obj("params")!!.str("sessionId"))
        chat.sendQueued(queued.first().id)
        fake.assertNoRequests()
        assertEquals(listOf("main"), userTexts())
        fake.reply(main, """{"stopReason":"cancelled"}""")
        val priority = fake.readPrompt("second")
        assertEquals(listOf(queued.first()), chat.state().queue)
        fake.assertNoRequests()
        fake.endTurn(priority)
        fake.endTurn(fake.readPrompt("first"))
        fake.assertNoRequests()
        assertEquals(listOf("main", "second", "first"), userTexts())
    }

    @Test fun failedInterruptionDoesNotDispatchThePriorityPrompt() {
        val main = startTurn()
        assertTrue(chat.enqueue("urgent", urgent = true))
        fake.read("session/cancel")
        fake.assertNoRequests()
        fake.reject(main)
        fake.assertNoRequests()
        assertEquals(ChatPhase.READY, chat.state().phase)
        assertNotNull(chat.state().error)
        assertNull(chat.state().sendingId)
        assertTrue(chat.state().queuePaused)
        assertEquals("urgent", chat.state().queue.single().preview)
        assertEquals(listOf("main"), userTexts())
    }

    @Test fun malformedSteeringReplyRequiresExplicitSelectionOfTheUncertainPrompt() {
        val main = startTurn(steering = true)
        assertTrue(chat.enqueue("urgent", urgent = true))
        val urgent = chat.state().queue.single()
        assertTrue(chat.enqueue("other"))
        val other = chat.state().queue.single { it.id != urgent.id }
        fake.reply(fake.readPrompt("urgent", steering = true), "{}")
        fake.endTurn(main)
        fake.assertNoRequests()
        assertTrue(chat.state().queuePaused)
        assertTrue(chat.state().queue.single { it.id == urgent.id }.uncertain)

        chat.sendQueued(other.id)
        val request = fake.readPrompt("other")
        fake.assertNoRequests()
        fake.endTurn(request)
        fake.assertNoRequests()
        assertTrue(chat.state().queuePaused)
        assertEquals(listOf(urgent.copy(uncertain = true)), chat.state().queue)

        chat.sendQueued(urgent.id)
        fake.endTurn(fake.readPrompt("urgent"))
        fake.assertNoRequests()
        assertTrue(chat.state().queue.isEmpty())
    }

    @Test fun steeringErrorDoesNotCancelOrReplayEvenAfterEndTurn() {
        val main = startTurn(steering = true)
        assertTrue(chat.enqueue("later"))
        val later = chat.state().queue.single()
        assertTrue(chat.enqueue("urgent", urgent = true))
        fake.reject(fake.readPrompt("urgent", steering = true))
        fake.assertNoRequests()
        assertNull(chat.state().sendingId)
        assertEquals(ChatPhase.RUNNING, chat.state().phase)
        fake.endTurn(main)
        fake.assertNoRequests()
        assertTrue(chat.state().queuePaused)
        assertTrue(later in chat.state().queue)
        assertNotNull(chat.state().error)
    }

    @Test fun failedQueuedPromptAndNonEndTurnBothPauseTheRemainder() {
        val main = startTurn()
        assertTrue(chat.enqueue("fails"))
        assertTrue(chat.enqueue("limited"))
        assertTrue(chat.enqueue("later"))
        val queued = chat.state().queue
        fake.endTurn(main)
        fake.reject(fake.readPrompt("fails"))
        fake.assertNoRequests()
        assertNotNull(chat.state().error)
        assertTrue(chat.state().queuePaused)
        assertTrue(queued.last() in chat.state().queue)

        chat.sendQueued(queued[1].id)
        fake.reply(fake.readPrompt("limited"), """{"stopReason":"max_tokens"}""")
        fake.assertNoRequests()
        assertTrue(chat.state().queuePaused)
        assertTrue(queued.last() in chat.state().queue)
    }

    @Test fun disconnectDuringQueuedPromptRequeuesItAsUncertainAndPauses() {
        val main = startTurn()
        assertTrue(chat.enqueue("in flight"))
        assertTrue(chat.enqueue("later"))
        val (sent, later) = chat.state().queue
        fake.endTurn(main)
        fake.readPrompt("in flight")
        assertEquals(listOf(later), chat.state().queue)
        fake.assertNoRequests()
        fake.destroy()
        until { chat.state().phase == ChatPhase.FAILED }
        assertTrue(chat.state().queuePaused)
        assertEquals(listOf(sent.copy(uncertain = true), later), chat.state().queue)
    }

    @Test fun disconnectKeepsQueuePausedThroughReconnectUntilExplicitResume() {
        val next = Agent()
        val agents = ArrayDeque(listOf(fake, next))
        chat = CodexChatSession(pool, { ChatLaunch(agents.removeFirst(), "/mock") }, id, false) {}
        fun connect(adapter: Agent, blockedId: Long? = null) {
            chat.start()
            adapter.reply(adapter.read("initialize"), """{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}""")
            val load = adapter.read("session/load")
            if (blockedId != null) chat.sendQueued(blockedId)
            adapter.assertNoRequests()
            adapter.reply(load, "{}")
            until { chat.state().phase == ChatPhase.READY }
        }
        try {
            connect(fake)
            assertTrue(chat.send("main"))
            fake.readPrompt("main")
            assertTrue(chat.enqueue("later"))
            val later = chat.state().queue.single()
            fake.assertNoRequests()
            fake.destroy()
            until { chat.state().phase == ChatPhase.FAILED }
            chat.sendQueued(later.id)
            assertTrue(chat.state().queuePaused)
            assertEquals(listOf(later), chat.state().queue)
            connect(next, later.id)
            next.assertNoRequests()
            assertTrue(chat.state().queuePaused)
            assertEquals(listOf(later), chat.state().queue)
            chat.sendQueued(later.id)
            next.endTurn(next.readPrompt("later"))
            next.assertNoRequests()
            assertTrue(chat.state().queue.isEmpty())
        } finally {
            next.destroy()
        }
    }

    private fun askCodex(request: String, session: String = id) = fake.write(
        """{"jsonrpc":"2.0","id":"$request","method":"elicitation/create","params":{
            "sessionId":"$session","mode":"form","message":"Choose a target",
            "_meta":{"codex":{"delivery":"async"}},
            "requestedSchema":{"type":"object","required":["question_0"],"properties":{
                "question_0":{"type":"string","title":"Target","_meta":{"codex":{"isOther":true}},
                    "oneOf":[{"const":"local","title":"Local"},{"const":"None of the above","title":"None of the above"}]},
                "question_0_note":{"type":"string","title":"Additional answer or note",
                    "_meta":{"codex":{"role":"user_note","questionId":"question_0"}}}
            }}}}""".replace("\n", ""),
    )

    private fun askClaude(request: Int) = fake.write(
        """{"jsonrpc":"2.0","id":$request,"method":"elicitation/create","params":{
            "sessionId":"$id","mode":"form","message":"Which checks?",
            "requestedSchema":{"type":"object","properties":{
                "question_0":{"type":"array","title":"Checks","items":{"anyOf":[
                    {"const":"lint","title":"Lint"},{"const":"test","title":"Tests"}]}},
                "question_0_custom":{"type":"string","title":"Other"}
            }}}}""".replace("\n", ""),
    )

    private fun assertQuestionReply(request: Any, action: String, content: String? = null) {
        val reply = fake.read(null)
        assertEquals(compactGson.toJsonTree(request), reply.get("id"))
        val result = checkNotNull(reply.obj("result"))
        assertEquals(action, result.str("action"))
        assertEquals(content?.let { checkNotNull(parseObject(it)) }, result.get("content"))
    }

    @Test fun asyncCodexQuestionAcceptsOneAnswerAfterEndTurn() {
        val main = startTurn()
        askCodex("target")
        fake.assertNoRequests()
        val question = checkNotNull(chat.state().question)
        assertTrue(question.async)
        assertEquals("question_0", question.fields.single { it.key == "question_0_note" }.noteFor)
        push("session/update", """{"sessionId":"$id","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Continuing"}}}""")
        fake.endTurn(main)
        fake.assertNoRequests()
        assertEquals(ChatPhase.READY, chat.state().phase)
        assertEquals("Continuing", (chat.state().items.last() as ChatItem.Message).text)
        assertEquals(question.id, chat.state().question?.id)

        assertFalse(chat.answerQuestion(question.id, mapOf("question_0" to listOf("None of the above"))))
        fake.assertNoRequests()
        val note = mapOf("question_0_note" to listOf("Remote"))
        assertTrue(chat.answerQuestion(question.id, note))
        assertQuestionReply("target", "accept", """{"question_0":"None of the above","question_0_note":"Remote"}""")
        assertNull(chat.state().question)
        assertFalse(chat.answerQuestion(question.id, note))
        fake.assertNoRequests()
        assertEquals(ChatPhase.READY, chat.state().phase)
    }

    @Test fun unsupportedUrlModeIsNotAFormOrPermission() {
        val main = startTurn()
        fake.write("""{"jsonrpc":"2.0","id":9,"method":"elicitation/create","params":{"sessionId":"$id","mode":"url","url":"https://example.org"}}""")
        val response = fake.read(null)
        assertEquals(9L, response.long("id"))
        assertEquals(-32602L, response.obj("error")?.long("code"))
        assertNull(chat.state().question)
        assertNull(chat.state().permission)
        fake.endTurn(main)
        fake.assertNoRequests()
    }

    @Test fun answeringAnAsyncQuestionDoesNotHideImageRejection() {
        start(images = true)
        fake.reply(fake.read("session/new"), """{"sessionId":"$id"}""")
        until { chat.state().phase == ChatPhase.READY }
        val image = ChatImage("YQ==", ChatThumbnail(null))
        assertTrue(chat.send("caption", listOf(image)))
        val request = fake.readPrompt("caption", image = image)
        askCodex("target")
        fake.assertNoRequests()
        assertTrue(chat.answerQuestion(chat.state().question!!.id, mapOf("question_0" to listOf("local"))))
        assertQuestionReply("target", "accept", """{"question_0":"local"}""")
        fake.reject(request)
        fake.assertNoRequests()
        assertTrue(chat.state().imagePromptRejected)
        assertEquals(listOf("Local"), userTexts())
    }

    @Test fun steeringDoesNotOverwriteAnAnswerWithMatchingPrefix() {
        val main = startTurn(steering = true)
        askCodex("target")
        fake.assertNoRequests()
        assertTrue(chat.enqueue("Local build", urgent = true))
        val steer = fake.readPrompt("Local build", steering = true)
        assertTrue(chat.answerQuestion(chat.state().question!!.id, mapOf("question_0" to listOf("local"))))
        assertQuestionReply("target", "accept", """{"question_0":"local"}""")
        fake.reply(steer, """{"outcome":"injected"}""")
        fake.endTurn(main)
        fake.assertNoRequests()
        assertEquals(listOf("main", "Local", "Local build"), userTexts())
    }

    @Test fun blockingClaudeQuestionReturnsMultipleChoicesAndCustomText() {
        val main = startTurn(ChatAgent.CLAUDE)
        askClaude(81)
        fake.assertNoRequests()
        val question = checkNotNull(chat.state().question)
        assertFalse(question.async)
        assertTrue(question.fields.single { it.key == "question_0" }.multiple)
        assertEquals("question_0", question.fields.single { it.key == "question_0_custom" }.noteFor)
        assertTrue(chat.enqueue("later"))
        assertFalse(chat.enqueue("urgent", urgent = true))
        val answers = mapOf("question_0" to listOf("lint", "test"), "question_0_custom" to listOf("Build"))
        assertFalse(chat.answerQuestion(question.id + 1, answers))
        assertFalse(chat.answerQuestion(question.id, mapOf("question_0" to listOf("unknown"))))
        fake.assertNoRequests()

        assertTrue(chat.answerQuestion(question.id, answers))
        assertQuestionReply(81, "accept", """{"question_0":["lint","test"],"question_0_custom":"Build"}""")
        assertNull(chat.state().question)
        fake.assertNoRequests()
        fake.endTurn(main)
        fake.endTurn(fake.readPrompt("later"))
        fake.assertNoRequests()
    }

    @Test fun asyncQuestionForAnotherSessionIsCancelled() {
        val main = startTurn()
        askCodex("foreign", session = id.dropLast(1) + "6")
        assertQuestionReply("foreign", "cancel")
        assertNull(chat.state().question)
        fake.endTurn(main)
        fake.assertNoRequests()
    }

    @Test fun blockingQuestionWithoutAnActiveTurnIsCancelled() {
        fake.endTurn(startTurn(ChatAgent.CLAUDE))
        fake.assertNoRequests()
        assertEquals(ChatPhase.READY, chat.state().phase)
        askClaude(82)
        assertQuestionReply(82, "cancel")
        assertNull(chat.state().question)
        fake.assertNoRequests()
    }

    @Test fun asyncCodexQuestionArrivingWhileReadyWaitsForExplicitSkip() {
        fake.endTurn(startTurn())
        fake.assertNoRequests()
        assertEquals(ChatPhase.READY, chat.state().phase)
        askCodex("late")
        fake.assertNoRequests()
        val question = checkNotNull(chat.state().question)
        assertTrue(question.async)
        assertTrue(chat.answerQuestion(question.id, null))
        assertQuestionReply("late", "decline")
        assertNull(chat.state().question)
        assertFalse(chat.answerQuestion(question.id, null))
        fake.assertNoRequests()
        assertEquals(ChatPhase.READY, chat.state().phase)
    }

    @Test fun permissionPreservesAsyncQuestionButBlocksSubmissionUntilAnswered() {
        val main = startTurn()
        askCodex("target")
        fake.assertNoRequests()
        val question = checkNotNull(chat.state().question)
        fake.write(
            """{"jsonrpc":"2.0","id":97,"method":"session/request_permission","params":{"sessionId":"$id",
                "toolCall":{"title":"edit","toolCallId":"a"},
                "options":[{"optionId":"yes","kind":"allow_once","name":"Allow"}]}}""".replace("\n", ""),
        )
        fake.assertNoRequests()
        val permission = checkNotNull(chat.state().permission)
        assertEquals(question, chat.state().question)
        val answers = mapOf("question_0" to listOf("local"))
        assertFalse(chat.answerQuestion(question.id, answers))
        assertFalse(chat.answerQuestion(question.id, null))
        fake.assertNoRequests()

        chat.answer(permission.id, "yes")
        assertEquals(97L, fake.read(null).long("id"))
        assertEquals(question.id, chat.state().question?.id)
        assertTrue(chat.answerQuestion(question.id, answers))
        assertQuestionReply("target", "accept", """{"question_0":"local"}""")
        assertNull(chat.state().question)
        fake.endTurn(main)
        fake.assertNoRequests()
    }

    @Test fun withdrawalCancelsOnlyTheMatchingQuestion() {
        val main = startTurn()
        askCodex("target")
        push("$/cancel_request", """{"requestId":"other"}""")
        fake.assertNoRequests()
        val question = checkNotNull(chat.state().question)
        push("$/cancel_request", """{"requestId":"target"}""")
        assertQuestionReply("target", "cancel")
        assertNull(chat.state().question)
        assertFalse(chat.answerQuestion(question.id, null))
        fake.endTurn(main)
        fake.assertNoRequests()
    }

    @Test fun stopCancelsPendingQuestionAndRejectsLateAnswers() {
        val main = startTurn()
        askCodex("target")
        fake.assertNoRequests()
        val question = checkNotNull(chat.state().question)
        chat.stop()
        assertQuestionReply("target", "cancel")
        fake.read("session/cancel")
        fake.reply(main, """{"stopReason":"cancelled"}""")
        fake.assertNoRequests()
        assertNull(chat.state().question)
        assertFalse(chat.answerQuestion(question.id, mapOf("question_0" to listOf("local"))))
        fake.assertNoRequests()
    }

    @Test fun permissionAllowsQueueingButBlocksForceAndRequiresExplicitDecision() {
        val main = startTurn(steering = true)
        fake.write("""{"jsonrpc":"2.0","id":97,"method":"session/request_permission","params":{"sessionId":"$id","toolCall":{"title":"edit","toolCallId":"a"},"options":[{"optionId":"yes","kind":"allow_once","name":"Allow"}]}}""")
        until { chat.state().permission != null }
        val permission = chat.state().permission!!
        assertTrue(chat.enqueue("later"))
        val later = chat.state().queue.single()
        chat.sendQueued(later.id)
        assertFalse(chat.enqueue("urgent", urgent = true))
        fake.assertNoRequests()
        assertEquals(permission, chat.state().permission)
        assertEquals(LiveStatus.WAITING_PERMISSION, chat.state().liveOverlay(true))
        assertEquals(listOf(later), chat.state().queue)
        assertNull(chat.state().sendingId)

        chat.answer(permission.id, null)
        val answer = fake.read(null)
        assertEquals(97L, answer.long("id"))
        assertEquals("cancelled", answer.obj("result")!!.obj("outcome")!!.str("outcome"))
        fake.assertNoRequests()
        fake.endTurn(main)
        fake.endTurn(fake.readPrompt("later"))
        fake.assertNoRequests()
    }

    @Test fun chatProvidesStatusWhenClaudeHooksAreNotInstalled() {
        val active = ChatState(phase = ChatPhase.RUNNING)
        assertNull(active.liveOverlay(false))
        assertEquals(LiveStatus.WORKING, active.liveOverlay(true))
        val asking = active.copy(permission = ChatPermission("1", "Write", "text", emptyList()))
        assertEquals(LiveStatus.WAITING_PERMISSION, asking.liveOverlay(true))
        assertEquals(LiveStatus.WAITING_PERMISSION, asking.liveOverlay(false))
        val ready = active.copy(phase = ChatPhase.READY)
        assertEquals(LiveStatus.IDLE, ready.liveOverlay(true))
        assertNull(ready.liveOverlay(false))
        assertNull(ready.copy(phase = ChatPhase.FAILED, sessionInUse = true).liveOverlay(true))
    }

    @Test fun claudeWriterConflictDuringTurnNeedsReconnect() {
        chat = CodexChatSession(pool, { ChatLaunch(fake, "/mock") }, id, false, agent = ChatAgent.CLAUDE) {}
        chat.start()
        fake.reply(fake.read("initialize"), """{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}""")
        fake.reply(fake.read("session/load"), "{}")
        until { chat.state().phase == ChatPhase.READY }
        assertTrue(chat.send("request"))
        val req = fake.read("session/prompt")
        fake.write("""{"jsonrpc":"2.0","id":${req.get("id")},"error":{"code":-32600,"data":{"reason":"thread_active_writer"}}}""")
        until { chat.state().phase != ChatPhase.RUNNING }
        assertTrue(chat.state().sessionInUse)
        assertEquals(ChatPhase.FAILED, chat.state().phase)
        assertFalse(chat.send("retry without reconnect"))
    }

    @Test fun imagePromptsIncludeNativeBlocksWithOrWithoutText() {
        start(images = true)
        fake.reply(fake.read("session/new"), """{"sessionId":"$id"}""")
        until { chat.state().phase == ChatPhase.READY }
        val a = ChatImage("YQ==", ChatThumbnail(null))
        val b = ChatImage("Yg==", ChatThumbnail(null))
        assertTrue(chat.send("describe", listOf(a, b)))
        val request = fake.read("session/prompt")
        val prompt = request.obj("params")!!.arr("prompt")!!
        assertEquals(3, prompt.size())
        assertEquals("describe", prompt[0].asJsonObject.str("text"))
        for ((i, image) in listOf(a, b).withIndex()) {
            val item = prompt[i + 1].asJsonObject
            assertEquals("image", item.str("type"))
            assertEquals("image/png", item.str("mimeType"))
            assertEquals(image.data, item.str("data"))
            assertFalse(item.has("uri"))
        }
        assertFalse(chat.state().toString().contains(a.data))
        fake.reply(request, """{"stopReason":"end_turn"}""")
        until { chat.state().phase == ChatPhase.READY }
        assertTrue(chat.send("", listOf(b)))
        val imagesOnly = fake.read("session/prompt").obj("params")!!.arr("prompt")!!
        assertEquals(1, imagesOnly.size())
        assertEquals(b.data, imagesOnly[0].asJsonObject.str("data"))
    }

    @Test fun rejectedImageIsNotShownAsSent() {
        start(images = true)
        val options = """[{"type":"select","id":"model","category":"model","currentValue":"a","options":[{"value":"a"},{"value":"b"}]}]"""
        fake.reply(fake.read("session/new"), """{"sessionId":"$id","configOptions":$options}""")
        until { chat.state().phase == ChatPhase.READY }
        assertTrue(chat.send("caption", listOf(ChatImage("YQ==", ChatThumbnail(null)))))
        val request = fake.read("session/prompt")
        fake.write("""{"jsonrpc":"2.0","id":${request.get("id")},"error":{"code":-32602,"message":"invalid"}}""")
        until { chat.state().phase == ChatPhase.READY }
        assertNotNull(chat.state().error)
        assertTrue(chat.state().imagePromptRejected)
        assertTrue(chat.state().items.isEmpty())
        chat.configure("model", "b")
        fake.reply(fake.read("session/set_config_option"), """{"configOptions":$options}""")
        until { chat.state().phase == ChatPhase.READY }
        assertTrue(chat.state().imagePromptRejected)
        assertTrue(chat.send("again", listOf(ChatImage("YQ==", ChatThumbnail(null)))))
        fake.reply(fake.read("session/prompt"), """{"stopReason":"max_tokens"}""")
        until { chat.state().phase == ChatPhase.READY }
        assertFalse(chat.state().imagePromptRejected)
        assertEquals(1, chat.state().items.size)
    }

    @Test fun connectionLossIsNotAConfirmedRejection() {
        start(images = true)
        fake.reply(fake.read("session/new"), """{"sessionId":"$id"}""")
        until { chat.state().phase == ChatPhase.READY }
        assertTrue(chat.send("caption", listOf(ChatImage("YQ==", ChatThumbnail(null)))))
        fake.read("session/prompt")
        fake.destroy()
        until { chat.state().phase == ChatPhase.FAILED }
        assertFalse(chat.state().imagePromptRejected)
        assertEquals(1, chat.state().items.size)
    }

    @Test fun neverSilentlyDropAnImageForTextOnlyAdapter() {
        start()
        fake.reply(fake.read("session/new"), """{"sessionId":"$id"}""")
        until { chat.state().phase == ChatPhase.READY }
        assertFalse(chat.send("keep draft", listOf(ChatImage("YQ==", ChatThumbnail(null)))))
        assertEquals(I18n.msg("chat.image.unsupported"), chat.state().error)
        assertTrue(chat.state().items.isEmpty())
        assertTrue(chat.send("only text"))
        assertEquals("only text", fake.read("session/prompt").obj("params")!!.arr("prompt")!!.single().asJsonObject.str("text"))
    }

    @Test fun busySessionCanBeRetriedWithTheSameId() {
        val next = Agent()
        val agents = ArrayDeque(listOf(fake, next))
        chat = CodexChatSession(pool, { ChatLaunch(agents.removeFirst(), "/mock") }, id, false) {}
        fun connect(agent: Agent): JsonObject {
            chat.start()
            agent.reply(agent.read("initialize"), """{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}""")
            val load = agent.read("session/load")
            assertEquals(id, load.obj("params")!!.str("sessionId"))
            return load
        }
        try {
            val request = connect(fake)
            fake.write("""{"jsonrpc":"2.0","id":${request.get("id")},"error":{"code":-32600,"data":{"reason":"thread_active_writer"}}}""")
            until { chat.state().phase == ChatPhase.FAILED }
            assertTrue(chat.state().sessionInUse)
            assertFalse(chat.send("not sent"))
            val second = connect(next)
            assertFalse(chat.state().sessionInUse)
            next.reply(second, "{}")
            until { chat.state().phase == ChatPhase.READY }
            assertEquals(id, chat.sessionId)
            assertNull(chat.state().error)
        } finally {
            next.destroy()
        }
    }

    @Test fun newPromptPermissionAndCancel() {
        start()
        val create = fake.read("session/new")
        assertEquals("/mock", create.obj("params")!!.str("cwd"))
        fake.reply(create, """{"sessionId":"$id"}""")
        until { chat.state().phase == ChatPhase.READY }
        assertEquals(id, chat.sessionId)
        assertTrue(chat.send("hello"))
        assertFalse(chat.send("duplicate"))
        val prompt = fake.read("session/prompt")
        assertEquals("hello", prompt.obj("params")!!.arr("prompt")!![0].asJsonObject.str("text"))
        fake.write("""{"jsonrpc":"2.0","id":97,"method":"session/request_permission","params":{"sessionId":"$id","toolCall":{"title":"edit","toolCallId":"a"},"options":[{"optionId":"yes","kind":"allow_once","name":"Allow"}]}}""")
        until { chat.state().permission != null }
        val permission = chat.state().permission!!
        chat.answer("wrong", "yes")
        assertNotNull(chat.state().permission)
        chat.answer(permission.id, "yes")
        val reply = fake.read(null)
        assertEquals(97L, reply.long("id"))
        assertEquals("yes", reply.obj("result")!!.obj("outcome")!!.str("optionId"))
        chat.stop()
        assertEquals(id, fake.read("session/cancel").obj("params")!!.str("sessionId"))
        fake.reply(prompt, """{"stopReason":"cancelled"}""")
        until { chat.state().phase == ChatPhase.READY }
        assertNull(chat.state().permission)
    }

    @Test fun cancelledTurnStopsOnlyItsUnfinishedCommands() {
        start()
        fake.reply(fake.read("session/new"), """{"sessionId":"$id"}""")
        until { chat.state().phase == ChatPhase.READY }
        assertTrue(chat.send("run"))
        val prompt = fake.read("session/prompt")
        fun status(tool: String, status: String) {
            push("session/update", """{"sessionId":"$id","update":{"sessionUpdate":"tool_call_update","toolCallId":"$tool","status":"$status"}}""")
        }
        status("a", "completed")
        status("b", "in_progress")
        status("c", "pending")
        status("d", "failed")
        status("b", "canceled")
        until { chat.state().items.filterIsInstance<ChatItem.Tool>().any { it.status == "cancelled" } }
        fake.reply(prompt, """{"stopReason":"cancelled"}""")
        until { chat.state().phase == ChatPhase.READY }
        assertEquals(listOf("completed", "cancelled", "cancelled", "failed"),
            chat.state().items.filterIsInstance<ChatItem.Tool>().map { it.status })
    }

    @Test fun loadAndStreamOnlyThisSession() {
        start(id)
        val load = fake.read("session/load")
        assertEquals(id, load.obj("params")!!.str("sessionId"))
        fun chunk(session: String, text: String) {
            fake.write("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"$text"}}}}""")
        }
        chunk("another", "wrong")
        chunk(id, "correct")
        fake.reply(load, "{}")
        until { chat.state().phase == ChatPhase.READY }
        assertEquals("correct", (chat.state().items.single() as ChatItem.Message).text)
        chat.send("second turn")
        val prompt = fake.read("session/prompt")
        chunk(id, "one")
        chunk(id, " two")
        fake.reply(prompt, """{"stopReason":"end_turn"}""")
        until { chat.state().phase == ChatPhase.READY }
        assertEquals("one two", (chat.state().items.last() as ChatItem.Message).text)
        assertEquals(3, chat.state().items.size)
    }

    @Test fun forkBindsNewIdAndLoadsHistory() {
        start(id, fork = true)
        val fork = fake.read("session/fork")
        val other = id.dropLast(1) + "6"
        fake.reply(fork, """{"sessionId":"$other"}""")
        val load = fake.read("session/load")
        assertEquals(other, load.obj("params")!!.str("sessionId"))
        fake.reply(load, "{}")
        until { chat.state().phase == ChatPhase.READY }
        assertEquals(other, chat.sessionId)
    }

    @Test fun failureAfterNewKeepsIdAndWorkingDirectoryForResume() {
        start()
        fake.reply(fake.read("session/new"), """{"sessionId":"$id"}""")
        until { chat.state().phase == ChatPhase.READY }
        fake.destroy()
        until { chat.state().phase == ChatPhase.FAILED }
        assertEquals(id, chat.sessionId)
        assertEquals("/mock", chat.cwd)
    }

    @Test fun closeDuringLaunchStillChecksDescendants() {
        val starting = CountDownLatch(1)
        val release = CountDownLatch(1)
        chat = CodexChatSession(pool, {
            starting.countDown()
            check(release.await(4, TimeUnit.SECONDS))
            ChatLaunch(fake, "/mock")
        }, null, false) {}
        chat.start()
        assertTrue(starting.await(4, TimeUnit.SECONDS))
        chat.close()
        release.countDown()
        until { !fake.isAlive }
        assertTrue(fake.checkedDescendants)
        assertNull(chat.sessionId)
    }

    @Test fun cantSendBeforeReadyOrAfterSetupError() {
        start()
        val create = fake.read("session/new")
        assertFalse(chat.send("ignore"))
        fake.reply(create, """{"sessionId":"not-a-uuid"}""")
        until { chat.state().phase == ChatPhase.FAILED }
        assertTrue(chat.state().items.isEmpty())
        assertNull(chat.sessionId)
    }

    @Test fun queuedApprovalsAreBoundToOneSessionAndTurn() {
        start(id)
        fake.reply(fake.read("session/load"), "{}")
        until { chat.state().phase == ChatPhase.READY }
        assertTrue(chat.send("edits"))
        val turn = fake.read("session/prompt")
        fun ask(session: String, request: Int) = fake.write(
            """{"jsonrpc":"2.0","id":$request,"method":"session/request_permission","params":{"sessionId":"$session",
            "toolCall":{"title":"Action $request","toolCallId":"call$request"},"options":[{"optionId":"allow","kind":"allow_once","name":"Allow"}]}}""".replace("\n", ""),
        )
        ask("foreign", 11)
        assertEquals("cancelled", fake.read(null).obj("result")!!.obj("outcome")!!.str("outcome"))
        ask(id, 12)
        ask(id, 13)
        until { chat.state().permission != null }
        val first = chat.state().permission!!.id
        chat.answer(first, null)
        assertEquals(12L, fake.read(null).long("id"))
        until { chat.state().permission != null && chat.state().permission!!.id != first }
        chat.answer(first, "allow")
        assertNotNull(chat.state().permission)
        chat.stop()
        val cancelled = fake.read(null)
        assertEquals(13L, cancelled.long("id"))
        assertEquals("cancelled", cancelled.obj("result")!!.obj("outcome")!!.str("outcome"))
        fake.read("session/cancel")
        fake.reply(turn, """{"stopReason":"cancelled"}""")
        until { chat.state().phase == ChatPhase.READY }
    }

    private class Choices : ChatChoiceStore {
        private val saved = mutableMapOf<String, ChatChoices>()
        override fun read(id: String) = saved[id] ?: ChatChoices()
        override fun update(id: String, change: (ChatChoices) -> ChatChoices) {
            saved[id] = change(read(id))
        }
    }

    private fun connectWithChoices(agent: Agent, store: ChatChoiceStore, original: String?): JsonObject {
        chat = CodexChatSession(pool, { ChatLaunch(agent, "/mock") }, original, false, store) {}
        chat.start()
        agent.reply(agent.read("initialize"), """{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}""")
        return agent.read(if (original == null) "session/new" else "session/load")
    }

    private fun selections(model: String, effort: String, speed: String) = """{"sessionId":"$id","configOptions":[
        {"id":"model","type":"select","currentValue":"$model","options":[{"value":"a"},{"value":"b"}]},
        {"id":"reasoning_effort","type":"select","currentValue":"$effort","options":[{"value":"high"},{"value":"xhigh"}]},
        {"id":"fast-mode","type":"select","currentValue":"$speed","options":[{"value":"off"},{"value":"fast"}]}
    ]}""".lineSequence().joinToString("")

    @Test fun togglingCommandsDuringATurnIsLocalAndSurvivesReload() {
        val store = Choices()
        val create = connectWithChoices(fake, store, null)
        fake.reply(create, selections("a", "high", "off"))
        until { chat.state().phase == ChatPhase.READY }
        assertFalse(chat.state().showCommands)
        assertTrue(chat.send("run"))
        val prompt = fake.read("session/prompt")
        chat.setCommandsVisible(true)
        assertTrue(chat.state().showCommands)
        assertEquals(ChatPhase.RUNNING, chat.state().phase)
        fake.reply(prompt, """{"stopReason":"end_turn"}""")
        until { chat.state().phase == ChatPhase.READY }
        chat.close()
        val next = Agent()
        val load = connectWithChoices(next, store, id)
        assertFalse(load.obj("params")!!.has("configOptions"))
        next.reply(load, selections("a", "high", "off"))
        until { chat.state().phase == ChatPhase.READY }
        assertTrue(chat.state().showCommands)
        chat.setCommandsVisible(false)
        assertEquals(ChatChoices(), store.read(id))
        assertFalse(chat.state().showCommands)
    }

    @Test fun claudeSettingsUseNativeIdsWithIndependentStorageAndNoPermissionChanges() {
        val store = Choices()
        store.update(id) { ChatChoices("codex-model", "xhigh", "off", true) }
        fun load(agent: Agent): JsonObject {
            chat = CodexChatSession(pool, { ChatLaunch(agent, "/mock") }, id, false, store, ChatAgent.CLAUDE) {}
            chat.start()
            val init = agent.read("initialize")
            val caps = init.obj("params")!!.obj("clientCapabilities")!!
            assertNotNull(caps.obj("session")!!.obj("notices"))
            agent.reply(init, """{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"promptCapabilities":{"image":true}}}""")
            val params = agent.read("session/load")
            assertEquals(id, params.obj("params")!!.str("sessionId"))
            return params
        }
        fun options(effort: String, fast: String) = """{"configOptions":[
            {"id":"model","type":"select","currentValue":"opus","options":[{"value":"opus"}]},
            {"id":"effort","type":"select","category":"thought_level","currentValue":"$effort","options":[{"value":"low"},{"value":"high"}]},
            {"id":"fast","type":"select","category":"speed","currentValue":"$fast","options":[{"value":"on"},{"value":"off"}]},
            {"id":"mode","type":"select","currentValue":"default","options":[{"value":"default"},{"value":"other"}]}
        ]}""".lineSequence().joinToString("")
        val first = load(fake)
        assertFalse(first.obj("params")!!.has("configOptions"))
        fake.reply(first, options("low", "off"))
        until { chat.state().phase == ChatPhase.READY }
        assertFalse(chat.state().showCommands)
        assertEquals("off", chat.state().config.speed?.current)
        chat.setCommandsVisible(true)
        chat.configure("mode", "other")
        chat.configure("effort", "high")
        val effort = fake.read("session/set_config_option")
        assertEquals("effort", effort.obj("params")!!.str("configId"))
        fake.reply(effort, options("high", "off"))
        until { chat.state().phase == ChatPhase.READY }
        chat.configure("fast", "fast")
        val fast = fake.read("session/set_config_option")
        assertEquals("fast", fast.obj("params")!!.str("configId"))
        assertEquals("on", fast.obj("params")!!.str("value"))
        fake.reply(fast, options("high", "on"))
        until { chat.state().phase == ChatPhase.READY }
        assertEquals("fast", chat.state().config.speed?.current)
        assertEquals(ChatChoices(null, "high", "fast", true), store.read("claude:$id"))
        assertEquals(ChatChoices("codex-model", "xhigh", "off", true), store.read(id))
        chat.close()
        val next = Agent()
        val request = load(next)
        val saved = request.obj("params")!!.arr("configOptions")!!.map {
            it.asJsonObject.str("configId") to it.asJsonObject.str("value")
        }
        assertEquals(listOf("effort" to "high", "fast" to "on"), saved)
        next.reply(request, options("high", "on"))
        until { chat.state().phase == ChatPhase.READY }
        assertTrue(chat.state().showCommands)
        chat.configure("fast", "off")
        val off = next.read("session/set_config_option")
        assertEquals("off", off.obj("params")!!.str("value"))
        next.reply(off, options("high", "off"))
        until { chat.state().phase == ChatPhase.READY }
        assertEquals("off", store.read("claude:$id").speed)
    }

    @Test fun claudeAdapterErrorUsesItsOwnName() {
        chat = CodexChatSession(pool, { ChatLaunch(fake, "/mock") }, id, false, agent = ChatAgent.CLAUDE) {}
        chat.start()
        fake.reply(fake.read("initialize"), """{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}""")
        val request = fake.read("session/load")
        fake.write("""{"jsonrpc":"2.0","id":${request.get("id")},"error":{"code":-32000,"message":"private"}}""")
        until { chat.state().phase == ChatPhase.FAILED }
        val error = requireNotNull(chat.state().error)
        assertTrue("Claude" in error)
        assertFalse("Codex" in error || "private" in error)
    }

    @Test fun reloadAppliesConfirmedChoicesEvenBeforeTheFirstPrompt() {
        val store = Choices()
        val create = connectWithChoices(fake, store, null)
        assertFalse(create.obj("params")!!.has("configOptions"))
        fake.reply(create, selections("a", "xhigh", "fast"))
        until { chat.state().phase == ChatPhase.READY }
        assertEquals(ChatChoices(), store.read(id))

        fun set(key: String, value: String, result: String) {
            chat.configure(key, value)
            fake.reply(fake.read("session/set_config_option"), result)
            until { chat.state().phase == ChatPhase.READY }
        }
        set("reasoning_effort", "high", selections("a", "high", "fast"))
        assertEquals(ChatChoices(effort = "high"), store.read(id))
        set("fast-mode", "off", selections("a", "high", "off"))
        set("model", "b", selections("b", "high", "off"))
        chat.close()

        val next = Agent()
        val load = connectWithChoices(next, store, id)
        val options = load.obj("params")!!.arr("configOptions")!!.map {
            it.asJsonObject.str("configId") to it.asJsonObject.str("value")
        }
        assertEquals(listOf("model" to "b", "reasoning_effort" to "high", "fast-mode" to "off"), options)
        next.reply(load, selections("b", "high", "off"))
        until { chat.state().phase == ChatPhase.READY }
        assertEquals("high", chat.state().config.effort?.current)
        assertEquals("off", chat.state().config.speed?.current)
    }

    @Test fun rejectedChoicesAndOtherSessionsDoNotOverwritePreferences() {
        val store = Choices()
        store.update(id) { ChatChoices(effort = "high") }
        val load = connectWithChoices(fake, store, id)
        val initial = load.obj("params")!!.arr("configOptions")!!.single().asJsonObject
        assertEquals("reasoning_effort", initial.str("configId"))
        assertEquals("high", initial.str("value"))
        // Недоступный выбор не мешает загрузке, показываем реальный ответ адаптера.
        fake.reply(load, selections("a", "xhigh", "off"))
        until { chat.state().phase == ChatPhase.READY }
        assertEquals("xhigh", chat.state().config.effort?.current)
        chat.configure("fast-mode", "fast")
        val request = fake.read("session/set_config_option")
        fake.write("""{"jsonrpc":"2.0","id":${request.get("id")},"error":{"code":-32602,"message":"unsupported"}}""")
        until { chat.state().phase == ChatPhase.READY }
        chat.configure("model", "b")
        fake.reply(fake.read("session/set_config_option"), selections("a", "xhigh", "off"))
        until { chat.state().phase == ChatPhase.READY }
        assertEquals(ChatChoices(effort = "high"), store.read(id))
        chat.close()
        val other = connectWithChoices(Agent(), store, id.dropLast(1) + "6")
        assertFalse(other.obj("params")!!.has("configOptions"))
    }

    @Test fun configUsesOnlyOptionsReportedByAdapter() {
        start(id)
        val load = fake.read("session/load")
        fun options(model: String) = """{"configOptions":[{"type":"select","id":"model","category":"model","currentValue":"$model","options":[{"value":"a","name":"A"},{"value":"b","name":"B"}]}]}"""
        fake.reply(load, options("a"))
        until { chat.state().phase == ChatPhase.READY }
        chat.configure("mode", "other")
        chat.configure("model", "unknown")
        chat.configure("model", "b")
        val change = fake.read("session/set_config_option")
        assertEquals("b", change.obj("params")!!.str("value"))
        assertFalse(chat.send("blocked"))
        fake.reply(change, options("b"))
        until { chat.state().phase == ChatPhase.READY }
        assertEquals("b", chat.state().config.model?.current)
    }

    @Test fun fastModeOnlySendsFastAndOffAndFollowsServerChanges() {
        start(id)
        fun speed(value: String) = """{"id":"fast-mode","type":"select","category":"speed","currentValue":"$value","options":[{"value":"off","name":"Standard"},{"value":"fast","name":"Fast"},{"value":"ultrafast","name":"Ultra Fast"}]}"""
        fake.reply(fake.read("session/load"), """{"configOptions":[${speed("off")}]}""")
        until { chat.state().phase == ChatPhase.READY }

        fun change(from: String, to: String) {
            chat.configure("fast-mode", to)
            assertEquals(ChatPhase.CONFIGURING, chat.state().phase)
            assertEquals(from, chat.state().config.speed?.current)
            val request = fake.read("session/set_config_option")
            val params = request.obj("params")!!
            assertEquals(id, params.str("sessionId"))
            assertEquals("fast-mode", params.str("configId"))
            assertEquals(to, params.str("value"))
            fake.reply(request, """{"configOptions":[${speed(to)}]}""")
            until { chat.state().phase == ChatPhase.READY }
            assertEquals(to, chat.state().config.speed?.current)
        }

        chat.configure("fast-mode", "ultrafast")
        chat.configure("fast-mode", "off")
        assertEquals(ChatPhase.READY, chat.state().phase)
        change("off", "fast")
        change("fast", "off")

        val model = """{"id":"model","type":"select","currentValue":"a","options":[{"value":"a"},{"value":"b"}]}"""
        push("session/update", """{"sessionId":"$id","update":{"sessionUpdate":"config_option_update","configOptions":[$model,${speed("fast")}]}}""")
        until { chat.state().config.speed?.current == "fast" }
        chat.configure("model", "b")
        val request = fake.read("session/set_config_option")
        assertEquals("model", request.obj("params")!!.str("configId"))
        fake.reply(request, """{"configOptions":[{"id":"model","type":"select","currentValue":"b","options":[{"value":"b"}]}]}""")
        until { chat.state().phase == ChatPhase.READY }
        assertNull(chat.state().config.speed)
        chat.configure("fast-mode", "off")
        assertEquals(ChatPhase.READY, chat.state().phase)
    }

    private fun startWithUsage() {
        chat = CodexChatSession(pool, { ChatLaunch(fake, "/mock") }, null, false) {}
        chat.start()
        fake.reply(fake.read("initialize"), """{"protocolVersion":1,"agentCapabilities":{"auth":{"status":{}},"quota":{}}}""")
        fake.reply(fake.read("session/new"), """{"sessionId":"$id"}""")
        until { chat.state().phase == ChatPhase.READY }
    }

    private fun account(email: String) =
        """{"state":"authenticated","accounts":[{"active":true,"email":"$email","label":"ChatGPT Prolite"}]}"""
    private fun quota(used: Int) =
        """{"pools":[{"poolId":"codex","meters":[{"meterId":"primary","window":"P7D","usedPercent":$used}]}]}"""
    private fun push(method: String, data: String) =
        fake.write("""{"jsonrpc":"2.0","method":"$method","params":$data}""")

    @Test fun delayedAuthAndLiveQuotaStayOutOfConversation() {
        startWithUsage()
        fake.reply(fake.read("auth/status"), """{"state":"unknown"}""")
        fake.reply(fake.read("quota/status"), quota(19))
        until { chat.state().usage?.limits?.singleOrNull()?.remaining == 81 }
        push("_auth/status_update", """{"authStatus":{"kind":"account","account":{"email":"a@example.test","plan":"prolite"}}}""")
        until { chat.state().usage?.account?.identity == "a@example.test" }
        val verified = fake.read("quota/status")
        push("auth/status_update", account("a@example.test"))
        push("quota/status_update", quota(39))
        fake.reply(verified, quota(50))
        until { chat.state().usage?.limits?.singleOrNull()?.remaining == 61 }
        val state = chat.state()
        assertEquals("ChatGPT Pro", state.usage?.account?.plan)
        assertTrue(state.items.isEmpty())
        assertFalse(state.toString().contains("a@example.test"))
        assertTrue(chat.send("text"))
        val req = fake.read("session/prompt")
        assertFalse(req.toString().contains("a@example.test"))
        fake.reply(req, """{"stopReason":"end_turn"}""")
    }

    @Test fun staleRepliesCannotOverwritePushOrLogout() {
        startWithUsage()
        val auth = fake.read("auth/status")
        val limits = fake.read("quota/status")
        push("auth/status_update", account("new@example.test"))
        push("quota/status_update", quota(11))
        fake.reply(auth, account("old@example.test"))
        fake.reply(limits, quota(90))
        until { chat.state().usage?.loading == false }
        assertEquals("new@example.test", chat.state().usage?.account?.identity)
        assertEquals(89, chat.state().usage?.limits?.single()?.remaining)
        chat.refreshUsage()
        chat.refreshUsage()
        val secondAuth = fake.read("auth/status")
        val secondLimits = fake.read("quota/status")
        push("auth/status_update", """{"state":"unauthenticated"}""")
        fake.reply(secondAuth, account("new@example.test"))
        fake.reply(secondLimits, quota(5))
        until { chat.state().usage?.loading == false }
        assertNull(chat.state().usage?.account)
        assertTrue(chat.state().usage!!.limits.isEmpty())
        chat.close()
        assertNull(chat.state().usage)
    }

    @Test fun quotaErrorDoesNotFailChatAndRefreshRecovers() {
        startWithUsage()
        fake.reply(fake.read("auth/status"), account("a@example.test"))
        val limits = fake.read("quota/status")
        fake.write("""{"jsonrpc":"2.0","id":${limits.get("id")},"error":{"code":-32603,"message":"offline"}}""")
        until { chat.state().usage?.failed == true }
        assertEquals(ChatPhase.READY, chat.state().phase)
        assertNull(chat.state().error)
        assertEquals("a@example.test", chat.state().usage?.account?.identity)
        chat.refreshUsage()
        fake.reply(fake.read("auth/status"), account("a@example.test"))
        fake.reply(fake.read("quota/status"), quota(80))
        until { chat.state().usage?.limits?.singleOrNull()?.remaining == 20 }
        assertFalse(chat.state().usage!!.failed)
    }

    @Test fun changingAccountDropsPreviousQuotaAndReadsNewOne() {
        startWithUsage()
        fake.reply(fake.read("auth/status"), account("first@example.test"))
        fake.reply(fake.read("quota/status"), quota(19))
        until { chat.state().usage?.limits?.singleOrNull()?.remaining == 81 }
        push("auth/status_update", account("second@example.test"))
        val next = fake.read("quota/status")
        assertEquals("second@example.test", chat.state().usage?.account?.identity)
        assertTrue(chat.state().usage!!.limits.isEmpty())
        fake.reply(next, quota(3))
        until { chat.state().usage?.limits?.singleOrNull()?.remaining == 97 }
    }

    @Test fun refreshesWhenTheWindowResetsWithoutSendingAPrompt() {
        startWithUsage()
        fake.reply(fake.read("auth/status"), account("a@example.test"))
        val read = fake.read("quota/status")
        val reset = java.time.Instant.now().plusMillis(700)
        fake.reply(read, quota(99).replace("99", """99,"resetsAt":"$reset""""))
        val afterReset = fake.read("quota/status")
        assertFalse(java.time.Instant.now().isBefore(reset))
        fake.reply(afterReset, quota(0))
        until { chat.state().usage?.limits?.singleOrNull()?.remaining == 100 }
        assertTrue(chat.state().items.isEmpty())
    }

    @Test fun firstAuthPushInvalidatesAnOutstandingAnonymousQuotaRequest() {
        startWithUsage()
        val auth = fake.read("auth/status")
        val previous = fake.read("quota/status")
        push("auth/status_update", account("current@example.test"))
        fake.reply(auth, account("previous@example.test"))
        fake.reply(previous, quota(80))
        val next = fake.read("quota/status")
        assertTrue(chat.state().usage!!.limits.isEmpty())
        fake.reply(next, quota(1))
        until { chat.state().usage?.limits?.singleOrNull()?.remaining == 99 }
        assertEquals("current@example.test", chat.state().usage?.account?.identity)
    }

    @Test fun nextWindowIsStillRefreshedAfterAnError() {
        startWithUsage()
        fake.reply(fake.read("auth/status"), account("a@example.test"))
        val initial = fake.read("quota/status")
        val now = java.time.Instant.now()
        fake.reply(initial, """{"pools":[{"poolId":"codex","meters":[
            {"window":"PT5H","usedPercent":81,"resetsAt":"${now.plusMillis(650)}"},
            {"window":"P7D","usedPercent":10,"resetsAt":"${now.plusMillis(2170)}"}]}]}""".replace("\n", ""))
        val refresh = fake.read("quota/status")
        fake.write("""{"jsonrpc":"2.0","id":${refresh.get("id")},"error":{"code":-32603,"message":"offline"}}""")
        until { chat.state().usage?.failed == true }
        fake.reply(fake.read("quota/status"), quota(0))
        until { chat.state().usage?.limits?.singleOrNull()?.remaining == 100 }
        assertFalse(chat.state().usage!!.failed)
    }

    @Test fun failedAccountReadDoesNotInvalidateSuccessfulQuota() {
        startWithUsage()
        val auth = fake.read("auth/status")
        fake.write("""{"jsonrpc":"2.0","id":${auth.get("id")},"error":{"code":-32603,"message":"offline"}}""")
        fake.reply(fake.read("quota/status"), quota(30))
        until { chat.state().usage?.accountFailed == true }
        assertFalse(chat.state().usage!!.failed)
        assertEquals(70, chat.state().usage!!.limits.single().remaining)
        assertTrue(chat.state().error == null)
    }

    @Test fun expiredReplyDuringManualRefreshDoesNotCancelReset() {
        startWithUsage()
        fake.reply(fake.read("auth/status"), account("a@example.test"))
        val first = fake.read("quota/status")
        val reset = java.time.Instant.now().plusMillis(700)
        val old = quota(99).replace("99", """99,"resetsAt":"${reset}"""")
        fake.reply(first, old)
        until { chat.state().usage?.loading == false }
        chat.refreshUsage()
        fake.reply(fake.read("auth/status"), account("a@example.test"))
        val pending = fake.read("quota/status")
        // Ответ ручного обновления приходит уже после срабатывания таймера сброса.
        pool.schedule({}, 1300, TimeUnit.MILLISECONDS).get(3, TimeUnit.SECONDS)
        fake.reply(pending, old)
        fake.reply(fake.read("quota/status"), quota(0))
        until { chat.state().usage?.limits?.singleOrNull()?.remaining == 100 }
    }

    private class Agent : Process() {
        private val commands = PipedInputStream(32768)
        private val stdin = PipedOutputStream(commands)
        private val stdout = PipedInputStream(32768)
        private val events = PipedOutputStream(stdout)
        private val reader = commands.bufferedReader()
        private val ended = CountDownLatch(1)
        @Volatile var checkedDescendants = false
        override fun descendants(): java.util.stream.Stream<ProcessHandle> {
            checkedDescendants = true
            return java.util.stream.Stream.empty()
        }
        override fun getInputStream() = stdout
        override fun getOutputStream() = stdin
        override fun getErrorStream() = InputStream.nullInputStream()
        override fun waitFor(): Int { ended.await(); return 0 }
        override fun exitValue() = if (ended.count == 0L) 0 else throw IllegalThreadStateException()
        override fun destroy() { ended.countDown(); events.close(); stdin.close() }
        fun read(method: String?): JsonObject {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            while (!reader.ready() && System.nanoTime() < until) Thread.sleep(5)
            assertTrue("Missing request $method", reader.ready())
            val obj = parseObject(reader.readLine())!!
            assertEquals(method, obj.str("method"))
            return obj
        }
        // ACP обрабатывает сообщения по порядку и пишет в один поток. До ответа на
        // контрольный запрос не должно быть ни команд, ни ответов на разрешения.
        fun assertNoRequests() {
            write("""{"jsonrpc":"2.0","id":-1,"method":"test/barrier","params":{}}""")
            val reply = read(null)
            assertEquals(-1L, reply.long("id"))
            assertEquals(-32601L, reply.obj("error")?.long("code"))
        }
        fun endTurn(request: JsonObject) = reply(request, """{"stopReason":"end_turn"}""")
        fun reject(request: JsonObject) =
            write("""{"jsonrpc":"2.0","id":${request.get("id")},"error":{"code":-32603,"message":"failed"}}""")
        fun write(s: String) { events.write((s+"\n").toByteArray()); events.flush() }
        fun reply(request: JsonObject, result: String) = write("""{"jsonrpc":"2.0","id":${request.get("id")},"result":$result}""")
    }
}
