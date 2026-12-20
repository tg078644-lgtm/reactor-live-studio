package com.castforge.studio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.sources.audio.InternalAudioSource
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.encoder.input.sources.video.Camera2Source
import com.pedro.encoder.input.sources.video.NoVideoSource
import com.pedro.encoder.input.sources.video.ScreenSource
import com.pedro.library.generic.GenericStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.pow

/**
 * Real hardware-accelerated RTMP/RTMPS Foreground Streaming Service powered by RootEncoder.
 *
 * Key behavior:
 *  - Uses real GenericStream + ScreenSource + InternalAudioSource (Android 10+ AudioPlaybackCapture)
 *    so ONLY internal device/app audio is streamed by default (zero mic/speaker bleed).
 *  - Normalizes YouTube Live ingest URLs (fixes missing 's' in a.rtmps.youtube.com, adds :443,
 *    ensures /live2 path, trims whitespace, handles full URL pasted into key box).
 *  - Automatically tries RTMP port 1935 fallback once if YouTube RTMPS TLS fails.
 *  - Broadcasts real ConnectChecker status, bitrate, and errorMessage back to the UI.
 */
class StreamingForegroundService : Service(), ConnectChecker {

    data class RtmpTarget(
        val id: String,
        val platform: String,
        val url: String,
        val streamKey: String,
        val endpointUrl: String,
        @Volatile var connected: Boolean = false,
        @Volatile var reconnectAttempt: Int = 0,
        @Volatile var triedPlainRtmpFallback: Boolean = false
    )

    private val scheduler = Executors.newScheduledThreadPool(2)
    private val streamingActive = AtomicBoolean(false)
    private val reconnectingActive = AtomicBoolean(false)

    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaProjection: MediaProjection? = null
    private var genericStream: GenericStream? = null

    private var telemetryTask: ScheduledFuture<*>? = null
    private var startTimeMs: Long = 0L

    private val activeTargets = CopyOnWriteArrayList<RtmpTarget>()
    private var currentPrimaryTarget: RtmpTarget? = null

    @Volatile private var micMuted = true // Internal audio ONLY by default
    @Volatile private var gameMuted = false
    @Volatile private var currentStatus = "idle"
    @Volatile private var lastErrorMessage = ""
    @Volatile private var liveBitrateKbps = 0

