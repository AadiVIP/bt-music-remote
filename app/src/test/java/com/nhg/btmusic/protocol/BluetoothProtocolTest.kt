package com.nhg.btmusic.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothProtocolTest {

    @Test
    fun trackStateWithArtRoundTrips() {
        val original = TrackState(
            title = "Song \"Quoted\" \\ Backslash",
            artist = "Artist\nLine2 🎵 日本語",
            isPlaying = true,
            positionMs = 12000L,
            durationMs = 210000L,
            volume = 8,
            maxVolume = 15,
            artBase64 = "/9j/4AAQSkZJRgABAQ==",
            screenOn = false,
            trackKey = "Song|Artist",
            hasArt = true
        )
        val json = original.toJson(includeArt = true)
        assertEquals("STATE", json.getString("type"))
        assertTrue(json.has("artBase64"))
        assertTrue(json.has("screenOn"))
        assertFalse(json.getBoolean("screenOn"))
        assertEquals("Song|Artist", json.getString("trackKey"))
        assertTrue(json.getBoolean("hasArt"))

        // Wire framing relies on readLine(): the serialized packet must be a single line.
        val line = json.toString()
        assertFalse(line.contains('\n'))
        assertFalse(line.contains('\r'))

        val parsed = parseState(JSONObject(line))
        assertEquals(original, parsed)
    }

    @Test
    fun trackStateWithoutArtOmitsArtOnWire() {
        val original = TrackState(
            title = "T",
            artist = "A",
            isPlaying = false,
            positionMs = 0L,
            durationMs = 0L,
            volume = 3,
            maxVolume = 15,
            artBase64 = "abc"
        )
        val noArt = original.toJson(includeArt = false)
        assertEquals("STATE", noArt.getString("type"))
        assertFalse(noArt.has("artBase64"))

        val parsed = parseState(JSONObject(noArt.toString()))
        assertNotNull(parsed)
        // null means "keep the bitmap already displayed" on the controller.
        assertNull(parsed!!.artBase64)
        assertEquals(original.copy(artBase64 = null), parsed)
    }

    @Test
    fun emptyArtAndExplicitNullAreDistinguished() {
        val empty = TrackState(title = "T", artist = "A", artBase64 = "").toJson(includeArt = true)
        assertTrue(empty.has("artBase64"))
        assertEquals("", empty.getString("artBase64"))
        assertEquals("", parseState(JSONObject(empty.toString()))!!.artBase64)

        val explicitNull = JSONObject(
            """{"type":"STATE","title":"x","artist":"y","isPlaying":true,"positionMs":1,"durationMs":2,"volume":3,"maxVolume":15,"artBase64":null}"""
        )
        assertNull(parseState(explicitNull)!!.artBase64)
    }

    @Test
    fun parseStateFillsDefaultsForMissingFields() {
        val parsed = parseState(JSONObject("""{"type":"STATE","title":"Only title"}"""))
        assertNotNull(parsed)
        assertEquals("Only title", parsed!!.title)
        assertEquals("", parsed.artist)
        assertFalse(parsed.isPlaying)
        assertEquals(0L, parsed.positionMs)
        assertEquals(0L, parsed.durationMs)
        assertEquals(0, parsed.volume)
        assertEquals(15, parsed.maxVolume)
        assertNull(parsed.artBase64)
        assertTrue(parsed.screenOn)
        assertEquals("", parsed.trackKey)
        assertFalse(parsed.hasArt)
    }

    @Test
    fun stateWithoutImagePayloadIsLightweight() {
        val state = TrackState(
            title = "Hot n Cold",
            artist = "Katy Perry",
            isPlaying = true,
            positionMs = 60000L,
            durationMs = 220000L,
            volume = 14,
            maxVolume = 15,
            artBase64 = "SHOULD_NOT_BE_ON_THE_WIRE",
            screenOn = true,
            trackKey = "Hot n Cold|Katy Perry",
            hasArt = true
        )
        val json = state.toJson()
        assertEquals("STATE", json.getString("type"))
        assertFalse("normal STATE must not carry image bytes", json.has("artBase64"))
        assertEquals("Hot n Cold|Katy Perry", json.getString("trackKey"))
        assertTrue(json.getBoolean("hasArt"))
        assertTrue("STATE should stay small (~200 bytes), was ${json.toString().length}", json.toString().length < 260)

        val parsed = parseState(JSONObject(json.toString()))!!
        assertNull(parsed.artBase64)
        assertEquals("Hot n Cold", parsed.title)
        assertEquals("Katy Perry", parsed.artist)
        assertEquals("Hot n Cold|Katy Perry", parsed.trackKey)
        assertTrue(parsed.hasArt)
    }

    @Test
    fun artPacketRoundTrips() {
        val art = ArtPacket(
            trackKey = "Hot n Cold|Katy Perry",
            artHash = 123456789L,
            artBase64 = "UklGRh4AAABXRUJQVlA4TBEAAAAvAAAAAAfQ//73v/+BiOh/AAA="
        )
        val json = art.toJson()
        assertEquals("ART", json.getString("type"))
        assertEquals(123456789L, json.getLong("artHash"))
        assertFalse(json.toString().contains('\n'))
        assertEquals(art, parseArt(JSONObject(json.toString())))
    }

    @Test
    fun emptyArtPacketClearsCover() {
        val empty = ArtPacket(trackKey = "T|A", artHash = 0L, artBase64 = "")
        val json = empty.toJson()
        assertEquals("ART", json.getString("type"))
        assertTrue(json.has("artBase64"))
        assertEquals("", json.getString("artBase64"))
        val parsed = parseArt(JSONObject(json.toString()))
        assertNotNull(parsed)
        assertEquals("", parsed!!.artBase64)
        assertEquals(0L, parsed.artHash)
    }

    @Test
    fun parseArtRejectsNonArtPackets() {
        assertNull(parseArt(JSONObject("""{"type":"STATE","title":"x"}""")))
        assertNull(parseArt(JSONObject("""{"type":"CMD","cmd":"NEXT"}""")))
    }

    @Test
    fun legacyInlineArtIsStillParsed() {
        val legacy = JSONObject(
            """{"type":"STATE","title":"x","artist":"y","isPlaying":true,"artBase64":"QUJD"}"""
        )
        val parsed = parseState(legacy)!!
        assertEquals("QUJD", parsed.artBase64)
        assertTrue(parsed.hasArt)
    }

    @Test
    fun screenOnDefaultsToTrueWhenOmittedButPreservesFalse() {
        val legacy = parseState(
            JSONObject("""{"type":"STATE","title":"T","artist":"A","volume":5,"maxVolume":15}""")
        )
        assertNotNull(legacy)
        assertTrue(legacy!!.screenOn)

        val explicitTrue = parseState(
            JSONObject("""{"type":"STATE","title":"T","screenOn":true}""")
        )
        assertTrue(explicitTrue!!.screenOn)

        val screenOff = TrackState(title = "T", artist = "A", screenOn = false)
        val decoded = parseState(JSONObject(screenOff.toJson(includeArt = false).toString()))
        assertNotNull(decoded)
        assertFalse(decoded!!.screenOn)

        // screenOn travels with art-less state updates too.
        assertTrue(screenOff.toJson(includeArt = false).has("screenOn"))
    }

    @Test
    fun allCommandsRoundTrip() {
        val commands = listOf(
            RemoteCommand(BluetoothProtocol.CMD_PLAY_PAUSE),
            RemoteCommand(BluetoothProtocol.CMD_NEXT),
            RemoteCommand(BluetoothProtocol.CMD_PREV),
            RemoteCommand(BluetoothProtocol.CMD_SEEK, 98765L),
            RemoteCommand(BluetoothProtocol.CMD_VOL_UP),
            RemoteCommand(BluetoothProtocol.CMD_VOL_DOWN),
            RemoteCommand(BluetoothProtocol.CMD_SYNC),
            RemoteCommand(BluetoothProtocol.CMD_WAKE_SCREEN)
        )
        for (command in commands) {
            val json = command.toJson()
            assertEquals("CMD", json.getString("type"))
            assertEquals(command.cmd, json.getString("cmd"))
            assertEquals(command.pos, json.optLong("pos", -1L))
            assertFalse(json.toString().contains('\n'))
            val parsed = parseCommand(JSONObject(json.toString()))
            assertEquals(command, parsed)
        }
    }

    @Test
    fun commandConstantsMatchWireFormat() {
        assertEquals("PLAY_PAUSE", BluetoothProtocol.CMD_PLAY_PAUSE)
        assertEquals("NEXT", BluetoothProtocol.CMD_NEXT)
        assertEquals("PREV", BluetoothProtocol.CMD_PREV)
        assertEquals("SEEK", BluetoothProtocol.CMD_SEEK)
        assertEquals("VOL_UP", BluetoothProtocol.CMD_VOL_UP)
        assertEquals("VOL_DOWN", BluetoothProtocol.CMD_VOL_DOWN)
        assertEquals("SYNC", BluetoothProtocol.CMD_SYNC)
        assertEquals("WAKE_SCREEN", BluetoothProtocol.CMD_WAKE_SCREEN)
        assertEquals("BTMusicRemote", BluetoothProtocol.SERVICE_NAME)
        assertEquals("8ce255c0-200a-11e0-ac64-0800200c9a66", BluetoothProtocol.APP_UUID)
    }

    @Test
    fun wrongTypeOrMissingCommandIsRejected() {
        assertNull(parseState(JSONObject("""{"type":"CMD","cmd":"NEXT"}""")))
        assertNull(parseCommand(JSONObject("""{"type":"STATE","title":"x"}""")))
        assertNull(parseCommand(JSONObject("""{"type":"CMD","cmd":""}""")))
        assertNull(parseCommand(JSONObject("""{"type":"CMD"}""")))
    }
}
