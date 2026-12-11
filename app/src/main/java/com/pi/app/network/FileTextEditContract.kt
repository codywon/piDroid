package com.pi.app.network

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.pi.app.data.model.FileTextEdit

/**
 * `POST /api/files/<path>?type=write` 的请求/错误契约（纯 JVM，可单测）。
 *
 * pi-web 0.21.0 起文件查看器可以就地保存一个已存在的文本文件（ADR 0009）：
 * - 读路由在首块里带 `edit: { editable: true, sha256 }` 或 `{ editable: false, reason }`；
 * - 保存时 `{ text, base }` 一起发，`base` 就是编辑器打开时那份字节的 sha256，
 *   服务端在 pi 的**逐文件写队列**里再比一次，不一致就 409 —— 所以「模型刚改过这个文件」
 *   不会被手机端悄悄覆盖掉；
 * - 服务端负责 BOM 与换行（LF / CRLF 一种），客户端只提交纯 `\n` 文本。
 *
 * 这条路只**替换**已存在的普通文件：路径不存在、是目录、是链接都会被拒（`text-edit-write.ts`）。
 */
internal object FileTextEditContract {

    /** 保存请求体：`{ text, base }`。 */
    fun payload(text: String, base: String): JsonObject = JsonObject().apply {
        addProperty("text", text)
        addProperty("base", base)
    }

    /** 解析读路由首块里的 `edit`；没有该字段（旧网关）时返回 null。 */
    fun editOf(root: JsonObject?): FileTextEdit? {
        val obj = root?.get("edit")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val editable = obj.get("editable")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
        val sha256 = obj.get("sha256")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
        val reason = obj.get("reason")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
        // 说「可编辑」却没有哈希是坏应答：当成不可编辑，别拿空哈希去撞服务端。
        if (editable && sha256.isBlank()) return FileTextEdit(editable = false, reason = "unknown")
        return FileTextEdit(editable = editable, sha256 = sha256, reason = reason)
    }

    /** 保存成功后的新哈希（用于连续编辑，不必重新拉全文）。 */
    fun savedSha(body: String?): String? {
        val obj = runCatching { JsonParser.parseString(body.orEmpty()).asJsonObject }.getOrNull() ?: return null
        return obj.get("sha256")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            ?.takeIf { it.isNotBlank() }
    }

    /** 不可编辑时给用户看的一句话；`null` = 可以编辑。 */
    fun blockedMessage(edit: FileTextEdit?): String? {
        if (edit == null) return "当前服务端不支持就地编辑（pi-web < 0.21.0）"
        if (edit.editable) return null
        return when (edit.reason) {
            "size" -> "文件较大，手机端不支持就地编辑"
            "encoding" -> "文件不是 UTF-8 文本，无法就地编辑"
            "lineEndings" -> "文件里换行符混用（LF / CRLF），无法就地编辑"
            "access" -> "该文件允许查看但不允许修改（引用来源或链接）"
            else -> "该文件无法就地编辑"
        }
    }

    /**
     * 失败文案。409 是**并发冲突**（磁盘上的文件已不是编辑器打开时那份），
     * 必须和普通失败分开说：用户唯一的出路是重新加载，而不是重试。
     */
    fun errorMessage(body: String?, httpCode: Int): String {
        val serverError = body?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
            runCatching {
                JsonParser.parseString(text).asJsonObject.get("error")
                    ?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
            }.getOrNull()
        }
        return when (httpCode) {
            409 -> "文件已在磁盘上被改动，请重新加载后再编辑"
            413 -> "内容太大，服务端拒绝保存（上限 4 MB）"
            415 -> "保存请求的内容类型不被接受"
            else -> serverError?.takeIf { it.isNotBlank() } ?: "HTTP $httpCode"
        }
    }
}
