package dev.xstreamka.ccsessions.ide

import com.intellij.ide.KeyboardAwareFocusOwner
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.project.ProjectManager
import dev.xstreamka.ccsessions.core.CodexIds
import com.intellij.testFramework.ApplicationRule
import dev.xstreamka.ccsessions.core.ChatAgent
import dev.xstreamka.ccsessions.core.ChatConfig
import dev.xstreamka.ccsessions.core.ChatItem
import dev.xstreamka.ccsessions.core.ChatOption
import dev.xstreamka.ccsessions.core.ChatPermission
import dev.xstreamka.ccsessions.core.ChatPhase
import dev.xstreamka.ccsessions.core.ChatQuestion
import dev.xstreamka.ccsessions.core.ChatSelector
import dev.xstreamka.ccsessions.core.ChatState
import dev.xstreamka.ccsessions.core.I18n
import dev.xstreamka.ccsessions.core.QuestionChoice
import dev.xstreamka.ccsessions.core.QuestionField
import dev.xstreamka.ccsessions.core.QueuedPrompt
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JRadioButton
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import javax.swing.TransferHandler

class CodexChatPanelTest {
    @get:Rule val app = ApplicationRule()

    private fun all(c: Component): List<Component> = listOf(c) +
        if (c is Container) c.components.flatMap(::all) else emptyList()

    private fun button(root: Component, key: String) = all(root).filterIsInstance<JButton>().single {
        it.text == CcBundle.message(key) && it.isVisible
    }

    @Test fun blockingQuestionKeepsTheDraftAndAnswersAcrossPermissionAndStreaming() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val replies = mutableListOf<Pair<Long, Map<String, List<String>>?>>()
        val queued = mutableListOf<String>()
        val permissions = mutableListOf<String?>()
        val panel = CodexChatPanel(
            { _, _ -> false }, {}, { _, _ -> }, { _, choice -> permissions.add(choice) }, {}, {},
            onEnqueue = { text, _, urgent -> assertFalse(urgent); queued.add(text) },
            onQuestion = { id, answers -> replies.add(id to answers) },
        )
        try {
            val draft = panel.preferredFocus as JTextArea
            draft.text = "next message"
            val title = "<html><b>Which one?</b>"
            val long = "<html>" + "Long option ".repeat(20)
            val pick = QuestionField("question_0", title, options = listOf(
                QuestionChoice("a", "Alpha"), QuestionChoice("b", long, "<html>Details"),
                QuestionChoice("c", "Gamma"), QuestionChoice("d", "Delta"),
                QuestionChoice("None of the above", "None of the above"),
            ), required = true)
            val note = QuestionField("question_0_note", "Note", noteFor = pick.key, codexNote = true)
            val state = ChatState(phase = ChatPhase.RUNNING, question = ChatQuestion(31, title, listOf(pick, note)),
                queue = listOf(QueuedPrompt(1, "queued", 0)), steeringSupported = true)
            panel.render(state)
            val card = all(panel).filterIsInstance<ChatQuestionPanel>().single()
            val submit = button(card, "chat.question.submit")
            val skip = button(card, "chat.question.skip")
            val text = all(card).filterIsInstance<JTextArea>()
            val custom = text.single { it.isEditable }
            val radios = all(card).filterIsInstance<JRadioButton>()
            assertEquals(1, text.count { it.text == title })
            assertTrue(text.single { it.text == long }.lineWrap)
            assertTrue(text.any { it.text == "<html>Details" })
            assertFalse(text.any { it.text == "None of the above" })
            assertEquals(5, radios.size)
            assertTrue(radios.none { it.isSelected })
            assertFalse(submit.isEnabled)
            assertFalse(submit.isDefaultCapable)
            assertFalse(skip.isDefaultCapable)
            assertTrue(all(panel).filterIsInstance<JLabel>().any { it.text == CcBundle.message("chat.panel.question") })
            assertTrue(button(panel, "chat.queue.add").isEnabled)
            assertFalse(button(panel, "chat.queue.now").isEnabled)
            assertFalse(button(panel, "chat.queue.sendNow").isEnabled)
            radios[0].doClick(0)
            radios[1].doClick(0)
            assertFalse(radios[0].isSelected)
            custom.text = "more context"
            panel.render(state.copy(items = listOf(ChatItem.Message(false, "partial"))))
            val permission = ChatPermission("p", "Edit?", "", listOf(ChatOption("yes", "Allow once")))
            panel.render(state.copy(permission = permission))
            assertFalse(card.isVisible)
            skip.doClick(0)
            submit.doClick(0)
            all(panel).filterIsInstance<JButton>().single { it.text == "Allow once" }.doClick(0)
            assertEquals(listOf("yes"), permissions)
            panel.render(state)
            assertTrue(card.isVisible)
            assertTrue(radios[1].isSelected)
            assertEquals("more context", custom.text)
            assertTrue(replies.isEmpty())
            submit.doClick(0)
            panel.render(state.copy(queue = emptyList()))
            submit.doClick(0)
            skip.doClick(0)
            assertEquals(listOf(31L to mapOf(pick.key to listOf("b"), note.key to listOf("more context"))), replies)
            assertSame(draft, panel.preferredFocus)
            assertEquals("next message", draft.text)
            button(panel, "chat.queue.add").doClick(0)
            assertEquals(listOf("next message"), queued)
            panel.render(state.copy(question = null))
            assertTrue(all(panel).none { it is ChatQuestionPanel })
            assertTrue(button(panel, "chat.queue.sendNow").isEnabled)
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }

