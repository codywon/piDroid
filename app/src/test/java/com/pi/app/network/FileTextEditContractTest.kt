package com.pi.app.network

import com.google.gson.JsonParser
import org.junit.Assert
import org.junit.Test

/**
 * `type=write` 的读写两侧契约（pi-web 0.21.0 / ADR 0009）。
 *
 * 关键在 `base`：读路由给的 sha256 必须原样回传，服务端在写队列里比一次。
 * 这里守的是三件容易写错的事 —— 没有哈希的「可编辑」不可信、409 要按并发冲突说、
 * 成功回包里没哈希时要沿用旧的（否则下一次保存必然 409）。
 */
class FileTextEditContractTest {

    @Test
    fun `payload carries the text and its base hash`() {
        val payload = FileTextEditContract.payload("hello\n", "a".repeat(64))

        Assert.assertEquals("hello\n", payload.get("text").asString)
        Assert.assertEquals("a".repeat(64), payload.get("base").asString)
    }

    @Test
    fun `editable chunk with a hash is accepted`() {
        val root = JsonParser.parseString(
            """{"content":"x","edit":{"editable":true,"sha256":"${"b".repeat(64)}"}}"""
        ).asJsonObject

        val edit = FileTextEditContract.editOf(root)!!

        Assert.assertTrue(edit.editable)
        Assert.assertEquals("b".repeat(64), edit.sha256)
        Assert.assertNull(FileTextEditContract.blockedMessage(edit))
    }

    @Test
    fun `editable without a hash is treated as not editable`() {
        val root = JsonParser.parseString("""{"edit":{"editable":true}}""").asJsonObject

        val edit = FileTextEditContract.editOf(root)!!

        Assert.assertFalse("没有哈希就无法防覆盖，不能放行", edit.editable)
        Assert.assertEquals("unknown", edit.reason)
    }

    @Test
    fun `chunk without edit field means an older server`() {
        Assert.assertNull(FileTextEditContract.editOf(JsonParser.parseString("""{"content":"x"}""").asJsonObject))
        Assert.assertEquals(
            "当前服务端不支持就地编辑（pi-web < 0.21.0）",
            FileTextEditContract.blockedMessage(null)
        )
    }

    @Test
    fun `blocked reasons are explained per上游语义`() {
        fun message(reason: String) = FileTextEditContract.blockedMessage(
            com.pi.app.data.model.FileTextEdit(editable = false, reason = reason)
        )

        Assert.assertEquals("文件较大，手机端不支持就地编辑", message("size"))
        Assert.assertEquals("文件不是 UTF-8 文本，无法就地编辑", message("encoding"))
        Assert.assertEquals("文件里换行符混用（LF / CRLF），无法就地编辑", message("lineEndings"))
        Assert.assertEquals("该文件允许查看但不允许修改（引用来源或链接）", message("access"))
    }

    @Test
    fun `a conflict is reported as a conflict rather than a generic failure`() {
        Assert.assertEquals(
            "文件已在磁盘上被改动，请重新加载后再编辑",
            FileTextEditContract.errorMessage("""{"error":"The file changed on disk"}""", 409)
        )
        Assert.assertEquals(
            "内容太大，服务端拒绝保存（上限 4 MB）",
            FileTextEditContract.errorMessage(null, 413)
        )
        Assert.assertEquals(
            "保存请求的内容类型不被接受",
            FileTextEditContract.errorMessage(null, 415)
        )
        Assert.assertEquals(
            "Not a file",
            FileTextEditContract.errorMessage("""{"error":"Not a file"}""", 400)
        )
    }

    @Test
    fun `saved hash is read from the answer and falls back when absent`() {
        Assert.assertEquals(
            "c".repeat(64),
            FileTextEditContract.savedSha("""{"sha256":"${"c".repeat(64)}"}""")
        )
        Assert.assertNull(FileTextEditContract.savedSha("""{"success":true}"""))
        Assert.assertNull(FileTextEditContract.savedSha("<html>ok</html>"))
    }
}
