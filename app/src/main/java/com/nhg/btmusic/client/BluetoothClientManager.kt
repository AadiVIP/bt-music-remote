package com.nhg.btmusic.client

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.util.Log
import com.nhg.btmusic.BuildConfig
import com.nhg.btmusic.protocol.ArtPacket
import com.nhg.btmusic.protocol.BluetoothProtocol
import com.nhg.btmusic.protocol.RemoteCommand
import com.nhg.btmusic.protocol.TrackState
import com.nhg.btmusic.protocol.parseArt
import com.nhg.btmusic.protocol.parseState
import com.nhg.btmusic.protocol.toJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID

sealed class ClientStatus {
    data object DISCONNECTED : ClientStatus()
    data object CONNECTING : ClientStatus()
    data class CONNECTED(val deviceName: String) : ClientStatus()
}

/**
 * Controller-side RFCOMM client. Connects to the host phone, receives
 * TrackState packets and sends RemoteCommand packets. Auto-reconnects every
 * 3 seconds while [shouldStayConnected] is true.
 */
object BluetoothClientManager {

    private const val TAG = "BluetoothClient"
    private const val RECONNECT_DELAY_MS = 3000L

    private val uuid: UUID = UUID.fromString(BluetoothProtocol.APP_UUID)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendMutex = Mutex()

    private val _status = MutableStateFlow<ClientStatus>(ClientStatus.DISCONNECTED)
    val status: StateFlow<ClientStatus> = _status.asStateFlow()

    private val _trackState = MutableStateFlow<TrackState?>(null)
    val trackState: StateFlow<TrackState?> = _trackState.asStateFlow()

    private val _artPacket = MutableStateFlow<ArtPacket?>(null)
    val artPacket: StateFlow<ArtPacket?> = _artPacket.asStateFlow()

    @Volatile
    private var device: BluetoothDevice? = null

    @Volatile
    private var shouldStayConnected = false

    @Volatile
    private var socket: BluetoothSocket? = null

    private var connectJob: Job? = null

    @Synchronized
    fun connect(target: BluetoothDevice) {
        shouldStayConnected = false
        connectJob?.cancel()
        connectJob = null
        closeQuietly(socket)
        socket = null

        device = target
        shouldStayConnected = true
        _trackState.value = null
        _artPacket.value = null
        _status.value = ClientStatus.CONNECTING
        connectJob = scope.launch { connectionLoop() }
    }

    @Synchronized
    fun disconnect() {
        shouldStayConnected = false
        connectJob?.cancel()
        connectJob = null
        closeQuietly(socket)
        socket = null
        _status.value = ClientStatus.DISCONNECTED
        _trackState.value = null
        _artPacket.value = null
    }

    /** Sends a command line; safe to call from the main thread. */
    fun sendCommand(cmd: String, pos: Long = 0L) {
        val line = RemoteCommand(cmd, pos).toJson().toString()
        if (BuildConfig.DEBUG) Log.d(TAG, "sendCommand: $line")
        scope.launch {
            sendMutex.withLock {
                val sock = socket ?: run {
                    Log.w(TAG, "sendCommand dropped (not connected): $cmd")
                    return@withLock
                }
                writeLine(sock, line)
            }
        }
    }

    private suspend fun connectionLoop() {
        while (shouldStayConnected && currentCoroutineContext().isActive) {
            val target = device ?: break
            _status.value = ClientStatus.CONNECTING
            var sock: BluetoothSocket? = null
            try {
                sock = target.createRfcommSocketToServiceRecord(uuid)
                socket = sock
                sock.connect()
                if (!shouldStayConnected) {
                    closeQuietly(sock)
                    break
                }
                val name = try {
                    target.name?.takeIf { it.isNotBlank() } ?: target.address
                } catch (e: SecurityException) {
                    target.address ?: "Bluetooth device"
                }
                _status.value = ClientStatus.CONNECTED(name)
                Log.i(TAG, "Connected to $name")
                readLoop(sock)
            } catch (e: CancellationException) {
                closeQuietly(sock)
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Connection attempt failed: ${e.message}")
            } finally {
                if (socket === sock) socket = null
                closeQuietly(sock)
            }

            if (!shouldStayConnected || !currentCoroutineContext().isActive) break

            // Socket dropped or attempt failed: show reconnecting state, then retry.
            _status.value = ClientStatus.CONNECTING
            delay(RECONNECT_DELAY_MS)
        }

        if (!shouldStayConnected && currentCoroutineContext().isActive) {
            _status.value = ClientStatus.DISCONNECTED
        }
    }

    private suspend fun readLoop(sock: BluetoothSocket) {
        // Ask the host for a full state snapshot right after connecting.
        sendMutex.withLock {
            writeLine(sock, RemoteCommand(BluetoothProtocol.CMD_SYNC).toJson().toString())
        }

        val reader = BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8))
        try {
            while (shouldStayConnected) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                val json = try {
                    JSONObject(line)
                } catch (e: Exception) {
                    Log.w(TAG, "Malformed packet: ${e.message}")
                    continue
                }
                when (json.optString("type")) {
                    BluetoothProtocol.TYPE_STATE -> {
                        val state = parseState(json) ?: continue
                        _trackState.value = state
                    }
                    BluetoothProtocol.TYPE_ART -> {
                        val art = parseArt(json) ?: continue
                        _artPacket.value = art
                    }
                }
            }
        } finally {
            closeQuietly(reader)
        }
    }

    private fun writeLine(sock: BluetoothSocket, line: String) {
        try {
            val out: OutputStream = sock.outputStream
            out.write((line + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
        } catch (e: Exception) {
            Log.w(TAG, "Write failed: ${e.message}")
            closeQuietly(sock)
        }
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }
}
