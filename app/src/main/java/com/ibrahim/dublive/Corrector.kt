package com.ibrahim.dublive

import android.content.SharedPreferences
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** ترجمة وتصحيح حسب السياق. ترجع null عند الفشل ليُستخدم ML Kit */
object Corrector {
    class Config(val provider: String, val key: String, val model: String, val account: String)

    val defaultModels = mapOf("gemini" to "gemini-3.5-flash-lite", "groq" to "openai/gpt-oss-120b",
        "openrouter" to "openrouter/free", "cloudflare" to "@cf/meta/llama-3.3-70b-instruct-fp8-fast")

    fun keyName(provider: String) = if (provider == "gemini") "key" else "key_$provider"

    /** null إذا كان التصحيح مطفأ أو البيانات ناقصة */
    fun config(prefs: SharedPreferences): Config? {
        if (!prefs.getBoolean("fix", false)) return null
        val provider = prefs.getString("provider", "gemini")!!
        val key = prefs.getString(keyName(provider), "")!!
        val account = prefs.getString("cf_account", "")!!
        if (key.isBlank() || (provider == "cloudflare" && account.isBlank())) return null
        val model = prefs.getString("model_$provider", "")!!.ifBlank { defaultModels.getValue(provider) }
        return Config(provider, key, model, account)
    }

    private val client = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()

    fun translate(config: Config, lang: String, lines: List<String>, previous: List<String>): List<String>? = runCatching {
        val prompt = "These are movie dialogue lines from automatic speech recognition (language: $lang). " +
            "Using the context, fix likely recognition errors and translate each line into natural Modern Standard Arabic " +
            "as concise film subtitles. Translate idioms by meaning, keep names and gender consistent. " +
            "Return only a JSON array of exactly ${lines.size} strings, same order. " +
            "Previous lines, context only: ${JSONArray(previous)}\nLines: ${JSONArray(lines)}"
        val gemini = config.provider == "gemini"
        val part = JSONObject().put("text", prompt)
        val body = if (gemini) JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(part))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        else JSONObject().put("model", config.model)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
        val url = when (config.provider) {
            "groq" -> "https://api.groq.com/openai/v1/chat/completions"
            "openrouter" -> "https://openrouter.ai/api/v1/chat/completions"
            "cloudflare" -> "https://api.cloudflare.com/client/v4/accounts/${config.account}/ai/v1/chat/completions"
            else -> "https://generativelanguage.googleapis.com/v1beta/models/${config.model}:generateContent"
        }
        val builder = Request.Builder().url(url).post(body.toString().toRequestBody("application/json".toMediaType()))
        if (gemini) builder.header("x-goog-api-key", config.key)
        else builder.header("Authorization", "Bearer ${config.key}")
        client.newCall(builder.build()).execute().use { response ->
            check(response.isSuccessful)
            val json = JSONObject(response.body!!.string())
            val text = if (gemini) json.getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
            else json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
            val array = JSONArray(text.substring(text.indexOf('['), text.lastIndexOf(']') + 1))
            check(array.length() == lines.size)
            List(array.length()) { array.getString(it) }
        }
    }.getOrNull()
}