    @Test fun ownAnswerNeedsTextAndCanBeRetriedWithoutSendingTheSentinel() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val replies = mutableListOf<Map<String, List<String>>?>()
        val panel = CodexChatPanel({ _, _ -> false }, {}, { _, _ -> }, { _, _ -> }, {}, {},
            onQuestion = { _, answers -> replies.add(answers); replies.size > 1 })
        try {
            val pick = QuestionField("question_0", "Choose", required = true, options = listOf(
                QuestionChoice("one", "One"), QuestionChoice("None of the above", "None of the above"),
            ))
            val note = QuestionField("question_0_note", "Note", noteFor = pick.key, codexNote = true)
            val state = ChatState(phase = ChatPhase.RUNNING, question = ChatQuestion(32, "Choose", listOf(pick, note)))
            panel.render(state)
            val card = all(panel).filterIsInstance<ChatQuestionPanel>().single()
            val submit = button(card, "chat.question.submit")
            val input = all(card).filterIsInstance<JTextArea>().single { it.isEditable }
            val radios = all(card).filterIsInstance<JRadioButton>()
            radios.first().doClick(0)
            assertTrue(submit.isEnabled)
            radios.last().doClick(0)
            input.text = "   "
            assertFalse(submit.isEnabled)
            input.text = "my answer"
            assertTrue(submit.isEnabled)
            submit.doClick(0)
            assertTrue(submit.isEnabled)
            assertEquals("my answer", input.text)
            panel.render(state.copy(phase = ChatPhase.FAILED, error = "offline"))
            assertFalse(card.isVisible)
            submit.doClick(0)
            assertEquals(1, replies.size)
            panel.render(state)
            submit.doClick(0)
            assertEquals(List(2) { mapOf(note.key to listOf("my answer")) }, replies)
            assertFalse(submit.isEnabled)
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }

