package com.project.puk.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.webkit.WebView
import androidx.core.app.NotificationCompat
import com.project.puk.R
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import android.bluetooth.BluetoothDevice
import android.media.AudioManager
import java.net.HttpURLConnection
import java.net.URL

import android.support.v4.media.MediaBrowserCompat
import androidx.media.MediaBrowserServiceCompat

class MediaNotificationService : MediaBrowserServiceCompat() {

    companion object {
        private const val TAG = "MediaNotifService"
        private const val CHANNEL_ID = "spotipuk_media_playback"
        private const val NOTIFICATION_ID = 1

        private const val ACTION_PLAY_PAUSE = "com.project.puk.ACTION_PLAY_PAUSE"
        private const val ACTION_NEXT = "com.project.puk.ACTION_NEXT"
        private const val ACTION_PREV = "com.project.puk.ACTION_PREV"
        private const val ACTION_FAVORITE = "com.project.puk.ACTION_FAVORITE"

        private const val CUSTOM_ACTION_TOGGLE_FAV = "toggle_fav"

        private val PLAYBACK_ACTIONS: Long =
            PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SEEK_TO

        private const val NOTIF_COLOR = 0xFFFF6A00.toInt()

        var webView: WebView? = null
        var instance: MediaNotificationService? = null

        // Пока WebView жив и его JS-таймеры крутятся (даже свёрнутый, даже на паузе),
        // страница open.spotify.com продолжает слать фоновые heartbeat-запросы
        // (connect-state), которые держат телефон "живым" кандидатом для Spotify Connect —
        // из-за этого воспроизведение может перехватить другое устройство (ПК и т.п.).
        // Решение: пока приложение свёрнуто и реально ничего не играет на этом телефоне —
        // усыпляем JS-таймеры WebView. Как только что-то начинает играть здесь или
        // приходит команда (уведомление/Bluetooth) — сразу будим обратно.
        @Volatile var isPlayingNow: Boolean = false
        @Volatile var isAppForeground: Boolean = true
            private set
        @Volatile var webViewDormant: Boolean = false
            private set

        fun onAppForegrounded() {
            isAppForeground = true
            wakeWebView()
        }

        fun onAppBackgrounded() {
            isAppForeground = false
            if (!isPlayingNow) sleepWebView()
        }

        fun wakeWebView() {
            webViewDormant = false
            android.util.Log.d("SpotiPukDiag", "native wakeWebView ${System.currentTimeMillis()}")
            webView?.let {
                it.onResume()
                it.resumeTimers()
                it.evaluateJavascript("if(window.__diag)__diag('native wakeWebView reached JS')", null)
            }
        }

        fun sleepWebView() {
            val wv = webView ?: return
            webViewDormant = true
            wv.pauseTimers()
            wv.onPause()
        }

        fun ensureWebViewAwake() {
            wakeWebView()
        }
    }

    private lateinit var mediaSession: MediaSessionCompat
    private var isPlaying = false
    private var isFavorite = false
    private var coverBitmap: Bitmap? = null
    private var currentTitle = ""
    private var currentArtist = ""
    private var currentPosition: Long = 0L
    private var currentDuration: Long = 0L
    private var lastCoverUrl = ""
    private var lastMetadataKey = ""
    private var lastNotificationKey = ""
    private var wakeLock: PowerManager.WakeLock? = null

