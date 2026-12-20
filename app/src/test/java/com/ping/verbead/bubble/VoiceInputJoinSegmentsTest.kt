package com.ping.verbead.bubble

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceInputJoinSegmentsTest {

    @Test
    fun joinSegments_insertsSpaceBetweenAsciiWords() {
        assertEquals("hello world", VoiceInputController.joinSegments("hello", "world"))
        assertEquals("hello, world", VoiceInputController.joinSegments("hello,", "world"))
        assertEquals("part 1 2", VoiceInputController.joinSegments("part 1", "2"))
    }

    @Test
    fun joinSegments_keepsCjkTight() {
        assertEquals("你好世界", VoiceInputController.joinSegments("你好", "世界"))
        assertEquals("你好，世界", VoiceInputController.joinSegments("你好，", "世界"))
        assertEquals("測試test", VoiceInputController.joinSegments("測試", "test"))
    }

    @Test
    fun joinSegments_handlesBlankSides() {
        assertEquals("world", VoiceInputController.joinSegments("  ", "world"))
        assertEquals("hello", VoiceInputController.joinSegments("hello", ""))
    }
}
