package com.ping.verbead.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrDiffTest {

    @Test fun identicalTextHasNoDifferences() {
        val r = AsrDiff.diff("今天天氣很好", "今天天氣很好", "Qwen3", "TinyASR")
        assertFalse(r.hasDifferences)
        assertEquals("今天天氣很好", r.assemble(IntArray(0)))
    }

    @Test fun chineseDivergentWordsCanBeMixedAndMatched() {
        val r = AsrDiff.diff("今天下午去台北開會", "今天下午去臺北開惠", "Qwen3", "X-ASR")
        assertTrue(r.hasDifferences)
        assertEquals(2, r.diffs.size)
        assertEquals(AsrDiff.Segment.Diff("台", "臺"), r.diffs[0])
        assertEquals(AsrDiff.Segment.Diff("會", "惠"), r.diffs[1])

        // Pick all primary
        assertEquals("今天下午去台北開會", r.assemble(intArrayOf(0, 0)))
        // Mix secondary for first diff, primary for second diff
        assertEquals("今天下午去臺北開會", r.assemble(intArrayOf(1, 0)))
        // Pick all secondary
        assertEquals("今天下午去臺北開惠", r.assemble(intArrayOf(1, 1)))
    }

    @Test fun englishWordsAreDiffedAsWholeWords() {
        val r = AsrDiff.diff("I want to use TinyASR today", "I want to use tiny today", "Qwen3", "Live")
        assertEquals(1, r.diffs.size)
        assertEquals(AsrDiff.Segment.Diff("TinyASR", "tiny"), r.diffs[0])
        assertEquals("I want to use TinyASR today", r.assemble(intArrayOf(0)))
        assertEquals("I want to use tiny today", r.assemble(intArrayOf(1)))
    }

    @Test fun insertionOrDeletionAllowsOmission() {
        val r = AsrDiff.diff("你好嗎？", "你好嗎", "Qwen3", "Live")
        assertEquals(1, r.diffs.size)
        assertEquals(AsrDiff.Segment.Diff("？", ""), r.diffs[0])
        assertEquals("你好嗎？", r.assemble(intArrayOf(0)))
        assertEquals("你好嗎", r.assemble(intArrayOf(1)))
    }

    @Test fun highlightsMatchChosenDiffRanges() {
        val r = AsrDiff.diff("去台北開會", "去臺北開惠")
        val (text, ranges) = r.assembleWithHighlights(intArrayOf(1, 0))
        assertEquals("去臺北開會", text)
        assertEquals(2, ranges.size)
        assertEquals("臺", text.substring(ranges[0]))
        assertEquals("會", text.substring(ranges[1]))
    }
}
