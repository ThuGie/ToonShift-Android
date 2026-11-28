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
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal fun Context.alertVault() = Vault(this, "nas-alert-config", "toonshift-nas-alert-v1")
internal fun Context.alertPrefs() = getSharedPreferences("nas-alert-status", Context.MODE_PRIVATE)

internal const val NAS_LISTENING = "nas-listening-enabled"

internal fun Activity.resumeNasListening() {
    val prefs = alertPrefs()
    if (prefs.contains(NAS_LISTENING) && !prefs.getBoolean(NAS_LISTENING, false)) return
    if (runCatching { alertVault().load().singleOrNull() }.getOrNull() == null) return
    if (!prefs.contains(NAS_LISTENING)) {
        // Carry over existing pairings, including the previous explicit Stop state.
        val enabled = prefs.getString("status", null) != "Alerts are off."
        prefs.edit().putBoolean(NAS_LISTENING, enabled).apply()
        if (!enabled) return
    }
    startForegroundService(Intent(this, NasAlertService::class.java))
}

private fun TextToSpeech.offlineVoices(): List<Voice> =
    voices.orEmpty().filter { !it.isNetworkConnectionRequired &&
        TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features }
        .sortedWith(compareByDescending<Voice> { it.locale == Locale.getDefault() }
            .thenByDescending { it.locale.language == Locale.getDefault().language }
            .thenByDescending { it.locale.language == "en" }
            .thenByDescending { it.quality }.thenBy { it.latency }.thenBy { it.name })

class BlissVoiceActivity : Activity() {
    private var engine: TextToSpeech? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32,32,32,32) }
        val status = TextView(this).apply { text = "Loading offline voices…"; textSize = 18f }
        val options = android.widget.Spinner(this)
        val preview = Button(this).apply { text = "Preview voice"; isEnabled = false }
        val save = Button(this).apply { text = "Use this voice"; isEnabled = false }
        listOf(status,options,preview,save).forEach { panel.addView(it) }
        setContentView(panel)
        engine = TextToSpeech(this) { result ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val tts = engine
                val voices = if (result == TextToSpeech.SUCCESS) tts?.offlineVoices().orEmpty() else emptyList()
                if (tts == null || voices.isEmpty()) {
                    status.text = "No offline voices are installed. Add an offline voice in Android’s text-to-speech settings."
                    return@runOnUiThread
                }
                status.text = "Bliss voice"
                val labels = listOf("Automatic · best match") + voices.map {
                    "${it.locale.getDisplayName(Locale.getDefault())} · ${it.name}"
                }
                options.adapter = android.widget.ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,labels)
                val savedVoice = alertPrefs().getString("bliss-voice",null)
                options.setSelection(voices.indexOfFirst { it.name == savedVoice } + 1)
                preview.isEnabled = true
                save.isEnabled = true
                preview.setOnClickListener {
                    val voice = voices.getOrNull(options.selectedItemPosition - 1) ?: voices.first()
                    tts.voice = voice
                    tts.setSpeechRate(0.94f)
                    val sample = if (voice.locale.language == "nl") "Dit is een voorbeeld van de stem van Bliss."
                        else "This is a preview of the Bliss voice."
                    tts.speak(sample,TextToSpeech.QUEUE_FLUSH,null,"bliss-preview")
                }
                save.setOnClickListener {
                    val selected = voices.getOrNull(options.selectedItemPosition - 1)
                    alertPrefs().edit().putString("bliss-voice",selected?.name).apply()
                    finish()
                }
            }
        }
    }

    override fun onPause() { engine?.stop(); super.onPause() }
    override fun onDestroy() { engine?.shutdown(); super.onDestroy() }
}

