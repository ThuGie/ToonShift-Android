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

internal data class GeminiCatalogVoice(val id: String, val language: String,
    val gender: String = "", val displayName: String = id) {
    val multilingual get() = id in setOf("achernar", "achird", "algenib", "algieba", "alnilam",
        "aoede", "autonoe", "callirrhoe", "charon", "despina", "enceladus", "erinome", "fenrir",
        "gacrux", "iapetus", "kore", "laomedeia", "leda", "orus", "puck", "pulcherrima",
        "rasalgethi", "sadachbia", "sadaltager", "schedar", "sulafat", "umbriel",
        "vindemiatrix", "zephyr", "zubenelgenubi")
}

internal data class GeminiAudioData(val data: String, val mimeType: String)
internal data class GeminiPcm(val bytes: ByteArray, val rate: Int, val channels: Int)


internal object GeminiVoice {
    fun replyLanguage(tag: String): String = Locale.forLanguageTag(tag).language.ifBlank { "en" }

    fun voicesForLanguage(voices: List<GeminiCatalogVoice>, language: String): List<GeminiCatalogVoice> =
        voices.filter { it.multilingual || Locale.forLanguageTag(it.language).language ==
            Locale.forLanguageTag(language.trim()).language }.sortedBy { it.multilingual }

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
                    voices.add(GeminiCatalogVoice(item.getString("id"), item.optString("language_code"), item.optString("gender"), item.optString("display_name", item.getString("id"))))
                }
            }
            val next = response.optString("next_page_token")
            page = if (next.isBlank()) "" else "&page_token=" + java.net.URLEncoder.encode(next, "UTF-8")
        } while (page.isNotEmpty() && seen.add(page))
        check(voices.isNotEmpty()) { "No prebuilt voices returned" }
        return voices.distinctBy { it.id }
    }

    fun audioData(response: JSONObject): GeminiAudioData {
        val candidate = response.optJSONArray("candidates")?.optJSONObject(0)
        val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")
        for (index in 0 until (parts?.length() ?: 0)) {
            val audio = parts!!.optJSONObject(index)?.optJSONObject("inlineData") ?: continue
            val data = audio.getString("data")
            check(data.isNotBlank()) { "Gemini returned empty audio." }
            return GeminiAudioData(data, audio.optString("mimeType"))
        }
        error("Gemini returned no speech audio. Try again.")
    }

    fun pcm(bytes: ByteArray, mime: String): GeminiPcm {
        if (mime.startsWith("audio/L16", ignoreCase = true)) {
            val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toInt() ?: 24000
            check(rate in 8000..96000 && bytes.size % 2 == 0) { "Invalid Gemini PCM audio." }
            return GeminiPcm(bytes, rate, 1)
        }
        check(mime.substringBefore(';').lowercase() in setOf("audio/wav", "audio/x-wav", "audio/wave")) {
            "Gemini returned an unsupported audio format: " + mime
        }
        check(bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") { "Invalid Gemini WAV audio." }
        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var rate = 0
        var channels = 0
        var data: ByteArray? = null
        while (offset <= bytes.size - 8) {
            val tag = String(bytes, offset, 4, Charsets.US_ASCII)
            val length = buffer.getInt(offset + 4)
            offset += 8
            check(length >= 0 && length <= bytes.size - offset) { "Incomplete Gemini WAV audio." }
            when (tag) {
                "fmt " -> {
                    check(length >= 16 && buffer.getShort(offset).toInt() == 1 &&
                        buffer.getShort(offset + 14).toInt() == 16) { "Gemini WAV must use 16-bit PCM." }
                    channels = buffer.getShort(offset + 2).toInt()
                    rate = buffer.getInt(offset + 4)
                }
                "data" -> data = bytes.copyOfRange(offset, offset + length)
            }
            offset += length + length % 2
        }
        check(rate in 8000..96000 && channels in 1..2 && data != null &&
            data.isNotEmpty() && data.size % (2 * channels) == 0) { "Invalid Gemini WAV format." }
        return GeminiPcm(data, rate, channels)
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
