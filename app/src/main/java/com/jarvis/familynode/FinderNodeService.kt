package com.jarvis.familynode

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.abs

class FinderNodeService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val torchHandler = Handler(Looper.getMainLooper())

    @Volatile private var isListening = false
    @Volatile private var isRelayPolling = false
    @Volatile private var isRinging = false

    private var socket: DatagramSocket? = null
    private var listenThread: Thread? = null
    private var relayThread: Thread? = null
    @Volatile private var activeRelayConn: HttpURLConnection? = null

    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaPlayer: MediaPlayer? = null
    private var originalAlarmVolume: Int? = null
    private var backCameraId: String? = null
    private var torchOn = false

    private val recentNonces = ArrayDeque<String>()
    private val nonceLock = Any()

    private val autoStopRunnable = Runnable { stopRinging() }

    private val torchBlinkRunnable = object : Runnable {
        override fun run() {
            if (!isRinging) {
                setTorchSafe(false)
                return
            }
            torchOn = !torchOn
            setTorchSafe(torchOn)
            torchHandler.postDelayed(this, 350L)
        }
    }

    companion object {
        private const val TAG = "FinderNodeService"
        private const val CHANNEL_SERVICE_ID = "family_node_service_channel"
        private const val CHANNEL_ALARM_ID = "family_node_alarm_channel"
        private const val NOTIF_SERVICE_ID = 301
        private const val NOTIF_ALARM_ID = 302
        private const val AUTO_STOP_MS = 90_000L
        private const val MAX_RECENT_NONCES = 64
        private const val MAX_CMD_AGE_SEC = 90L

        private const val RELAY_POLL_INTERVAL_MS = 4000L
        private const val RELAY_FAST_POLL_MS = 500L
        private const val HTTP_CONNECT_TIMEOUT_MS = 5000
        private const val HTTP_READ_TIMEOUT_MS = 6000

        const val ACTION_START = "com.jarvis.familynode.ACTION_START"
        const val ACTION_STOP_ALARM = "com.jarvis.familynode.ACTION_STOP_ALARM"
        const val ACTION_DISABLE_NODE = "com.jarvis.familynode.ACTION_DISABLE_NODE"
        const val ACTION_TEST_ALARM = "com.jarvis.familynode.ACTION_TEST_ALARM"

        @Volatile var onAlarmStoppedCallback: (() -> Unit)? = null
        @Volatile var isServiceRunning: Boolean = false
            private set

        fun startService(context: Context) {
            val intent = Intent(context, FinderNodeService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopAlarm(context: Context) {
            val intent = Intent(context, FinderNodeService::class.java).apply {
                action = ACTION_STOP_ALARM
            }
            context.startService(intent)
        }

        fun testAlarm(context: Context) {
            val intent = Intent(context, FinderNodeService::class.java).apply {
                action = ACTION_TEST_ALARM
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun disableNode(context: Context) {
            FinderNodePrefs.setEnabled(context, false)
            val intent = Intent(context, FinderNodeService::class.java).apply {
                action = ACTION_DISABLE_NODE
            }
            context.startService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        createNotificationChannels()
        startAsForeground()
        acquireMulticastLock()
        startUdpListener()
        startRelayPoller()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ALARM -> {
                stopRinging()
                if (!FinderNodePrefs.isEnabled(this)) {
                    shutdownService()
                    return START_NOT_STICKY
                }
            }
            ACTION_DISABLE_NODE -> {
                FinderNodePrefs.setEnabled(this, false)
                stopRinging()
                shutdownService()
                return START_NOT_STICKY
            }
            ACTION_TEST_ALARM -> {
                startAsForeground()
                startRinging(isTest = true)
            }
            else -> {
                if (!FinderNodePrefs.isEnabled(this) || FinderNodePrefs.getPairCode(this).length < 4) {
                    shutdownService()
                    return START_NOT_STICKY
                }
                startAsForeground()
                if (!isListening) startUdpListener()
                if (!isRelayPolling) startRelayPoller()
            }
        }
        return START_STICKY
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SERVICE_ID,
                "Status Siaga Cari HP Rumah",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Menjaga HP bisa dibunyikan saat terselip (tanpa mic/GPS)."
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALARM_ID,
                "Alarm Cari Perangkat",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Menampilkan tombol matikan alarm saat HP dipanggil."
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    private fun startAsForeground() {
        val openAppPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val disablePi = PendingIntent.getService(
            this, 1,
            Intent(this, FinderNodeService::class.java).apply { action = ACTION_DISABLE_NODE },
            PendingIntent.FLAG_IMMUTABLE
        )
        val name = FinderNodePrefs.getDeviceName(this).ifEmpty { "HP Keluarga" }
        val modeText = if (FinderNodePrefs.isValidRelayUrl(FinderNodePrefs.getRelayUrl(this))) {
            "Siaga Wi-Fi & internet (tanpa mic atau GPS)."
        } else {
            "Siaga alarm Wi-Fi rumah (tanpa mic atau GPS)."
        }
        val notif = NotificationCompat.Builder(this, CHANNEL_SERVICE_ID)
            .setContentTitle("Family Finder Aktif • $name")
            .setContentText(modeText)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentIntent(openAppPi)
            .addAction(0, "Matikan", disablePi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_SERVICE_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIF_SERVICE_ID, notif)
        }
    }

    private fun acquireMulticastLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wm.createMulticastLock("FamilyFinderNodeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gagal mengaktifkan MulticastLock: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    // ==================== JALUR 1: UDP LOKAL ====================

    private fun startUdpListener() {
        if (isListening) return
        isListening = true
        listenThread = Thread {
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(FinderNodePrefs.UDP_PORT))
                }
                val buf = ByteArray(2048)
                while (isListening) {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket?.receive(pkt) ?: break
                    val jsonStr = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val pairCode = FinderNodePrefs.getPairCode(this)
                    val myId = FinderNodePrefs.getDeviceId(this)
                    val myName = FinderNodePrefs.getDeviceName(this).ifEmpty { myId }
                    handleVerifiedPayload(
                        jsonStr = jsonStr,
                        source = "UDP",
                        pairCode = pairCode,
                        myId = myId,
                        myName = myName,
                        udpPacket = pkt,
                        relayUrl = "",
                        relayChannelId = "",
                        relayAuthToken = ""
                    )
                }
            } catch (e: Exception) {
                if (isListening) Log.e(TAG, "Error UDP listener: ${e.message}")
            } finally {
                isListening = false
                try { socket?.close() } catch (_: Exception) {}
                socket = null
            }
        }.apply {
            name = "FamilyFinderUdpListener"
            isDaemon = true
            start()
        }
    }

    // ==================== JALUR 2: HTTPS RELAY POLLING ====================

    private fun startRelayPoller() {
        if (isRelayPolling) return
        isRelayPolling = true
        relayThread = Thread {
            var backoffMs = 5000L
            while (isRelayPolling) {
                val enabled = FinderNodePrefs.isEnabled(this)
                val pairCode = FinderNodePrefs.getPairCode(this)
                val relayUrl = FinderNodePrefs.getRelayUrl(this)
                if (!enabled || pairCode.length < 4 || !FinderNodePrefs.isValidRelayUrl(relayUrl)) {
                    sleepQuietly(3000L)
                    continue
                }

                val myId = FinderNodePrefs.getDeviceId(this)
                val myName = FinderNodePrefs.getDeviceName(this).ifEmpty { myId }
                val authToken = FinderNodePrefs.getRelayToken(this)
                val channelId = FinderNodePrefs.makeChannelId(pairCode, myId)

                val gotCommand = try {
                    val cmdJson = httpGetRelay("$relayUrl/api/cmd/$channelId", authToken)
                    backoffMs = 5000L
                    if (cmdJson != null) {
                        handleVerifiedPayload(
                            jsonStr = cmdJson,
                            source = "RELAY",
                            pairCode = pairCode,
                            myId = myId,
                            myName = myName,
                            udpPacket = null,
                            relayUrl = relayUrl,
                            relayChannelId = channelId,
                            relayAuthToken = authToken
                        )
                        true
                    } else {
                        false
                    }
                } catch (e: Exception) {
                    if (isRelayPolling) {
                        Log.w(TAG, "Relay poll gagal (${e.javaClass.simpleName}): ${e.message}")
                    }
                    sleepQuietly(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                    continue
                }

                sleepQuietly(if (gotCommand) RELAY_FAST_POLL_MS else RELAY_POLL_INTERVAL_MS)
            }
            isRelayPolling = false
        }.apply {
            name = "FamilyFinderRelayPoller"
            isDaemon = true
            start()
        }
    }

    private fun stopRelayPoller() {
        isRelayPolling = false
        val conn = activeRelayConn
        activeRelayConn = null
        if (conn != null) {
            Thread {
                try { conn.disconnect() } catch (_: Exception) {}
            }.start()
        }
        try { relayThread?.interrupt() } catch (_: Exception) {}
        relayThread = null
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    private fun httpGetRelay(urlStr: String, authToken: String): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection)
        activeRelayConn = conn
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = HTTP_CONNECT_TIMEOUT_MS
            conn.readTimeout = HTTP_READ_TIMEOUT_MS
            if (authToken.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $authToken")
            }
            when (conn.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                }
                else -> {
                    try { conn.errorStream?.close() } catch (_: Exception) {}
                    null
                }
            }
        } finally {
            if (activeRelayConn === conn) activeRelayConn = null
            conn.disconnect()
        }
    }

    private fun httpPostRelay(urlStr: String, body: String, authToken: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val conn = (URL(urlStr).openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = HTTP_CONNECT_TIMEOUT_MS
            conn.readTimeout = HTTP_READ_TIMEOUT_MS
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            if (authToken.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $authToken")
            }
            conn.outputStream.use { os ->
                os.write(bytes)
                os.flush()
            }
            val code = conn.responseCode
            try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.close()
            } catch (_: Exception) {
            }
        } finally {
            conn.disconnect()
        }
    }

    // ==================== VERIFIKASI & EKSEKUSI PERINTAH ====================

    private fun handleVerifiedPayload(
        jsonStr: String,
        source: String,
        pairCode: String,
        myId: String,
        myName: String,
        udpPacket: DatagramPacket?,
        relayUrl: String,
        relayChannelId: String,
        relayAuthToken: String
    ) {
        if (!FinderNodePrefs.isEnabled(this) || pairCode.length < 4) return

        val json = try {
            JSONObject(jsonStr)
        } catch (_: Exception) {
            return
        }

        if (json.optString("type") != "FAMILY_FINDER") return
        val action = json.optString("action").uppercase(Locale.ROOT)
        val rawTarget = json.optString("targetId").trim()
        val nonce = json.optString("nonce").trim()
        val token = json.optString("token").trim()
        val ts = json.optLong("ts", 0L)
        if (action !in setOf("PING", "STOP", "DISCOVER") || nonce.isEmpty() || token.isEmpty() || ts <= 0L) {
            return
        }

        // Abaikan perintah yang sudah kedaluwarsa (> 90 detik)
        val nowSec = System.currentTimeMillis() / 1000L
        if (abs(nowSec - ts) > MAX_CMD_AGE_SEC) {
            Log.w(TAG, "Perintah $source kedaluwarsa (${nowSec - ts}s), diabaikan.")
            return
        }

        val normalizedTarget = if (rawTarget == "*") "*" else FinderNodePrefs.normalizeId(rawTarget)
        if (source == "RELAY") {
            if (normalizedTarget != myId) return
        } else {
            if (normalizedTarget != "*" && normalizedTarget != myId) return
        }

        val expectedToken = FinderNodePrefs.makeToken(pairCode, action, normalizedTarget, nonce, ts)
        if (!FinderNodePrefs.constantTimeEquals(token, expectedToken)) {
            Log.w(TAG, "Token $source tidak cocok untuk aksi $action")
            return
        }

        // Kirim ACK bertanda tangan + timestamp
        val ackTs = System.currentTimeMillis() / 1000L
        val ackJson = JSONObject().apply {
            put("type", "ACK")
            put("deviceId", myId)
            put("deviceName", myName)
            put("nonce", nonce)
            put("ts", ackTs)
            put("token", FinderNodePrefs.makeToken(pairCode, "ACK", myId, nonce, ackTs))
        }.toString()

        if (source == "UDP" && udpPacket != null) {
            try {
                val bytes = ackJson.toByteArray(Charsets.UTF_8)
                socket?.send(DatagramPacket(bytes, bytes.size, udpPacket.address, udpPacket.port))
            } catch (e: Exception) {
                Log.w(TAG, "Gagal mengirim ACK UDP: ${e.message}")
            }
        } else if (source == "RELAY" && relayUrl.isNotBlank() && relayChannelId.isNotBlank()) {
            try {
                httpPostRelay("$relayUrl/api/ack/$relayChannelId", ackJson, relayAuthToken)
            } catch (e: Exception) {
                Log.w(TAG, "Gagal mengirim ACK relay: ${e.message}")
            }
        }

        val isDuplicate = markNonceSeen("$action|$nonce")
        if (isDuplicate && action == "PING") return

        when (action) {
            "PING" -> mainHandler.post { startRinging(isTest = false) }
            "STOP" -> mainHandler.post { stopRinging() }
            "DISCOVER" -> Unit
        }
    }

    private fun markNonceSeen(key: String): Boolean {
        synchronized(nonceLock) {
            if (recentNonces.contains(key)) return true
            recentNonces.addLast(key)
            while (recentNonces.size > MAX_RECENT_NONCES) {
                recentNonces.removeFirst()
            }
            return false
        }
    }

    // ==================== ALARM, GETAR & SENTER ====================

    private fun startRinging(isTest: Boolean) {
        val wasRinging = isRinging
        isRinging = true
        mainHandler.removeCallbacks(autoStopRunnable)
        mainHandler.postDelayed(autoStopRunnable, AUTO_STOP_MS)

        if (!wasRinging) {
            acquireAlarmWakeLock()
            startAlarmAudio()
            startVibration()
            if (FinderNodePrefs.isUseFlashlight(this)) {
                torchHandler.removeCallbacksAndMessages(null)
                torchHandler.post(torchBlinkRunnable)
            }
        }

        showAlarmNotification(isTest)
        try {
            val intent = Intent(this, RingAlarmActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("IS_TEST", isTest)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Layar alarm ditahan OS; mengandalkan notifikasi full-screen: ${e.message}")
        }
    }

    private fun stopRinging() {
        isRinging = false
        mainHandler.removeCallbacks(autoStopRunnable)
        torchHandler.removeCallbacksAndMessages(null)
        torchOn = false
        setTorchSafe(false)
        stopAlarmAudio()
        stopVibration()
        releaseAlarmWakeLock()
        val nm = getSystemService(NotificationManager::class.java)
        nm.cancel(NOTIF_ALARM_ID)
        onAlarmStoppedCallback?.invoke()
    }

    private fun showAlarmNotification(isTest: Boolean) {
        val fullScreenIntent = Intent(this, RingAlarmActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("IS_TEST", isTest)
        }
        val fullScreenPi = PendingIntent.getActivity(
            this, 10, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 11,
            Intent(this, FinderNodeService::class.java).apply { action = ACTION_STOP_ALARM },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val devName = FinderNodePrefs.getDeviceName(this).ifEmpty { "HP ini" }
        val title = if (isTest) "Tes Alarm • $devName" else "$devName Dipanggil"
        val notif = NotificationCompat.Builder(this, CHANNEL_ALARM_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText("Tekan KETEMU / STOP untuk menghentikan bunyi.")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(fullScreenPi, true)
            .setContentIntent(fullScreenPi)
            .addAction(0, "KETEMU / STOP", stopPi)
            .setOngoing(true)
            .build()

        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ALARM_ID, notif)
    }

    private fun startAlarmAudio() {
        stopAlarmAudio()
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (originalAlarmVolume == null) {
                originalAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
            }
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val targetVol = (maxVol * 0.85f).toInt().coerceAtLeast(1)
            try { am.setStreamVolume(AudioManager.STREAM_ALARM, targetVol, 0) } catch (_: Exception) {}

            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@FinderNodeService, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Gagal memutar alarm: ${e.message}")
        }
    }

    private fun stopAlarmAudio() {
        try { mediaPlayer?.stop() } catch (_: Exception) {}
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        val prevVol = originalAlarmVolume
        if (prevVol != null) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.setStreamVolume(AudioManager.STREAM_ALARM, prevVol, 0)
            } catch (_: Exception) {}
            originalAlarmVolume = null
        }
    }

    private fun startVibration() {
        try {
            val pattern = longArrayOf(0, 500, 300, 500, 300)
            val vib = getVibrator() ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(pattern, 0)
            }
        } catch (_: Exception) {}
    }

    private fun stopVibration() {
        try { getVibrator()?.cancel() } catch (_: Exception) {}
    }

    private fun getVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun setTorchSafe(turnOn: Boolean) {
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            if (backCameraId == null) {
                for (id in cm.cameraIdList) {
                    val chars = cm.getCameraCharacteristics(id)
                    val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    val lens = chars.get(CameraCharacteristics.LENS_FACING)
                    if (hasFlash && lens == CameraCharacteristics.LENS_FACING_BACK) {
                        backCameraId = id
                        break
                    }
                }
            }
            backCameraId?.let { cm.setTorchMode(it, turnOn) }
        } catch (_: Exception) {}
    }

    private fun acquireAlarmWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FamilyFinderNode:AlarmLock").apply {
                acquire(AUTO_STOP_MS + 5_000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseAlarmWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
    }

    private fun shutdownService() {
        isListening = false
        stopRelayPoller()
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        releaseMulticastLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isServiceRunning = false
        stopRinging()
        isListening = false
        stopRelayPoller()
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        releaseMulticastLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