    private var videoWidth = 1280
    private var videoHeight = 720
    private var videoFps = 30
    private var videoBitrateKbps = 3500
    private var audioBitrateKbps = 128
    private var recordLocalMp4 = false
    private var offlineRecordOnly = false
    private var disconnectProtectionEnabled = true
    private var currentSourceMode = "screen"
    private var isRecordingActive = false
    private var activeOutputMp4Path: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runCatching { createNotificationChannel() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ACTION_START -> handleStart(intent)
                ACTION_STOP -> handleStop()
                ACTION_UPDATE_SCENE -> Unit
                ACTION_SET_SOURCE_MODE -> {
                    currentSourceMode = intent.getStringExtra(EXTRA_SOURCE_MODE) ?: currentSourceMode
                }
                ACTION_AUDIO_MIX -> {
                    val nextMicMuted = intent.getBooleanExtra("micMuted", micMuted)
                    val nextGameMuted = intent.getBooleanExtra("gameMuted", gameMuted)
                    val changed = (nextMicMuted != micMuted) || (nextGameMuted != gameMuted)
                    micMuted = nextMicMuted
                    gameMuted = nextGameMuted
                    if (changed && streamingActive.get()) {
                        applyAudioSourceForCurrentMuteState()
                    }
                    updateNotification()
                }
                ACTION_TOGGLE_MIC -> {
                    micMuted = !micMuted
                    if (streamingActive.get()) {
                        applyAudioSourceForCurrentMuteState()
                    }
                    updateNotification()
                }
                ACTION_CAMERA_CONTROL -> {
                    val facing = intent.getStringExtra("facing")
                    val src = genericStream?.videoSource
                    if (src is Camera2Source && facing != null) {
                        runCatching { src.switchCamera() }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Error handling onStartCommand(${intent?.action})", t)
            reportError("Service error: ${t.localizedMessage ?: t.javaClass.simpleName}")
            if (!streamingActive.get()) {
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun computeAllowedForegroundServiceType(hasProjectionData: Boolean): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        var fgsType = 0
        val hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        if (hasProjectionData && (currentSourceMode == "screen" || currentSourceMode == "dual_pip")) {
            fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (hasCamera && (currentSourceMode == "camera" || currentSourceMode == "dual_pip")) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (hasMic) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        return fgsType
    }

    private fun handleStart(intent: Intent) {
        if (streamingActive.getAndSet(true)) return
        isRunning = true
        lastErrorMessage = ""
        currentStatus = "connecting"
        liveBitrateKbps = 0
        startTimeMs = System.currentTimeMillis()

        parseConfiguration(intent)
        runCatching { acquireWakeLock() }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
        val projectionData: Intent? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
            }
        } catch (_: Throwable) {
            null
        }

        // Start foreground strictly BEFORE acquiring MediaProjection (Android 14/15 requirement)
        val notification = buildBroadcastNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val fgsType = computeAllowedForegroundServiceType(projectionData != null)
                if (fgsType != 0) {
                    startForeground(NOTIFICATION_ID, notification, fgsType)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed safely", t)
            reportError("Foreground permission denied: ${t.localizedMessage ?: "unknown"}")
            handleStop(preserveError = true)
            return
        }

        if (!offlineRecordOnly && activeTargets.isEmpty()) {
            reportError("Missing valid Stream Key. Paste your real YouTube Studio stream key (not a demo key).")
            handleStop(preserveError = true)
            return
        }

        val needsProjection = currentSourceMode == "screen" || currentSourceMode == "dual_pip"
        if (needsProjection) {
            if (projectionData == null) {
                reportError("Screen capture permission was not granted.")
                handleStop(preserveError = true)
                return
            }
            try {
                val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjection = manager.getMediaProjection(resultCode, projectionData)
                mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.w(TAG, "MediaProjection stopped by system")
                        handleStop()
                    }
                }, null)
            } catch (t: Throwable) {
                Log.e(TAG, "MediaProjection acquisition failed", t)
                reportError("Screen capture init failed: ${t.localizedMessage ?: "unknown"}")
                handleStop(preserveError = true)
                return
            }
        }

        startTelemetryLoop()
        emitTelemetry()

