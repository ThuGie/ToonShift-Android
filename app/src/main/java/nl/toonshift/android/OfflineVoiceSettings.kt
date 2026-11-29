package nl.toonshift.android

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.Locale

class BlissVoiceActivity : ComponentActivity() {
    private var engine: TextToSpeech? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        setContent { ToonTheme { OfflineVoiceSettings() } }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun OfflineVoiceSettings() {
        val t = TextKit(Locale.getDefault().language == "nl")
        var voices by remember { mutableStateOf(emptyList<Voice>()) }
        var selected by remember { mutableStateOf(alertPrefs().getString("bliss-voice", null)) }
        var loading by remember { mutableStateOf(true) }
        var expanded by remember { mutableStateOf(false) }
        DisposableEffect(Unit) {
            engine = TextToSpeech(this@BlissVoiceActivity) { result ->
                runOnUiThread {
                    voices = if (result == TextToSpeech.SUCCESS) engine?.offlineVoices().orEmpty() else emptyList()
                    loading = false
                }
            }
            onDispose { engine?.stop(); engine?.shutdown(); engine = null }
        }
        SettingsPage(t.tr("On-device voice", "Stem op dit apparaat"), { finish() }) {
            PageHeading(t.tr("Speak with your phone", "Spreken met je telefoon"),
                t.tr("Use an installed voice for Bliss.", "Gebruik een geïnstalleerde stem voor Bliss."))
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!loading && voices.isEmpty()) {
                Text(t.tr("No offline voices are installed. Download a voice in Android's text-to-speech settings, then return here.",
                    "Er zijn geen offline stemmen geïnstalleerd. Download een stem via de tekst-naar-spraakinstellingen van Android en kom hier terug."))
                OutlinedButton(onClick = { startActivity(android.content.Intent("com.android.settings.TTS_SETTINGS")) }) {
                    Text(t.tr("Open Android voice settings", "Steminstellingen van Android openen"))
                }
            }
            if (voices.isNotEmpty()) {
                val current = voices.firstOrNull { it.name == selected }
                val label = current?.let { "${it.locale.getDisplayName(Locale.getDefault())} · ${it.name}" }
                    ?: t.tr("Automatic · best match", "Automatisch · beste keuze")
                ExposedDropdownMenuBox(expanded, { expanded = !expanded }) {
                    OutlinedTextField(label, {}, Modifier.fillMaxWidth().menuAnchor(), readOnly = true,
                        label = { Text(t.tr("Voice", "Stem")) }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) })
                    ExposedDropdownMenu(expanded, { expanded = false }) {
                        DropdownMenuItem(text = { Text(t.tr("Automatic", "Automatisch")) }, onClick = { selected = null; expanded = false })
                        voices.forEach { voice -> DropdownMenuItem(text = {
                            Text("${voice.locale.getDisplayName(Locale.getDefault())} · ${voice.name}")
                        }, onClick = { selected = voice.name; expanded = false }) }
                    }
                }
                OutlinedButton(onClick = {
                    val voice = current ?: voices.first()
                    engine?.voice = voice
                    engine?.setSpeechRate(.94f)
                    engine?.speak(if (voice.locale.language == "nl") "Hallo, dit is de stem van Bliss." else "Hello, this is the voice of Bliss.",
                        TextToSpeech.QUEUE_FLUSH, null, "bliss-preview")
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(t.tr("Preview voice", "Stem beluisteren")) }
                Button(onClick = {
                    alertPrefs().edit().putString("bliss-voice", selected)
                        .putString("bliss-language", (current ?: voices.first()).locale.toLanguageTag())
                        .putString("bliss-voice-mode", "offline").apply()
                    finish()
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(t.tr("Use on-device voice", "Stem op dit apparaat gebruiken")) }
            }
        }
    }

    override fun onPause() { engine?.stop(); super.onPause() }
}
