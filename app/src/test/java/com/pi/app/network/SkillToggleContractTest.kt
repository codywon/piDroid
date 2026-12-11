package com.pi.app.network

import com.google.gson.JsonParser
import org.junit.Assert
import org.junit.Test

/**
 * `PATCH /api/skills` 的 payload 契约。
 *
 * 0.22.0 起服务端先 `cwdAccessRefusal(cwd)` 再按该 cwd 的技能列表做写白名单，
 * 不带 cwd 一律 400 `cwd required`；旧实现只发 filePath，于是开关静默失败
 * （界面已切、服务端没落盘）。这几条用例锁住 cwd 必须出现在两种 payload 里。
 */
class SkillToggleContractTest {

    @Test
    fun `single toggle carries cwd and the flag`() {
        val payload = SkillToggleContract.payload(
            filePath = "C:/skills/demo/SKILL.md",
            disableModelInvocation = true,
            cwd = "D:/myscript/pi-app"
        )

        Assert.assertEquals("D:/myscript/pi-app", payload.get("cwd").asString)
        Assert.assertEquals("C:/skills/demo/SKILL.md", payload.get("filePath").asString)
        Assert.assertTrue(payload.get("disableModelInvocation").asBoolean)
    }

    @Test
    fun `blank cwd is omitted rather than sent empty`() {
        val payload = SkillToggleContract.payload("C:/skills/demo/SKILL.md", false, "   ")

        Assert.assertFalse("空 cwd 交给服务端拒绝，别发一个空字符串冒充有效值", payload.has("cwd"))
        Assert.assertFalse(payload.get("disableModelInvocation").asBoolean)
    }

    @Test
    fun `batch toggle carries cwd and every path`() {
        val paths = listOf("C:/a/SKILL.md", "C:/b/SKILL.md")

        val payload = SkillToggleContract.batchPayload(paths, disableModelInvocation = true, cwd = "D:/repo")

        Assert.assertEquals("D:/repo", payload.get("cwd").asString)
        Assert.assertEquals(
            paths,
            payload.getAsJsonArray("filePaths").map { it.asString }
        )
        Assert.assertTrue(payload.get("disableModelInvocation").asBoolean)
    }

    @Test
    fun `server error text wins over the status code`() {
        val message = SkillToggleContract.errorMessage("""{"error":"cwd required"}""", 400)

        Assert.assertEquals("cwd required", message)
    }

    @Test
    fun `non json body falls back to the status code`() {
        Assert.assertEquals("HTTP 502", SkillToggleContract.errorMessage("<html>bad gateway</html>", 502))
        Assert.assertEquals("HTTP 500", SkillToggleContract.errorMessage(null, 500))
    }

    @Test
    fun `read only entries are reported from a batch answer`() {
        val body = """
            {"results":[
              {"filePath":"C:/a/SKILL.md"},
              {"filePath":"C:/b/SKILL.md","error":"Skill file is read-only","code":"read_only"}
            ]}
        """.trimIndent()

        val readOnly = SkillToggleContract.readOnlyPaths(body)

        Assert.assertEquals(listOf("C:/b/SKILL.md"), readOnly)
        Assert.assertTrue(SkillToggleContract.readOnlyPaths("{}").isEmpty())
        Assert.assertTrue(SkillToggleContract.readOnlyPaths(null).isEmpty())
    }

    @Test
    fun `payload round trips through json`() {
        val payload = SkillToggleContract.payload("C:/x/SKILL.md", true, "D:/repo")

        val parsed = JsonParser.parseString(payload.toString()).asJsonObject

        Assert.assertEquals("D:/repo", parsed.get("cwd").asString)
        Assert.assertEquals("C:/x/SKILL.md", parsed.get("filePath").asString)
    }
}