    private val audioBecomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                val prefs = getSharedPreferences("spotipuk_prefs", MODE_PRIVATE)
                if (prefs.getBoolean("BtAutoPause", false)) pausePlayback()
            }
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val prefs = getSharedPreferences("spotipuk_prefs", MODE_PRIVATE)
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    if (prefs.getBoolean("BtAutoPause", false)) pausePlayback()
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    if (prefs.getBoolean("BtAutoResume", false)) resumePlayback()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        setupMediaSession()
        sessionToken = mediaSession.sessionToken
        
        // Initialize MediaSession with starting state and metadata
        updatePlaybackState()
        updateMetadata()
        
        registerDisconnectReceivers()
        try {
            startForeground(NOTIFICATION_ID, buildNotification(), getStartForegroundServiceType())
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to start foreground", e)
            stopSelf()
            return
        }
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        return BrowserRoot("root", null)
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>
    ) {
        result.sendResult(mutableListOf())
    }

    @Suppress("DEPRECATION")
    private fun getStartForegroundServiceType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            val action = intent.action
            if (action != null) {
                when (action) {
                    ACTION_PLAY_PAUSE -> {
                        execJs("actPlayPause(${!isPlaying})")
                    }
                    ACTION_NEXT -> execJs("actSkipForward()")
                    ACTION_PREV -> execJs("actSkipBack()")
                    ACTION_FAVORITE -> execJs("actAddToFav()")
                    else -> {
                        MediaButtonReceiver.handleIntent(mediaSession, intent)
                    }
                }
            } else {
                MediaButtonReceiver.handleIntent(mediaSession, intent)
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Пользователь реально смахнул приложение из списка недавних —
        // источника звука (WebView) больше нет, останавливаем уведомление/сессию,
        // вместо того чтобы оставлять его висеть в состоянии "Playing" без звука.
        stopPlaybackAndSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    /**
     * Вызывается, когда пользователь ДЕЙСТВИТЕЛЬНО закрыл приложение (Activity.isFinishing == true),
     * а не просто свернул его или пересоздал WebView. Без этого сервис продолжал висеть в
     * состоянии "Playing" (уведомление + MediaSession) даже когда реального источника звука
     * (WebView) уже не существует — то есть фактически "проигрывал пустоту".
     */
    fun stopPlaybackAndSelf() {
        try {
            releaseWakeLock()
            mediaSession.isActive = false
            val stoppedState = PlaybackStateCompat.Builder()
                .setState(PlaybackStateCompat.STATE_STOPPED, 0, 1f)
                .build()
            mediaSession.setPlaybackState(stoppedState)
        } catch (_: Exception) {
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        instance = null
        try { unregisterReceiver(bluetoothReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(audioBecomingNoisyReceiver) } catch (_: Exception) {}
        mediaSession.release()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Media Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "SpotiPuk media playback controls"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    @Suppress("DEPRECATION")
    private fun setupMediaSession() {
        mediaSession = MediaSessionCompat(this, "SpotiPukSession").apply {
            setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    execJs("actPlayPause(true)")
                }

                override fun onPause() {
                    execJs("actPlayPause(false)")
                }

                override fun onSkipToNext() {
                    execJs("actSkipForward()")
                }

                override fun onSkipToPrevious() {
                    execJs("actSkipBack()")
                }

                override fun onStop() {
                    execJs("actPlayPause(false)")
                }

                override fun onSeekTo(pos: Long) {
                    execJs("actSeek($pos)")
                }

                override fun onCustomAction(action: String?, extras: Bundle?) {
                    if (action == CUSTOM_ACTION_TOGGLE_FAV) {
                        execJs("actAddToFav()")
                    }
                }
            })
            isActive = true
        }
    }

    private fun registerDisconnectReceivers() {
        val noisyFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(audioBecomingNoisyReceiver, noisyFilter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(audioBecomingNoisyReceiver, noisyFilter)
        }

        val btFilter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bluetoothReceiver, btFilter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(bluetoothReceiver, btFilter)
        }
    }

    private fun execJs(js: String) {
        ensureWebViewAwake()
        webView?.evaluateJavascript(js, null)
    }

    private fun pausePlayback() {
        isPlaying = false
        isPlayingNow = false
        updatePlaybackState()
        showNotification()
        try {
            mediaSession.controller.transportControls.pause()
        } catch (_: Exception) {}
        execJs("actPlayPause(false)")
        if (!isAppForeground) sleepWebView()
    }

    private fun resumePlayback() {
        isPlaying = true
        isPlayingNow = true
        updatePlaybackState()
        showNotification()
        try {
            mediaSession.controller.transportControls.play()
        } catch (_: Exception) {}
        execJs("actPlayPause(true)")
    }

    fun updateFromMediaStatus(json: String) {
        try {
            val obj = org.json.JSONObject(json)
            currentTitle = obj.optString("track", "")
            currentArtist = obj.optString("artist", "")
            isPlaying = obj.optBoolean("playing", false)
            isPlayingNow = isPlaying
            if (!isAppForeground) {
                if (isPlaying) wakeWebView() else sleepWebView()
            }
            isFavorite = obj.optBoolean("fav", false)
            currentDuration = obj.optLong("duration", 0L)
            currentPosition = obj.optLong("position", 0L)
            val coverUrl = obj.optString("cover", "")

            if (isPlaying) acquireWakeLock() else releaseWakeLock()

            if (coverUrl.isNotEmpty() && coverUrl != "null" && coverUrl != lastCoverUrl) {
                lastCoverUrl = coverUrl
                coverBitmap = null
                loadCoverArt(coverUrl)
            } else if (coverUrl.isEmpty() || coverUrl == "null") {
                lastCoverUrl = ""
                coverBitmap = null
            }

            updatePlaybackState()
            publishMetadataAndNotification()
        } catch (_: Exception) {}
    }

    fun updatePlaybackPosition(position: Long) {
        currentPosition = position
        updatePlaybackState()
    }

    private fun updatePlaybackState() {
        val favIcon = if (isFavorite) R.drawable.ic_favorite_filled else R.drawable.ic_favorite
        val state = PlaybackStateCompat.Builder()
            .setActions(PLAYBACK_ACTIONS)
            .setState(
                if (isPlaying) PlaybackStateCompat.STATE_PLAYING
                else PlaybackStateCompat.STATE_PAUSED,
                currentPosition, if (isPlaying) 1f else 0f
            )
            .addCustomAction(
                CUSTOM_ACTION_TOGGLE_FAV,
                if (isFavorite) "Unlike" else "Like",
                favIcon
            )
            .build()
        mediaSession.setPlaybackState(state)
    }

    private fun updateMetadata() {
        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle.ifEmpty { "SpotiPuk" })
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, currentArtist.ifEmpty { "Spotify Player" })
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "SpotiPuk")
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, currentTitle.ifEmpty { "SpotiPuk" })
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, currentArtist.ifEmpty { "Spotify Player" })
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, currentDuration)
        coverBitmap?.let { bmp ->
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bmp)
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, bmp)
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, bmp)
        }
        mediaSession.setMetadata(builder.build())
    }

    private fun publishMetadataAndNotification(force: Boolean = false) {
        val metadataKey = listOf(
            currentTitle,
            currentArtist,
            currentDuration.toString(),
            lastCoverUrl,
            coverBitmap?.hashCode()?.toString() ?: "no-cover"
        ).joinToString("|")
        if (force || metadataKey != lastMetadataKey) {
            lastMetadataKey = metadataKey
            updateMetadata()
        }

        val notificationKey = listOf(
            metadataKey,
            isPlaying.toString(),
            isFavorite.toString()
        ).joinToString("|")
        if (force || notificationKey != lastNotificationKey) {
            lastNotificationKey = notificationKey
            showNotification()
        }
    }

    private fun loadCoverArt(url: String) {
        Thread {
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.connect()
                val stream = conn.inputStream
                val raw = BitmapFactory.decodeStream(stream)
                stream.close()
                conn.disconnect()
                if (raw != null) {
                    if (url != lastCoverUrl) {
                        raw.recycle()
                        return@Thread
                    }
                    val target = 384
                    val maxSide = kotlin.math.max(raw.width, raw.height)
                    val scaled = if (maxSide > target) {
                        val scale = target.toFloat() / maxSide.toFloat()
                        val w = (raw.width * scale).toInt().coerceAtLeast(1)
                        val h = (raw.height * scale).toInt().coerceAtLeast(1)
                        Bitmap.createScaledBitmap(raw, w, h, true)
                    } else {
                        raw
                    }
                    if (scaled != raw) raw.recycle()
                    coverBitmap = scaled
                    publishMetadataAndNotification(force = true)
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun showNotification() {
        try {
            if (isPlaying) {
                startForeground(NOTIFICATION_ID, buildNotification(), getStartForegroundServiceType())
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(false)
                }
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIFICATION_ID, buildNotification())
            }
        } catch (e: Exception) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun buildNotification(): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prevAction = NotificationCompat.Action.Builder(
            R.drawable.ic_skip_prev, "Previous", getActionPendingIntent(ACTION_PREV)
        ).build()

        val playPauseAction = NotificationCompat.Action.Builder(
            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
            if (isPlaying) "Pause" else "Play",
            getActionPendingIntent(ACTION_PLAY_PAUSE)
        ).build()

        val nextAction = NotificationCompat.Action.Builder(
            R.drawable.ic_skip_next, "Next", getActionPendingIntent(ACTION_NEXT)
        ).build()

        val favAction = NotificationCompat.Action.Builder(
            if (isFavorite) R.drawable.ic_favorite_filled else R.drawable.ic_favorite,
            if (isFavorite) "Unlike" else "Like",
            getActionPendingIntent(ACTION_FAVORITE)
        ).build()

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(currentTitle.ifEmpty { "SpotiPuk" })
            .setContentText(currentArtist.ifEmpty { "Spotify Player" })
            .setSubText("SpotiPuk")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(contentIntent)
            .setOngoing(isPlaying)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setColor(NOTIF_COLOR)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .addAction(favAction)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
                    .setShowCancelButton(true)
                    .setCancelButtonIntent(getActionPendingIntent(ACTION_PLAY_PAUSE))
            )

        coverBitmap?.let { builder.setLargeIcon(it) }

        return builder.build()
    }

    private fun getActionPendingIntent(action: String): PendingIntent {
        val intent = Intent(this, MediaNotificationService::class.java).apply {
            this.action = action
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this, action.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this, action.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "spotilol:media_playback"
            ).apply { acquire(60 * 60 * 1000L) }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
            wakeLock = null
        }
    }
}
