package com.pi.app.data.model

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * pi-web 0.25.0 条目侧：`GET /api/sessions/{id}` 根级 `labels` 的解析与归属。
 */
class EntryLabelsTest {

    private fun item(
        entryId: String?,
        role: MessageRole,
        toolCallId: String? = null
    ): ChatItem = ChatItem(
        entryId = entryId,
        role = role,
        content = if (role == MessageRole.TOOL) "" else "x",
        toolCall = if (toolCallId == null) null else ToolCallInfo(
            toolCallId = toolCallId,
            toolName = "bash"
        )
    )

    @Test
    fun `parse reads string labels and skips blanks and non strings`() {
        val json = JsonParser.parseString(
            """{"e1":"重点","e2":"","e3":null,"e4":{"nested":1},"":"空白 id","e5":"  带空格  "}"""
        ).asJsonObject
        val labels = EntryLabels.parse(json)
        assertEquals(mapOf("e1" to "重点", "e5" to "带空格"), labels)
        assertTrue(EntryLabels.parse(null).isEmpty())
        assertTrue(EntryLabels.parse(JsonParser.parseString("{}").asJsonObject).isEmpty())
    }

    @Test
    fun `label attaches to its own message`() {
        val items = listOf(
            item("u1", MessageRole.USER),
            item("a1", MessageRole.AGENT)
        )
        val byMessage = EntryLabels.byMessage(items, mapOf("a1" to "重点"))
        assertEquals(mapOf(1 to listOf("重点")), byMessage)
    }

    @Test
    fun `assistant entry split into text and tool cards gets the label once on the text bubble`() {
        val items = listOf(
            item("u1", MessageRole.USER),
            item("a1", MessageRole.AGENT),
            item("a1", MessageRole.TOOL, toolCallId = "tc1"),
            item("a1", MessageRole.TOOL, toolCallId = "tc2")
        )
        val byMessage = EntryLabels.byMessage(items, mapOf("a1" to "重点"))
        assertEquals(mapOf(1 to listOf("重点")), byMessage)
    }

    @Test
    fun `tool result label goes to the card that made the call`() {
        val items = listOf(
            item("u1", MessageRole.USER),
            item("a1", MessageRole.AGENT),
            item("a1", MessageRole.TOOL, toolCallId = "tc1"),
            item("tr1", MessageRole.TOOL, toolCallId = "tc1")
        )
        val byMessage = EntryLabels.byMessage(items, mapOf("tr1" to "关键结果"))
        assertEquals(mapOf(1 to listOf("关键结果")), byMessage)
    }

    @Test
    fun `multiple labels on one message keep order and unknown ids are ignored`() {
        val items = listOf(
            item("a1", MessageRole.AGENT),
            item("a1", MessageRole.TOOL, toolCallId = "tc1")
        )
        val byMessage = EntryLabels.byMessage(items, mapOf("a1" to "甲", "ghost" to "无主"))
        assertEquals(mapOf(0 to listOf("甲")), byMessage)
        assertTrue(EntryLabels.byMessage(items, emptyMap()).isEmpty())
    }

    @Test
    fun `item without entry id is never labeled`() {
        val items = listOf(item(null, MessageRole.USER), item("", MessageRole.AGENT))
        assertTrue(EntryLabels.byMessage(items, mapOf("" to "x")).isEmpty())
    }
}
