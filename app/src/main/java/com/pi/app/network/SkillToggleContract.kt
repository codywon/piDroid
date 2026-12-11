package com.pi.app.network

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * `PATCH /api/skills` 的请求/错误契约（纯 JVM，可单测）。
 *
 * pi-web 0.22.0 起这条路由**必须**带 `cwd`：`app/api/skills/route.ts` 先用
 * `cwdAccessRefusal(cwd)` 拒掉空 cwd（400 `cwd required`），再用
 * `loadSkillsWithInstallInfo(cwd)` 的技能列表当写白名单 —— 只有「这个 cwd 下确实被加载成技能」
 * 的文件才允许改 frontmatter。0.20.0 及更早走的是 `getSkillEditRoots()` 白名单，不需要 cwd，
 * 所以历史上这里只发了 `filePath` / `filePaths`。
 *
 * 不带 cwd 的后果是静默失败：服务端回 400，客户端旧实现只看 HTTP 层，
 * 界面已经先切了状态，下次刷新才弹回去。
 */
internal object SkillToggleContract {

    /** 单个技能：`{ cwd, filePath, disableModelInvocation }`（cwd 为空则省略，交给服务端拒绝）。 */
    fun payload(filePath: String, disableModelInvocation: Boolean, cwd: String): JsonObject =
        JsonObject().apply {
            cwd.trim().takeIf { it.isNotEmpty() }?.let { addProperty("cwd", it) }
            addProperty("filePath", filePath)
            addProperty("disableModelInvocation", disableModelInvocation)
        }

    /** 批量（面板的「全部启用 / 全部隐藏」）：`{ cwd, filePaths, disableModelInvocation }`。 */
    fun batchPayload(filePaths: List<String>, disableModelInvocation: Boolean, cwd: String): JsonObject =
        JsonObject().apply {
            cwd.trim().takeIf { it.isNotEmpty() }?.let { addProperty("cwd", it) }
            add("filePaths", com.google.gson.JsonArray().apply { filePaths.forEach { add(it) } })
            addProperty("disableModelInvocation", disableModelInvocation)
        }

    /**
     * 失败时的用户可读文案：优先服务端 `error`（如 `cwd required` / `Skill not found`），
     * 否则退回 HTTP 码。空 body / HTML 错误页都不能抛。
     */
    fun errorMessage(body: String?, httpCode: Int): String {
        val serverError = body?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
            runCatching {
                JsonParser.parseString(text).asJsonObject.get("error")
                    ?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
            }.getOrNull()
        }
        return serverError?.takeIf { it.isNotBlank() } ?: "HTTP $httpCode"
    }

    /**
     * 批量回包里 `code == "read_only"` 的条目名（0.22.0 新增：技能文件所在位置不可写）。
     * 服务端在 `results[]` 里逐条报，其余条目仍然生效，所以这批名字只用来提示。
     */
    fun readOnlyPaths(body: String?): List<String> {
        val text = body?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val array = runCatching {
            JsonParser.parseString(text).asJsonObject.get("results")?.takeIf { it.isJsonArray }?.asJsonArray
        }.getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val code = obj.get("code")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
            if (code != "read_only") return@mapNotNull null
            obj.get("filePath")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
        }
    }
}