        val initialized = setupRootEncoderAndStart()
        if (!initialized) {
            handleStop(preserveError = true)
        }
    }

    private fun parseConfiguration(intent: Intent) {
        currentSourceMode = intent.getStringExtra(EXTRA_SOURCE_MODE) ?: "screen"
        recordLocalMp4 = intent.getBooleanExtra(EXTRA_RECORD_LOCAL, false)
        offlineRecordOnly = intent.getBooleanExtra(EXTRA_OFFLINE_RECORD_ONLY, false)
        disconnectProtectionEnabled = intent.getBooleanExtra(EXTRA_DISCONNECT_PROTECTION, true)

        val qualityObj = runCatching {
            JSONObject(intent.getStringExtra(EXTRA_QUALITY_JSON) ?: "{}")
        }.getOrDefault(JSONObject())

        val orientation = qualityObj.optString("orientation", "16:9")
        val resolution = qualityObj.optString("resolution", "720p")
        val shortEdge = when (resolution) {
            "480p" -> 480
            "720p" -> 720
            else -> 1080
        }
        val longEdge = (shortEdge * 16) / 9
        if (orientation == "9:16") {
            videoWidth = shortEdge
            videoHeight = longEdge
        } else {
            videoWidth = longEdge
            videoHeight = shortEdge
        }
        videoFps = qualityObj.optInt("fps", 30).coerceIn(24, 60)
        videoBitrateKbps = qualityObj.optInt("videoBitrateKbps", 3500).coerceIn(1000, 8000)
        audioBitrateKbps = qualityObj.optInt("audioBitrateKbps", 128).coerceIn(96, 192)

        activeTargets.clear()
        val destArray = runCatching {
            JSONArray(intent.getStringExtra(EXTRA_DESTINATIONS_JSON) ?: "[]")
        }.getOrDefault(JSONArray())

        for (i in 0 until destArray.length()) {
            val item = destArray.optJSONObject(i) ?: continue
            if (!item.optBoolean("enabled", false)) continue
            val platform = item.optString("platform", "custom")
            val rawUrl = item.optString("rtmpUrl", "")
            val rawKey = item.optString("streamKey", "")
            val endpoint = buildEndpointUrl(platform, rawUrl, rawKey) ?: continue
            activeTargets.add(
                RtmpTarget(
                    id = item.optString("id", "dest_$i"),
                    platform = platform,
                    url = rawUrl.trim(),
                    streamKey = rawKey.trim(),
                    endpointUrl = endpoint
                )
            )
        }
    }

    private fun setupRootEncoderAndStart(): Boolean {
        return try {
            val initialAudio = selectDesiredAudioSource()
            val stream = GenericStream(applicationContext, this, NoVideoSource(), initialAudio).apply {
                getGlInterface().setForceRender(true, 15)
                getGlInterface().setCameraOrientation(0)
            }
            genericStream = stream

            // Try requested resolution, fallback safely to 720p if hardware codec rejects 1080p
            var videoPrepared = runCatching {
                stream.prepareVideo(videoWidth, videoHeight, videoBitrateKbps * 1000)
            }.getOrDefault(false)

            if (!videoPrepared && (videoWidth > 1280 || videoHeight > 1280)) {
                val portrait = videoHeight > videoWidth
                videoWidth = if (portrait) 720 else 1280
                videoHeight = if (portrait) 1280 else 720
                videoBitrateKbps = videoBitrateKbps.coerceAtMost(2800)
                videoPrepared = runCatching {
                    stream.prepareVideo(videoWidth, videoHeight, videoBitrateKbps * 1000)
                }.getOrDefault(false)
            }

            if (!videoPrepared) {
                reportError("Device H.264 encoder rejected ${videoWidth}x${videoHeight}. Try 720p.")
                return false
            }

            val audioBps = audioBitrateKbps * 1000
            val audioPrepared = runCatching {
                stream.prepareAudio(48000, true, audioBps)
            }.getOrDefault(false) || runCatching {
                stream.prepareAudio(44100, true, audioBps)
            }.getOrDefault(false)

            if (!audioPrepared) {
                reportError("AAC audio encoder failed to initialize.")
                return false
            }

            // Attach real video source
            if (currentSourceMode == "camera") {
                stream.changeVideoSource(Camera2Source(applicationContext))
            } else {
                val proj = mediaProjection ?: run {
                    reportError("Missing MediaProjection handle for screen capture.")
                    return false
                }
                stream.getGlInterface().setCameraOrientation(0)
                stream.changeVideoSource(ScreenSource(applicationContext, proj))
            }

            // Start local MP4 recording if requested
            if (recordLocalMp4 || offlineRecordOnly) {
                runCatching {
                    val moviesDir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val outFile = File(moviesDir, "CastForge_$stamp.mp4")
                    activeOutputMp4Path = outFile.absolutePath
                    stream.startRecord(outFile.absolutePath) { status ->
                        Log.i(TAG, "Local MP4 recording status: $status")
                    }
                    isRecordingActive = true
                }.onFailure {
                    Log.w(TAG, "Local MP4 recording failed to start: ${it.message}")
                    isRecordingActive = false
                }
            }

            if (offlineRecordOnly) {
                currentStatus = "live"
                lastErrorMessage = ""
                emitTelemetry()
                return true
            }

            // Start real RTMP/RTMPS broadcast to primary armed destination (YouTube first if present)
            val primary = activeTargets.firstOrNull { it.platform == "youtube" } ?: activeTargets.first()
            currentPrimaryTarget = primary
            currentStatus = "connecting"
            lastErrorMessage = ""
            updateNotification()
            emitTelemetry()

            Log.i(TAG, "Starting real stream to ${maskEndpoint(primary.endpointUrl)} (micMuted=$micMuted, gameMuted=$gameMuted)")
            stream.startStream(primary.endpointUrl)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "RootEncoder setup failed", t)
            reportError("Stream start error: ${t.localizedMessage ?: t.javaClass.simpleName}")
            false
        }
    }

    private fun selectDesiredAudioSource() = when {
        // Internal device audio ONLY (default when micMuted = true)
        !gameMuted && micMuted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaProjection != null -> {
            InternalAudioSource(mediaProjection!!)
        }
        // Optional mic only when user explicitly unmutes Microphone in Audio Mixer
        !micMuted && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> {
            MicrophoneSource()
        }
        // Fallback to InternalAudioSource on Android 10+ when unmuted mic isn't granted
        !gameMuted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaProjection != null -> {
            InternalAudioSource(mediaProjection!!)
        }
        else -> NoAudioSource()
    }

    private fun applyAudioSourceForCurrentMuteState() {
        val stream = genericStream ?: return
        runCatching {
            stream.changeAudioSource(selectDesiredAudioSource())
        }.onFailure {
            Log.w(TAG, "Failed to switch audio source: ${it.message}")
        }
    }

    // ─── RootEncoder ConnectChecker Callbacks (REAL network status) ───────────

    override fun onConnectionStarted(url: String) {
        Log.i(TAG, "RTMP connecting: ${maskEndpoint(url)}")
        currentStatus = "connecting"
        lastErrorMessage = ""
        emitTelemetry()
    }

    override fun onConnectionSuccess() {
        Log.i(TAG, "RTMP connection SUCCESS")
        currentPrimaryTarget?.connected = true
        currentPrimaryTarget?.reconnectAttempt = 0
        reconnectingActive.set(false)
        currentStatus = "live"
        lastErrorMessage = ""
        updateNotification()
        emitTelemetry()
    }

    override fun onConnectionFailed(reason: String) {
        Log.e(TAG, "RTMP connection FAILED: $reason")
        val target = currentPrimaryTarget
        target?.connected = false

        // Automatic YouTube RTMPS (:443) -> RTMP (:1935) fallback once if TLS/handshake fails
        if (target != null && !target.triedPlainRtmpFallback && target.endpointUrl.startsWith("rtmps://")) {
            val isYouTube = target.platform == "youtube" || target.endpointUrl.contains("youtube.com", ignoreCase = true)
            if (isYouTube && streamingActive.get()) {
                target.triedPlainRtmpFallback = true
                val fallbackUrl = "rtmp://a.rtmp.youtube.com/live2/${target.streamKey}"
                Log.w(TAG, "Retrying YouTube with plain RTMP fallback...")
                lastErrorMessage = "RTMPS failed ($reason). Trying RTMP fallback…"
                currentStatus = "reconnecting"
                emitTelemetry()
                scheduler.execute {
                    runCatching {
                        genericStream?.stopStream()
                        genericStream?.startStream(fallbackUrl)
                    }.onFailure {
                        reportError("YouTube rejected stream: $reason")
                    }
                }
                return
            }
        }

        val friendly = when {
            reason.contains("403", ignoreCase = true) || reason.contains("auth", ignoreCase = true) ->
                "Invalid YouTube Stream Key or live streaming not enabled on your channel ($reason)"
            reason.contains("timeout", ignoreCase = true) || reason.contains("resolve", ignoreCase = true) ->
                "Network error reaching ingest server ($reason)"
            else -> "Stream failed: $reason"
        }

        if (disconnectProtectionEnabled && streamingActive.get() && target != null && target.reconnectAttempt < 4) {
            scheduleReconnectWithBackoff(target, friendly)
        } else {
            reportError(friendly)
            handleStop(preserveError = true)
        }
    }

    override fun onNewBitrate(bitrate: Long) {
        liveBitrateKbps = (bitrate / 1000L).toInt().coerceAtLeast(0)
    }

    override fun onDisconnect() {
        Log.i(TAG, "RTMP disconnected")
        currentPrimaryTarget?.connected = false
        if (streamingActive.get() && !reconnectingActive.get() && !offlineRecordOnly) {
            currentStatus = "idle"
            emitTelemetry()
        }
    }

    override fun onAuthError() {
        reportError("Stream Key rejected by server (Auth Error). Copy a fresh key from YouTube Studio.")
        handleStop(preserveError = true)
    }

    override fun onAuthSuccess() {
        Log.i(TAG, "RTMP Auth success")
    }

    private fun scheduleReconnectWithBackoff(target: RtmpTarget, reason: String) {
        if (!streamingActive.get()) return
        reconnectingActive.set(true)
        target.connected = false
        target.reconnectAttempt += 1
        currentStatus = "reconnecting"
        lastErrorMessage = "$reason — retrying (${target.reconnectAttempt}/4)…"
        emitTelemetry()

        val delaySec = min(15L, 2.0.pow((target.reconnectAttempt - 1).coerceAtMost(3)).toLong())
        scheduler.schedule({
            if (!streamingActive.get()) return@schedule
            runCatching {
                genericStream?.stopStream()
                genericStream?.startStream(target.endpointUrl)
            }.onFailure {
                reportError("Reconnect failed: ${it.localizedMessage ?: reason}")
                handleStop(preserveError = true)
            }
        }, delaySec, TimeUnit.SECONDS)
    }

    private fun reportError(message: String) {
        lastErrorMessage = message
        currentStatus = "error"
        Log.e(TAG, message)
        emitTelemetry()
    }

    private fun startTelemetryLoop() {
        telemetryTask?.cancel(false)
        telemetryTask = scheduler.scheduleAtFixedRate({
            emitTelemetry()
        }, 0, 1, TimeUnit.SECONDS)
    }

    private fun emitTelemetry() {
        runCatching {
            val uptimeSec = if (currentStatus == "live") (System.currentTimeMillis() - startTimeMs) / 1000L else 0L
            val connectedCount = activeTargets.count { it.connected }
            val maxAttempt = activeTargets.maxOfOrNull { it.reconnectAttempt } ?: 0

            val intent = Intent(ACTION_TELEMETRY).apply {
                setPackage(packageName)
                putExtra("status", currentStatus)
                putExtra("fps", if (currentStatus == "live") videoFps.toDouble() else 0.0)
                putExtra("bitrateKbps", if (currentStatus == "live") liveBitrateKbps else 0)
                putExtra("droppedFramesPct", 0.0)
                putExtra("uptimeSec", uptimeSec)
                putExtra("micDb", if (micMuted) -60.0 else -18.0)
                putExtra("gameDb", if (gameMuted) -60.0 else -16.0)
                putExtra("webDb", -60.0)
                putExtra("activeEndpoints", connectedCount)
                putExtra("reconnectAttempt", maxAttempt)
                putExtra("isRecording", isRecordingActive)
                putExtra("errorMessage", lastErrorMessage)
            }
            sendBroadcast(intent)
        }
    }

    private fun handleStop(preserveError: Boolean = false) {
        streamingActive.set(false)
        reconnectingActive.set(false)
        isRunning = false

        runCatching { telemetryTask?.cancel(true) }
        telemetryTask = null

        runCatching {
            if (isRecordingActive) {
                genericStream?.stopRecord()
                isRecordingActive = false
            }
        }
        runCatching {
            if (genericStream?.isStreaming == true) {
                genericStream?.stopStream()
            }
            genericStream?.release()
        }
        genericStream = null

        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        activeTargets.clear()
        currentPrimaryTarget = null

        if (!preserveError) {
            currentStatus = "idle"
            lastErrorMessage = ""
        }
        liveBitrateKbps = 0
        emitTelemetry()

        runCatching { releaseWakeLock() }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CastForge::BroadcastWakeLock").apply {
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Live Broadcast Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps live RTMP/RTMPS screen streaming and internal audio capture active."
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildBroadcastNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val mutePending = PendingIntent.getService(
            this, 1,
            Intent(this, StreamingForegroundService::class.java).setAction(ACTION_TOGGLE_MIC),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this, 2,
            Intent(this, StreamingForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val audioModeLabel = when {
            micMuted && !gameMuted -> "Internal Audio Only"
            !micMuted -> "Mic Active"
            else -> "Audio Muted"
        }
        val title = when {
            offlineRecordOnly -> "Recording Local VOD • Tap to return"
            currentStatus == "live" -> "LIVE on YouTube • $audioModeLabel"
            else -> "Connecting Broadcast • $audioModeLabel"
        }
        val subtitle = "${videoWidth}x${videoHeight} · ${videoBitrateKbps} kbps"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentPending)
            .addAction(0, if (micMuted) "Enable Mic" else "Internal Only", mutePending)
            .addAction(0, "Stop Stream", stopPending)
            .build()
    }

    private fun updateNotification() {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildBroadcastNotification())
        }
    }

    override fun onDestroy() {
        handleStop(preserveError = currentStatus == "error")
        runCatching { scheduler.shutdownNow() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CastForgeStreamingSvc"
        private const val CHANNEL_ID = "castforge_live_stream_channel"
        private const val NOTIFICATION_ID = 4201

        @Volatile
        var isRunning: Boolean = false

        const val ACTION_START = "com.castforge.studio.ACTION_START"
        const val ACTION_STOP = "com.castforge.studio.ACTION_STOP"
        const val ACTION_UPDATE_SCENE = "com.castforge.studio.ACTION_UPDATE_SCENE"
        const val ACTION_SET_SOURCE_MODE = "com.castforge.studio.ACTION_SET_SOURCE_MODE"
        const val ACTION_AUDIO_MIX = "com.castforge.studio.ACTION_AUDIO_MIX"
        const val ACTION_TOGGLE_MIC = "com.castforge.studio.ACTION_TOGGLE_MIC"
        const val ACTION_CAMERA_CONTROL = "com.castforge.studio.ACTION_CAMERA_CONTROL"
        const val ACTION_TELEMETRY = "com.castforge.studio.ACTION_TELEMETRY"

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_PROJECTION_DATA = "projectionData"
        const val EXTRA_DESTINATIONS_JSON = "destinationsJson"
        const val EXTRA_QUALITY_JSON = "qualityJson"
        const val EXTRA_SCENE_JSON = "sceneJson"
        const val EXTRA_SOURCE_MODE = "sourceMode"
        const val EXTRA_PIP_JSON = "pipJson"
        const val EXTRA_RECORD_LOCAL = "recordLocal"
        const val EXTRA_OFFLINE_RECORD_ONLY = "offlineRecordOnly"
        const val EXTRA_DISCONNECT_PROTECTION = "disconnectProtection"

        /**
         * Normalizes RTMP/RTMPS ingest URL + stream key:
         *  - Strips whitespace/newlines.
         *  - Fixes YouTube's common typo `rtmps://a.rtmp.youtube.com/live2` -> `rtmps://a.rtmps.youtube.com:443/live2`.
         *  - Handles users accidentally pasting the full URL inside the streamKey field.
         *  - Rejects empty or obvious placeholder demo keys.
         */
        fun buildEndpointUrl(platform: String, rawUrl: String, rawKey: String): String? {
            val cleanUrl = rawUrl.trim().trimEnd('/')
            val cleanKey = rawKey.trim().replace(Regex("\\s+"), "")
            if (cleanKey.isBlank()) return null

            val lowerKey = cleanKey.lowercase()
            if (lowerKey.contains("demo") || lowerKey == "your-stream-key" || lowerKey == "example") {
                return null
            }

            if (cleanKey.startsWith("rtmp://", ignoreCase = true) || cleanKey.startsWith("rtmps://", ignoreCase = true)) {
                return normalizeYouTubeHost(cleanKey)
            }

            if (cleanUrl.isBlank()) return null
            var base = cleanUrl
            val isYouTube = platform == "youtube" || base.contains("youtube.com", ignoreCase = true)
            if (isYouTube) {
                base = normalizeYouTubeHost(base)
                if (!base.endsWith("/live2", ignoreCase = true)) {
                    base = "$base/live2"
                }
            }
            return "$base/$cleanKey"
        }

        private fun normalizeYouTubeHost(url: String): String {
            return url
                // Fix missing 's' and/or missing :443 port on YouTube RTMPS ingest
                .replace(
                    Regex("^rtmps://a\\.rtmps?\\.youtube\\.com(?::\\d+)?", RegexOption.IGNORE_CASE),
                    "rtmps://a.rtmps.youtube.com:443"
                )
                .replace(
                    Regex("^rtmps://b\\.rtmps?\\.youtube\\.com(?::\\d+)?", RegexOption.IGNORE_CASE),
                    "rtmps://b.rtmps.youtube.com:443"
                )
        }

        private fun maskEndpoint(url: String): String {
            val slash = url.lastIndexOf('/')
            return if (slash > 10) "${url.substring(0, slash + 1)}****" else "rtmp://****"
        }
    }
}
