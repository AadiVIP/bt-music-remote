package com.nhg.btmusic.client

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import com.nhg.btmusic.BuildConfig
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Sends Consumer Control HID reports (Volume Increment / Decrement) to the
 * host phone. HID volume reports are handled by the phone's input stack, the
 * same way a physical keyboard/headset volume key is handled, so they still
 * work on OEM builds that block third-party AudioManager volume changes.
 */
@RequiresApi(Build.VERSION_CODES.P)
class BluetoothHidVolumeClient(private val context: Context) {

    companion object {
        private const val TAG = "HidVolume"
        private const val REPORT_ID = 1
        private const val USAGE_VOLUME_INCREMENT: Byte = 0x01
        private const val USAGE_VOLUME_DECREMENT: Byte = 0x02

        private val CONSUMER_HID_DESCRIPTOR = byteArrayOf(
            0x05.toByte(), 0x0C.toByte(), // Usage Page (Consumer)
            0x09.toByte(), 0x01.toByte(), // Usage (Consumer Control)
            0xA1.toByte(), 0x01.toByte(), // Collection (Application)
            0x85.toByte(), 0x01.toByte(), //   Report ID (1)
            0x15.toByte(), 0x00.toByte(), //   Logical Minimum (0)
            0x25.toByte(), 0x01.toByte(), //   Logical Maximum (1)
            0x75.toByte(), 0x01.toByte(), //   Report Size (1)
            0x95.toByte(), 0x02.toByte(), //   Report Count (2)
            0x09.toByte(), 0xE9.toByte(), //   Usage (Volume Increment) -> 0x01
            0x09.toByte(), 0xEA.toByte(), //   Usage (Volume Decrement) -> 0x02
            0x81.toByte(), 0x02.toByte(), //   Input (Data, Var, Abs)
            0x75.toByte(), 0x06.toByte(), //   Report Size (6)
            0x95.toByte(), 0x01.toByte(), //   Report Count (1)
            0x81.toByte(), 0x03.toByte(), //   Input (Const, Var, Abs)
            0xC0.toByte()                 // End Collection
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var hidDevice: BluetoothHidDevice? = null

    @Volatile
    private var registered = false

    @Volatile
    private var connectedDevice: BluetoothDevice? = null

    @Volatile
    private var hostDevice: BluetoothDevice? = null

    private var proxyRequested = false

    private val sdpSettings = BluetoothHidDeviceAppSdpSettings(
        "BTMusicRemote",
        "Media Volume Control",
        "NHG",
        BluetoothHidDevice.SUBCLASS1_NONE,
        CONSUMER_HID_DESCRIPTOR
    )

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val hid = proxy as? BluetoothHidDevice
            if (hid == null) {
                Log.w(TAG, "HID_DEVICE unsupported on this device")
                proxyRequested = false
                return
            }
            hidDevice = hid
            val ok = try {
                hid.registerApp(sdpSettings, null, null, executor, callback)
            } catch (e: Exception) {
                Log.w(TAG, "registerApp failed", e)
                false
            }
            Log.i(TAG, "registerApp returned $ok")
            if (!ok) {
                Log.w(TAG, "HID_DEVICE unsupported on this device")
                closeProfileProxy()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            Log.w(TAG, "HID_DEVICE service disconnected")
            hidDevice = null
            registered = false
            connectedDevice = null
            proxyRequested = false
        }
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, isRegistered: Boolean) {
            registered = isRegistered
            Log.i(TAG, "onAppStatusChanged(registered=$isRegistered, plugged=${pluggedDevice?.address})")
            if (isRegistered) {
                val host = hostDevice ?: pluggedDevice
                if (host != null) {
                    mainHandler.post { connectToHost(host) }
                }
            } else {
                connectedDevice = null
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            Log.i(TAG, "onConnectionStateChanged(${device.address}, state=$state)")
            if (state == BluetoothProfile.STATE_CONNECTED) {
                connectedDevice = device
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                if (connectedDevice?.address == device.address) connectedDevice = null
            }
        }
    }

    /** Starts the HID device profile and connects it to [host]. */
    fun start(host: BluetoothDevice) {
        val adapter = try {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (e: Exception) {
            null
        }
        val enabled = try {
            adapter?.isEnabled == true
        } catch (e: SecurityException) {
            Log.w(TAG, "Bluetooth permission missing", e)
            false
        }
        if (adapter == null || !enabled) {
            Log.w(TAG, "Bluetooth adapter unavailable")
            return
        }
        hostDevice = host
        val hid = hidDevice
        if (hid != null) {
            if (registered) connectToHost(host)
            return
        }
        if (proxyRequested) return
        proxyRequested = true
        val ok = try {
            adapter.getProfileProxy(context, serviceListener, BluetoothProfile.HID_DEVICE)
        } catch (e: Exception) {
            Log.w(TAG, "getProfileProxy failed", e)
            false
        }
        Log.i(TAG, "getProfileProxy(HID_DEVICE) returned $ok")
        if (!ok) {
            proxyRequested = false
            Log.w(TAG, "HID_DEVICE unsupported on this device")
        }
    }

    private fun connectToHost(host: BluetoothDevice) {
        val hid = hidDevice ?: return
        if (!registered) return
        try {
            val ok = hid.connect(host)
            Log.i(TAG, "connect(${host.address}) returned $ok")
        } catch (e: Exception) {
            Log.w(TAG, "connect failed", e)
        }
    }

    fun sendVolumeUp(): Boolean = sendVolume(USAGE_VOLUME_INCREMENT, "VOL_UP")

    fun sendVolumeDown(): Boolean = sendVolume(USAGE_VOLUME_DECREMENT, "VOL_DOWN")

    private fun sendVolume(usageBit: Byte, label: String): Boolean {
        if (executor.isShutdown) return false
        val hid = hidDevice ?: return false
        val device = connectedDevice ?: return false
        val reportDown = byteArrayOf(usageBit)
        val reportUp = byteArrayOf(0x00)
        return try {
            executor.execute {
                try {
                    val sent = hid.sendReport(device, REPORT_ID, reportDown)
                    Thread.sleep(40L)
                    val released = hid.sendReport(device, REPORT_ID, reportUp)
                    if (BuildConfig.DEBUG) {
                        Log.d(TAG, "$label HID report sent=$sent released=$released to ${device.address}")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "$label HID sendReport failed", e)
                }
            }
            true
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "$label HID sender is released")
            false
        }
    }

    fun isConnected(): Boolean = connectedDevice != null

    fun release() {
        val hid = hidDevice
        val device = connectedDevice ?: hostDevice
        if (hid != null) {
            try {
                if (device != null) hid.disconnect(device)
            } catch (_: Exception) {
            }
            try {
                if (registered) hid.unregisterApp()
            } catch (_: Exception) {
            }
        }
        registered = false
        connectedDevice = null
        closeProfileProxy()
        executor.shutdown()
    }

    private fun closeProfileProxy() {
        val hid = hidDevice ?: return
        hidDevice = null
        proxyRequested = false
        try {
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
        } catch (_: Exception) {
        }
    }
}
