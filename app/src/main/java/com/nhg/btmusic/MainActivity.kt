package com.nhg.btmusic

import android.Manifest
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.palette.graphics.Palette
import com.google.android.material.slider.Slider
import com.nhg.btmusic.client.BluetoothClientManager
import com.nhg.btmusic.client.BluetoothHidVolumeClient
import com.nhg.btmusic.client.ClientStatus
import com.nhg.btmusic.databinding.ActivityMainBinding
import com.nhg.btmusic.host.BluetoothHostServer
import com.nhg.btmusic.host.HostForegroundService
import com.nhg.btmusic.host.HostStatus
import com.nhg.btmusic.protocol.ArtPacket
import com.nhg.btmusic.protocol.BluetoothProtocol
import com.nhg.btmusic.protocol.TrackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.zip.CRC32

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val PREFS_NAME = "bt_music_prefs"
        private const val KEY_MODE = "last_mode"
        private const val KEY_LAST_MAC = "last_device_mac"
        private const val KEY_WAKE_FOR_HID_VOLUME = "wake_for_hid_volume"
        private const val MODE_HOST = "HOST"
        private const val MODE_CONTROLLER = "CONTROLLER"
        private const val WAKE_THEN_HID_DELAY_MS = 200L
        private val DEFAULT_TOP_COLOR = Color.parseColor("#1A1A1A")
    }

    private lateinit var binding: ActivityMainBinding
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    /** null = mode selector, otherwise MODE_HOST / MODE_CONTROLLER. */
    private var currentMode: String? = null
    private var pendingPermissionAction: (() -> Unit)? = null

    // Controller playback state
    private var currentTrack: TrackState? = null
    private var basePositionMs: Long = 0L
    private var basePositionSetAt: Long = 0L
    private var isSlidingSeekBar = false
    private var tickerJob: Job? = null

    // Host screen playback ticker (keeps the position readout moving between updates)
    private var hostBasePositionMs: Long = 0L
    private var hostBasePositionSetAt: Long = 0L
    private var hostTickerJob: Job? = null

    // HID Consumer Control volume sender (tablet controller side)
    private var hidVolumeClient: BluetoothHidVolumeClient? = null

    // Album art gradient
    private var currentTopColor: Int = DEFAULT_TOP_COLOR
    private var gradientAnimator: ValueAnimator? = null
    private var displayedArtHash: Long? = null
    private var artJob: Job? = null
    private var currentArtBitmap: Bitmap? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val action = pendingPermissionAction
        pendingPermissionAction = null
        if (hasRequiredPermissions()) {
            action?.invoke()
        } else {
            toast(getString(R.string.permission_required))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupPill(binding.connectionStatusText)
        setupControllerViews()
        setupClickListeners()
        observeState()

        val savedMode = prefs.getString(KEY_MODE, null)
        if (savedMode == MODE_HOST || savedMode == MODE_CONTROLLER) {
            enterMode(savedMode, persist = false)
        } else {
            showModeSelector()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshHostUi()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && currentMode == MODE_CONTROLLER) {
            applyImmersiveFullscreen()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rebindLayout()
    }

    override fun onDestroy() {
        gradientAnimator?.cancel()
        artJob?.cancel()
        stopTicker()
        stopHostTicker()
        releaseHidVolume()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Setup
    // ---------------------------------------------------------------------

    private fun setupPill(tv: TextView) {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 1000f
            setColor(ContextCompat.getColor(this@MainActivity, R.color.pill_background))
        }
        tv.background = bg
        val h = dp(11)
        val v = dp(4)
        tv.setPadding(h, v, h, v)
    }

    private fun setupControllerViews() {
        binding.trackTitleText.isSelected = true
        updateGradient(currentTopColor)

        binding.seekSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                isSlidingSeekBar = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                isSlidingSeekBar = false
                val pos = slider.value.toLong().coerceAtLeast(0L)
                basePositionMs = pos
                basePositionSetAt = SystemClock.elapsedRealtime()
                binding.elapsedText.text = formatTime(pos)
                BluetoothClientManager.sendCommand(BluetoothProtocol.CMD_SEEK, pos)
            }
        })
        binding.seekSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                binding.elapsedText.text = formatTime(value.toLong())
            }
        }
    }

    private fun setupClickListeners() = with(binding) {
        hostModeButton.setOnClickListener { enterMode(MODE_HOST) }
        controllerModeButton.setOnClickListener { enterMode(MODE_CONTROLLER) }
        hostSwitchModeButton.setOnClickListener { showModeSelector() }
        controllerSwitchModeButton.setOnClickListener { showModeSelector() }

        openNotificationAccessButton.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (e: Exception) {
                Log.w(TAG, "Unable to open notification listener settings", e)
                toast(getString(R.string.notification_access_denied))
            }
        }
        hostToggleButton.setOnClickListener { toggleHostServer() }

        devicePickerButton.setOnClickListener {
            ensurePermissions { showDevicePicker() }
        }
        playPauseButton.setOnClickListener {
            BluetoothClientManager.sendCommand(BluetoothProtocol.CMD_PLAY_PAUSE)
        }
        prevButton.setOnClickListener {
            BluetoothClientManager.sendCommand(BluetoothProtocol.CMD_PREV)
        }
        nextButton.setOnClickListener {
            BluetoothClientManager.sendCommand(BluetoothProtocol.CMD_NEXT)
        }
        volumeDownButton.setOnClickListener { handleControllerVolume(up = false) }
        volumeUpButton.setOnClickListener { handleControllerVolume(up = true) }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    BluetoothHostServer.status.collect { status ->
                        renderHostStatus(status)
                    }
                }
                launch {
                    BluetoothHostServer.trackState.collect { state ->
                        renderHostTrack(state)
                    }
                }
                launch {
                    BluetoothClientManager.status.collect { status ->
                        renderConnectionStatus(status)
                    }
                }
                launch {
                    BluetoothClientManager.trackState.collect { state ->
                        if (state != null) applyTrackState(state) else clearTrackState()
                    }
                }
                launch {
                    BluetoothClientManager.artPacket.collect { art ->
                        if (art != null) applyArtPacket(art)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Mode handling
    // ---------------------------------------------------------------------

    private fun showModeSelector() {
        currentMode = null
        prefs.edit().remove(KEY_MODE).apply()
        stopTicker()
        stopHostTicker()
        releaseHidVolume()
        if (BluetoothHostServer.status.value !is HostStatus.STOPPED) {
            HostForegroundService.stop(this)
        }
        exitImmersiveFullscreen()
        binding.hostContainer.visibility = View.GONE
        binding.controllerContainer.visibility = View.GONE
        showContainer(binding.modeSelectorContainer)
        refreshHostUi()
    }

    /**
     * The manifest declares configChanges (orientation|screenSize|screenLayout),
     * so the activity is not recreated on rotation. Re-inflate manually to pick
     * up layout-land and restore the current mode / playback state.
     */
    private fun rebindLayout() {
        gradientAnimator?.cancel()
        gradientAnimator = null
        binding.albumArt.animate().cancel()
        binding.artPlaceholder.animate().cancel()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupPill(binding.connectionStatusText)
        setupControllerViews()
        setupClickListeners()

        val mode = currentMode
        binding.modeSelectorContainer.visibility = if (mode == null) View.VISIBLE else View.GONE
        binding.hostContainer.visibility = if (mode == MODE_HOST) View.VISIBLE else View.GONE
        binding.controllerContainer.visibility =
            if (mode == MODE_CONTROLLER) View.VISIBLE else View.GONE

        refreshHostUi()
        renderConnectionStatus(BluetoothClientManager.status.value)
        isSlidingSeekBar = false
        bindControllerUi()

        if (mode == MODE_CONTROLLER) {
            applyImmersiveFullscreen()
            updateTicker()
        }
    }

    private fun enterMode(mode: String, persist: Boolean = true) {
        currentMode = mode
        if (persist) prefs.edit().putString(KEY_MODE, mode).apply()

        binding.modeSelectorContainer.visibility = View.GONE
        if (mode == MODE_HOST) {
            stopTicker()
            exitImmersiveFullscreen()
            updateHostTicker()
            BluetoothClientManager.disconnect()
            binding.controllerContainer.visibility = View.GONE
            showContainer(binding.hostContainer)
            refreshHostUi()
        } else {
            stopHostTicker()
            binding.hostContainer.visibility = View.GONE
            showContainer(binding.controllerContainer)
            if (BluetoothHostServer.status.value !is HostStatus.STOPPED) {
                HostForegroundService.stop(this)
            }
            applyImmersiveFullscreen()
            ensurePermissions { autoConnectLastDevice() }
            updateTicker()
        }
    }

    private fun showContainer(view: View) {
        view.alpha = 0f
        view.visibility = View.VISIBLE
        view.animate().alpha(1f).setDuration(180L).start()
    }

    private fun applyImmersiveFullscreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attrs = window.attributes
            attrs.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = attrs
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun exitImmersiveFullscreen() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())
    }

    // ---------------------------------------------------------------------
    // Permissions & Bluetooth devices
    // ---------------------------------------------------------------------

    private fun requiredPermissions(): List<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list
    }

    private fun hasRequiredPermissions(): Boolean = requiredPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensurePermissions(action: () -> Unit) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            action()
            return
        }
        pendingPermissionAction = action
        permissionLauncher.launch(missing.toTypedArray())
    }

    private fun bluetoothAdapter(): BluetoothAdapter? =
        (getSystemService(BluetoothManager::class.java))?.adapter

    private fun showDevicePicker() {
        val adapter = bluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) {
            toast(getString(R.string.bluetooth_unavailable))
            return
        }
        val devices: List<BluetoothDevice> = try {
            adapter.bondedDevices?.toList() ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
        if (devices.isEmpty()) {
            toast(getString(R.string.device_picker_empty))
            return
        }
        val labels = devices.map { device ->
            val name = try {
                device.name?.takeIf { it.isNotBlank() }
            } catch (e: SecurityException) {
                null
            } ?: getString(R.string.unknown_device)
            "$name\n${device.address}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(R.string.device_picker_title)
            .setItems(labels) { _, which ->
                val device = devices[which]
                prefs.edit().putString(KEY_LAST_MAC, device.address).apply()
                BluetoothClientManager.connect(device)
                startHidVolume(device)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun autoConnectLastDevice() {
        val mac = prefs.getString(KEY_LAST_MAC, null) ?: return
        val adapter = bluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) return
        val status = BluetoothClientManager.status.value
        if (status is ClientStatus.CONNECTED || status is ClientStatus.CONNECTING) {
            try {
                startHidVolume(adapter.getRemoteDevice(mac))
            } catch (_: Exception) {
            }
            return
        }
        try {
            val device = adapter.getRemoteDevice(mac)
            BluetoothClientManager.connect(device)
            startHidVolume(device)
        } catch (e: Exception) {
            Log.w(TAG, "Auto-connect failed", e)
        }
    }

    private fun startHidVolume(device: BluetoothDevice) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val client = hidVolumeClient
            ?: BluetoothHidVolumeClient(applicationContext).also { hidVolumeClient = it }
        client.start(device)
    }

    private fun releaseHidVolume() {
        hidVolumeClient?.release()
        hidVolumeClient = null
    }

    /**
     * Tablet volume buttons: prefer the HID Consumer Control channel (handled by the
     * phone's input stack, so it bypasses OEM AudioManager volume restrictions).
     * When the phone screen is off, ask the host to briefly wake it first, then send
     * the HID report. Falls back to RFCOMM VOL_UP/VOL_DOWN if HID is not connected.
     */
    private fun handleControllerVolume(up: Boolean) {
        val hid = hidVolumeClient
        if (hid != null && hid.isConnected()) {
            if (currentTrack?.screenOn == false) {
                BluetoothClientManager.sendCommand(BluetoothProtocol.CMD_WAKE_SCREEN)
                lifecycleScope.launch {
                    delay(WAKE_THEN_HID_DELAY_MS)
                    sendHidVolumeWithFallback(up)
                }
            } else {
                sendHidVolumeWithFallback(up)
            }
        } else {
            BluetoothClientManager.sendCommand(
                if (up) BluetoothProtocol.CMD_VOL_UP else BluetoothProtocol.CMD_VOL_DOWN
            )
        }
    }

    private fun sendHidVolumeWithFallback(up: Boolean) {
        val sent = if (up) {
            hidVolumeClient?.sendVolumeUp() == true
        } else {
            hidVolumeClient?.sendVolumeDown() == true
        }
        if (sent) {
            if (BuildConfig.DEBUG) Log.d(TAG, if (up) "VOL_UP sent via HID" else "VOL_DOWN sent via HID")
        } else {
            BluetoothClientManager.sendCommand(
                if (up) BluetoothProtocol.CMD_VOL_UP else BluetoothProtocol.CMD_VOL_DOWN
            )
        }
    }

    // ---------------------------------------------------------------------
    // Host screen
    // ---------------------------------------------------------------------

    private fun isNotificationAccessGranted(): Boolean = try {
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
    } catch (e: Exception) {
        false
    }

    private fun refreshHostUi() {
        val granted = isNotificationAccessGranted()
        binding.notificationStatusText.text = getString(
            if (granted) R.string.notification_access_granted
            else R.string.notification_access_denied
        )
        binding.notificationStatusText.setTextColor(
            ContextCompat.getColor(this, if (granted) R.color.accent else R.color.text_secondary)
        )
        setupWakeForHidVolumeSwitch()
        renderHostStatus(BluetoothHostServer.status.value)
        renderHostTrack(BluetoothHostServer.trackState.value)
    }

    private fun isWakeForHidVolumeEnabled(): Boolean {
        val defaultValue = Build.MANUFACTURER.equals("vivo", ignoreCase = true)
        return prefs.getBoolean(KEY_WAKE_FOR_HID_VOLUME, defaultValue)
    }

    private fun setupWakeForHidVolumeSwitch() {
        val switch = binding.wakeForHidVolumeSwitch
        switch.setOnCheckedChangeListener(null)
        switch.isChecked = isWakeForHidVolumeEnabled()
        switch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_WAKE_FOR_HID_VOLUME, checked).apply()
        }
    }

    private fun toggleHostServer() {
        val running = BluetoothHostServer.status.value !is HostStatus.STOPPED
        if (running) {
            HostForegroundService.stop(this)
        } else {
            ensurePermissions {
                HostForegroundService.start(this)
            }
        }
    }

    private fun renderHostStatus(status: HostStatus) {
        binding.hostStatusText.text = when (status) {
            is HostStatus.STOPPED -> getString(R.string.host_status_stopped)
            is HostStatus.WAITING -> getString(R.string.host_status_waiting)
            is HostStatus.CONNECTED -> getString(R.string.host_status_connected, status.deviceName)
        }
        binding.hostStatusText.setTextColor(
            ContextCompat.getColor(
                this,
                when (status) {
                    is HostStatus.STOPPED -> R.color.text_tertiary
                    is HostStatus.WAITING -> R.color.accent
                    is HostStatus.CONNECTED -> R.color.white
                }
            )
        )
        binding.hostToggleButton.text = getString(
            if (status is HostStatus.STOPPED) R.string.start_host_server
            else R.string.stop_host_server
        )
    }

    private fun renderHostTrack(state: TrackState?) {
        if (state == null || state.title.isBlank()) {
            stopHostTicker()
            hostBasePositionMs = 0L
            hostBasePositionSetAt = 0L
            binding.hostTrackTitle.text = getString(R.string.host_no_track)
            binding.hostTrackArtist.text = getString(R.string.host_no_track_hint)
            binding.hostTrackMeta.text = ""
            return
        }
        hostBasePositionMs = state.positionMs.coerceAtLeast(0L)
        hostBasePositionSetAt = SystemClock.elapsedRealtime()
        binding.hostTrackTitle.text = state.title
        binding.hostTrackArtist.text = state.artist.ifBlank { getString(R.string.unknown_artist) }
        renderHostTrackMeta(state, hostBasePositionMs)
        updateHostTicker()
    }

    private fun renderHostTrackMeta(state: TrackState, positionMs: Long) {
        val metaRes = if (state.isPlaying) R.string.host_meta_playing else R.string.host_meta_paused
        binding.hostTrackMeta.text = getString(
            metaRes,
            formatTime(positionMs.coerceIn(0L, state.durationMs.coerceAtLeast(positionMs))),
            formatTime(state.durationMs),
            state.volume,
            state.maxVolume
        )
    }

    private fun updateHostTicker() {
        val state = BluetoothHostServer.trackState.value
        val shouldTick = currentMode == MODE_HOST &&
            state != null &&
            state.title.isNotBlank() &&
            state.isPlaying &&
            state.durationMs > 0L
        if (shouldTick) startHostTicker() else stopHostTicker()
    }

    private fun startHostTicker() {
        if (hostTickerJob?.isActive == true) return
        hostTickerJob = lifecycleScope.launch {
            while (isActive) {
                delay(500L)
                tickHostPlayback()
            }
        }
    }

    private fun stopHostTicker() {
        hostTickerJob?.cancel()
        hostTickerJob = null
    }

    private fun tickHostPlayback() {
        if (currentMode != MODE_HOST) return
        val state = BluetoothHostServer.trackState.value ?: return
        if (!state.isPlaying || state.durationMs <= 0L) return
        val pos = (hostBasePositionMs + (SystemClock.elapsedRealtime() - hostBasePositionSetAt))
            .coerceIn(0L, state.durationMs)
        renderHostTrackMeta(state, pos)
    }

    // ---------------------------------------------------------------------
    // Controller screen
    // ---------------------------------------------------------------------

    private fun renderConnectionStatus(status: ClientStatus) {
        binding.connectionStatusText.text = when (status) {
            is ClientStatus.DISCONNECTED -> getString(R.string.status_disconnected)
            is ClientStatus.CONNECTING -> getString(R.string.status_connecting)
            is ClientStatus.CONNECTED -> getString(R.string.status_connected, status.deviceName)
        }
    }

    private fun applyTrackState(state: TrackState) {
        currentTrack = state
        basePositionMs = state.positionMs.coerceAtLeast(0L)
        basePositionSetAt = SystemClock.elapsedRealtime()
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "applyTrackState key=${state.trackKey} vol=${state.volume}/${state.maxVolume} playing=${state.isPlaying} screenOn=${state.screenOn}")
        }

        // Text first: title, artist, play state, seek bar and volume render immediately.
        updateTrackTexts(state)

        val duration = state.durationMs.coerceAtLeast(0L)
        if (!isSlidingSeekBar) {
            binding.elapsedText.text = formatTime(state.positionMs.coerceAtLeast(0L))
            updateSeekSlider(state.positionMs.coerceIn(0L, duration), duration)
        }

        // Backward compatibility with old hosts that inline artBase64 in STATE.
        val embeddedArt = state.artBase64
        if (embeddedArt != null) {
            val key = state.trackKey.ifEmpty { BluetoothProtocol.trackKeyOf(state.title, state.artist) }
            val hash = CRC32().apply { update(embeddedArt.toByteArray(Charsets.UTF_8)) }.value
            applyArtPacket(ArtPacket(key, hash, embeddedArt))
        }

        updateTicker()
    }

    private fun updateTrackTexts(state: TrackState) {
        val title = state.title.ifBlank { getString(R.string.nothing_playing) }
        if (binding.trackTitleText.text.toString() != title) {
            binding.trackTitleText.text = title
            binding.trackTitleText.isSelected = false
            binding.trackTitleText.isSelected = true
        }
        binding.trackArtistText.text = state.artist.ifBlank { getString(R.string.unknown_artist) }
        binding.durationText.text = formatTime(state.durationMs)
        binding.volumeText.text = getString(R.string.volume_format, state.volume, state.maxVolume)
        binding.playPauseButton.setImageResource(
            if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
        binding.playPauseButton.contentDescription = getString(
            if (state.isPlaying) R.string.cd_pause else R.string.cd_play
        )
    }

    /** Restores the controller screen from in-memory state after a layout re-inflation. */
    private fun bindControllerUi() {
        val state = currentTrack
        if (state != null) {
            updateTrackTexts(state)
            val duration = state.durationMs.coerceAtLeast(0L)
            binding.elapsedText.text = formatTime(state.positionMs.coerceAtLeast(0L))
            updateSeekSlider(state.positionMs.coerceIn(0L, duration), duration)
        } else {
            binding.trackTitleText.text = getString(R.string.nothing_playing)
            binding.trackArtistText.text = getString(R.string.unknown_artist)
            binding.elapsedText.text = getString(R.string.time_zero)
            binding.durationText.text = getString(R.string.time_zero)
            binding.volumeText.text = getString(R.string.volume_format, 0, 15)
            binding.playPauseButton.setImageResource(R.drawable.ic_play)
            binding.playPauseButton.contentDescription = getString(R.string.cd_play)
            binding.seekSlider.value = 0f
            if (binding.seekSlider.valueTo != 1f) binding.seekSlider.valueTo = 1f
            binding.seekSlider.isEnabled = false
        }
        binding.trackTitleText.isSelected = false
        binding.trackTitleText.isSelected = true

        val bitmap = currentArtBitmap
        if (bitmap != null) {
            binding.albumArt.setImageBitmap(bitmap)
            binding.albumArt.alpha = 1f
            binding.artPlaceholder.alpha = 0f
        } else {
            binding.albumArt.setImageDrawable(null)
            binding.albumArt.alpha = 0f
            binding.artPlaceholder.alpha = 0.22f
        }
        updateGradient(currentTopColor)
    }

    private fun updateSeekSlider(positionMs: Long, durationMs: Long) {
        val slider = binding.seekSlider
        if (durationMs > 0L) {
            val maxValue = durationMs.toFloat()
            if (slider.value > maxValue) slider.value = maxValue
            if (slider.valueTo != maxValue) slider.valueTo = maxValue
            slider.value = positionMs.toFloat().coerceIn(0f, maxValue)
            slider.isEnabled = true
        } else {
            slider.value = 0f
            if (slider.valueTo != 1f) slider.valueTo = 1f
            slider.isEnabled = false
        }
    }

    private fun clearTrackState() {
        currentTrack = null
        stopTicker()
        binding.trackTitleText.text = getString(R.string.nothing_playing)
        binding.trackArtistText.text = getString(R.string.unknown_artist)
        binding.elapsedText.text = getString(R.string.time_zero)
        binding.durationText.text = getString(R.string.time_zero)
        binding.volumeText.text = getString(R.string.volume_format, 0, 15)
        binding.playPauseButton.setImageResource(R.drawable.ic_play)
        binding.playPauseButton.contentDescription = getString(R.string.cd_play)
        binding.seekSlider.value = 0f
        if (binding.seekSlider.valueTo != 1f) binding.seekSlider.valueTo = 1f
        binding.seekSlider.isEnabled = false
        clearAlbumArt()
    }

    // ---------------------------------------------------------------------
    // Album art + palette gradient
    // ---------------------------------------------------------------------

    /**
     * Handles a dedicated ART packet off the main thread: Base64 decode + bitmap
     * decode + palette extraction all run on Dispatchers.Default, then the image
     * (160 ms crossfade) and gradient (220 ms ValueAnimator) are applied together
     * on the main thread in one frame.
     */
    private fun applyArtPacket(art: ArtPacket) {
        val latestKey = currentTrack?.let {
            it.trackKey.ifEmpty { BluetoothProtocol.trackKeyOf(it.title, it.artist) }
        }
        if (art.trackKey.isNotEmpty() && latestKey != null && art.trackKey != latestKey) {
            if (BuildConfig.DEBUG) Log.d(TAG, "Ignoring stale ART key=${art.trackKey} current=$latestKey")
            return
        }
        if (art.artHash == displayedArtHash) return
        artJob?.cancel()
        artJob = null
        if (art.artBase64.isEmpty()) {
            // Host explicitly has no cover for this track: clear to placeholder.
            displayedArtHash = art.artHash
            currentArtBitmap = null
            clearAlbumArtView()
            return
        }
        artJob = lifecycleScope.launch {
            val decoded = withContext(Dispatchers.Default) {
                try {
                    val bytes = Base64.decode(art.artBase64, Base64.DEFAULT)
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: return@withContext null
                    val palette = Palette.from(bmp)
                        .resizeBitmapArea(64 * 64)
                        .maximumColorCount(8)
                        .generate()
                    val color = palette.getDarkVibrantColor(
                        palette.getDominantColor(DEFAULT_TOP_COLOR)
                    )
                    Triple(bmp, color, bytes.size)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to decode album art", e)
                    null
                }
            } ?: return@launch
            if (!isActive) return@launch
            // Drop the result if the track changed while we were decoding.
            val latest = currentTrack?.let {
                it.trackKey.ifEmpty { BluetoothProtocol.trackKeyOf(it.title, it.artist) }
            }
            if (art.trackKey.isNotEmpty() && latest != null && art.trackKey != latest) {
                return@launch
            }
            val (bitmap, topColor, byteCount) = decoded
            displayedArtHash = art.artHash
            currentArtBitmap = bitmap
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "ART rendered key=${art.trackKey} hash=${art.artHash} bytes=$byteCount")
            }
            showAlbumArt(bitmap, topColor)
        }
    }

    private fun showAlbumArt(bitmap: Bitmap, topColor: Int) {
        val view = binding.albumArt
        view.animate().cancel()
        binding.artPlaceholder.animate().cancel()
        binding.artPlaceholder.animate().alpha(0f).setDuration(160L).start()

        if (view.drawable != null && view.alpha > 0.5f) {
            view.animate().alpha(0f).setDuration(80L).withEndAction {
                view.setImageBitmap(bitmap)
                view.animate().alpha(1f).setDuration(160L).start()
            }.start()
        } else {
            view.setImageBitmap(bitmap)
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(160L).start()
        }
        // Same main-thread frame as the image swap.
        animateGradient(topColor, 220L)
    }

    private fun clearAlbumArt() {
        displayedArtHash = null
        currentArtBitmap = null
        artJob?.cancel()
        artJob = null
        clearAlbumArtView()
    }

    private fun clearAlbumArtView() {
        val view = binding.albumArt
        view.animate().cancel()
        view.setImageDrawable(null)
        view.alpha = 0f
        binding.artPlaceholder.animate().cancel()
        binding.artPlaceholder.alpha = 0.22f
        animateGradient(DEFAULT_TOP_COLOR, 220L)
    }

    private fun animateGradient(targetColor: Int, durationMs: Long = 220L) {
        gradientAnimator?.cancel()
        if (currentTopColor == targetColor || durationMs <= 0L) {
            updateGradient(targetColor)
            return
        }
        val animator = ValueAnimator.ofObject(ArgbEvaluator(), currentTopColor, targetColor)
        animator.duration = durationMs
        animator.addUpdateListener { animation ->
            updateGradient(animation.animatedValue as Int)
        }
        gradientAnimator = animator
        animator.start()
    }

    private fun updateGradient(color: Int) {
        currentTopColor = color
        val colors = intArrayOf(color, Color.BLACK)
        val drawable = binding.gradientOverlay.background as? GradientDrawable
        if (drawable != null) {
            drawable.colors = colors
        } else {
            binding.gradientOverlay.background =
                GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors)
        }
    }

    // ---------------------------------------------------------------------
    // Playback ticker
    // ---------------------------------------------------------------------

    private fun updateTicker() {
        val playing = currentMode == MODE_CONTROLLER && currentTrack?.isPlaying == true
        if (playing) startTicker() else stopTicker()
    }

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = lifecycleScope.launch {
            while (isActive) {
                delay(500L)
                tickPlayback()
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun tickPlayback() {
        if (currentMode != MODE_CONTROLLER) return
        val state = currentTrack ?: return
        if (!state.isPlaying) return
        val duration = state.durationMs
        if (duration <= 0L) return
        val pos = (basePositionMs + (SystemClock.elapsedRealtime() - basePositionSetAt))
            .coerceIn(0L, duration)
        if (!isSlidingSeekBar) {
            binding.elapsedText.text = formatTime(pos)
            val slider = binding.seekSlider
            val maxValue = duration.toFloat()
            if (slider.valueTo == maxValue) {
                val target = pos.toFloat().coerceIn(0f, maxValue)
                if (slider.value != target) slider.value = target
            }
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private fun formatTime(ms: Long): String {
        val totalSeconds = ms.coerceAtLeast(0L) / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