    @Test fun blockingQuestionPreservesOnlyPendingBackgroundDrafts() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val pick = QuestionField("question_0", "Pick", multiple = true, required = true, itemCount = 2..2,
            options = listOf(QuestionChoice("a", "A"), QuestionChoice("b", "B"), QuestionChoice("c", "C")))
        val note = QuestionField("question_0_custom", "Note", noteFor = pick.key, length = 2..5)
        val background = ChatQuestion(35, "Pick", listOf(pick, note), async = true)
        val blocking = ChatQuestion(36, "Explain", listOf(QuestionField("why", "Explain")))
        val active = ChatState(phase = ChatPhase.RUNNING, question = background, pendingQuestionIds = setOf(background.id))
        val interrupted = active.copy(question = blocking, pendingQuestionIds = setOf(background.id, blocking.id))
        lateinit var panel: CodexChatPanel
        panel = CodexChatPanel({ _, _ -> false }, {}, { _, _ -> }, { _, _ -> }, {}, {},
            onQuestion = { id, answers ->
                assertEquals(blocking.id, id)
                assertNull(answers)
                panel.render(active)
                true
            })
        try {
            fun card() = all(panel).filterIsInstance<ChatQuestionPanel>().single()
            panel.render(active)
            val original = card()
            val text = all(original).filterIsInstance<JTextArea>()
            assertTrue(text.any { it.text == CcBundle.message("chat.question.itemCount", "2") })
            assertTrue(text.any { it.text == CcBundle.message("chat.question.length", "2–5") })
            val input = text.single { it.isEditable }
            val checks = all(original).filterIsInstance<JCheckBox>()
            val submit = button(original, "chat.question.submit")
            checks[0].doClick(0)
            input.text = "draft"
            assertFalse(submit.isEnabled)
            checks[2].doClick(0)
            assertTrue(submit.isEnabled)

            panel.render(interrupted)
            assertEquals(blocking.id, card().id)
            assertFalse(submit.isEnabled)
            button(card(), "chat.question.skip").doClick(0)
            assertSame(original, card())
            assertEquals("draft", input.text)
            assertEquals(listOf(true, false, true), checks.map { it.isSelected })
            assertTrue(submit.isEnabled)

            panel.render(interrupted)
            panel.render(interrupted.copy(pendingQuestionIds = setOf(blocking.id)))
            panel.render(active)
            assertNotSame(original, card())
            assertFalse(button(card(), "chat.question.submit").isEnabled)
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }

    @Test fun asyncQuestionSupportsMultipleChoicesAndExplicitSkipOnReplacement() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val replies = mutableListOf<Pair<Long, Map<String, List<String>>?>>()
        val next = ChatQuestion(34, "Explain", listOf(QuestionField("why", "Explain", required = true)), async = true)
        val active = ChatState(phase = ChatPhase.RUNNING, steeringSupported = true)
        lateinit var panel: CodexChatPanel
        panel = CodexChatPanel({ _, _ -> false }, {}, { _, _ -> }, { _, _ -> }, {}, {},
            onQuestion = { id, answers ->
                replies.add(id to answers)
                panel.render(active.copy(question = if (id == 33L) next else null))
                true
            })
        try {
            val many = QuestionField("question_0", "Pick", multiple = true, options = listOf(
                QuestionChoice("a", "First"), QuestionChoice("None of the above", "None of the above"), QuestionChoice("c", "Third"),
            ))
            val note = QuestionField("question_0_custom", "Custom", noteFor = many.key)
            val form = ChatQuestion(33, "Options", listOf(note, many), async = true)
            panel.render(active.copy(question = form))
            (panel.preferredFocus as JTextArea).text = "draft"
            assertTrue(button(panel, "chat.queue.now").isEnabled)
            assertTrue(all(panel).filterIsInstance<JLabel>().any { it.text == CcBundle.message("chat.panel.running") })
            fun card() = all(panel).filterIsInstance<ChatQuestionPanel>().single()
            val checks = all(card()).filterIsInstance<JCheckBox>()
            val oldSkip = button(card(), "chat.question.skip")
            val submit = button(card(), "chat.question.submit")
            assertFalse(submit.isEnabled)
            assertEquals(3, checks.size)
            assertTrue(checks.none { it.isSelected })
            checks[0].doClick(0)
            checks[2].doClick(0)
            all(card()).filterIsInstance<JTextArea>().single { it.isEditable }.text = "extra"
            submit.doClick(0)
            oldSkip.doClick(0)
            assertEquals(listOf(33L to mapOf(many.key to listOf("a", "c"), note.key to listOf("extra"))), replies)
            assertEquals(34L, card().id)
            val fresh = all(card()).filterIsInstance<JTextArea>().single { it.isEditable }
            assertEquals("", fresh.text)
            assertFalse(button(card(), "chat.question.submit").isEnabled)
            fresh.text = "two\nlines"
            assertTrue(button(card(), "chat.question.submit").isEnabled)
            button(card(), "chat.question.skip").doClick(0)
            assertEquals(34L to null, replies.last())
            assertEquals(2, replies.size)
            assertTrue(all(panel).none { it is ChatQuestionPanel })
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }

