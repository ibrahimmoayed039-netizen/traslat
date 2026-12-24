package com.ibrahim.dublive

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** ترجمة وتصحيح حسب السياق. ترجع null عند الفشل ليُستخدم ML Kit */
object Corrector {
    private val client = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()

    fun translate(key: String, lang: String, lines: List<String>, previous: List<String>): List<String>? = runCatching {
        val prompt = "These are movie dialogue lines from automatic speech recognition (language: $lang). " +
            "Using the context, fix likely recognition errors and translate each line into natural Arabic. " +
            "Return only a JSON array of exactly ${lines.size} strings, same order. " +
            "Previous lines, context only: ${JSONArray(previous)}\nLines: ${JSONArray(lines)}"
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent")
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val text = JSONObject(response.body!!.string()).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
            val array = JSONArray(text)
            check(array.length() == lines.size)
            List(array.length()) { array.getString(it) }
        }
    }.getOrNull()
}
