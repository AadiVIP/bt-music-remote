package com.nhg.btmusic.protocol

import org.json.JSONObject

/**
 * Wire protocol shared by the host phone and the controller tablet.
 * Framing: single-line UTF-8 JSON terminated by '\n'.
 */
object BluetoothProtocol {

    const val SERVICE_NAME = "BTMusicRemote"
    const val APP_UUID = "8ce255c0-200a-11e0-ac64-0800200c9a66"

    const val TYPE_STATE = "STATE"
    const val TYPE_CMD = "CMD"

    const val CMD_PLAY_PAUSE = "PLAY_PAUSE"
    const val CMD_NEXT = "NEXT"
    const val CMD_PREV = "PREV"
    const val CMD_SEEK = "SEEK"
    const val CMD_VOL_UP = "VOL_UP"
    const val CMD_VOL_DOWN = "VOL_DOWN"
    const val CMD_SYNC = "SYNC"
    const val CMD_WAKE_SCREEN = "WAKE_SCREEN"
}

data class TrackState(
    val title: String = "",
    val artist: String = "",
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volume: Int = 0,
    val maxVolume: Int = 15,
    val artBase64: String? = null,
    val screenOn: Boolean = true
)

data class RemoteCommand(
    val cmd: String,
    val pos: Long = 0L
)

fun TrackState.toJson(includeArt: Boolean = true): JSONObject {
    val json = JSONObject()
    json.put("type", BluetoothProtocol.TYPE_STATE)
    json.put("title", title)
    json.put("artist", artist)
    json.put("isPlaying", isPlaying)
    json.put("positionMs", positionMs)
    json.put("durationMs", durationMs)
    json.put("volume", volume)
    json.put("maxVolume", maxVolume)
    json.put("screenOn", screenOn)
    if (includeArt) {
        json.put("artBase64", artBase64 ?: "")
    }
    return json
}

fun RemoteCommand.toJson(): JSONObject {
    val json = JSONObject()
    json.put("type", BluetoothProtocol.TYPE_CMD)
    json.put("cmd", cmd)
    json.put("pos", pos)
    return json
}

fun parseState(json: JSONObject): TrackState? {
    if (json.optString("type") != BluetoothProtocol.TYPE_STATE) return null
    val art: String? = if (json.has("artBase64") && !json.isNull("artBase64")) {
        json.optString("artBase64", "")
    } else {
        null
    }
    return TrackState(
        title = json.optString("title", ""),
        artist = json.optString("artist", ""),
        isPlaying = json.optBoolean("isPlaying", false),
        positionMs = json.optLong("positionMs", 0L),
        durationMs = json.optLong("durationMs", 0L),
        volume = json.optInt("volume", 0),
        maxVolume = json.optInt("maxVolume", 15),
        artBase64 = art,
        screenOn = json.optBoolean("screenOn", true)
    )
}

fun parseCommand(json: JSONObject): RemoteCommand? {
    if (json.optString("type") != BluetoothProtocol.TYPE_CMD) return null
    val cmd = json.optString("cmd", "")
    if (cmd.isEmpty()) return null
    return RemoteCommand(cmd = cmd, pos = json.optLong("pos", 0L))
}