    @Test fun releasingAnOldPressCannotInterruptANewTurn() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val panel = CodexChatPanel(
            { _, _ -> false }, { fail("Unexpected stop") }, { _, _ -> }, { _, _ -> }, {}, {},
            onEnqueue = { _, _, _ -> fail("Unexpected interrupt"); false },
            onSendQueued = { fail("Unexpected queue dispatch") },
        )
        try {
            val state = ChatState(phase = ChatPhase.RUNNING, queue = listOf(QueuedPrompt(1L, "waiting", 0)), turnId = 4L)
            panel.render(state)
            val input = panel.preferredFocus as JTextArea
            input.text = "urgent"
            val buttons = all(panel).filterIsInstance<JButton>().filter {
                it.text == CcBundle.message("chat.queue.stopAndSend") || it.text == CcBundle.message("chat.panel.stop")
            }
            assertEquals(3, buttons.size)
            buttons.forEach { it.model.isArmed = true; it.model.isPressed = true }
            panel.render(state.copy(turnId = 5L))
            buttons.forEach { it.model.isPressed = false }
            assertEquals("urgent", input.text)
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }

    @Test fun queuedInputAndUrgentActionsRespectDraftAndPermissionState() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val prompts = mutableListOf<Pair<String, Boolean>>()
        val sent = mutableListOf<Long>()
        val removed = mutableListOf<Long>()
        var accepted = false
        val panel = CodexChatPanel(
            { _, _ -> fail("Should use queue"); false }, {}, { _, _ -> }, { _, _ -> }, {}, {},
            onEnqueue = { text, _, urgent -> prompts.add(text to urgent); accepted },
            onSendQueued = { sent.add(it) }, onRemoveQueued = { removed.add(it) },
        )
        try {
            val input = panel.preferredFocus as JTextArea
            val queue = all(panel).filterIsInstance<ChatQueuePanel>().single()
            fun buttons() = all(panel).filterIsInstance<JButton>()
            fun button(key: String) = buttons().first { it.text == CcBundle.message(key) && it.isVisible }
            fun enter() = input.actionMap.get("send").actionPerformed(ActionEvent(input, 1, "send"))
            val active = ChatState(phase = ChatPhase.RUNNING, steeringSupported = true)
            panel.render(active)
            assertFalse(queue.isVisible)
            input.text = "draft"
            enter()
            assertEquals("draft", input.text)
            accepted = true
            enter()
            assertEquals("", input.text)
            input.text = "urgent"
            button("chat.queue.now").doClick(0)
            assertEquals("", input.text)
            assertEquals(listOf("draft" to false, "draft" to false, "urgent" to true), prompts)
            val queued = active.copy(queue = listOf(QueuedPrompt(41, "<html>demo", 1), QueuedPrompt(42, "later", 0)))
            panel.render(queued)
            assertTrue(queue.isVisible)
            val remove = buttons().filter { it.toolTipText == CcBundle.message("chat.queue.remove") }
            assertEquals(2, remove.size)
            remove.last().doClick(0)
            assertEquals(listOf(42L), removed)
            button("chat.queue.sendNow").doClick(0)
            assertEquals(listOf(41L), sent)
            panel.render(queued.copy(sendingId = 41L))
            assertFalse(button("chat.queue.sending").isEnabled)
            assertFalse(remove.first().isEnabled)
            panel.render(queued.copy(permission = ChatPermission("1", "Edit", "Allow?", emptyList())))
            input.text = "later"
            assertTrue(button("chat.queue.add").isEnabled)
            assertFalse(button("chat.queue.now").isEnabled)
            assertFalse(button("chat.queue.sendNow").isEnabled)
            enter()
            assertEquals("later" to false, prompts.last())
            panel.render(active.copy(steeringSupported = false))
            assertFalse(queue.isVisible)
            input.text = "interrupt"
            button("chat.queue.stopAndSend").doClick(0)
            assertEquals("interrupt" to true, prompts.last())
            panel.render(queued.copy(phase = ChatPhase.READY, queuePaused = true))
            button("chat.queue.sendNow").doClick(0)
            assertEquals(listOf(41L, 41L), sent)
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }

