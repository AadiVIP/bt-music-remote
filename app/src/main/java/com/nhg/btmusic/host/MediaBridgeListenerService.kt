package com.nhg.btmusic.host

import android.content.ComponentName
import android.database.ContentObserver
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Base64
import android.util.Log
import com.nhg.btmusic.protocol.BluetoothProtocol
import com.nhg.btmusic.protocol.RemoteCommand
import com.nhg.btmusic.protocol.TrackState
import java.io.ByteArrayOutputStream

/**
 * Bridges the phone's active media session to the Bluetooth host server.
 * Requires Notification Access to be granted by the user.
 */
class MediaBridgeListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "MediaBridge"
        private const val VOLUME_POLL_MS = 300L
        private const val ART_SIZE = 512
        private const val ART_QUALITY = 90

        @Volatile
        var instance: MediaBridgeListenerService? = null
    }

    private lateinit var mediaSessionManager: MediaSessionManager
    private lateinit var audioManager: AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val componentName by lazy { ComponentName(this, MediaBridgeListenerService::class.java) }

    private var activeController: MediaController? = null

    private var lastTitle: String? = null
    private var lastArtist: String? = null
    private var cachedArtBase64: String = ""

    private var lastObservedVolume = -1
    private var lastObservedMax = -1

    private val pushRunnable = Runnable { pushState() }

    /**
     * Hardware volume keys are handled by the system and do not emit a media
     * session callback. Watch the persisted volume settings for an immediate
     * update, plus poll the stream volume as a fallback.
     */
    private val volumeObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            if (checkVolumeChanged()) pushState()
        }
    }

    private val volumePollRunnable = object : Runnable {
        override fun run() {
            if (checkVolumeChanged()) pushState()
            handler.postDelayed(this, VOLUME_POLL_MS)
        }
    }

    private fun checkVolumeChanged(): Boolean {
        val volume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (volume != lastObservedVolume || max != lastObservedMax) {
            lastObservedVolume = volume
            lastObservedMax = max
            Log.i(TAG, "Volume changed to $volume/$max")
            return true
        }
        return false
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            bindController(controllers)
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            pushState()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            pushState()
        }

        override fun onSessionDestroyed() {
            refreshSessions()
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        mediaSessionManager = getSystemService(MediaSessionManager::class.java)
        audioManager = getSystemService(AudioManager::class.java)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        startVolumePolling()
        refreshSessions()
    }

    override fun onListenerDisconnected() {
        stopVolumePolling()
        handler.postDelayed({ refreshSessions() }, 1000L)
    }

    override fun onDestroy() {
        stopVolumePolling()
        handler.removeCallbacksAndMessages(null)
        try {
            mediaSessionManager.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        } catch (_: Exception) {
        }
        activeController?.unregisterCallback(controllerCallback)
        activeController = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun startVolumePolling() {
        handler.removeCallbacks(volumePollRunnable)
        lastObservedVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        lastObservedMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        try {
            contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI,
                true,
                volumeObserver
            )
        } catch (e: Exception) {
            Log.w(TAG, "Unable to observe volume settings", e)
        }
        handler.postDelayed(volumePollRunnable, VOLUME_POLL_MS)
    }

    private fun stopVolumePolling() {
        handler.removeCallbacks(volumePollRunnable)
        try {
            contentResolver.unregisterContentObserver(volumeObserver)
        } catch (_: Exception) {
        }
    }

    private fun refreshSessions() {
        try {
            mediaSessionManager.addOnActiveSessionsChangedListener(
                sessionsChangedListener,
                componentName,
                handler
            )
            val sessions = mediaSessionManager.getActiveSessions(componentName)
            bindController(sessions)
        } catch (e: SecurityException) {
            Log.w(TAG, "Notification access not granted", e)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query active sessions", e)
        }
    }

    private fun bindController(controllers: List<MediaController>?) {
        val list = controllers ?: emptyList()
        val chosen = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: list.firstOrNull()
        if (chosen?.sessionToken == activeController?.sessionToken) {
            if (chosen != null) pushState()
            return
        }
        activeController?.unregisterCallback(controllerCallback)
        activeController = chosen
        if (chosen != null) {
            chosen.registerCallback(controllerCallback, handler)
            pushState()
        }
    }

    private fun pushState() {
        val controller = activeController
        val metadata = controller?.metadata
        val playbackState = controller?.playbackState

        val title = metadata?.let { md ->
            md.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        }.orEmpty()

        val artist = metadata?.let { md ->
            md.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        }.orEmpty()

        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L
        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val positionMs = computePosition(playbackState, durationMs)

        val artBase64 = resolveArt(metadata, title, artist)

        val state = TrackState(
            title = title,
            artist = artist,
            isPlaying = isPlaying,
            positionMs = positionMs,
            durationMs = durationMs,
            volume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
            maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
            artBase64 = artBase64
        )
        BluetoothHostServer.updateState(state)
    }

    private fun computePosition(state: PlaybackState?, durationMs: Long): Long {
        if (state == null) return 0L
        var pos = state.position
        if (state.state == PlaybackState.STATE_PLAYING && state.lastPositionUpdateTime > 0L) {
            val elapsed = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
            val speed = if (state.playbackSpeed > 0f) state.playbackSpeed else 1f
            pos += (elapsed * speed).toLong()
        }
        if (pos < 0L) pos = 0L
        if (durationMs > 0L && pos > durationMs) pos = durationMs
        return pos
    }

    private fun resolveArt(metadata: MediaMetadata?, title: String, artist: String): String {
        val sameTrack = title == lastTitle && artist == lastArtist && lastTitle != null
        if (sameTrack && cachedArtBase64.isNotEmpty()) {
            return cachedArtBase64
        }
        val bitmap = extractArt(metadata)
        val encoded = encodeArt(bitmap)
        lastTitle = title
        lastArtist = artist
        cachedArtBase64 = encoded
        return encoded
    }

    private fun extractArt(metadata: MediaMetadata?): Bitmap? {
        if (metadata == null) return null
        val candidates = listOf(
            MediaMetadata.METADATA_KEY_ALBUM_ART,
            MediaMetadata.METADATA_KEY_ART,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON
        )
        for (key in candidates) {
            val bmp = metadata.getBitmap(key)
            if (bmp != null) return bmp
        }
        return null
    }

    private fun encodeArt(bitmap: Bitmap?): String {
        if (bitmap == null) return ""
        return try {
            val scaled = Bitmap.createScaledBitmap(bitmap, ART_SIZE, ART_SIZE, true)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, ART_QUALITY, out)
            if (scaled !== bitmap) scaled.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to encode album art", e)
            ""
        }
    }

    private fun schedulePush() {
        handler.removeCallbacks(pushRunnable)
        handler.postDelayed(pushRunnable, 200L)
    }

    /** Called from the Bluetooth server IO thread; dispatched to the main looper. */
    fun executeCommand(cmd: RemoteCommand) {
        handler.post { handleCommand(cmd) }
    }

    private fun handleCommand(cmd: RemoteCommand) {
        val controller = activeController
        when (cmd.cmd) {
            BluetoothProtocol.CMD_PLAY_PAUSE -> {
                val playing = controller?.playbackState?.state == PlaybackState.STATE_PLAYING
                if (playing) controller?.transportControls?.pause()
                else controller?.transportControls?.play()
                schedulePush()
            }
            BluetoothProtocol.CMD_NEXT -> {
                controller?.transportControls?.skipToNext()
                schedulePush()
            }
            BluetoothProtocol.CMD_PREV -> {
                controller?.transportControls?.skipToPrevious()
                schedulePush()
            }
            BluetoothProtocol.CMD_SEEK -> {
                controller?.transportControls?.seekTo(cmd.pos)
                schedulePush()
            }
            BluetoothProtocol.CMD_VOL_UP -> {
                adjustMediaVolume(AudioManager.ADJUST_RAISE, "VOL_UP")
                pushState()
            }
            BluetoothProtocol.CMD_VOL_DOWN -> {
                adjustMediaVolume(AudioManager.ADJUST_LOWER, "VOL_DOWN")
                pushState()
            }
            BluetoothProtocol.CMD_SYNC -> pushState()
            else -> Log.d(TAG, "Unknown command: ${cmd.cmd}")
        }
    }

    private fun adjustMediaVolume(direction: Int, label: String) {
        val before = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
        Log.i(TAG, "$label adjustStreamVolume: $before -> ${audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)}")
    }
}
