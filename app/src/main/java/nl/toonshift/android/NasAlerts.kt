package nl.toonshift.android

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.media.RingtoneManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.json.JSONArray
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.X509TrustManager

internal fun Context.alertVault() = Vault(this, "nas-alert-config", "toonshift-nas-alert-v1")
internal fun Context.alertPrefs() = getSharedPreferences("nas-alert-status", Context.MODE_PRIVATE)
internal fun Context.savedNasConnections(): List<Toon> {
    val saved = runCatching { alertVault().load() }.getOrDefault(emptyList())
    val primary = saved.firstOrNull() ?: return emptyList()
    return saved.filter { it.token == primary.token && it.pin == primary.pin }.distinctBy { it.host }.take(3)
}

internal const val NAS_LISTENING = "nas-listening-enabled"

internal fun Activity.resumeNasListening() {
    val prefs = alertPrefs()
    if (prefs.contains(NAS_LISTENING) && !prefs.getBoolean(NAS_LISTENING, false)) return
    if (savedNasConnections().isEmpty()) return
    if (!prefs.contains(NAS_LISTENING)) {
        // Carry over existing pairings, including the previous explicit Stop state.
        val enabled = prefs.getString("status", null) != "Alerts are off."
        prefs.edit().putBoolean(NAS_LISTENING, enabled).apply()
        if (!enabled) return
    }
    startForegroundService(Intent(this, NasAlertService::class.java))
}

internal fun TextToSpeech.offlineVoices(): List<Voice> =
    voices.orEmpty().filter { !it.isNetworkConnectionRequired &&
        TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features }
        .sortedWith(compareByDescending<Voice> { it.locale == Locale.getDefault() }
            .thenByDescending { it.locale.language == Locale.getDefault().language }
            .thenByDescending { it.locale.language == "en" }
            .thenByDescending { it.quality }.thenBy { it.latency }.thenBy { it.name })

internal data class AlertConfig(val url: String, val key: String, val pin: String) {
    fun client(): OkHttpClient {
        val builder = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(3, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS)
        if (pin.isNotEmpty()) {
            val trust = object : X509TrustManager {
                override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
                override fun checkClientTrusted(chain: Array<X509Certificate>?, type: String?) {
                    throw CertificateException("Client certificate unsupported")
                }
                override fun checkServerTrusted(chain: Array<X509Certificate>?, type: String?) {
                    val certificate = chain?.firstOrNull() ?: throw CertificateException("No NAS certificate")
                    certificate.checkValidity()
                    if (!MessageDigest.isEqual(sha256(certificate.encoded).toByteArray(), pin.toByteArray())) {
                        throw CertificateException("NAS certificate changed")
                    }
                }
            }
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            val host = url.toHttpUrl().host
            builder.sslSocketFactory(ssl.socketFactory, trust).hostnameVerifier { name, _ -> name == host }
        }
        return builder.build()
    }

    fun stored(alternates: JSONArray?): List<Toon> {
        val primary = Toon("nas", "NAS", url, pin, key, "")
        if (pin.isEmpty() || alternates == null) return listOf(primary)
        val allowed = (0 until minOf(alternates.length(), 4)).mapNotNull { index ->
            val candidate = runCatching { alternates.getString(index).toHttpUrl() }.getOrNull()
                ?: return@mapNotNull null
            val ip = candidate.host.split('.').mapNotNull { it.toIntOrNull() }
            val nasAddress = ip.size == 4 && (ip[0] == 10 || ip[0] == 192 && ip[1] == 168 ||
                ip[0] == 172 && ip[1] in 16..31 || ip[0] == 100 && ip[1] in 64..127)
            if (!nasAddress || !candidate.isHttps || candidate.port != 5001 ||
                candidate.encodedPath != "/toonshift-home/" || candidate.username.isNotEmpty() ||
                candidate.password.isNotEmpty() || candidate.query != null || candidate.fragment != null)
                return@mapNotNull null
            Toon("nas-alternate", "NAS", candidate.toString(), pin, key, "")
        }
        return (listOf(primary) + allowed).distinctBy { it.host }.take(3)
    }

    companion object {
        fun parse(text: String, address: String): AlertConfig {
            val data = JSONObject(text)
            val url = (address.ifBlank { data.getString("url") }).trim().toHttpUrl()
            require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
            require(url.query == null && url.fragment == null && url.encodedPath.endsWith("/toonshift-home/"))
            val key = data.getString("key")
            val pin = data.optString("pin").takeUnless { it == "null" }.orEmpty()
            require(Regex("[0-9a-f]{64}").matches(key))
            require(pin.isEmpty() || Regex("[0-9a-f]{64}").matches(pin))
            return AlertConfig(url.toString(),key,pin)
        }
    }
}