internal data class AlertConfig(val url: String, val key: String, val pin: String) {
    fun client(): OkHttpClient {
        val builder = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(8, TimeUnit.SECONDS)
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
        val saved = runCatching { alertVault().load().singleOrNull() }.getOrNull()
        if (saved == null) { stopSelf(); return }
        val config = AlertConfig(saved.host,saved.token,saved.pin)
        val client = config.client()
        val route = config.url.toHttpUrl().resolve("api/v1/phone/alerts") ?: return
        var failures = 0
        var previousNetwork = networkGeneration.get()
        while (!Thread.currentThread().isInterrupted) {
            networkWake.drainPermits()
            val network = networkGeneration.get()
            if (network != previousNetwork) {
                client.connectionPool.evictAll()
                failures = 0
                previousNetwork = network
            }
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
                    alertPrefs().edit().putLong("last-check",System.currentTimeMillis()).apply()
                    val body = JSONObject(response.body?.string().orEmpty())
                    if (network != networkGeneration.get()) return@use
                    val alerts = body.getJSONArray("alerts")
                    val serverTime = body.getLong("server_time")
                    var cursor = alertPrefs().getLong("cursor",0)
                    var cursorTime = alertPrefs().getLong("cursor-time",0)
                    for (index in alerts.length() - 1 downTo 0) {
                        val alert = alerts.getJSONObject(index)
                        val id = alert.getLong("id")
                        val received = alert.getLong("received")
                        if (received < cursorTime || received == cursorTime && id <= cursor) continue
                        if (serverTime - received in 0..120) {
                            alertPrefs().edit().putLong("last-ring",System.currentTimeMillis()).apply()
                            if (notificationIssue() == null) ring(alert)
                            else break
                        }
                        cursor = id
                        cursorTime = received
                    }
                    alertPrefs().edit().putLong("cursor",cursor).putLong("cursor-time",cursorTime).apply()
                }
                failures = 0
                updateConnection(notificationIssue() ?: "Connected. Listening for home alerts.")
            } catch (_: Exception) {
                if (network != networkGeneration.get()) continue
                failures = (failures + 1).coerceAtMost(5)
                updateConnection(if (authRejected)
                    "NAS rejected access. Retrying; check the pairing if this continues."
                    else "NAS unavailable. Retrying automatically.")
            } finally {
                alertCall.compareAndSet(call, null)
            }
            try { networkWake.tryAcquire(10L + 5L * failures, TimeUnit.SECONDS) }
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

    private fun ring(alert: JSONObject) {
        val id = (alert.getLong("id") % 100000).toInt() + 20000
        val rule = alert.getString("rule")
        if (rule !in setOf("electricity_high", "gas_high", "heat_away", "test_ring")) return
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
        manager.notify(id,builder.build().apply { flags = flags or Notification.FLAG_INSISTENT })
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

class NasDeclineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra("notification",-1))
    }
}

