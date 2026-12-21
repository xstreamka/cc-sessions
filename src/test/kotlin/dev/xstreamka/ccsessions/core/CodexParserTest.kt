package dev.xstreamka.ccsessions.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class CodexParserTest {
    private val id = CodexIds.key("11111111-1234-4321-8000-111111111111")

    private fun parse(vararg rows: String) = CodexParser.parse(id, rows.asSequence())

    @Test
    fun desktopMessagesInBothOrdersAndHiddenContext() {
        val t = parse(
            """{"type":"session_meta","payload":{"id":"${CodexIds.native(id)}","source":"vscode","timestamp":"2025-01-02T03:04:00Z","cwd":"/sample","base_instructions":"hidden"}}""",
            """{"type":"event_msg","payload":{"type":"task_started"}}""",
            """{"type":"response_item","payload":{"type":"message","role":"developer","content":[{"type":"input_text","text":"hidden"}]}}""",
            """{"type":"response_item","payload":{"type":"message","role":"system","content":"hidden"}}""",
            """{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"# AGENTS.md instructions for /sample\n<INSTRUCTIONS>hidden</INSTRUCTIONS>"},{"type":"input_text","text":"<environment_context>hidden</environment_context>"}]}}""",
            """{"type":"turn_context","payload":{"model":"demo","cwd":"/sample/app"}}""",
            """{"timestamp":"2025-01-02T03:04:01Z","type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"<environment_context>hidden</environment_context>"},{"type":"input_text","text":"Проверка"}]}}""",
            """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"UserMessage","content":[{"type":"text","text":"Проверка"}]}}}""",
            """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"Reasoning","summary_text":"hidden"}}}""",
            """{"type":"response_item","payload":{"type":"reasoning","summary":[{"text":"hidden"}]}}""",
            """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"AgentMessage","content":[{"type":"Text","text":"Готово"}]}}}""",
            """{"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Готово"}]}}""",
            """{"timestamp":"2025-01-02T03:04:05Z","type":"event_msg","payload":{"type":"task_complete","last_agent_message":"Готово"}}""",
        )
        assertEquals(2, t.items.size)
        assertEquals(TItem.UserPrompt(Instant.parse("2025-01-02T03:04:01Z"), "Проверка"), t.items.first())
        assertEquals("Готово", (t.items.last() as TItem.AssistantText).text)
        assertFalse(t.toString().contains("hidden"))
        with(t.summary) {
            assertEquals(this@CodexParserTest.id, id)
            assertEquals("/sample/app", cwd)
            assertEquals("demo", model)
            assertEquals("Проверка", title)
            assertEquals(1, prompts)
            assertEquals(1, assistantMessages)
            assertEquals(Instant.parse("2025-01-02T03:04:00Z"), createdAt)
            assertEquals(Instant.parse("2025-01-02T03:04:05Z"), updatedAt)
        }
    }

    @Test
    fun standaloneCompletedItemsAndRepeatedPrompts() {
        val rows = listOf("UserMessage" to "AgentMessage", "userMessage" to "agentMessage", "user_message" to "agent_message")
            .flatMap { (user, agent) ->
                listOf(
                    """{"type":"event_msg","payload":{"type":"task_started"}}""",
                    """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"$user","content":[{"type":"text","text":"Ещё"}]}}}""",
                    """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"$agent","content":[{"type":"Text","text":"Да"}]}}}""",
                    """{"type":"event_msg","payload":{"type":"task_complete"}}""",
                )
            }
        val t = CodexParser.parse(id, rows.asSequence())
        assertEquals(List(3) { "Ещё" }, t.items.filterIsInstance<TItem.UserPrompt>().map { it.text })
        assertEquals(List(3) { "Да" }, t.items.filterIsInstance<TItem.AssistantText>().map { it.text })
        assertEquals(3, t.summary.prompts)
        assertEquals(3, t.summary.assistantMessages)
    }

    @Test
    fun legacyAndMixedRowsIgnoreBrokenRecords() {
        val t = parse(
            "not JSON", "[]", """{"type":"event_msg","payload":false}""",
            """{"type":"event_msg","payload":{"type":"user_message","message":"Первый"}}""",
            """{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"Первый"}]}}""",
            """{"type":"event_msg","payload":{"type":"agent_reasoning","text":"hidden"}}""",
            """{"type":"event_msg","payload":{"type":"agent_message","message":"Раз"}}""",
            """{"type":"response_item","payload":{"type":"agent_message","text":"Раз"}}""",
            """{"type":"event_msg","payload":{"type":"user_message","message":"Второй","images":["data:image/png;base64,AA=="]}}""",
            """{"type":"response_item","payload":{"type":"agent_message","message":"Два"}}""",
            """{"type":"event_msg","payload":{"type":"user_message","message":"partial""",
        )
        assertEquals(4, t.items.size)
        assertEquals(1, (t.items[2] as TItem.UserPrompt).images)
        assertEquals("Первый", t.summary.firstPrompt)
        assertEquals("Второй", t.summary.lastPrompt)
        assertEquals(listOf("Раз", "Два"), t.items.filterIsInstance<TItem.AssistantText>().map { it.text })
    }

    @Test
    fun toolsKeepArgumentsAndMatchResultsByCallId() {
        val t = parse(
            """{"type":"response_item","payload":{"type":"function_call","call_id":"f","name":"read","arguments":"{\"path\":\"sample\"}"}}""",
            """{"type":"response_item","payload":{"type":"custom_tool_call","call_id":"c","name":"edit","input":"patch"}}""",
            """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"CommandExecution","id":"f"}}}""",
            """{"type":"response_item","payload":{"type":"custom_tool_call_output","call_id":"c","output":"failed","is_error":true}}""",
            """{"type":"response_item","payload":{"type":"function_call_output","call_id":"f","output":[{"type":"output_text","text":"ok"}]}}""",
        )
        assertEquals(2, t.summary.toolCalls)
        assertEquals(2, t.items.size)
        val (read, edit) = t.items.filterIsInstance<TItem.ToolCall>()
        assertEquals("sample", read.input.str("path"))
        assertEquals("ok", read.result?.text)
        assertEquals("patch", edit.input.str("input"))
        assertTrue(edit.result!!.isError)
        assertEquals("failed", edit.result?.text)
    }

    @Test
    fun standaloneToolsAndRepeatedIdsInBothOrders() {
        val t = parse(
            """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"CommandExecution","id":"cmd","command":"echo demo","aggregated_output":"demo","exit_code":1}}}""",
            """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"command_execution","id":"cmd"}}}""",
            """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"fileChange","id":"edit","changes":[{"path":"sample.txt"}]}}}""",
            """{"type":"response_item","payload":{"type":"custom_tool_call","call_id":"edit","name":"edit","input":"patch"}}""",
            """{"type":"response_item","payload":{"type":"function_call","call_id":"mcp","name":"lookup","arguments":"{}"}}""",
            """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"McpToolCall","id":"mcp","tool":"lookup","result":{"content":[{"type":"text","text":"found"}]}}}}""",
            """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"DynamicToolCall","id":"dynamic","tool":"read"}}}""",
            """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"WebSearch","id":"search","query":"demo"}}}""",
        )
        val tools = t.items.filterIsInstance<TItem.ToolCall>()
        assertEquals(5, t.summary.toolCalls)
        assertEquals(listOf("cmd", "edit", "mcp", "dynamic", "search"), tools.map { it.id })
        assertEquals("echo demo", tools[0].input.str("command"))
        assertEquals("demo", tools[0].result?.text)
        assertTrue(tools[0].result!!.isError)
        assertEquals("found", tools[2].result?.text)
        assertEquals("read", tools[3].name)
        assertEquals("demo", tools[4].input.str("query"))
    }

    @Test
    fun cumulativeUsageIsNotAddedTwice() {
        val t = parse(
            """{"type":"token_usage_record","payload":{"model":"demo","thread_token_usage":{"input_tokens":100,"cached_input_tokens":30,"output_tokens":20},"usage":{"input_tokens":50}}}""",
            """{"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"input_tokens":120,"cached_input_tokens":30,"output_tokens":25},"last_token_usage":{"input_tokens":20,"cached_input_tokens":10}}}}""",
            """{"type":"event_msg","payload":{"type":"token_count","info":null}}""",
        )
        assertEquals(Usage(input = 90, output = 25, cacheRead = 30), t.summary.usage)
        assertEquals(20L, t.summary.lastContext)
        assertEquals("demo", t.summary.model)
    }
}
