package com.pi.app.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * pi 1.11.0 / pi-web 0.25.0 的引用文本：`@` 不再留在正文里，空白与命令前缀加引号。
 */
class MentionTextTest {

    @Test
    fun `plain path keeps no at sign and gets a trailing space`() {
        assertEquals("src/app.ts ", MentionText.mention("src/app.ts"))
        assertEquals("src/ ", MentionText.mention("src", isDir = true))
        assertEquals("src/ ", MentionText.mention("src/", isDir = true))
    }

    @Test
    fun `path with whitespace is quoted whole`() {
        assertEquals("\"my dir/a b.md\" ", MentionText.mention("my dir/a b.md"))
        assertEquals("\"my dir/\" ", MentionText.mention("my dir", isDir = true))
    }

    @Test
    fun `leading bang is prefixed with dot slash so it is not sent as a command`() {
        assertEquals("./!date ", MentionText.mention("!date"))
        assertEquals("\"./!a b\" ", MentionText.mention("!a b"))
    }

    @Test
    fun `single root segment absolute path is quoted`() {
        assertEquals("\"/export\" ", MentionText.mention("/export"))
        assertEquals("/home/me/a.txt ", MentionText.mention("/home/me/a.txt"))
        assertEquals("C:/repo/a.txt ", MentionText.mention("C:/repo/a.txt"))
    }

    @Test
    fun `force quotes wins`() {
        assertEquals("\"src/app.ts\"", MentionText.pathText("src/app.ts", forceQuotes = true))
    }
}