    @Test fun claudePanelLabelsAndNormalizedFastToggle() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val changes = mutableListOf<Pair<String, String>>()
        val panel = CodexChatPanel(
            { _, _ -> false }, {}, { id, value -> changes.add(id to value) }, { _, _ -> }, {}, {},
            agent = ChatAgent.CLAUDE,
        )
        try {
            val loader = all(panel).filterIsInstance<CodexChatLoader>().single()
            val label = all(loader).filterIsInstance<JLabel>().single()
            assertTrue("Claude" in label.text)
            assertNotNull(label.icon)
            val input = panel.preferredFocus as ChatInput
            assertTrue("Claude" in input.emptyText.text)
            assertEquals(input.emptyText.text, input.accessibleContext.accessibleName)
            val toggle = all(panel).filterIsInstance<JCheckBox>().single { it.text == "Fast" }
            assertEquals(CcBundle.message("chat.panel.fast.hint.claude"), toggle.toolTipText)
            fun render(current: String) {
                val speed = ChatSelector("speed", current, listOf(ChatOption("off", "Standard"), ChatOption("fast", "Fast")))
                panel.render(ChatState(phase = ChatPhase.READY, config = ChatConfig(speed = speed)))
            }
            render("off")
            toggle.doClick(0)
            render("fast")
            assertTrue(toggle.isSelected)
            toggle.doClick(0)
            assertEquals(listOf("speed" to "fast", "speed" to "off"), changes)
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }

    @Test fun loaderCoversStartupAndRetryWithoutBlockingTheDraft() {
        val locale = I18n.localeProvider
        lateinit var panel: CodexChatPanel
        lateinit var loader: CodexChatLoader
        fun awaitHistory() {
            var visible = true
            val deadline = System.nanoTime() + 4_000_000_000L
            while (visible && System.nanoTime() < deadline) {
                Thread.sleep(10)
                SwingUtilities.invokeAndWait { visible = loader.isVisible }
            }
            assertFalse("History did not replace the loader", visible)
        }

        SwingUtilities.invokeAndWait {
            panel = CodexChatPanel({ _, _ -> false }, {}, { _, _ -> }, { _, _ -> }, {}, {})
        }
        try {
            SwingUtilities.invokeAndWait {
                loader = all(panel).filterIsInstance<CodexChatLoader>().single()
                assertTrue(loader.isVisible)
                panel.render(ChatState(items = listOf(ChatItem.Message(false, "partial history"))))
                assertTrue(loader.isVisible)
                (panel.preferredFocus as JTextArea).text = "draft"
                panel.render(ChatState(phase = ChatPhase.FAILED, error = "offline"))
            }
            awaitHistory()
            SwingUtilities.invokeAndWait {
                panel.render(ChatState())
                assertTrue(loader.isVisible)
                panel.render(ChatState(phase = ChatPhase.READY))
            }
            awaitHistory()
            SwingUtilities.invokeAndWait {
                panel.render(ChatState(phase = ChatPhase.RUNNING))
                assertFalse(loader.isVisible)
                assertEquals("draft", (panel.preferredFocus as JTextArea).text)
            }
        } finally {
            SwingUtilities.invokeAndWait {
                Disposer.dispose(panel)
                I18n.localeProvider = locale
            }
        }
    }

