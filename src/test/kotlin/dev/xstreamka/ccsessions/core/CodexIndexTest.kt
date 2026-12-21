package dev.xstreamka.ccsessions.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.time.Instant

class CodexIndexTest {
    @get:Rule val folder = TemporaryFolder()

    private val home by lazy { folder.newFolder("codex").toPath() }
    private val day by lazy { Files.createDirectories(home.resolve("sessions/2025/02/03")) }
    private val index = CodexIndex()
    private val uuid = "11111111-1234-4321-8000-111111111111"
    private val id = CodexIds.key(uuid)
    private val file by lazy { day.resolve("rollout-2025-02-03T00-00-00-$uuid.jsonl") }
    private val meta = """{"type":"session_meta","payload":{"id":"$uuid","cwd":"/sample","timestamp":"2025-02-03T00:00:00Z","source":"vscode","parent_thread_id":null}}"""
    private val prompt = """{"timestamp":"2025-02-03T00:00:01Z","type":"event_msg","payload":{"type":"user_message","message":"Запрос"}}"""

    private fun append(row: String) {
        Files.writeString(file, row + "\n", APPEND)
    }

    private fun event(second: Int, type: String, extra: String = ""): LiveState {
        val timestamp = Instant.parse("2025-02-03T00:00:00Z").plusSeconds(second.toLong())
        append("""{"timestamp":"$timestamp","type":"event_msg","payload":{"type":"$type"$extra}}""")
        index.scan(home)
        return index.states().getValue(id)
    }

    @Test
    fun incrementalReadWithBrokenAndPartialRows() {
        val answer = """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"AgentMessage","content":[{"type":"Text","text":"Ответ"}]}}}"""
        Files.writeString(file, "$meta\n$prompt\n{broken}\n" + answer.dropLast(4))
        val first = index.scan(home).single()
        assertEquals(id, first.id)
        assertEquals(file, first.file)
        assertEquals("Запрос", first.title)
        assertEquals(0, first.assistantMessages)
        assertEquals(listOf(first), index.scan(home))

        append(answer.takeLast(4))
        assertEquals(1, index.scan(home).single().assistantMessages)
        append("""{"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Ответ"}]}}""")
        append("""{"type":"turn_context","payload":{"cwd":"/second","model":"test-model"}}""")
        val s = index.scan(home).single()
        assertEquals(1, s.assistantMessages)
        assertEquals(1, s.prompts)
        assertEquals("test-model", s.model)
        assertEquals("/second", s.cwd)
        assertEquals(Files.size(file), s.sizeBytes)
        assertEquals(s.cwd, index.states().getValue(id).cwd)
        assertEquals(s, Files.newBufferedReader(file).useLines { CodexParser.parse(id, it) }.summary.copy(file = file, sizeBytes = s.sizeBytes))

        Files.writeString(file, "$meta\n$prompt\n")
        assertEquals(first.copy(sizeBytes = Files.size(file)), index.scan(home).single())
        Files.delete(file)
        assertTrue(index.scan(home).isEmpty())
        assertTrue(index.states().isEmpty())
    }

    @Test
    fun renameDoesNotNeedANewRolloutEvent() {
        Files.writeString(file, "$meta\n$prompt\n")
        val names = home.resolve("session_index.jsonl")
        Files.writeString(names, """{"id":"$uuid","thread_name":"Начало","updated_at":"2025-02-03T00:00:02Z"}""" + "\n")
        assertEquals("Начало", index.scan(home).single().title)
        val state = index.states()
        Files.writeString(names, """{"id":"$uuid","thread_name":"Новое имя","updated_at":"2025-02-03T00:00:03Z"}""" + "\n{bad}\n", APPEND)
        val s = index.scan(home).single()
        assertEquals("Новое имя", s.title)
        assertEquals(Instant.parse("2025-02-03T00:00:03Z"), s.updatedAt)
        assertEquals(state, index.states())
        assertEquals("$meta\n$prompt\n", Files.readString(file))
        Files.delete(names)
        assertEquals("Запрос", index.scan(home).single().title)
    }

