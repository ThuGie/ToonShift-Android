package nl.toonshift.android

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.enableEdgeToEdge
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class NasAlertsActivity : ComponentActivity() {
    override fun onStart() {
        super.onStart()
        resumeNasListening()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { ToonTheme { NasSettings() } }
    }

    @Composable
    private fun NasSettings() {
        val prefs = remember { alertPrefs() }
        val nl = Locale.getDefault().language == "nl"
        fun tr(en: String, dutch: String) = if (nl) dutch else en
        var saved by remember { mutableStateOf(savedNasConnections().firstOrNull()) }
        var pairing by remember { mutableStateOf("") }
        var address by remember { mutableStateOf(saved?.host.orEmpty()) }
        var mode by remember { mutableStateOf(prefs.getString("bliss-voice-mode","offline") ?: "offline") }
        var status by remember { mutableStateOf("") }
        var received by remember { mutableLongStateOf(0) }
        var lastFailure by remember { mutableStateOf("") }
        var activeAddress by remember { mutableStateOf("") }
        var connected by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        var editConnection by remember { mutableStateOf(saved == null) }

        LaunchedEffect(Unit) {
            while (true) {
                mode = prefs.getString("bliss-voice-mode", "offline").takeIf { it == "gemini" } ?: "offline"
                val last = prefs.getLong("last-check",0)
                val state = prefs.getString("status","Alerts are off.").orEmpty()
                val recent = last > 0 && System.currentTimeMillis() - last < 60_000
                val allowed = getSystemService(NotificationManager::class.java).areNotificationsEnabled()
                connected = recent && state.startsWith("Connected") && allowed
                status = when {
                    !allowed -> tr("Android notifications are disabled.","Android-meldingen staan uit.")
                    !recent && state.startsWith("Connected") -> tr("No recent check-in.","Geen recente verbinding.")
                    else -> state
                }
                received = prefs.getLong("last-ring",0)
                activeAddress = prefs.getString("last-reachable-address",null).orEmpty()
                val failureAt = prefs.getLong("last-connection-error-at",0)
                lastFailure = if (failureAt > 0) {
                    prefs.getString("last-connection-error","").orEmpty() + " · " +
                        DateFormat.getDateTimeInstance().format(Date(failureAt))
                } else ""
                delay(1000)
            }
        }

        fun start() {
            try {
                val data = if (pairing.isNotBlank()) pairing.trim() else saved?.let {
                    JSONObject().put("url",it.host).put("key",it.token).put("pin",it.pin).toString()
                } ?: error("Missing pairing")
                val config = AlertConfig.parse(data,address)
                val existing = savedNasConnections()
                val advertised = JSONObject(data).optJSONArray("addresses")
                val known = advertised ?: org.json.JSONArray(existing.map { it.host })
                val next = config.stored(known)
                if (next != existing) {
                    alertVault().save(next)
                    stopService(Intent(this,NasAlertService::class.java))
                    if (config.key != saved?.token) {
                        prefs.edit().remove("cursor").remove("cursor-time")
                            .remove("pending-ring-receipts").remove("last-reachable-address").apply()
                    }
                }
                saved = next.first()
                address = next.first().host
                pairing = ""
                editConnection = false
                prefs.edit().putBoolean(NAS_LISTENING, true).apply()
                resumeNasListening()
                message = tr("Connecting to your NAS.","Verbinden met je NAS.")
            } catch (_: Exception) {
                message = tr("Check the pairing text and HTTPS address.","Controleer de koppeltekst en het HTTPS-adres.")
            }
        }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) start() else message = tr("Allow notifications to receive calls.","Sta meldingen toe om oproepen te ontvangen.")
        }

        SettingsPage("ToonShift Home", { finish() }) {
                    SettingsRow(tr("Bliss voice", "Stem van Bliss"),
                        if (mode == "gemini") tr("Gemini · voice and language settings", "Gemini · instellingen voor stem en taal")
                        else tr("On-device voice · set up Gemini", "Stem op dit apparaat · Gemini instellen")) {
                        startActivity(Intent(this@NasAlertsActivity, GeminiVoiceActivity::class.java))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically) {
                            SectionHeading(tr("Connection","Verbinding"))
                            StatusPill(if (connected) tr("Connected","Verbonden") else tr("Offline","Offline"),connected)
                        }
                        if (saved != null) Text(activeAddress.ifBlank { saved?.host.orEmpty() },style=MaterialTheme.typography.bodySmall)
                        Text(status,style=MaterialTheme.typography.bodyMedium)
                        if (lastFailure.isNotBlank()) Text(tr("Last connection error: ","Laatste verbindingsfout: ") + lastFailure,
                            style=MaterialTheme.typography.bodySmall)
                        if (received > 0) Text(tr("Last ring: ","Laatste oproep: ") + DateFormat.getDateTimeInstance().format(Date(received)),
                            style=MaterialTheme.typography.bodySmall)
                        if (editConnection) {
                            Text(tr("In ToonShift Home, select Pair Android and paste the pairing text here.","Kies Android koppelen in ToonShift Home en plak de koppeltekst hier."))
                            OutlinedTextField(pairing,{pairing=it},Modifier.fillMaxWidth(),
                                label={Text(tr("Pairing text","Koppeltekst"))},visualTransformation=PasswordVisualTransformation())
                            OutlinedTextField(address,{address=it},Modifier.fillMaxWidth(),
                                label={Text(tr("HTTPS address (optional)","HTTPS-adres (optioneel)"))},singleLine=true)
                        }
                        if (message.isNotBlank()) Text(message,style=MaterialTheme.typography.bodySmall)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(modifier = Modifier.fillMaxWidth(), onClick = {
                                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                else start()
                            }) { Text(tr("Start listening","Luisteren starten")) }
                            if (saved != null && prefs.getBoolean(NAS_LISTENING, false)) OutlinedButton(onClick = {
                                prefs.edit().putBoolean(NAS_LISTENING, false)
                                    .putString("status", "Alerts are off.").apply()
                                stopService(Intent(this@NasAlertsActivity,NasAlertService::class.java))
                                message = tr("Alerts stopped.","Meldingen gestopt.")
                            }) { Text(tr("Stop","Stop")) }
                        }
                        if (saved != null && !editConnection)
                            TextButton(onClick = { editConnection = true }) { Text(tr("Edit connection","Verbinding aanpassen")) }
                    }
                    androidx.compose.material3.HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        SectionHeading(tr("Incoming calls","Inkomende oproepen"))
                        Button(modifier = Modifier.fillMaxWidth(), enabled = saved != null, onClick = {
                            startActivity(Intent(this@NasAlertsActivity,NasAlertAnswerActivity::class.java)
                                .putExtra("outgoing",true))
                        }) { Text(tr("Call Bliss","Bel Bliss")) }
                        Text(tr("Use Test ring in the NAS dashboard to check delivery.","Gebruik Testoproep op het NAS-dashboard om de verbinding te controleren."))
                        OutlinedButton(onClick = {
                            val manager = getSystemService(NotificationManager::class.java)
                            val intent = if (manager.getNotificationChannel("nas-rings") != null)
                                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID,"nas-rings")
                            else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE,packageName))
                        }) { Text(tr("Ringtone and notifications","Beltoon en meldingen")) }
                    }
        }
    }
}
