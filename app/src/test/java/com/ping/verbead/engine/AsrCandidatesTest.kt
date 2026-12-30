package com.ping.verbead.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrCandidatesTest {

    @Test fun collapsesIdenticalResultsKeepingFirstPriority() {
        val out = AsrCandidates.deduplicate(
            listOf(
                AsrCandidate("Hello world", "Qwen3-ASR"),
                AsrCandidate("  hello   world ", "TinyASR"),
            )
        )
        assertEquals(1, out.size)
        assertEquals("Hello world", out[0].text)
        assertEquals("Qwen3-ASR", out[0].label)
    }

    @Test fun keepsDistinctResultsInOrder() {
        val out = AsrCandidates.deduplicate(
            listOf(
                AsrCandidate("今天開會", "Qwen3-ASR"),
                AsrCandidate("今天開惠", "X-ASR"),
            )
        )
        assertEquals(2, out.size)
        assertEquals("今天開會", out[0].text)
        assertEquals("今天開惠", out[1].text)
    }

    @Test fun dropsBlankCandidates() {
        val out = AsrCandidates.deduplicate(
            listOf(
                AsrCandidate("   ", "Qwen3-ASR"),
                AsrCandidate("測試文字", "X-ASR"),
                AsrCandidate("", "TinyASR"),
            )
        )
        assertEquals(listOf(AsrCandidate("測試文字", "X-ASR")), out)
        assertTrue(AsrCandidates.deduplicate(listOf(AsrCandidate(" ", "A"))).isEmpty())
    }
}
