package com.pi.app.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert
import org.junit.Test

/**
 * `samplingParams` / `samplingParamsByThinkingLevel`（pi-web 0.22.0）。
 *
 * pi 的 schema 要求这两个键是**对象**：写成字符串或数组会让整份 models.json 读不出来。
 * 所以这里守三件事：读的时候原样保留、写的时候只在能解析成对象时落盘、界面文本不作数前先校验。
 */
class SamplingParamsFieldsTest {

    @Test
    fun `an object is shown as pretty json`() {
        val text = SamplingParamsFields.format(
            JsonParser.parseString("""{"temperature":0.2}""")
        )

        Assert.assertTrue(text.contains("\"temperature\""))
        Assert.assertTrue("缩进过的 JSON 更好读", text.contains("\n"))
    }

    @Test
    fun `a string value is shown as it was stored`() {
        // 磁盘上存的是「没解析成功的原文」时，编辑框要原样还回去，不能悄悄抹掉
        val stored = com.google.gson.JsonPrimitive("{半截")
        Assert.assertEquals("{半截", SamplingParamsFields.format(stored))
    }

    @Test
    fun `missing value is empty text`() {
        Assert.assertEquals("", SamplingParamsFields.format(null))
        Assert.assertEquals("", SamplingParamsFields.format(com.google.gson.JsonNull.INSTANCE))
    }

    @Test
    fun `validation accepts blank and objects only`() {
        Assert.assertNull(SamplingParamsFields.validate(""))
        Assert.assertNull(SamplingParamsFields.validate("  "))
        Assert.assertNull(SamplingParamsFields.validate("""{"temperature":0.2}"""))
        Assert.assertEquals("不是合法的 JSON", SamplingParamsFields.validate("""{"temperature":0.2"""))
        Assert.assertEquals("必须是一个 JSON 对象", SamplingParamsFields.validate("""[1,2]"""))
        Assert.assertEquals("必须是一个 JSON 对象", SamplingParamsFields.validate("0.2"))
    }

    @Test
    fun `validateAll names the offending field`() {
        Assert.assertEquals(
            "samplingParams：不是合法的 JSON",
            SamplingParamsFields.validateAll("{oops", "")
        )
        Assert.assertEquals(
            "samplingParamsByThinkingLevel：必须是一个 JSON 对象",
            SamplingParamsFields.validateAll("", "[1]")
        )
        Assert.assertNull(SamplingParamsFields.validateAll("", "{}"))
    }

    @Test
    fun `blank text removes the key and an object writes it`() {
        val target = JsonObject().apply { addProperty("id", "m1") }

        SamplingParamsFields.apply(target, SamplingParamsFields.KEY, """{"temperature":0.2}""")
        Assert.assertTrue(target.has("samplingParams"))
        Assert.assertEquals(0.2, target.getAsJsonObject("samplingParams").get("temperature").asDouble, 0.0001)

        SamplingParamsFields.apply(target, SamplingParamsFields.KEY, "")
        Assert.assertFalse("清空输入框就该删键，而不是写一个空对象", target.has("samplingParams"))
    }

    @Test
    fun `invalid text never overwrites the stored value`() {
        val target = JsonObject().apply {
            add("samplingParams", JsonParser.parseString("""{"temperature":0.1}"""))
        }

        SamplingParamsFields.apply(target, SamplingParamsFields.KEY, "{broken")

        Assert.assertEquals(
            0.1,
            target.getAsJsonObject("samplingParams").get("temperature").asDouble,
            0.0001
        )
    }

    @Test
    fun `sampling params survive a models json round trip`() {
        val source = """
            {
              "providers": {
                "relay": {
                  "baseUrl": "https://relay.example/v1",
                  "api": "openai-completions",
                  "models": [
                    {
                      "id": "deepseek-x",
                      "contextWindow": 128000,
                      "maxTokens": 8192,
                      "samplingParams": { "temperature": 0.2, "top_p": 0.9 },
                      "samplingParamsByThinkingLevel": { "high": { "temperature": 0.7 } }
                    }
                  ]
                }
              }
            }
        """.trimIndent()
        val root = JsonParser.parseString(source).asJsonObject

        val providers = ModelConfigConverter.parseProvidersConfig(root)
        val model = providers.single().models.single()
        Assert.assertTrue(model.samplingParamsText.contains("\"temperature\""))
        Assert.assertTrue(model.samplingParamsByLevelText.contains("\"high\""))

        val saved = ModelConfigConverter.serializeProvidersConfig(providers, root)
        val savedModel = saved.getAsJsonObject("providers").getAsJsonObject("relay")
            .getAsJsonArray("models")[0].asJsonObject

        Assert.assertEquals(0.2, savedModel.getAsJsonObject("samplingParams").get("temperature").asDouble, 0.0001)
        Assert.assertEquals(
            0.7,
            savedModel.getAsJsonObject("samplingParamsByThinkingLevel")
                .getAsJsonObject("high").get("temperature").asDouble,
            0.0001
        )
    }

    @Test
    fun `clearing the text drops the keys from models json`() {
        val source = """
            {"providers":{"relay":{"baseUrl":"https://r/v1","models":[
              {"id":"m1","samplingParams":{"temperature":0.2}}]}}}
        """.trimIndent()
        val root = JsonParser.parseString(source).asJsonObject
        val providers = ModelConfigConverter.parseProvidersConfig(root).toMutableList()
        providers[0] = providers[0].copy(
            models = listOf(providers[0].models[0].copy(samplingParamsText = ""))
        )

        val saved = ModelConfigConverter.serializeProvidersConfig(providers, root)
        val savedModel = saved.getAsJsonObject("providers").getAsJsonObject("relay")
            .getAsJsonArray("models")[0].asJsonObject

        Assert.assertFalse(savedModel.has("samplingParams"))
    }
}
