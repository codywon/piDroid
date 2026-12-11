package com.pi.app.network

import com.google.gson.JsonObject
import com.pi.app.data.model.ExtensionUiDialog

/**
 * `extension_ui_request` 的字段解析（纯 JVM，可单测）。
 *
 * 为什么单独抽出来：PiSseClient 对**不认识**的类型有一层兼容 fallback，会把载荷里的
 * `text` / `content` 当正文增量。`extension_ui_request` 里恰好有 `set_editor_text`（带 `text`）、
 * `custom`（带 `lines`）这类方法，落在 fallback 上就会把扩展的文本印成模型输出。
 * 所以这个类型必须被显式认出来，解析结果也只从这条路径产生。
 *
 * 权威依据：pi-web `lib/types.ts` 的 `ExtensionUiRequest`、`lib/extension-ui-queue.ts`
 * 的 `isBlockingExtensionUiRequest()`。
 */
object ExtensionUiParsing {

    /** 解析一条 `extension_ui_request`；`id` 或 `method` 缺失时返回 null（无法回答的请求不算对话框）。 */
    fun of(obj: JsonObject): ExtensionUiDialog? {
        val id = obj.stringOrNull("id") ?: return null
        val method = obj.stringOrNull("method") ?: return null
        // pi-web 0.21.0（ADR 0008）：`custom` 可能由扩展注册的 web card 承接，`lines` 只是兜底。
        val webCard = obj.get("webCard")?.takeIf { it.isJsonObject }?.asJsonObject
        return ExtensionUiDialog(
            id = id,
            method = method,
            title = obj.stringOrNull("title") ?: "",
            message = obj.stringOrNull("message") ?: "",
            options = obj.stringList("options"),
            placeholder = obj.stringOrNull("placeholder") ?: "",
            prefill = obj.stringOrNull("prefill") ?: "",
            lines = obj.stringList("lines"),
            notifyType = obj.stringOrNull("notifyType") ?: "",
            // 只有带截止时间的请求才给：pi-web 只在 `timeout` 为正且有限时下发 expiresAt。
            expiresAt = obj.longOrNull("expiresAt"),
            // 只有显式 true 才算已关闭：缺字段（旧版本、或非 custom）一律当未关闭处理。
            closed = obj.get("closed")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true,
            webCardPlacement = webCard?.stringOrNull("placement") ?: "",
            webCardToolCallId = webCard?.stringOrNull("toolCallId") ?: ""
        )
    }
}

private fun JsonObject.stringOrNull(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.takeIf { it.isNotEmpty() }

private fun JsonObject.longOrNull(key: String): Long? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong

/** 只收字符串元素：`lines` / `options` 里万一混进非字符串，跳过它而不是整条请求失败。 */
private fun JsonObject.stringList(key: String): List<String> =
    get(key)?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { el -> el.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
        ?: emptyList()
