package nl.toonshift.android

import android.app.Activity
import android.os.Bundle
import android.content.Context
import android.text.InputType
import android.widget.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.text.BreakIterator
import java.util.concurrent.TimeUnit

internal fun Context.geminiVault() = Vault(this, "gemini-key", "toonshift-gemini-v1")

internal object GeminiVoice {
    private val client = OkHttpClient.Builder().callTimeout(45, TimeUnit.SECONDS).build()

    fun request(key: String, path: String, body: JSONObject? = null): Call {
        val builder = Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/$path")
            .header("x-goog-api-key", key)
        if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
        return client.newCall(builder.build())
    }

    fun json(call: Call): JSONObject = call.execute().use {
        check(it.isSuccessful) { "Gemini request failed (HTTP ${it.code})" }
        JSONObject(requireNotNull(it.body).string())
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
        return request(key, "models/gemini-2.5-flash-preview-tts:generateContent", body)
    }
}

class GeminiVoiceActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val prefs = alertPrefs()
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(28,28,28,28) }
        val key = EditText(this).apply {
            hint = "Gemini API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(geminiVault().load().firstOrNull()?.token.orEmpty())
        }
        val status = TextView(this)
        val voice = Spinner(this)
        val language = AutoCompleteTextView(this).apply {
            hint = "Language tag, e.g. nl-NL, en-GB, de-DE"
            setText(prefs.getString("gemini-language", Locale.getDefault().toLanguageTag()))
        }
        var ids = listOf<String>()
        var verifiedKey = ""
        val refresh = Button(this).apply { text = "Load live Gemini voices" }
        val save = Button(this).apply { text = "Use Gemini voice"; isEnabled = false }
        refresh.setOnClickListener {
            save.isEnabled = false
            refresh.isEnabled = false
            status.text = "Loading voices…"
            val credential = key.text.toString().trim()
            Thread {
                val result = runCatching {
                    val found = mutableListOf<String>()
                    val languages = sortedSetOf<String>()
                    var page = ""
                    val seen = mutableSetOf<String>()
                    do {
                        val response = GeminiVoice.json(GeminiVoice.request(credential, "voices?page_size=100$page"))
                        val entries = response.optJSONArray("voices")
                        for (i in 0 until (entries?.length() ?: 0)) {
                            val item = entries!!.getJSONObject(i)
                            if (item.optString("type") == "prebuilt") {
                                found.add(item.getString("id"))
                                item.optString("language_code").takeIf { it.isNotBlank() }?.let(languages::add)
                            }
                        }
                        val next = response.optString("next_page_token")
                        page = if (next.isBlank()) "" else "&page_token=" + java.net.URLEncoder.encode(next, "UTF-8")
                    } while (page.isNotEmpty() && seen.add(page))
                    check(found.isNotEmpty()) { "No prebuilt voices returned" }
                    found.distinct() to languages.toList()
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    refresh.isEnabled = true
                    result.onSuccess {
                        ids = it.first
                        verifiedKey = credential
                        language.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, it.second))
                        language.threshold = 0
                        language.setOnClickListener { language.showDropDown() }
                        voice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ids)
                        voice.setSelection(ids.indexOf(prefs.getString("gemini-voice", "Kore")).coerceAtLeast(0))
                        save.isEnabled = true
                        status.text = "Choose a voice and language. Speech is sent to Google one sentence at a time."
                    }.onFailure { status.text = it.message ?: "Could not load voices" }
                }
            }.start()
        }
        save.setOnClickListener {
            if (key.text.toString().trim() != verifiedKey) {
                status.text = "Load voices again after changing the key"
                return@setOnClickListener
            }
            val tag = language.text.toString().trim()
            if (Locale.forLanguageTag(tag).language.isBlank()) { status.text = "Enter a language tag"; return@setOnClickListener }
            geminiVault().save(listOf(Toon("gemini", "Gemini", "", "", verifiedKey, tag)))
            prefs.edit().putString("gemini-voice", ids[voice.selectedItemPosition])
                .putString("gemini-language", tag).putString("bliss-voice-mode", "gemini").apply()
            finish()
        }
        val remove = Button(this).apply { text = "Remove Gemini key and use on-device voice" }
        remove.setOnClickListener {
            geminiVault().save(emptyList())
            prefs.edit().putString("bliss-voice-mode", "offline").apply()
            finish()
        }
        listOf(key,refresh,voice,language,save,remove,status).forEach(layout::addView)
        setContentView(ScrollView(this).apply { addView(layout) })
    }
}
