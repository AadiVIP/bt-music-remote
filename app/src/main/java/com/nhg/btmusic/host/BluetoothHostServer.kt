package com.nhg.btmusic.host

import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import com.nhg.btmusic.protocol.ArtPacket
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
 * Host-side RFCOMM server. Listens for the controller tablet, pushes lightweight
 * STATE updates and separate ART packets, and dispatches incoming RemoteCommand
 * packets to the media bridge.
 *
 * Outgoing packets go through a single writer coroutine with a prioritized,
 * coalescing outbox: STATE always goes before a queued ART and only the newest
 * STATE / newest ART are kept, so a slow cover transfer can never queue stale
 * text updates or stale images.
 */
object BluetoothHostServer {

    private const val TAG = "BluetoothHostServer"

    private val uuid: UUID = UUID.fromString(BluetoothProtocol.APP_UUID)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow<HostStatus>(HostStatus.STOPPED)
    val status: StateFlow<HostStatus> = _status.asStateFlow()

    private val _trackState = MutableStateFlow<TrackState?>(null)

    /** Latest track state seen by the media bridge (for the host screen preview). */
    val trackState: StateFlow<TrackState?> = _trackState.asStateFlow()

    @Volatile
    private var latestState: TrackState = TrackState()

    @Volatile
    private var latestArt: ArtPacket? = null

    // Outbox guarded by outboxLock; the writer coroutine drains it.
    private val outboxLock = Any()
    private val stateQueue = ArrayDeque<String>()
    private var pendingArtLine: String? = null
    private var lastSentArtHash: Long = Long.MIN_VALUE
    private val outboxSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var clientActive = false

    private var writerJob: Job? = null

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
        val appContext = context.applicationContext
        serverJob = scope.launch { acceptLoop(appContext) }
    }

    @Synchronized
    fun stop() {
        running = false
        clientActive = false
        serverJob?.cancel()
        serverJob = null
        writerJob?.cancel()
        writerJob = null
        closeQuietly(serverSocket)
        serverSocket = null
        closeQuietly(clientSocket)
        clientSocket = null
        synchronized(outboxLock) {
            stateQueue.clear()
            pendingArtLine = null
            lastSentArtHash = Long.MIN_VALUE
        }
        _status.value = HostStatus.STOPPED
    }

    /** Called by the media bridge whenever playback/media text state changes. */
    fun updateState(state: TrackState) {
        latestState = state
        _trackState.value = state
        synchronized(outboxLock) {
            if (!clientActive) return
            // Coalesce: only the newest snapshot matters, and STATE jumps ahead of ART.
            stateQueue.clear()
            stateQueue.addLast(state.toJson(includeArt = false).toString())
        }
        outboxSignal.trySend(Unit)
    }

    /** Called by the media bridge after encoding (or clearing) the cover art. */
    fun updateArt(art: ArtPacket) {
        latestArt = art
        synchronized(outboxLock) {
            if (!clientActive) return
            enqueueArtLocked(art)
        }
        outboxSignal.trySend(Unit)
    }

    /** Must be called while holding [outboxLock]. */
    private fun enqueueArtLocked(art: ArtPacket) {
        if (art.artHash == lastSentArtHash) return
        lastSentArtHash = art.artHash
        pendingArtLine = art.toJson().toString()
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

    /** Single writer per client: STATE before ART, newest-only coalescing. */
    private suspend fun writerLoop(socket: BluetoothSocket) {
        for (signal in outboxSignal) {
            while (true) {
                val next: String = synchronized<String?>(outboxLock) {
                    when {
                        stateQueue.isNotEmpty() -> stateQueue.removeFirst()
                        pendingArtLine != null -> {
                            val line = pendingArtLine!!
                            pendingArtLine = null
                            line
                        }
                        else -> null
                    }
                } ?: break
                if (!writeLocked(socket, next)) return
            }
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
        synchronized(outboxLock) {
            stateQueue.clear()
            pendingArtLine = null
            lastSentArtHash = Long.MIN_VALUE
        }
        clientActive = true
        val job = scope.launch { writerLoop(socket) }
        writerJob = job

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
            // Fresh client: immediately queue the latest STATE followed by the cached ART.
            synchronized(outboxLock) {
                stateQueue.clear()
                stateQueue.addLast(latestState.toJson(includeArt = false).toString())
                latestArt?.let { enqueueArtLocked(it) }
            }
            outboxSignal.trySend(Unit)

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
                    if (cmd.cmd == BluetoothProtocol.CMD_SYNC) {
                        // A re-syncing client gets the fresh STATE (via MediaBridge) first,
                        // followed by the cached cover if it has not received this hash yet.
                        synchronized(outboxLock) {
                            if (clientActive) latestArt?.let { enqueueArtLocked(it) }
                        }
                        outboxSignal.trySend(Unit)
                    }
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
            clientActive = false
            writerJob?.cancel()
            writerJob = null
            if (clientSocket === socket) clientSocket = null
            synchronized(outboxLock) {
                stateQueue.clear()
                pendingArtLine = null
                lastSentArtHash = Long.MIN_VALUE
            }
            closeQuietly(socket)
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