class NasAlertAnswerActivity : Activity() {
    private var speech: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var offlineModel: org.vosk.Model? = null
    private var offlineRecognizer: org.vosk.Recognizer? = null
    private var offlineSpeech: org.vosk.android.SpeechService? = null
    private lateinit var downloadModel: Button
    private val speechLanguage get() = Locale.getDefault().language
    private var speaking = false
    private var voicePlayer: android.media.MediaPlayer? = null
    private var voiceBoost: LoudnessEnhancer? = null
    private var voiceFile: java.io.File? = null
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
            setTextColor(0xffedf5ff.toInt())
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
        val note = TextView(this).apply {
            text = "TOONSHIFT HOME"
            textSize = 12f
            letterSpacing = 0.16f
            gravity = android.view.Gravity.CENTER
            setTextColor(0xffa7bfd6.toInt())
        }
        status = TextView(this).apply {
            textSize = 17f
            gravity = android.view.Gravity.CENTER
            setTextColor(0xffd5e4f5.toInt())
            text = if (outgoing) "Calling Bliss…" else alert.ifBlank { "Voice greeting unavailable" }
        }
        reply = EditText(this).apply {
            hint = "Reply, e.g. lower the room temperature"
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
            isChecked = handsFree
            setOnCheckedChangeListener { _, enabled ->
                handsFree = enabled
                if (enabled && !voicePending && voicePlayer == null && speech?.isSpeaking != true && send.isEnabled && pendingId == null) listenForReply()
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
            gravity = android.view.Gravity.CENTER
            listOf(voice,keyboard,close).forEach { addView(it) }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xff0e1726.toInt())
            setPadding(dp(24),dp(44),dp(24),dp(24))
        }
        val avatarLayout = LinearLayout.LayoutParams(dp(100),dp(100)).apply { bottomMargin = dp(14) }
        panel.addView(avatar,avatarLayout)
        listOf(note,heading,status,controls,automatic,downloadModel,approve,dismissProposal,reply,send).forEach { view ->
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
        alertPrefs().getString("bliss-voice-mode","offline") in setOf("stella", "tide")

    private fun stopVoice() {
        synchronized(voiceCall) {
            playbackGeneration++
            voiceCall.getAndSet(null)?.cancel()
        }
        voicePending = false
        voiceBoost?.release()
        voiceBoost = null
        voicePlayer?.release()
        voicePlayer = null
        voiceFile?.delete()
        voiceFile = null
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
        val voice = alertPrefs().getString("bliss-voice-mode","stella")
        val context = applicationContext
        Thread {
            val audio = runCatching {
                val saved = context.alertVault().load().single()
                val config = AlertConfig(saved.host,saved.token,saved.pin)
                val url = requireNotNull(config.url.toHttpUrl().resolve("api/v1/phone/voice"))
                val data = JSONObject().put("text",text.take(1100)).put("voice",voice).put("stream_pcm",true)
                val request = Request.Builder().url(url).header("Authorization","Bearer ${config.key}")
                    .post(data.toString().toRequestBody("application/json".toMediaType())).build()
                val call = config.client().newBuilder()
                    .callTimeout(45,TimeUnit.SECONDS).readTimeout(27,TimeUnit.SECONDS).build()
                    .newCall(request)
                synchronized(voiceCall) {
                    if (playbackGeneration != generation) return@Thread
                    voiceCall.set(call)
                }
                try {
                    if (playbackGeneration != generation) return@Thread
                    call.execute().use { response ->
                        check(response.isSuccessful)
                        val source = requireNotNull(response.body).source()
                        if (response.header("X-Bliss-Audio") == "pcm-s16le-24000") {
                            playPcm(source, generation)
                            return@use null
                        }
                        check(response.body?.contentType()?.toString() == "audio/wav")
                        val buffer = okio.Buffer()
                        var total = 0L
                        while (true) {
                            val read = source.read(buffer,8192)
                            if (read == -1L) break
                            total += read
                            require(total <= 8 * 1024 * 1024)
                        }
                        val file = java.io.File.createTempFile("bliss-voice-", ".wav",context.cacheDir)
                        try { file.writeBytes(buffer.readByteArray()) } catch (error: Exception) { file.delete(); throw error }
                        file
                    }
                } finally {
                    voiceCall.compareAndSet(call, null)
                }
            }
            runOnUiThread {
                if (!active || playbackGeneration != generation) {
                    audio.getOrNull()?.delete()
                    return@runOnUiThread
                }
                voicePending = false
                if (audio.isFailure) {
                    fallbackVoice()
                    return@runOnUiThread
                }
                val file = audio.getOrNull()
                if (file == null) {
                    voiceFinished()
                    return@runOnUiThread
                }
                voiceFile = file
                try {
                    val player = android.media.MediaPlayer()
                    voicePlayer = player
                    player.setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    player.setDataSource(file.absolutePath)
                    player.setOnPreparedListener {
                        if (active && voicePlayer === player) {
                            voiceBoost = neuralLoudness(it.audioSessionId)
                            it.start()
                        }
                    }
                    player.setOnCompletionListener {
                        stopVoice()
                        voiceFinished()
                    }
                    player.setOnErrorListener { _, _, _ -> stopVoice(); fallbackVoice(); true }
                    player.prepareAsync()
                } catch (_: Exception) { stopVoice(); fallbackVoice() }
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

    private fun playPcm(source: okio.BufferedSource, generation: Int) {
        val rate = 24_000
        val channels = AudioFormat.CHANNEL_OUT_MONO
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
            var carry = 0
            var total = 0
            var written = 0
            while (playbackGeneration == generation) {
                val count = source.read(bytes, carry, bytes.size - carry)
                if (count == -1) break
                total += count
                check(total <= 8 * 1024 * 1024)
                val available = count + carry
                val aligned = available and 1.inv()
                if (written == 0 && aligned > 0) track.play()
                var offset = 0
                while (offset < aligned && playbackGeneration == generation) {
                    val size = track.write(bytes, offset, aligned - offset, AudioTrack.WRITE_BLOCKING)
                    check(size > 0 && size % 2 == 0)
                    offset += size
                    written += size
                }
                carry = available - aligned
                if (carry == 1) bytes[0] = bytes[aligned]
            }
            if (playbackGeneration != generation) return
            check(written > 0 && carry == 0)
            val deadline = android.os.SystemClock.elapsedRealtime() + 3000
            while (playbackGeneration == generation && track.playbackHeadPosition < written / 2) {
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

    private fun fallbackVoice() {
        if (!active) return
        status.text = status.text.toString() + "\nNeural audio unavailable. You can read the reply on screen."
        voiceFinished()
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
            override fun onReadyForSpeech(params: Bundle?) { status.text = "Listening…" }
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
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE,Locale.getDefault().toLanguageTag())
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
            if (service.startListening(listener,12_000)) status.text = "Listening offline…"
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
            .put("alert_context",alert.take(180)).put("language",if (neuralEnabled()) "en" else Locale.getDefault().language)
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
                val saved = alertVault().load().single()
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
            val language = if (neuralEnabled()) "en" else Locale.getDefault().language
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
