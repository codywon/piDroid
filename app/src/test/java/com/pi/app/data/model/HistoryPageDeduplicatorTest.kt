package com.pi.app.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryPageDeduplicatorTest {

    @Test
    fun `mergeOlderPage preserves parallel tool calls sharing same timestamp and empty content`() {
        val t1 = ToolCallInfo(toolCallId = "tc-1", toolName = "read", preview = "a.kt")
        val t2 = ToolCallInfo(toolCallId = "tc-2", toolName = "read", preview = "b.kt")
        val page = listOf(
            ChatItem(id = "p1", role = MessageRole.TOOL, content = "", timestamp = 1000L, toolCall = t1),
            ChatItem(id = "p2", role = MessageRole.TOOL, content = "", timestamp = 1000L, toolCall = t2)
        )

        val merged = HistoryPageDeduplicator.mergeOlderPage(
            pageMessages = page,
            existingOlder = emptyList(),
            existingCurrent = emptyList()
        )
        assertEquals(2, merged.size)
        assertEquals("tc-1", merged[0].toolCall?.toolCallId)
        assertEquals("tc-2", merged[1].toolCall?.toolCallId)
    }

    @Test
    fun `mergeOlderPage disambiguates ids colliding with current messages`() {
        val current = listOf(
            ChatItem(id = "shared-id", entryId = "e2", role = MessageRole.AGENT, content = "newer", timestamp = 2000L)
        )
        val page = listOf(
            ChatItem(id = "shared-id", entryId = "e1", role = MessageRole.AGENT, content = "older", timestamp = 1000L)
        )

        val merged = HistoryPageDeduplicator.mergeOlderPage(page, emptyList(), current)
        assertEquals(1, merged.size)
        assertEquals("older", merged[0].content)
        val allIds = (merged + current).map { it.id }
        assertEquals(allIds.size, allIds.toSet().size)
    }
}