class NasAlertService : Service() {
    private var worker: Thread? = null
    private val networkWake = Semaphore(0)
    private val networkGeneration = AtomicInteger()
    private val alertCall = AtomicReference<Call?>()
    private val connectivity get() = getSystemService(ConnectivityManager::class.java)
    private var watchingNetwork = false
    private val networkCallback = NetworkWatcher()
    private val transportCallback = NetworkWatcher()

    private inner class NetworkWatcher : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = reconnect()
        override fun onLost(network: Network) = reconnect()

        private fun reconnect() {
            networkGeneration.incrementAndGet()
            alertCall.get()?.cancel()
            networkWake.release()
        }
    }
    private val manager get() = getSystemService(NotificationManager::class.java)
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!alertPrefs().getBoolean(NAS_LISTENING, false)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (worker?.isAlive == true) return START_STICKY
        val serviceChannel = NotificationChannel("nas-link", "ToonShift NAS connection", NotificationManager.IMPORTANCE_LOW)
        val ringChannel = NotificationChannel("nas-rings", "ToonShift incoming alerts", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
        }
        manager.createNotificationChannels(listOf(serviceChannel,ringChannel))
        startForeground(18080, linkNotification("Connecting to your NAS"))
        if (!watchingNetwork) {
            connectivity.registerDefaultNetworkCallback(networkCallback)
            // Tailscale may stay the default network while its underlying connection changes.
            connectivity.registerNetworkCallback(NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .build(), transportCallback)
            watchingNetwork = true
        }
        worker = Thread({ listen() }, "toonshift-nas-alerts").also { it.start() }
        return START_STICKY
    }

    private fun settingsIntent() = PendingIntent.getActivity(this, 0,
        Intent(this,NasAlertsActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun linkNotification(text: String): Notification = Notification.Builder(this,"nas-link")
        .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("ToonShift Home alerts")
        .setContentText(text).setContentIntent(settingsIntent()).setOngoing(true).build()

    private fun updateConnection(text: String) {
        if (Thread.currentThread().isInterrupted) return
        alertPrefs().edit().putString("status",text).apply()
        manager.notify(18080,linkNotification(text))
    }

    private fun listen() {
        var saved = savedNasConnections()
        val primary = saved.firstOrNull() ?: run { stopSelf(); return }
        var index = 0
        val clients = mutableMapOf<String, OkHttpClient>()
        val prefs = alertPrefs()
        val receipts = RingReceipts(prefs)
        var failures = 0
        var previousNetwork = networkGeneration.get()
        while (!Thread.currentThread().isInterrupted) {
            networkWake.drainPermits()
            val network = networkGeneration.get()
            if (network != previousNetwork) {
                clients.values.forEach { it.connectionPool.evictAll() }
                failures = 0
                previousNetwork = network
            }
            val current = saved[index]
            val config = AlertConfig(current.host,current.token,current.pin)
            val client = clients.getOrPut(config.url) { config.client() }
            val route = config.url.toHttpUrl().resolve("api/v1/phone/alerts") ?: return
            val request = Request.Builder().url(route).header("Authorization","Bearer ${config.key}").build()
            val call = client.newCall(request)
            alertCall.set(call)
            var authRejected = false
            try {
                if (Thread.currentThread().isInterrupted) return
                if (network != networkGeneration.get()) continue
                call.execute().use { response ->
                    if (Thread.currentThread().isInterrupted) return
                    authRejected = response.code == 401
                    check(response.isSuccessful)
                    val body = JSONObject(response.body?.string().orEmpty())
                    if (network != networkGeneration.get()) return@use
                    prefs.edit().putLong("last-check",System.currentTimeMillis())
                        .putString("last-reachable-address",config.url).apply()
                    val advertised = body.optJSONArray("addresses")
                    if (advertised != null && primary.pin.isNotBlank()) {
                        val next = AlertConfig(primary.host,primary.token,primary.pin).stored(advertised)
                        if (next != saved) {
                            runCatching { alertVault().save(next) }.onSuccess {
                                saved = next
                                index = next.indexOfFirst { it.host == current.host }.coerceAtLeast(0)
                            }
                        }
                    }
                    val alerts = body.getJSONArray("alerts")
                    val serverTime = body.getLong("server_time")
                    var cursor = alertPrefs().getLong("cursor",0)
                    var cursorTime = alertPrefs().getLong("cursor-time",0)
                    for (index in alerts.length() - 1 downTo 0) {
                        val alert = alerts.getJSONObject(index)
                        val id = alert.getLong("id")
                        val received = alert.getLong("received")
                        if (received < cursorTime || received == cursorTime && id <= cursor) continue
                        val window = alert.optLong("window_seconds",120L).coerceIn(1L,300L)
                        if (serverTime - received in 0..window) {
                            if (notificationIssue() != null) {
                                receipts.record(id,received,"blocked")
                                break
                            }
                            val outcome = ring(alert)
                            receipts.record(id,received,outcome)
                            if (outcome.startsWith("posted")) {
                                prefs.edit().putLong("last-ring",System.currentTimeMillis()).apply()
                            }
                        } else {
                            receipts.record(id,received,"expired")
                        }
                        cursor = id
                        cursorTime = received
                    }
                    alertPrefs().edit().putLong("cursor",cursor).putLong("cursor-time",cursorTime).apply()
                }
                if (network != networkGeneration.get()) continue
                failures = 0
                updateConnection(notificationIssue() ?: "Connected. Listening for home alerts.")
                receipts.flush(client,config)
            } catch (error: Exception) {
                if (network != networkGeneration.get()) continue
                failures = (failures + 1).coerceAtMost(5)
                val detail = when {
                    authRejected -> "Pairing rejected"
                    error is SSLHandshakeException -> "NAS certificate not trusted"
                    error is UnknownHostException -> "NAS hostname not found"
                    error is ConnectException -> "NAS address unreachable"
                    error is SocketTimeoutException -> "NAS connection timed out"
                    else -> "NAS request failed"
                }
                prefs.edit().putString("last-connection-error", detail)
                    .putLong("last-connection-error-at", System.currentTimeMillis()).apply()
                if (saved.size > 1) index = (index + 1) % saved.size
                updateConnection("$detail. Retrying automatically.")
            } finally {
                alertCall.compareAndSet(call, null)
            }
            val wait = if (failures == 0) 10L else if (failures < saved.size) 1L else (2L * failures).coerceAtMost(12L)
            try { networkWake.tryAcquire(wait, TimeUnit.SECONDS) }
            catch (_: InterruptedException) { return }
        }
    }

    private fun notificationIssue(): String? {
        if (!manager.areNotificationsEnabled() ||
            manager.getNotificationChannel("nas-rings")?.importance == NotificationManager.IMPORTANCE_NONE) {
            return "Connected, but Android is blocking incoming alerts. Open sound settings."
        }
        return null
    }

    private fun ring(alert: JSONObject): String {
        val id = (alert.getLong("id") % 100000).toInt() + 20000
        val rule = alert.getString("rule")
        if (rule !in setOf("electricity_high", "gas_high", "heat_away", "test_ring")) return "not_posted"
        val greeting = alert.optString("greeting").takeUnless { it.isBlank() || it == "null" }
        val answer = PendingIntent.getActivity(this,id,Intent(this,NasAlertAnswerActivity::class.java)
            .putExtra("text",greeting).putExtra("notification",id),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val decline = PendingIntent.getBroadcast(this,id, Intent(this,NasDeclineReceiver::class.java)
            .putExtra("notification",id),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = Notification.Builder(this,"nas-rings").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setCategory(Notification.CATEGORY_CALL).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentTitle("Bliss · ToonShift Home").setContentText(greeting ?: "Voice greeting unavailable")
            .setContentIntent(answer).setAutoCancel(true).setTimeoutAfter(45_000)
        if (Build.VERSION.SDK_INT >= 31) {
            val caller = android.app.Person.Builder().setName("Bliss").setImportant(true).build()
            builder.setStyle(Notification.CallStyle.forIncomingCall(caller,decline,answer))
        } else {
            builder.addAction(Notification.Action.Builder(null,"Decline",decline).build())
                .addAction(Notification.Action.Builder(null,"Answer",answer).build())
        }
        return runCatching {
            manager.notify(id,builder.build().apply { flags = flags or Notification.FLAG_INSISTENT })
            Thread.sleep(150)
            when {
                manager.activeNotifications.none { it.id == id } -> "not_posted"
                manager.getNotificationChannel("nas-rings")?.sound == null -> "posted_silent"
                else -> "posted"
            }
        }.getOrDefault("not_posted")
    }

    override fun onDestroy() {
        if (watchingNetwork) {
            connectivity.unregisterNetworkCallback(networkCallback)
            connectivity.unregisterNetworkCallback(transportCallback)
        }
        worker?.interrupt()
        alertCall.getAndSet(null)?.cancel()
        val prefs = alertPrefs()
        prefs.edit().putString("status", if (prefs.getBoolean(NAS_LISTENING, false))
            "Listener restarting." else "Alerts are off.").apply()
        super.onDestroy()
    }
}

private class RingReceipts(private val prefs: SharedPreferences) {
    private val pending = ArrayDeque<JSONObject>().apply {
        runCatching {
            val saved = JSONArray(prefs.getString("pending-ring-receipts", "[]"))
            for (index in 0 until saved.length()) add(saved.getJSONObject(index))
        }
    }

    fun record(id: Long, received: Long, status: String) {
        pending.removeAll { it.getLong("id") == id && it.getLong("received") == received }
        pending.add(JSONObject().put("id",id).put("received",received).put("status",status))
        while (pending.size > 40) pending.removeFirst()
        save()
    }

    fun flush(client: OkHttpClient, config: AlertConfig) {
        val endpoint = config.url.toHttpUrl().resolve("api/v1/phone/alerts/receipt") ?: return
        val quick = client.newBuilder().callTimeout(2, TimeUnit.SECONDS).build()
        repeat(4) {
            val receipt = pending.firstOrNull() ?: return
            val request = Request.Builder().url(endpoint).header("Authorization","Bearer ${config.key}")
                .post(receipt.toString().toRequestBody("application/json".toMediaType())).build()
            val accepted = runCatching {
                quick.newCall(request).execute().use { response -> response.isSuccessful || response.code == 404 }
            }.getOrDefault(false)
            if (!accepted) return
            pending.removeFirst()
            save()
        }
    }

    private fun save() {
        prefs.edit().putString("pending-ring-receipts", JSONArray(pending.toList()).toString()).apply()
    }
}

class NasDeclineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra("notification",-1))
    }
}

