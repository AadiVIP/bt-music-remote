package com.nhg.btmusic.host

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import com.nhg.btmusic.BuildConfig
import com.nhg.btmusic.protocol.ArtPacket
import com.nhg.btmusic.protocol.BluetoothProtocol
import com.nhg.btmusic.protocol.RemoteCommand
import com.nhg.btmusic.protocol.TrackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * Bridges the phone's active media session to the Bluetooth host server.
 * Requires Notification Access to be granted by the user.
 */
class MediaBridgeListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "MediaBridge"
        private const val VOLUME_POLL_MS = 300L
        private const val ART_SIZE = 320
        private const val ART_QUALITY = 78
        private const val PREFS_NAME = "bt_music_prefs"
        private const val KEY_WAKE_FOR_HID_VOLUME = "wake_for_hid_volume"
        private const val WAKE_LOCK_TAG = "BTMusicRemote:HidVolWake"
        private const val WAKE_LOCK_TIMEOUT_MS = 1500L
        private const val SCREEN_STATE_PUSH_DELAY_MS = 300L

        @Volatile
        var instance: MediaBridgeListenerService? = null
    }

    private lateinit var mediaSessionManager: MediaSessionManager
    private lateinit var audioManager: AudioManager
    private lateinit var powerManager: PowerManager
    private val handler = Handler(Looper.getMainLooper())
    private val componentName by lazy { ComponentName(this, MediaBridgeListenerService::class.java) }

    private var activeController: MediaController? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Pushes the new screen state so the controller knows whether to request a brief wake. */
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF -> {
                    handler.removeCallbacks(pushRunnable)
                    handler.postDelayed(pushRunnable, SCREEN_STATE_PUSH_DELAY_MS)
                }
            }
        }
    }

    private val artScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var artEncodeJob: Job? = null

    @Volatile
    private var currentTrackKey: String = ""
    private var latestArtPacket: ArtPacket? = null

    private var lastObservedVolume = -1
    private var lastObservedMax = -1

    private val pushRunnable = Runnable { pushState(scheduleArt = false) }

    /**
     * Hardware volume keys are handled by the system and do not emit a media
     * session callback. Watch the persisted volume settings for an immediate
     * update, plus poll the stream volume as a fallback.
     */
    private val volumeObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            if (checkVolumeChanged()) pushState(scheduleArt = false)
        }
    }

    private val volumePollRunnable = object : Runnable {
        override fun run() {
            if (checkVolumeChanged()) pushState(scheduleArt = false)
            handler.postDelayed(this, VOLUME_POLL_MS)
        }
    }

    private fun checkVolumeChanged(): Boolean {
        val volume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (volume != lastObservedVolume || max != lastObservedMax) {
            lastObservedVolume = volume
            lastObservedMax = max
            if (BuildConfig.DEBUG) Log.d(TAG, "Volume changed to $volume/$max")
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
            // Text state goes out immediately; cover encoding happens asynchronously.
            pushState(scheduleArt = true)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            pushState(scheduleArt = false)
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
        powerManager = getSystemService(PowerManager::class.java)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        registerScreenStateReceiver()
        startVolumePolling()
        refreshSessions()
    }

    override fun onListenerDisconnected() {
        unregisterScreenStateReceiver()
        stopVolumePolling()
        handler.postDelayed({ refreshSessions() }, 1000L)
    }

    override fun onDestroy() {
        unregisterScreenStateReceiver()
        stopVolumePolling()
        releaseWakeLock()
        artEncodeJob?.cancel()
        artScope.cancel()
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

    private fun registerScreenStateReceiver() {
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            Log.w(TAG, "Unable to observe screen state", e)
        }
    }

    private fun unregisterScreenStateReceiver() {
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {
        }
    }

    private fun isWakeForHidVolumeEnabled(): Boolean {
        val default = Build.MANUFACTURER.equals("vivo", ignoreCase = true)
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_WAKE_FOR_HID_VOLUME, default)
    }

    /**
     * Briefly wakes the screen so vivo applies the incoming HID Consumer Control
     * volume report (vivo drops HID volume events while the phone is asleep).
     */
    @Suppress("DEPRECATION")
    private fun wakeScreenForHidVolume() {
        if (!isWakeForHidVolumeEnabled()) {
            if (BuildConfig.DEBUG) Log.d(TAG, "WAKE_SCREEN ignored: wake_for_hid_volume disabled")
            return
        }
        if (powerManager.isInteractive) return
        try {
            releaseWakeLock()
            val lock = powerManager.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                WAKE_LOCK_TAG
            )
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = lock
            if (BuildConfig.DEBUG) Log.d(TAG, "Brief wake lock acquired for HID volume")
            handler.postDelayed({ pushState(scheduleArt = false) }, 250L)
            handler.postDelayed({
                releaseWakeLock()
                pushState(scheduleArt = false)
            }, WAKE_LOCK_TIMEOUT_MS + 100L)
        } catch (e: SecurityException) {
            Log.w(TAG, "Unable to wake screen for HID volume", e)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to wake screen for HID volume", e)
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock
        wakeLock = null
        if (lock != null) {
            try {
                if (lock.isHeld) lock.release()
            } catch (_: Exception) {
            }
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
            if (chosen != null) pushState(scheduleArt = true)
            return
        }
        activeController?.unregisterCallback(controllerCallback)
        activeController = chosen
        if (chosen != null) {
            chosen.registerCallback(controllerCallback, handler)
            pushState(scheduleArt = true)
        }
    }

    /**
     * Sends a tiny text-only STATE packet (no bitmap work on the caller thread).
     * When [scheduleArt] is true, the cover is encoded asynchronously on
     * [Dispatchers.Default] and delivered as a separate ART packet; any previous
     * encode job is cancelled so rapid skips never publish stale covers.
     */
    private fun pushState(scheduleArt: Boolean = false) {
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

        val key = BluetoothProtocol.trackKeyOf(title, artist)
        currentTrackKey = key

        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L
        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val positionMs = computePosition(playbackState, durationMs)

        val state = TrackState(
            title = title,
            artist = artist,
            isPlaying = isPlaying,
            positionMs = positionMs,
            durationMs = durationMs,
            volume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
            maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
            artBase64 = null,
            screenOn = powerManager.isInteractive,
            trackKey = key,
            hasArt = latestArtPacket?.let { it.trackKey == key && it.artBase64.isNotEmpty() } == true
        )
        BluetoothHostServer.updateState(state)

        if (scheduleArt) scheduleArtEncode(metadata, key)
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

    private fun scheduleArtEncode(metadata: MediaMetadata?, trackKey: String) {
        artEncodeJob?.cancel()
        artEncodeJob = artScope.launch {
            val packet = encodeArtPacket(metadata, trackKey)
            if (!isActive) return@launch
            withContext(Dispatchers.Main.immediate) {
                if (currentTrackKey == trackKey) {
                    latestArtPacket = packet
                    BluetoothHostServer.updateArt(packet)
                }
            }
        }
    }

    /**
     * Runs on Dispatchers.Default. Downscales to 320x320, compresses to WebP q78
     * and hashes the compressed bytes with CRC32 so identical covers (even across
     * repeated metadata callbacks) are deduplicated by content.
     */
    private fun encodeArtPacket(metadata: MediaMetadata?, trackKey: String): ArtPacket {
        return try {
            val bitmap = extractArt(metadata)
            if (bitmap == null) {
                ArtPacket(trackKey, 0L, "")
            } else {
                val scaled = Bitmap.createScaledBitmap(bitmap, ART_SIZE, ART_SIZE, true)
                val out = ByteArrayOutputStream()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, ART_QUALITY, out)
                } else {
                    @Suppress("DEPRECATION")
                    scaled.compress(Bitmap.CompressFormat.WEBP, ART_QUALITY, out)
                }
                if (scaled !== bitmap) scaled.recycle()
                val bytes = out.toByteArray()
                val crc = CRC32().apply { update(bytes) }
                val hash = crc.value
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "Art encoded: ${bytes.size} bytes hash=$hash key=$trackKey")
                }
                ArtPacket(trackKey, hash, Base64.encodeToString(bytes, Base64.NO_WRAP))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to encode album art", e)
            ArtPacket(trackKey, 0L, "")
        }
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
                if (controller == null) {
                    if (BuildConfig.DEBUG) Log.w(TAG, "PREV ignored: no active media controller")
                } else {
                    val actions = controller.playbackState?.actions ?: 0L
                    if (actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS == 0L) {
                        if (BuildConfig.DEBUG) {
                            Log.w(TAG, "PREV: controller does not advertise ACTION_SKIP_TO_PREVIOUS")
                        }
                    }
                    controller.transportControls?.skipToPrevious()
                }
                schedulePush()
            }
            BluetoothProtocol.CMD_SEEK -> {
                controller?.transportControls?.seekTo(cmd.pos)
                schedulePush()
            }
            BluetoothProtocol.CMD_VOL_UP -> {
                adjustMediaVolume(AudioManager.ADJUST_RAISE, "VOL_UP")
                pushState(scheduleArt = false)
            }
            BluetoothProtocol.CMD_VOL_DOWN -> {
                adjustMediaVolume(AudioManager.ADJUST_LOWER, "VOL_DOWN")
                pushState(scheduleArt = false)
            }
            BluetoothProtocol.CMD_WAKE_SCREEN -> wakeScreenForHidVolume()
            BluetoothProtocol.CMD_SYNC -> pushState(scheduleArt = false)
            else -> if (BuildConfig.DEBUG) Log.d(TAG, "Unknown command: ${cmd.cmd}")
        }
    }

    private fun adjustMediaVolume(direction: Int, label: String) {
        val before = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "$label adjustStreamVolume: $before -> ${audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)}")
        }
    }
}
