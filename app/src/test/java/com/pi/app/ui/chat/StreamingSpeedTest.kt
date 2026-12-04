package com.pi.app.ui.chat

import com.pi.app.data.model.ChatItem
import com.pi.app.data.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingSpeedTest {

    @Test
    fun `streamingMetricText puts thinking before content so IncrementalTokenCounter stays prefixed`() {
        val thinking = "Let me inspect the repository carefully. "
        val item1 = ChatItem(
            id = "a1",
            role = MessageRole.AGENT,
            content = "Hello",
            thinking = thinking,
            isStreaming = true
        )
        val item2 = item1.copy(content = "Hello world!")

        val metric1 = item1.streamingMetricText()
        val metric2 = item2.streamingMetricText()
        assertTrue(metric2.startsWith(metric1))

        val counter = IncrementalTokenCounter()
        val t1 = counter.update(metric1)
        val t2 = counter.update(metric2)
        assertEquals(TokenEstimate.of(metric2), t2, 0.001)
        assertTrue(t2 > t1)
    }
}