class NasAlertAnswerActivity : Activity() {
    private var speech: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var offlineModel: org.vosk.Model? = null
    private var offlineModelLanguage: String? = null
    private var offlineRecognizer: org.vosk.Recognizer? = null
    private var offlineSpeech: org.vosk.android.SpeechService? = null
    private lateinit var downloadModel: Button
    private val selectedLanguage get() = if (neuralEnabled())
        alertPrefs().getString("gemini-language", Locale.getDefault().toLanguageTag())!!
        else alertPrefs().getString("bliss-language", Locale.getDefault().toLanguageTag())!!
    private val listeningLabel get() = "Listening · " + Locale.forLanguageTag(selectedLanguage).getDisplayName(Locale.getDefault())
    private val speechLanguage get() = GeminiVoice.replyLanguage(selectedLanguage)
    private var speaking = false
    @Volatile private var playbackGeneration = 0
    private val voiceCall = AtomicReference<Call?>()
    private var voicePending = false
    private var neuralGreetingStarted = false
    private var outgoingStarted = false
    private var queuedSpeech: String? = null
    private var pendingId: String? = null
    private var handsFree = false
    private var active = false
    private val history = ArrayDeque<JSONObject>()
    private lateinit var alert: String
    private lateinit var reply: EditText
    private lateinit var status: TextView
    private lateinit var send: Button
    private lateinit var approve: Button
    private lateinit var dismissProposal: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        alert = intent.getStringExtra("text").orEmpty()
        getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra("notification",-1))
        val outgoing = intent.getBooleanExtra("outgoing",false)
        handsFree = outgoing
        val heading = TextView(this).apply {
            text = "Bliss"
            textSize = 34f
            gravity = android.view.Gravity.CENTER
            setTextColor(0xffe4f1ed.toInt())
        }
        val avatar = TextView(this).apply {
            text = "B"
            textSize = 45f
            gravity = android.view.Gravity.CENTER
            setTextColor(0xff12312d.toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xff8adfc9.toInt())
            }
        }
        status = TextView(this).apply {
            textSize = 17f
            gravity = android.view.Gravity.CENTER
            setTextColor(0xffe4f1ed.toInt())
            text = if (outgoing) "Calling Bliss…" else alert.ifBlank { "Voice greeting unavailable" }
        }
        reply = EditText(this).apply {
            hint = "Reply, e.g. lower the room temperature"
            setTextColor(0xffe4f1ed.toInt())
            setHintTextColor(0xffafc7c0.toInt())
            minHeight = (56 * resources.displayMetrics.density).toInt()
            filters = arrayOf(android.text.InputFilter.LengthFilter(450))
        }
        send = Button(this).apply { text = "Send reply"; setOnClickListener { sendReply() } }
        approve = Button(this).apply {
            text = "Approve change"
            visibility = android.view.View.GONE
            setOnClickListener { pendingId?.let { approveTarget(it) } }
        }
        dismissProposal = Button(this).apply {
            text = "Dismiss proposal"
            visibility = android.view.View.GONE
            setOnClickListener { clearProposal(); status.text = "Proposal dismissed." }
        }
        downloadModel = Button(this).apply {
            text = "Download offline speech (about 40 MB)"
            visibility = android.view.View.GONE
            setOnClickListener {
                isEnabled = false
                status.text = "Downloading the speech model…"
                Thread {
                    val result = runCatching { OfflineSpeechModel.download(applicationContext,speechLanguage) }
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        isEnabled = true
                        if (result.isSuccess) {
                            visibility = android.view.View.GONE
                            status.text = "Offline speech is ready. Tap Speak reply."
                        } else status.text = "Speech model download failed. Check your connection and try again."
                    }
                }.start()
            }
        }
        val voice = Button(this).apply { text = "Speak reply"; setOnClickListener { listenForReply() } }
        val automatic = android.widget.Switch(this).apply {
            text = "Hands-free"
            setTextColor(0xffe4f1ed.toInt())
            isChecked = handsFree
            setOnCheckedChangeListener { _, enabled ->
                handsFree = enabled
                if (enabled && !voicePending && speech?.isSpeaking != true && send.isEnabled && pendingId == null) listenForReply()
                if (!enabled) stopListening()
            }
        }
        val close = Button(this).apply {
            text = "End call"
            backgroundTintList = android.content.res.ColorStateList.valueOf(0xffbc354c.toInt())
            setTextColor(android.graphics.Color.WHITE)
            setOnClickListener { finish() }
        }
        val keyboard = Button(this).apply {
            text = "Type"
            setOnClickListener {
                val show = reply.visibility != android.view.View.VISIBLE
                reply.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
                send.visibility = reply.visibility
                if (show) {
                    stopListening()
                    reply.requestFocus()
                    getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        .showSoftInput(reply,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        reply.visibility = android.view.View.GONE
        send.visibility = android.view.View.GONE
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            listOf(voice,keyboard,close).forEach {
                addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xff111e1c.toInt())
            setPadding(dp(24),dp(24),dp(24),dp(24))
        }
        listOf(voice, keyboard, send, approve, dismissProposal, downloadModel).forEach {
            it.backgroundTintList = android.content.res.ColorStateList.valueOf(0xff254b42.toInt())
            it.setTextColor(0xffe4f1ed.toInt())
            it.minHeight = dp(48)
            it.isAllCaps = false
        }
        val avatarLayout = LinearLayout.LayoutParams(dp(100),dp(100)).apply { bottomMargin = dp(14) }
        val face = resources.getFont(R.font.inter)
        listOf(heading, status, reply, send, approve, dismissProposal, downloadModel, voice, automatic, close, keyboard).forEach {
            it.typeface = face
        }
        panel.addView(avatar,avatarLayout)
        listOf(heading,status,controls,automatic,downloadModel,approve,dismissProposal,reply,send).forEach { view ->
            panel.addView(view,LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(10) })
        }
        setContentView(ScrollView(this).apply { isFillViewport = true; addView(panel) })
        speech = TextToSpeech(this) { result ->
            val engine = speech
            if (result == TextToSpeech.SUCCESS && engine != null) {
                val offline = engine.offlineVoices()
                val savedVoice = alertPrefs().getString("bliss-voice",null)
                val selected = offline.firstOrNull { it.name == savedVoice } ?: offline.firstOrNull()
                if (selected != null) {
                    engine.voice = selected
                    if (!neuralEnabled()) alertPrefs().edit().putString("bliss-language", selected.locale.toLanguageTag()).apply()
                    engine.setSpeechRate(0.94f)
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) = Unit
                        override fun onError(id: String?) = Unit
                        override fun onDone(id: String?) {
                            runOnUiThread { if (active && handsFree && send.isEnabled && pendingId == null) listenForReply() }
                        }
                    })
                    speaking = true
                    val next = queuedSpeech ?: if (!outgoing) alert else ""
                    queuedSpeech = null
                    if (active && next.isNotBlank() && !neuralEnabled()) speak(next)
                }
            }
        }
    }

    private fun neuralEnabled(): Boolean =
        alertPrefs().getString("bliss-voice-mode","offline") == "gemini"

    private fun stopVoice() {
        synchronized(voiceCall) {
            playbackGeneration++
            voiceCall.getAndSet(null)?.cancel()
        }
        voicePending = false
        speech?.stop()
    }

    private fun speak(text: String) {
        if (!active || text.isBlank()) return
        if (!neuralEnabled()) {
            if (speaking) speech?.speak(text,TextToSpeech.QUEUE_FLUSH,null,"toonshift-alert")
            else queuedSpeech = text
            return
        }
        stopVoice()
        voicePending = true
        val generation = playbackGeneration
        val context = applicationContext
        Thread {
            val audio = runCatching {
                val key = context.geminiVault().load().single().token
                val language = alertPrefs().getString("gemini-language", "nl-NL")!!
                val selected = alertPrefs().getString("gemini-voice", "Kore")!!
                if (playbackGeneration != generation) return@Thread
                val call = GeminiVoice.audio(key, text, selected, language)
                synchronized(voiceCall) {
                    if (playbackGeneration != generation) return@Thread
                    voiceCall.set(call)
                }
                try {
                    val response = GeminiVoice.json(call)
                    val audio = GeminiVoice.audioData(response)
                    val decoded = android.util.Base64.decode(audio.data, android.util.Base64.DEFAULT)
                    val pcm = GeminiVoice.pcm(decoded, audio.mimeType)
                    playPcm(okio.Buffer().write(pcm.bytes), generation, pcm.rate, pcm.channels)
                } finally {
                    voiceCall.compareAndSet(call, null)
                }
                Unit
            }
            runOnUiThread {
                if (!active || playbackGeneration != generation) return@runOnUiThread
                voicePending = false
                if (audio.isFailure) fallbackVoice(audio.exceptionOrNull()) else voiceFinished()
            }
        }.start()
    }

    private fun neuralLoudness(session: Int): LoudnessEnhancer? =
        runCatching {
            val effect = LoudnessEnhancer(session)
            try {
                effect.setTargetGain(600)
                check(effect.setEnabled(true) == android.media.audiofx.AudioEffect.SUCCESS)
                effect
            } catch (error: Exception) {
                effect.release()
                throw error
            }
        }.getOrNull()

    private fun playPcm(source: okio.BufferedSource, generation: Int, rate: Int, channelCount: Int) {
        val channels = if (channelCount == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val capacity = AudioTrack.getMinBufferSize(rate, channels, encoding)
        check(capacity > 0)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                .setChannelMask(channels).setEncoding(encoding).build())
            .setBufferSizeInBytes(capacity)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        val boost = neuralLoudness(track.audioSessionId)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                track.setStartThresholdInFrames(minOf(track.bufferSizeInFrames, rate / 25))
            }
            val bytes = ByteArray(4096)
            val frameSize = 2 * channelCount
            var carry = 0
            var total = 0
            var written = 0
            while (playbackGeneration == generation) {
                val count = source.read(bytes, carry, bytes.size - carry)
                if (count == -1) break
                total += count
                check(total <= 8 * 1024 * 1024)
                val available = count + carry
                val aligned = available - available % frameSize
                if (written == 0 && aligned > 0) track.play()
                var offset = 0
                while (offset < aligned && playbackGeneration == generation) {
                    val size = track.write(bytes, offset, aligned - offset, AudioTrack.WRITE_BLOCKING)
                    check(size > 0 && size % frameSize == 0)
                    offset += size
                    written += size
                }
                carry = available - aligned
                if (carry > 0) bytes.copyInto(bytes, 0, aligned, available)
            }
            if (playbackGeneration != generation) return
            check(written > 0 && carry == 0)
            val deadline = android.os.SystemClock.elapsedRealtime() + 3000
            while (playbackGeneration == generation && track.playbackHeadPosition < written / (2 * channelCount)) {
                check(android.os.SystemClock.elapsedRealtime() < deadline)
                Thread.sleep(20)
            }
        } finally {
            boost?.release()
            track.release()
        }
    }

    private fun voiceFinished() {
        if (active && handsFree && send.isEnabled && pendingId == null) listenForReply()
    }

    private fun fallbackVoice(error: Throwable?) {
        if (!active) return
        val detail = if (error is IllegalStateException) error.message.orEmpty()
            else "Check your connection and Gemini voice settings."
        status.text = status.text.toString() + "\n\nSpeech stopped. " + detail +
            "\nTap Speak reply to continue, or choose the on-device voice in Settings."
        // Keep the failure visible. Restarting hands-free listening replaces status immediately.
    }

    private fun listenForReply() {
        if (!active || !send.isEnabled || pendingId != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
            return
        }
        stopVoice()
        stopListening()
        if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            startOfflineReply()
            return
        }
        recognizer?.destroy()
        val local = runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(this) }.getOrElse {
            startOfflineReply()
            return
        }
        recognizer = local
        local.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { status.text = listeningLabel }
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                acceptTranscript(text)
            }
            override fun onError(error: Int) {
                if (recognizer !== local || !active || error == SpeechRecognizer.ERROR_CLIENT) return
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    status.text = "No speech recognized. Tap Speak reply to try again."
                else startOfflineReply()
            }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        local.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE,selectedLanguage)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,true))
    }

    private fun acceptTranscript(text: String?) {
        if (!active) return
        if (text.isNullOrBlank()) {
            status.text = "No speech recognized. Try again or type a reply."
            return
        }
        reply.setText(text.take(450))
        if (handsFree && send.isEnabled && pendingId == null) sendReply()
        else status.text = "Review the text and tap Send reply."
    }

    private fun stopListening() {
        recognizer?.cancel()
        offlineSpeech?.cancel()
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun startOfflineReply() {
        if (!OfflineSpeechModel.supports(speechLanguage)) {
            downloadModel.visibility = android.view.View.GONE
            status.text = "On-device recognition is unavailable for " +
                Locale.forLanguageTag(selectedLanguage).getDisplayName(Locale.getDefault()) +
                ". Install that language in Android speech settings, or type a reply."
            return
        }
        val modelPath = OfflineSpeechModel.installed(this,speechLanguage)
        if (modelPath == null) {
            downloadModel.visibility = android.view.View.VISIBLE
            status.text = "Android offline speech is unavailable for this language. Download the local speech model or type a reply."
            return
        }
        recognizer?.destroy()
        recognizer = null
        offlineSpeech?.shutdown()
        offlineRecognizer?.close()
        offlineSpeech = null
        offlineRecognizer = null
        try {
            if (offlineModelLanguage != speechLanguage) {
                offlineModel?.close()
                offlineModel = null
                offlineModelLanguage = speechLanguage
            }
            val model = offlineModel ?: org.vosk.Model(modelPath.absolutePath).also { offlineModel = it }
            val decoder = org.vosk.Recognizer(model,16_000f).also { offlineRecognizer = it }
            val service = org.vosk.android.SpeechService(decoder,16_000f).also { offlineSpeech = it }
            val listener = object : org.vosk.android.RecognitionListener {
                private var finished = false
                private fun accept(hypothesis: String?) {
                    if (finished || offlineSpeech !== service || !active) return
                    val text = runCatching { JSONObject(hypothesis.orEmpty()).optString("text") }.getOrNull()
                    if (text.isNullOrBlank()) return
                    finished = true
                    service.cancel()
                    acceptTranscript(text)
                }
                override fun onPartialResult(hypothesis: String?) = Unit
                override fun onResult(hypothesis: String?) = accept(hypothesis)
                override fun onFinalResult(hypothesis: String?) = accept(hypothesis)
                override fun onError(exception: Exception?) {
                    if (offlineSpeech === service && active) status.text = "Could not start offline recognition."
                }
                override fun onTimeout() {
                    if (!finished && offlineSpeech === service && active) status.text = "No speech recognized. Tap Speak reply again."
                }
            }
            if (service.startListening(listener,12_000)) status.text = listeningLabel + " · offline"
        } catch (_: Exception) {
            status.text = "Could not start offline recognition. You can type a reply."
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode,permissions,results)
        if (requestCode == 2 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) listenForReply()
    }

    private fun clearProposal() {
        pendingId = null
        approve.visibility = android.view.View.GONE
        dismissProposal.visibility = android.view.View.GONE
    }

    private fun sendReply() {
        val text = reply.text.toString().trim()
        if (text.isEmpty() || !send.isEnabled || !active) return
        stopListening()
        clearProposal()
        perform("reply", JSONObject().put("question",text)
            .put("alert_context",alert.take(180)).put("language",GeminiVoice.replyLanguage(selectedLanguage))
            .put("history",org.json.JSONArray(history.toList()))) { result ->
            val answer = result.optString("answer")
            if (result.optBoolean("generated")) {
                history.addLast(JSONObject().put("role","user").put("text",text))
                history.addLast(JSONObject().put("role","assistant").put("text",answer))
                while (history.size > 6) history.removeFirst()
                reply.text.clear()
            }
            val proposed = result.optJSONObject("proposal")
            if (proposed == null) {
                status.text = answer
                if (result.optBoolean("generated")) speak(answer)
            } else {
                pendingId = proposed.getString("id")
                val before = degrees(proposed.getInt("current_centi_celsius"))
                val target = degrees(proposed.getInt("target_centi_celsius"))
                val change = "Change room target from $before to $target?"
                status.text = "$answer\n\n$change"
                approve.visibility = android.view.View.VISIBLE
                dismissProposal.visibility = android.view.View.VISIBLE
                if (result.optBoolean("generated")) speak(answer)
            }
        }
    }

    private fun degrees(value: Int) = java.text.NumberFormat.getNumberInstance().format(value / 100.0) + " °C"

    private fun approveTarget(id: String) {
        if (getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) {
            status.text = "Unlock your phone to approve the room target."
            return
        }
        clearProposal()
        perform("approve", JSONObject().put("id",id)) { result ->
            val actual = result.optInt("actual_centi_celsius",0)
            val message = when {
                result.optBoolean("grant_rejected") -> "The Toon rejected control access."
                result.optBoolean("confirmed") -> "Toon confirmed ${degrees(actual)}."
                actual > 0 -> "Change unconfirmed. Toon reports ${degrees(actual)}."
                else -> "The Toon could not confirm the change."
            }
            status.text = message

        }
    }

    private fun perform(action: String, data: JSONObject, onSuccess: (JSONObject) -> Unit) {
        send.isEnabled = false
        status.text = if (action == "reply") "Waiting for your NAS…" else "Checking the Toon…"
        Thread {
            val result = runCatching {
                val connections = savedNasConnections()
                val current = alertPrefs().getString("last-reachable-address",null)
                val saved = connections.firstOrNull { it.host == current } ?: connections.first()
                val config = AlertConfig(saved.host,saved.token,saved.pin)
                val endpoint = requireNotNull(config.url.toHttpUrl().resolve("api/v1/phone/$action"))
                val request = Request.Builder().url(endpoint).header("Authorization","Bearer ${config.key}")
                    .post(data.toString().toRequestBody("application/json".toMediaType())).build()
                config.client().newBuilder().callTimeout(58,TimeUnit.SECONDS).readTimeout(55,TimeUnit.SECONDS).build()
                    .newCall(request).execute().use { response ->
                        val message = when (response.code) {
                            401 -> "Phone access expired. Pair again from the NAS dashboard."
                            403 -> "Allow phone replies from the NAS dashboard."
                            409, 410 -> "The target changed or the proposal expired. Send a fresh reply."
                            429 -> "The NAS daily AI allowance is used. Check Settings in the ToonShift Home dashboard for the count and reset time."
                            503 -> "DeepSeek is disabled or unavailable. Check the NAS dashboard."
                            else -> "The NAS could not complete the request."
                        }
                        if (!response.isSuccessful) throw IllegalStateException(message)
                        JSONObject(response.body?.string().orEmpty())
                    }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                send.isEnabled = true
                result.fold(
                    onSuccess = onSuccess,
                    onFailure = { error ->
                        status.text = if (error is IllegalStateException) error.message
                            else "Cannot reach the NAS. Check Tailscale."
                    })
            }
        }.start()
    }
    override fun onResume() {
        super.onResume()
        active = true
        if (intent.getBooleanExtra("outgoing",false) && !outgoingStarted) {
            outgoingStarted = true
            val language = GeminiVoice.replyLanguage(selectedLanguage)
            perform("reply",JSONObject()
                .put("question","I just called you. Answer the call with a short greeting and invite me to speak. Do not read out the dashboard or propose any action.")
                .put("language",language)) { result ->
                val greeting = result.optString("answer")
                status.text = greeting
                if (result.optBoolean("generated")) speak(greeting)
            }
        } else if (neuralEnabled() && alert.isNotBlank() && !neuralGreetingStarted) {
            neuralGreetingStarted = true
            speak(alert)
        }
    }

    override fun onPause() {
        active = false
        stopListening()
        stopVoice()
        super.onPause()
    }
    override fun onDestroy() {
        recognizer?.destroy()
        offlineSpeech?.shutdown()
        offlineRecognizer?.close()
        offlineModel?.close()
        speech?.shutdown()
        super.onDestroy()
    }
}
