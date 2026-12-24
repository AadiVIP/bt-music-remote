package com.nhg.btmusic.host

import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import com.nhg.btmusic.protocol.BluetoothProtocol
import com.nhg.btmusic.protocol.RemoteCommand
import com.nhg.btmusic.protocol.TrackState
import com.nhg.btmusic.protocol.parseCommand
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
import java.io.IOException
import java.io.InputStreamReader
import java.util.UUID

sealed class HostStatus {
    data object STOPPED : HostStatus()
    data object WAITING : HostStatus()
    data class CONNECTED(val deviceName: String) : HostStatus()
}

/**
 * Host-side RFCOMM server. Listens for the controller tablet, pushes TrackState
 * updates and dispatches incoming RemoteCommand packets to the media bridge.
 */
object BluetoothHostServer {

    private const val TAG = "BluetoothHostServer"

    private val uuid: UUID = UUID.fromString(BluetoothProtocol.APP_UUID)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendMutex = Mutex()

    private val _status = MutableStateFlow<HostStatus>(HostStatus.STOPPED)
    val status: StateFlow<HostStatus> = _status.asStateFlow()

    private val _trackState = MutableStateFlow<TrackState?>(null)

    /** Latest track state seen by the media bridge (for the host screen preview). */
    val trackState: StateFlow<TrackState?> = _trackState.asStateFlow()

    @Volatile
    private var latestState: TrackState = TrackState()

    private var lastSentTitle: String? = null
    private var lastSentArtist: String? = null

    private var serverJob: Job? = null
    private var serverSocket: BluetoothServerSocket? = null

    @Volatile
    private var clientSocket: BluetoothSocket? = null

    @Volatile
    private var running = false

    @Synchronized
    fun start(context: Context) {
        if (running) return
        running = true
        lastSentTitle = null
        lastSentArtist = null
        val appContext = context.applicationContext
        serverJob = scope.launch { acceptLoop(appContext) }
    }

    @Synchronized
    fun stop() {
        running = false
        serverJob?.cancel()
        serverJob = null
        closeQuietly(serverSocket)
        serverSocket = null
        closeQuietly(clientSocket)
        clientSocket = null
        _status.value = HostStatus.STOPPED
    }

    /** Called by the media bridge whenever playback/media state changes. */
    fun updateState(state: TrackState) {
        latestState = state
        _trackState.value = state
        if (!running || clientSocket == null) return
        scope.launch {
            sendMutex.withLock {
                val socket = clientSocket ?: return@withLock
                val trackChanged = state.title != lastSentTitle || state.artist != lastSentArtist
                val line = state.toJson(includeArt = trackChanged).toString()
                writeLocked(socket, line)
            }
        }
    }

    /** Thread-safe raw line send. Returns false if the socket dropped. */
    suspend fun sendJson(line: String): Boolean = sendMutex.withLock {
        val socket = clientSocket ?: return@withLock false
        writeLocked(socket, line)
    }

    private fun writeLocked(socket: BluetoothSocket, line: String): Boolean {
        return try {
            val out = socket.outputStream
            out.write((line + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            true
        } catch (e: IOException) {
            Log.w(TAG, "Send failed: ${e.message}")
            closeQuietly(socket)
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "Send failed: ${e.message}")
            closeQuietly(socket)
            false
        }
    }

    private suspend fun acceptLoop(context: Context) {
        val adapter = try {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (e: Exception) {
            Log.w(TAG, "Bluetooth adapter unavailable", e)
            null
        }
        if (adapter == null) {
            Log.w(TAG, "No Bluetooth adapter on this device")
            running = false
            _status.value = HostStatus.STOPPED
            return
        }

        while (running && currentCoroutineContext().isActive) {
            var server: BluetoothServerSocket? = null
            try {
                if (!adapter.isEnabled) {
                    _status.value = HostStatus.STOPPED
                    delay(1000L)
                    if (running) _status.value = HostStatus.WAITING
                    continue
                }
                server = adapter.listenUsingRfcommWithServiceRecord(
                    BluetoothProtocol.SERVICE_NAME,
                    uuid
                )
                serverSocket = server
                _status.value = HostStatus.WAITING
                val socket = server.accept()
                closeQuietly(server)
                serverSocket = null
                server = null

                if (!running) {
                    closeQuietly(socket)
                    break
                }
                handleClient(socket)
            } catch (e: CancellationException) {
                closeQuietly(server)
                throw e
            } catch (e: SecurityException) {
                Log.w(TAG, "Bluetooth permission missing: ${e.message}")
                closeQuietly(server)
                if (running) {
                    _status.value = HostStatus.STOPPED
                    delay(1500L)
                }
            } catch (e: IOException) {
                closeQuietly(server)
                if (running) {
                    Log.w(TAG, "Server socket error: ${e.message}")
                    _status.value = HostStatus.WAITING
                    delay(1000L)
                }
            } finally {
                if (serverSocket === server) serverSocket = null
            }
        }
    }

    private suspend fun handleClient(socket: BluetoothSocket) {
        clientSocket = socket
        val deviceName = try {
            socket.remoteDevice?.name?.takeIf { it.isNotBlank() }
                ?: socket.remoteDevice?.address
                ?: "Unknown device"
        } catch (e: SecurityException) {
            "Bluetooth device"
        }
        _status.value = HostStatus.CONNECTED(deviceName)
        Log.i(TAG, "Client connected: $deviceName")

        try {
            // Fresh client: always deliver full state including album art.
            sendMutex.withLock {
                lastSentTitle = null
                lastSentArtist = null
                writeLocked(socket, latestState.toJson(includeArt = true).toString())
                lastSentTitle = latestState.title
                lastSentArtist = latestState.artist
            }

            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            try {
                while (running) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val json = try {
                        JSONObject(line)
                    } catch (e: Exception) {
                        Log.w(TAG, "Malformed packet: ${e.message}")
                        continue
                    }
                    val cmd: RemoteCommand = parseCommand(json) ?: continue
                    Log.i(TAG, "Received command: ${cmd.cmd} pos=${cmd.pos}")
                    MediaBridgeListenerService.instance?.executeCommand(cmd)
                }
            } finally {
                closeQuietly(reader)
            }
        } catch (e: IOException) {
            Log.w(TAG, "Client connection lost: ${e.message}")
        } catch (e: SecurityException) {
            Log.w(TAG, "Client connection lost: ${e.message}")
        } finally {
            if (clientSocket === socket) clientSocket = null
            closeQuietly(socket)
            sendMutex.withLock {
                lastSentTitle = null
                lastSentArtist = null
            }
            if (running) {
                _status.value = HostStatus.WAITING
            }
            Log.i(TAG, "Client disconnected")
        }
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: IOException) {
        }
    }
}
