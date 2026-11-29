package nl.toonshift.android

import android.content.Context
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.text.BreakIterator
import java.util.concurrent.TimeUnit

internal fun Context.geminiVault() = Vault(this, "gemini-key", "toonshift-gemini-v1")

internal data class GeminiCatalogVoice(val id: String, val language: String)

internal object GeminiVoice {
    fun replyLanguage(tag: String): String = Locale.forLanguageTag(tag).language.ifBlank { "en" }

    fun voicesForLanguage(voices: List<GeminiCatalogVoice>, language: String): List<GeminiCatalogVoice> =
        voices.filter { it.language.equals(language.trim(), ignoreCase = true) }

    private val client = OkHttpClient.Builder().callTimeout(45, TimeUnit.SECONDS).build()

    fun request(key: String, path: String, body: JSONObject? = null): Call {
        val builder = Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/$path")
            .header("x-goog-api-key", key)
        if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
        return client.newCall(builder.build())
    }

    fun json(call: Call): JSONObject = call.execute().use {
        check(it.isSuccessful) {
            when (it.code) {
                401, 403 -> "Gemini rejected the API key or model access. Check your key."
                429 -> "Gemini request limit reached. Wait a moment and try again."
                else -> "Gemini request failed (HTTP " + it.code + "). Try again."
            }
        }
        JSONObject(requireNotNull(it.body).string())
    }

    fun catalog(key: String): List<GeminiCatalogVoice> {
        val voices = mutableListOf<GeminiCatalogVoice>()
        var page = ""
        val seen = mutableSetOf<String>()
        do {
            val response = json(request(key, "voices?page_size=100$page"))
            val entries = response.optJSONArray("voices")
            for (i in 0 until (entries?.length() ?: 0)) {
                val item = entries!!.getJSONObject(i)
                if (item.optString("type") == "prebuilt") {
                    voices.add(GeminiCatalogVoice(item.getString("id"), item.optString("language_code")))
                }
            }
            val next = response.optString("next_page_token")
            page = if (next.isBlank()) "" else "&page_token=" + java.net.URLEncoder.encode(next, "UTF-8")
        } while (page.isNotEmpty() && seen.add(page))
        check(voices.isNotEmpty()) { "No prebuilt voices returned" }
        return voices.distinctBy { it.id }
    }

    fun audioData(response: JSONObject): String {
        val candidate = response.optJSONArray("candidates")?.optJSONObject(0)
        val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")
        for (index in 0 until (parts?.length() ?: 0)) {
            val audio = parts!!.optJSONObject(index)?.optJSONObject("inlineData") ?: continue
            check(audio.optString("mimeType").startsWith("audio/L16") &&
                audio.optString("mimeType").contains("rate=24000")) { "Gemini returned an unsupported audio format." }
            return audio.getString("data").also { check(it.isNotBlank()) { "Gemini returned empty audio." } }
        }
        error("Gemini returned no speech audio. Try again.")
    }

    fun sentences(text: String, language: String): List<String> {
        val iterator = BreakIterator.getSentenceInstance(Locale.forLanguageTag(language))
        iterator.setText(text)
        val result = mutableListOf<String>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            text.substring(start, end).trim().takeIf { it.isNotEmpty() }?.let(result::add)
            start = end
            end = iterator.next()
        }
        return result
    }

    fun audio(key: String, text: String, voice: String, language: String): Call {
        val speech = JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig",
            JSONObject().put("voiceName", voice)))
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts",
            JSONArray().put(JSONObject().put("text", "Read aloud in $language: $text")))))
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", speech))
        return request(key, "models/gemini-3.8-flash-tts:generateContent", body)
    }
}
