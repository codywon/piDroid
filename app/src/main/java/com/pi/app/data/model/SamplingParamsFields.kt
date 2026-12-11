package com.pi.app.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * models.json 里的 `samplingParams` / `samplingParamsByThinkingLevel`（pi-web 0.22.0）。
 *
 * 它们是「合并进每次请求 body 的字段」，例如 `{"temperature":0.2,"top_p":0.9}`；
 * 按思考档位的那份是 `{"low":{...},"high":{...}}`，覆盖在通用那份之上。
 *
 * pi 的 schema 要求两者都是**对象**：不是对象时 pi 会整份 models.json 读不出来
 * （上游 `lib/model-sampling-params.ts` 因此把非法输入当成拒绝保存的理由，而不是静默丢弃）。
 * 手机端同样处理：输入框里放的是 JSON 文本，保存前必须能解析成对象，否则拦住并说明原因。
 *
 * 只在 `openai-completions` / `openai-responses` / `azure-openai-responses` 上生效，
 * 但**不因此隐藏或拒绝输入**：provider 的 `api` 可能来自内置默认，界面看不出来。
 */
object SamplingParamsFields {

    const val KEY = "samplingParams"
    const val BY_LEVEL_KEY = "samplingParamsByThinkingLevel"

    /** 把 models.json 里的值变成编辑框里的文本：未设置 → 空；对象 → 缩进 JSON；字符串 → 原样。 */
    fun format(value: com.google.gson.JsonElement?): String = when {
        value == null || value.isJsonNull -> ""
        value.isJsonPrimitive && value.asJsonPrimitive.isString -> value.asString
        value.isJsonObject || value.isJsonArray -> pretty(value)
        else -> ""
    }

    private fun pretty(value: com.google.gson.JsonElement): String =
        runCatching { com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(value) }.getOrDefault("")

    /**
     * 校验一个编辑框的文本：空 = 未设置（合法）；能解析成 JSON 对象 = 合法；
     * 其它（不是 JSON / 是数组 / 是标量）都不合法，返回给用户看的原因。
     */
    fun validate(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val element = runCatching { JsonParser.parseString(trimmed) }.getOrNull()
            ?: return "不是合法的 JSON"
        return if (element.isJsonObject) null else "必须是一个 JSON 对象"
    }

    /** 把编辑框文本写进模型对象：空则删键，对象则写入；非法文本**不写**（由 validate 先拦）。 */
    fun apply(target: JsonObject, key: String, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            target.remove(key)
            return
        }
        val element = runCatching { JsonParser.parseString(trimmed) }.getOrNull()
        if (element != null && element.isJsonObject) target.add(key, element)
    }

    /** 两个编辑框一起校验：返回第一条错误（含字段名），都合法时返回 null。 */
    fun validateAll(samplingParams: String, byLevel: String): String? {
        validate(samplingParams)?.let { return "$KEY：$it" }
        validate(byLevel)?.let { return "$BY_LEVEL_KEY：$it" }
        return null
    }
}