    @Test fun fallbackTogglesCommandsWithoutTouchingTheDraft() {
        val locale = I18n.localeProvider
        lateinit var panel: CodexChatPanel
        val state = ChatState(listOf(
            ChatItem.Tool("a", "sample-command", "completed", "sample-output"),
            ChatItem.Message(false, "sample reply"),
        ), ChatPhase.RUNNING)
        fun checkAndToggle(visible: Boolean) {
            var checked = false
            val deadline = System.nanoTime() + 4_000_000_000L
            while (!checked && System.nanoTime() < deadline) {
                Thread.sleep(10)
                SwingUtilities.invokeAndWait {
                    val key = if (visible) "chat.commands.hideAll" else "chat.commands.showAll"
                    val button = all(panel).filterIsInstance<JButton>().firstOrNull {
                        it.isVisible && it.text == CcBundle.message(key)
                    } ?: return@invokeAndWait
                    val text = all(panel).filterIsInstance<JTextArea>().single { "sample reply" in it.text }.text
                    assertEquals(visible, "sample-command" in text)
                    assertEquals(visible, "sample-output" in text)
                    assertEquals("draft", (panel.preferredFocus as JTextArea).text)
                    button.doClick(0)
                    checked = true
                }
            }
            assertTrue("No fallback command toggle", checked)
        }
        try {
            SwingUtilities.invokeAndWait {
                panel = CodexChatPanel({ _, _ -> false }, {}, { _, _ -> }, { _, _ -> }, {}, {},
                    onCommands = { panel.render(state.copy(showCommands = it)) })
                (panel.preferredFocus as JTextArea).text = "draft"
                panel.render(state)
            }
            checkAndToggle(false)
            checkAndToggle(true)
        } finally {
            SwingUtilities.invokeAndWait {
                Disposer.dispose(panel)
                I18n.localeProvider = locale
            }
        }
    }

    @Test fun onlyImagePasteBypassesIdeEditorPaste() = SwingUtilities.invokeAndWait {
        val clipboard = Clipboard("test")
        val input = ChatInput { clipboard }
        fun skip(key: Int = KeyEvent.VK_V, modifiers: Int = InputEvent.CTRL_DOWN_MASK) =
            input.skipKeyEventDispatcher(KeyEvent(input, KeyEvent.KEY_PRESSED, 0, modifiers, key, KeyEvent.CHAR_UNDEFINED))
        clipboard.setContents(StringSelection("text"), null)
        assertFalse(skip())
        clipboard.setContents(object : Transferable {
            override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
            override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
            override fun getTransferData(flavor: DataFlavor) = error("Only query formats during key dispatch")
        }, null)
        assertTrue(skip())
        assertFalse(skip(KeyEvent.VK_C))
        assertFalse(skip(modifiers = InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK))
        assertFalse(skip(modifiers = 0))
        input.isEditable = false
        assertFalse(skip())
        assertFalse(ChatInput { throw IllegalStateException("busy") }.skipKeyEventDispatcher(
            KeyEvent(input, KeyEvent.KEY_PRESSED, 0, InputEvent.CTRL_DOWN_MASK, KeyEvent.VK_V, KeyEvent.CHAR_UNDEFINED)
        ))
    }

