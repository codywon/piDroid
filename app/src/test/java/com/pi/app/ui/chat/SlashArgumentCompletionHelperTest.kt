package com.pi.app.ui.chat

import com.pi.app.data.model.SlashCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlashArgumentCompletionHelperTest {

    @Test
    fun `detectTarget recognizes command name and argument prefix after first space`() {
        val emptyPrefix = SlashArgumentCompletionHelper.detectTarget("/deploy ")
        assertNotNull(emptyPrefix)
        assertEquals("deploy", emptyPrefix!!.commandName)
        assertEquals("", emptyPrefix.prefix)
        assertEquals(8, emptyPrefix.start)
        assertEquals(8, emptyPrefix.end)

        val withPrefix = SlashArgumentCompletionHelper.detectTarget("/deploy staging --dry")
        assertNotNull(withPrefix)
        assertEquals("deploy", withPrefix!!.commandName)
        assertEquals("staging --dry", withPrefix.prefix)
        assertEquals(8, withPrefix.start)
        assertEquals(21, withPrefix.end)

        val leadingSpaces = SlashArgumentCompletionHelper.detectTarget("  /env pro")
        assertNotNull(leadingSpaces)
        assertEquals("env", leadingSpaces!!.commandName)
        assertEquals("pro", leadingSpaces.prefix)
        assertEquals(7, leadingSpaces.start)
        assertEquals(10, leadingSpaces.end)
    }

    @Test
    fun `detectTarget ignores non-slash, bare command without space, empty name, and multiline text`() {
        assertNull(SlashArgumentCompletionHelper.detectTarget("hello /deploy "))
        assertNull(SlashArgumentCompletionHelper.detectTarget("/deploy"))
        assertNull(SlashArgumentCompletionHelper.detectTarget("/ "))
        assertNull(SlashArgumentCompletionHelper.detectTarget("/deploy \nsecond line"))
    }

    @Test
    fun `isExtensionCommand matches only extension source commands`() {
        val commands = listOf(
            SlashCommand(name = "compact", source = "builtin"),
            SlashCommand(name = "review", source = "prompt"),
            SlashCommand(name = "deploy", source = "extension"),
            SlashCommand(name = "docs", source = "skill")
        )
        assertTrue(SlashArgumentCompletionHelper.isExtensionCommand("deploy", commands))
        assertFalse(SlashArgumentCompletionHelper.isExtensionCommand("compact", commands))
        assertFalse(SlashArgumentCompletionHelper.isExtensionCommand("review", commands))
        assertFalse(SlashArgumentCompletionHelper.isExtensionCommand("docs", commands))
        assertFalse(SlashArgumentCompletionHelper.isExtensionCommand("unknown", commands))
    }

    @Test
    fun `applyCompletion replaces only argument range and preserves trailing text`() {
        val text = "/deploy st --verbose"
        val target = SlashArgumentCompletionHelper.detectTarget(text, caret = 10)!!
        val (nextText, nextCaret) = SlashArgumentCompletionHelper.applyCompletion(text, target, "staging")

        assertEquals("/deploy staging --verbose", nextText)
        assertEquals(15, nextCaret)
    }
}
