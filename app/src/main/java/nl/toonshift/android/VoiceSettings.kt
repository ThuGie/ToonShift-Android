package nl.toonshift.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class GeminiVoiceActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        setContent { ToonTheme { GeminiSettings() } }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun GeminiSettings() {
        val t = TextKit(Locale.getDefault().language == "nl")
        val prefs = remember { alertPrefs() }
        val stored = remember { runCatching { geminiVault().load().firstOrNull() }.getOrNull() }
        var key by remember { mutableStateOf(stored?.token.orEmpty()) }
        var showKey by remember { mutableStateOf(false) }
        var voice by rememberSaveable { mutableStateOf(prefs.getString("gemini-voice", "Kore") ?: "Kore") }
        var language by rememberSaveable { mutableStateOf(prefs.getString("gemini-language", Locale.getDefault().toLanguageTag()) ?: "nl-NL") }
        var catalogVoices by remember { mutableStateOf(emptyList<GeminiCatalogVoice>()) }
        val languages = catalogVoices.map { it.language }.filter { it.isNotBlank() }.distinct().sorted()
        val voices = GeminiVoice.voicesForLanguage(catalogVoices, language)
        fun voiceLabel(option: GeminiCatalogVoice): String {
            val gender = when (option.gender.lowercase()) {
                "female" -> t.tr("Female", "Vrouwelijk")
                "male" -> t.tr("Male", "Mannelijk")
                else -> t.tr("Gender unspecified", "Geslacht niet vermeld")
            }
            val kind = if (option.multilingual) t.tr(" · Multilingual", " · Meertalig") else ""
            return option.displayName + " · " + gender + kind
        }
        val selectedVoice = voices.firstOrNull { it.id.equals(voice, ignoreCase = true) } ?: voices.firstOrNull()
        var verifiedKey by remember { mutableStateOf("") }
        var loading by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        var error by remember { mutableStateOf(false) }
        var voiceMenu by remember { mutableStateOf(false) }
        var languageMenu by remember { mutableStateOf(false) }
        var removing by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()

        fun load() {
            if (key.isBlank() || loading) return
            val credential = key.trim()
            loading = true
            message = ""
            scope.launch {
                try {
                    val catalog = withContext(Dispatchers.IO) { GeminiVoice.catalog(credential) }
                    catalogVoices = catalog
                    verifiedKey = credential
                    error = false
                    message = t.tr("Voice catalog updated.", "Stemmenlijst bijgewerkt.")
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) {
                    error = true
                    message = t.tr("Couldn't load voices. Check your API key and internet connection.",
                        "Stemmen laden mislukt. Controleer je API-sleutel en internetverbinding.")
                } finally { loading = false }
            }
        }

        SettingsPage(t.tr("Gemini voice", "Gemini-stem"), { finish() }) {
            SectionHeading(t.tr("API key", "API-sleutel"))
            Text(t.tr("Your Google Gemini key is stored encrypted on this phone.",
                "Je Google Gemini-sleutel wordt versleuteld op deze telefoon opgeslagen."),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(key, { key = it; verifiedKey = ""; message = "" },
                Modifier.fillMaxWidth(), label = { Text(t.tr("Gemini API key", "Gemini API-sleutel")) },
                singleLine = true, enabled = !loading,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { TextButton(onClick = { showKey = !showKey }) {
                    Text(if (showKey) t.tr("Hide", "Verberg") else t.tr("Show", "Toon"))
                } })
            Button(onClick = { load() }, enabled = key.isNotBlank() && !loading,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (loading) t.tr("Loading voices…", "Stemmen laden…") else t.tr("Load voices", "Stemmen laden"))
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (message.isNotBlank()) Text(message, color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            if (catalogVoices.isNotEmpty()) {
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionHeading(t.tr("Voice & language", "Stem en taal"))
            ExposedDropdownMenuBox(languageMenu, { languageMenu = !languageMenu }) {
                OutlinedTextField(language, { language = it }, Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryEditable),
                    label = { Text(t.tr("Language", "Taal")) },
                    supportingText = { Text(t.tr("Choose a suggestion or enter a tag, e.g. nl-NL.", "Kies een suggestie of voer een taalcode in, bijv. nl-NL.")) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(languageMenu) })
                ExposedDropdownMenu(languageMenu, { languageMenu = false }) {
                    languages.forEach { tag -> DropdownMenuItem(text = {
                        Text("${Locale.forLanguageTag(tag).getDisplayName(Locale.getDefault())} · $tag")
                    }, onClick = { language = tag; languageMenu = false }) }
                }
            }
            ExposedDropdownMenuBox(voiceMenu, { if (voices.isNotEmpty()) voiceMenu = !voiceMenu }) {
                OutlinedTextField(selectedVoice?.let(::voiceLabel).orEmpty(), {}, Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable), readOnly = true,
                    enabled = voices.isNotEmpty(), label = { Text(t.tr("Voice", "Stem")) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(voiceMenu) })
                ExposedDropdownMenu(voiceMenu, { voiceMenu = false }) {
                    voices.forEach { option -> DropdownMenuItem(text = { Text(voiceLabel(option)) },
                        onClick = { voice = option.id; voiceMenu = false }) }
                }
            }
            if (voices.isEmpty()) Text(t.tr("No voices are available for this language. Choose a language from the list.",
                "Er zijn geen stemmen beschikbaar voor deze taal. Kies een taal uit de lijst."),
                color = MaterialTheme.colorScheme.error)
            Text(t.tr("Reply text is sent to Google for speech, one sentence at a time.",
                "Reactietekst wordt per zin naar Google gestuurd om voor te lezen."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = {
                try {
                    val tag = Locale.Builder().setLanguageTag(language.trim()).build().toLanguageTag()
                    require(tag != "und")
                    geminiVault().save(listOf(Toon("gemini", "Gemini", "", "", verifiedKey, tag)))
                    prefs.edit().putString("gemini-voice", requireNotNull(selectedVoice).id).putString("gemini-language", tag)
                        .putString("bliss-voice-mode", "gemini").apply()
                    finish()
                } catch (_: Exception) {
                    error = true
                    message = t.tr("Couldn't save. Check the language tag and try again.", "Opslaan mislukt. Controleer de taalcode en probeer opnieuw.")
                }
            }, enabled = verifiedKey == key.trim() && verifiedKey.isNotBlank() && selectedVoice != null && !loading,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(t.tr("Save & use Gemini", "Opslaan en Gemini gebruiken"))
            }
            } else Text(t.tr("Load voices to choose a voice and language.", "Laad stemmen om een stem en taal te kiezen."),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (stored != null) TextButton(onClick = { removing = true }) {
                Text(t.tr("Remove API key", "API-sleutel verwijderen"), color = MaterialTheme.colorScheme.error)
            }
        }
        if (removing) AlertDialog(onDismissRequest = { removing = false },
            title = { Text(t.tr("Remove Gemini key?", "Gemini-sleutel verwijderen?")) },
            text = { Text(t.tr("Bliss will use the on-device voice.", "Bliss gebruikt daarna de stem op dit apparaat.")) },
            confirmButton = { TextButton(onClick = {
                try {
                    geminiVault().save(emptyList())
                    prefs.edit().putString("bliss-voice-mode", "offline").apply()
                    finish()
                } catch (_: Exception) { message = t.tr("Couldn't remove the key. Try again.", "Sleutel verwijderen mislukt. Probeer opnieuw."); error = true }
                removing = false
            }) { Text(t.tr("Remove key", "Sleutel verwijderen")) } },
            dismissButton = { TextButton(onClick = { removing = false }) { Text(t.tr("Cancel", "Annuleren")) } })
    }
}