    @Test
    fun liveStatesAndInterruptions() {
        Files.writeString(file, "$meta\n")
        val started = event(1, "task_started")
        assertEquals(id, started.sessionId)
        assertEquals(file.toString(), started.transcriptPath)
        assertEquals("/sample", started.cwd)
        assertEquals(LiveStatus.WORKING, started.status)
        assertFalse(started.turnEnded)
        append("""{"timestamp":"2025-02-03T00:00:02Z","type":"response_item","payload":{"type":"function_call","name":"read","call_id":"f","arguments":"{}"}}""")
        index.scan(home)
        val tool = index.states().getValue(id)
        assertEquals(LiveStatus.TOOL, tool.status)
        assertEquals("read", tool.tool)
        assertEquals(LiveStatus.WAITING_PERMISSION, event(3, "exec_approval_request").status)
        append("""{"timestamp":"2025-02-03T00:00:04Z","type":"response_item","payload":{"type":"function_call_output","call_id":"f","output":"ok"}}""")
        index.scan(home)
        assertEquals(LiveStatus.WORKING, index.states().getValue(id).status)
        val failure = event(5, "error", ""","message":"Тестовая ошибка"""")
        assertEquals(LiveStatus.ERROR, failure.status)
        assertEquals("Тестовая ошибка", failure.error)
        assertFalse(failure.turnEnded)
        assertNull(event(6, "task_started").error)
        val aborted = event(7, "turn_aborted")
        assertEquals(LiveStatus.IDLE, aborted.status)
        assertFalse(aborted.turnEnded)
        assertNull(aborted.tool)
    }

    @Test
    fun parallelToolsDoNotCancelAnotherPermissionRequest() {
        Files.writeString(file, "$meta\n$prompt\n")
        append("""{"type":"response_item","payload":{"type":"function_call","name":"read","call_id":"a"}}""")
        append("""{"type":"response_item","payload":{"type":"custom_tool_call","name":"edit","call_id":"b"}}""")
        val waiting = event(2, "exec_approval_request", ""","call_id":"a"""")
        assertEquals(LiveStatus.WAITING_PERMISSION, waiting.status)
        assertEquals("read", waiting.tool)
        append("""{"type":"response_item","payload":{"type":"custom_tool_call_output","call_id":"b","output":"ok"}}""")
        assertEquals(2, index.scan(home).single().toolCalls)
        assertEquals(waiting, index.states().getValue(id))
        assertEquals(waiting, event(3, "exec_command_end", ""","call_id":"b""""))
        assertEquals(waiting, event(4, "item_completed", ""","item":{"type":"CommandExecution","id":"c"}"""))
        append("""{"type":"response_item","payload":{"type":"function_call","name":"third","call_id":"c"}}""")
        assertEquals(3, index.scan(home).single().toolCalls)
        assertEquals(waiting, index.states().getValue(id))

        val second = event(5, "apply_patch_approval_request", ""","call_id":"d","tool_name":"patch"""")
        assertEquals("patch", second.tool)
        val stillWaiting = event(6, "patch_apply_end", ""","call_id":"d"""")
        assertEquals(LiveStatus.WAITING_PERMISSION, stillWaiting.status)
        assertEquals("read", stillWaiting.tool)
        assertEquals(LiveStatus.WORKING, event(7, "item_completed", ""","item":{"type":"CommandExecution","id":"a"}""").status)
        assertEquals(3, index.scan(home).single().toolCalls)
    }

    @Test
    fun permissionWaitsEndWithTheTurn() {
        Files.writeString(file, "$meta\n$prompt\n")
        event(2, "permission_request", ""","call_id":"old"""")
        assertTrue(event(3, "task_complete").turnEnded)
        assertEquals(LiveStatus.WORKING, event(4, "task_started").status)
        event(5, "permission_request", ""","call_id":"new"""")
        assertEquals(LiveStatus.WAITING_PERMISSION, event(6, "exec_command_end", ""","call_id":"old"""").status)
        assertEquals(LiveStatus.WAITING_PERMISSION, event(7, "exec_command_end").status)
        assertEquals(LiveStatus.IDLE, event(8, "turn_aborted").status)
    }

    @Test
    fun conflictingMetadataExcludesSessionAndLiveState() {
        val noId = """{"type":"session_meta","payload":{"cwd":"/sample"}}"""
        Files.writeString(file, "$noId\n$prompt\n")
        assertEquals(id, index.scan(home).single().id)
        val mismatch = meta.replace(uuid, "22222222-1234-4321-8000-222222222222")
        append(mismatch)
        assertTrue(index.scan(home).isEmpty())
        assertTrue(index.states().isEmpty())
        assertTrue(CodexIndex().scan(home).isEmpty())
        assertTrue(CodexParser.parse(id, sequenceOf(mismatch, prompt)).items.isEmpty())
    }

    @Test
    fun completionKeepsItsOwnTimeBetweenPolls() {
        Files.writeString(file, "$meta\n$prompt\n")
        val done = event(2, "task_complete")
        assertTrue(done.turnEnded)
        assertEquals(LiveStatus.IDLE, done.status)
        assertEquals(Instant.parse("2025-02-03T00:00:02Z").toEpochMilli(), done.updatedAt)
        assertEquals(done, event(3, "token_count", ""","info":{"total_token_usage":{"input_tokens":10}}"""))
        append("""{"timestamp":"2025-02-03T00:00:04Z","type":"token_usage_record","payload":{"model":"demo","usage":{"input_tokens":10}}}""")
        assertEquals(done, event(5, "thread_settings_applied"))

        // Весь следующий ход между двумя опросами. Оба снимка IDLE, время завершения другое.
        append("""{"timestamp":"2025-02-03T00:00:06Z","type":"event_msg","payload":{"type":"turn_started"}}""")
        val next = event(7, "turn_complete")
        assertTrue(next.turnEnded)
        assertEquals(Instant.parse("2025-02-03T00:00:07Z").toEpochMilli(), next.updatedAt)
        assertEquals(next, event(8, "token_count"))
        assertFalse(event(9, "task_started").turnEnded)
        assertFalse(event(10, "turn_aborted").turnEnded)
    }

    @Test
    fun excludesChildSessionsAndInvalidNames() {
        val child = meta.replace("\"vscode\"", """{"subagent":{"thread_spawn":{}}}""")
        Files.writeString(file, "$child\n$prompt\n")
        Files.writeString(day.resolve("rollout-sample-invalid.jsonl"), "$meta\n$prompt\n")
        Files.writeString(day.resolve("other-$uuid.jsonl"), "$meta\n$prompt\n")
        Files.writeString(home.resolve("sessions").resolve(file.fileName), "$meta\n$prompt\n")
        assertTrue(index.scan(home).isEmpty())
        assertTrue(index.states().isEmpty())
        assertTrue(CodexParser.parse(id, sequenceOf(child, prompt)).items.isEmpty())
        val parent = meta.replace("null", "\"22222222-1234-4321-8000-222222222222\"")
        Files.writeString(file, "$parent\n$prompt\n")
        assertTrue(CodexIndex().scan(home).isEmpty())
    }

    @Test
    fun skipsSymlinkedFilesDirectoriesAndTitles() {
        val outside = folder.newFolder("outside").toPath()
        val target = Files.writeString(outside.resolve(file.fileName), "$meta\n$prompt\n")
        val names = Files.writeString(outside.resolve("names"), """{"id":"$uuid","thread_name":"Другое"}""")
        val linkedDay = day.resolveSibling("04")
        try {
            Files.createSymbolicLink(file, target)
            Files.createSymbolicLink(linkedDay, outside)
            Files.createSymbolicLink(home.resolve("session_index.jsonl"), names)
        } catch (e: IOException) {
            assumeNoException(e)
        } catch (e: UnsupportedOperationException) {
            assumeNoException(e)
        }
        assertTrue(index.scan(home).isEmpty())
        assertTrue(index.states().isEmpty())
        Files.delete(file)
        Files.writeString(file, "$meta\n$prompt\n")
        assertEquals("Запрос", index.scan(home).single().title)
    }
}