    @Test fun pastePicturesAndTextIntoDraft() {
        val locale = I18n.localeProvider
        val source = object : Transferable {
            override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
            override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
            override fun getTransferData(flavor: DataFlavor): BufferedImage {
                check(!SwingUtilities.isEventDispatchThread())
                return BufferedImage(10, 4, BufferedImage.TYPE_INT_ARGB)
            }
        }
        lateinit var panel: CodexChatPanel
        lateinit var input: JTextArea
        val attempts = mutableListOf<Pair<String, Int>>()
        var accept = false
        fun paste(data: Transferable) {
            val support = TransferHandler.TransferSupport(input, data)
            assertTrue(input.transferHandler.canImport(support))
            assertTrue(input.transferHandler.importData(support))
        }
        fun send() = all(panel).filterIsInstance<JButton>().first { it.text == CcBundle.message("chat.panel.send") }
        fun removeButtons() = all(panel).filterIsInstance<JButton>().filter { it.toolTipText == CcBundle.message("chat.image.remove") }
        try {
            SwingUtilities.invokeAndWait {
                panel = CodexChatPanel({ text, pictures ->
                    attempts.add(text to pictures.size)
                    accept
                }, {}, { _, _ -> }, { _, _ -> }, {}, {})
                panel.render(ChatState(phase = ChatPhase.READY))
                input = panel.preferredFocus as JTextArea
                assertTrue(input is KeyboardAwareFocusOwner)
                input.text = "before"
                input.selectAll()
                paste(StringSelection("caption"))
                assertEquals("caption", input.text)
                paste(source)
                paste(source)
                assertFalse(send().isEnabled)
                assertTrue(attempts.isEmpty())
            }
            var ready = false
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!ready && System.nanoTime() < deadline) {
                Thread.sleep(10)
                SwingUtilities.invokeAndWait { ready = send().isEnabled }
            }
            SwingUtilities.invokeAndWait {
                assertTrue(ready)
                send().doClick(0)
                assertEquals(listOf("caption" to 2), attempts)
                assertEquals("caption", input.text)
                removeButtons().first().doClick(0)
                input.text = ""
                assertTrue(send().isEnabled)
                accept = true
                input.actionMap.get("send").actionPerformed(ActionEvent(input, 1, "send"))
                assertEquals("" to 1, attempts.last())
                assertTrue(removeButtons().isEmpty())
                assertFalse(send().isEnabled)
                val refused = ChatState(phase = ChatPhase.READY, error = "Adapter refused the prompt", imagePromptRejected = true)
                panel.render(refused)
                assertEquals(1, removeButtons().size)
                input.text = "try again"
                send().doClick(0)
                panel.render(ChatState(phase = ChatPhase.RUNNING))
                input.text = "next draft"
                panel.render(refused)
                assertEquals("next draft", input.text)
                assertTrue(removeButtons().isEmpty())
                val restore = all(panel).filterIsInstance<JButton>().first { it.text == CcBundle.message("chat.image.restore") }
                assertFalse(restore.isEnabled)
                input.text = ""
                panel.render(refused)
                assertTrue(removeButtons().isEmpty())
                restore.doClick(0)
                assertEquals("try again", input.text)
                assertEquals(1, removeButtons().size)
                assertTrue(send().isEnabled)
                send().doClick(0)
                panel.render(ChatState(phase = ChatPhase.READY, error = "max_tokens"))
                assertTrue(removeButtons().isEmpty())
                assertEquals("", input.text)
                assertFalse(send().isEnabled)
            }
        } finally {
            SwingUtilities.invokeAndWait {
                Disposer.dispose(panel)
                I18n.localeProvider = locale
            }
        }
    }

    @Test fun busySessionOffersTranscriptAndRetry() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val actions = mutableListOf<String>()
        val panel = CodexChatPanel(
            { _, _ -> false }, {}, { _, _ -> }, { _, _ -> },
            onRetry = { actions.add("retry") }, onTerminal = { actions.add("terminal") },
            onTranscript = { actions.add("transcript") },
        )
        try {
            fun button(key: String) = all(panel).filterIsInstance<JButton>().firstOrNull { it.text == CcBundle.message(key) }
            val busy = ChatState(phase = ChatPhase.FAILED, error = "busy", sessionInUse = true)
            panel.render(busy)
            assertNull(button("chat.panel.terminal"))
            button("cc.action.openTranscript")!!.doClick(0)
            button("chat.panel.retry")!!.doClick(0)
            assertEquals(listOf("transcript", "retry"), actions)
            panel.render(busy.copy(error = "offline", sessionInUse = false))
            assertNull(button("cc.action.openTranscript"))
            button("chat.panel.terminal")!!.doClick(0)
            assertEquals("terminal", actions.last())
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }

    @Test fun sendDraftAndPermission() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val sent = mutableListOf<String>()
        val answers = mutableListOf<String?>()
        var accept = false
        val panel = CodexChatPanel(
            { value, _ -> if (accept) sent.add(value) else false }, {}, { _, _ -> },
            { _, option -> answers.add(option) }, {}, {},
        )
        try {
            val text = panel.preferredFocus as JTextArea
            val state = ChatState(listOf(ChatItem.Message(false, "Demo")), ChatPhase.READY)
            fun send() = text.actionMap.get("send").actionPerformed(ActionEvent(text, 1, "send"))
            panel.render(state)
            text.text = "draft"
            send()
            assertEquals("draft", text.text)
            panel.render(state)
            accept = true
            send()
            assertEquals(listOf("draft"), sent)
            assertTrue(text.text.isEmpty())
            val approval = ChatPermission("id", "Edit?", "test", listOf(ChatOption("one", "Allow once")))
            panel.render(state.copy(phase = ChatPhase.RUNNING, permission = approval))
            text.text = "next turn"
            send()
            assertEquals("next turn", text.text)
            assertTrue(answers.isEmpty())
            val allow = all(panel).filterIsInstance<JButton>().first { it.text == "Allow once" }
            allow.doClick(0)
            allow.doClick(0)
            assertEquals(listOf<String?>("one"), answers)
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }

    @Test fun remembersPerTabModeAcrossReopen() = SwingUtilities.invokeAndWait {
        val project = ProjectManager.getInstance().defaultProject
        val first = CodexIds.key("abcdef12-0000-4000-8000-000000000001")
        val second = CodexIds.key("abcdef12-0000-4000-8000-000000000002")
        val original = CcOpenTabs(project)
        original.sessionOpened(first, chat = true)
        original.sessionOpened(second)
        val restored = CcOpenTabs(project)
        restored.loadState(original.state)
        assertTrue(restored.isChat(first))
        assertFalse(restored.isChat(second))
        restored.sessionOpened(first, chat = false)
        assertFalse(restored.isChat(first))
        assertEquals(listOf(first, second), restored.sessions())
        // Старый workspace ничего не знал о графическом режиме.
        val legacy = CcOpenTabs.S().also { it.sessions.add(first) }
        restored.loadState(legacy)
        assertFalse(restored.isChat(first))
    }

    @Test fun fastModeFollowsAdapterAndDoesNotChangeTheDraft() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val changes = mutableListOf<String>()
        val panel = CodexChatPanel({ _, _ -> true }, {}, { id, value -> changes.add("$id=$value") }, { _, _ -> }, {}, {})
        try {
            val speed = ChatSelector("fast-mode", "off", listOf(ChatOption("off", "Standard"), ChatOption("fast", "Fast")))
            val standard = ChatState(phase = ChatPhase.READY, config = ChatConfig(speed = speed))
            val fast = standard.copy(config = ChatConfig(speed = speed.copy(current = "fast")))
            val unavailable = standard.copy(config = ChatConfig())
            val input = panel.preferredFocus as JTextArea
            val toggle = all(panel).filterIsInstance<JCheckBox>().single { it.text == "Fast" }
            input.text = "draft"
            panel.render(unavailable)
            assertFalse(toggle.isVisible)
            panel.render(standard)
            assertTrue(toggle.isVisible && toggle.isEnabled && !toggle.isSelected)
            toggle.doClick(0)
            toggle.doClick(0)
            assertFalse(toggle.isEnabled)
            assertEquals(listOf("fast-mode=fast"), changes)
            panel.render(standard.copy(phase = ChatPhase.CONFIGURING))
            panel.render(standard.copy(error = "rejected"))
            assertTrue(toggle.isEnabled && !toggle.isSelected)
            panel.render(fast.copy(phase = ChatPhase.RUNNING))
            assertTrue(toggle.isSelected && !toggle.isEnabled)
            panel.render(fast)
            toggle.doClick(0)
            panel.render(standard)
            assertFalse(toggle.isSelected)
            panel.render(unavailable)
            assertFalse(toggle.isVisible)
            assertEquals(listOf("fast-mode=fast", "fast-mode=off"), changes)
            assertEquals("draft", input.text)
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }

    @Test fun modelChangesAreExplicit() = SwingUtilities.invokeAndWait {
        val locale = I18n.localeProvider
        val changes = mutableListOf<String>()
        val panel = CodexChatPanel({ _, _ -> true }, {}, { id, value -> changes.add("$id=$value") }, { _, _ -> }, {}, {})
        try {
            val selector = ChatSelector("model", "a", listOf(ChatOption("a", "Alpha"), ChatOption("b", "Beta")))
            val state = ChatState(phase = ChatPhase.READY, config = ChatConfig(model = selector))
            panel.render(state)
            panel.render(state.copy(items = listOf(ChatItem.Message(true, "Hi"))))
            assertTrue(changes.isEmpty())
            val select = all(panel).filterIsInstance<JComboBox<*>>().first { it.itemCount == 2 }
            select.selectedIndex = 1
            assertEquals(listOf("model=b"), changes)
        } finally {
            Disposer.dispose(panel)
            I18n.localeProvider = locale
        }
    }
}
