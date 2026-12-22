package com.subdub.player.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class EdgeTtsDrmTest {

    @Test
    fun secMsGecV2MatchesOfficialEdgeTts() {
        val expected = "FD647B89CB4589B2-60103B750EC7109A7C9A581C817578D476C2367DB5B457E5F4F5FD9394F14507"
        val actual = EdgeTtsDrm.generateSecMsGecV2(1766400000.0)
        assertEquals(expected, actual)
    }

    @Test
    fun voiceNameMappingMatchesMicrosoftFormat() {
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (vi-VN, HoaiMyNeural)",
            EdgeTtsClient.toFullEdgeVoiceName("vi-VN-HoaiMyNeural")
        )
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (vi-VN, NamMinhNeural)",
            EdgeTtsClient.toFullEdgeVoiceName("vi-VN-NamMinhNeural")
        )
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (en-US, EmmaMultilingualNeural)",
            EdgeTtsClient.toFullEdgeVoiceName("en-US-EmmaMultilingualNeural")
        )
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (en-US, AndrewMultilingualNeural)",
            EdgeTtsClient.toFullEdgeVoiceName("en-US-AndrewMultilingualNeural")
        )
    }
}
