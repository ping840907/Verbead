package com.ping.verbead.engine

/**
 * Aligns two ASR candidate strings (e.g. Final vs Live) into alternating [Segment.Common] and
 * [Segment.Diff] chunks so the user only has to pick the divergent words/phrases and submit the
 * composed sentence.
 */
object AsrDiff {

    sealed class Segment {
        data class Common(val text: String) : Segment()
        data class Diff(val primary: String, val secondary: String) : Segment() {
            fun option(index: Int): String = if (index == 1) secondary else primary
        }
    }

    data class Result(
        val segments: List<Segment>,
        val primaryLabel: String,
        val secondaryLabel: String,
    ) {
        val diffs: List<Segment.Diff> = segments.filterIsInstance<Segment.Diff>()
        val hasDifferences: Boolean get() = diffs.isNotEmpty()

        /** Assembles the final text using [choices] (0 = primary, 1 = secondary) for each [Segment.Diff]. */
        fun assemble(choices: IntArray): String {
            val sb = StringBuilder()
            var diffIdx = 0
            for (seg in segments) {
                when (seg) {
                    is Segment.Common -> sb.append(seg.text)
                    is Segment.Diff -> {
                        val pick = if (diffIdx < choices.size) choices[diffIdx] else 0
                        sb.append(seg.option(pick))
                        diffIdx++
                    }
                }
            }
            return sb.toString().trim()
        }

        /**
         * Returns the assembled text along with the `[start, end)` character ranges of every
         * non-empty chosen [Segment.Diff] so the UI can highlight them in the preview.
         */
        fun assembleWithHighlights(choices: IntArray): Pair<String, List<IntRange>> {
            val sb = StringBuilder()
            val ranges = ArrayList<IntRange>()
            var diffIdx = 0
            for (seg in segments) {
                when (seg) {
                    is Segment.Common -> sb.append(seg.text)
                    is Segment.Diff -> {
                        val pick = if (diffIdx < choices.size) choices[diffIdx] else 0
                        val part = seg.option(pick)
                        val start = sb.length
                        sb.append(part)
                        if (part.isNotEmpty()) {
                            ranges.add(start until sb.length)
                        }
                        diffIdx++
                    }
                }
            }
            val raw = sb.toString()
            val leadTrim = raw.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) raw.length else it }
            val trimmed = raw.trim()
            if (leadTrim == 0 && trimmed.length == raw.length) {
                return trimmed to ranges
            }
            val adjusted = ranges.mapNotNull { r ->
                val s = (r.first - leadTrim).coerceIn(0, trimmed.length)
                val e = (r.last + 1 - leadTrim).coerceIn(0, trimmed.length)
                if (e > s) s until e else null
            }
            return trimmed to adjusted
        }
    }

    private const val MAX_DP_CELLS = 40_000

    fun diff(
        primaryText: String,
        secondaryText: String,
        primaryLabel: String = "",
        secondaryLabel: String = "",
    ): Result {
        val a = primaryText.trim()
        val b = secondaryText.trim()
        if (a.isEmpty() && b.isEmpty()) return Result(emptyList(), primaryLabel, secondaryLabel)
        if (a.isEmpty()) return Result(listOf(Segment.Common(b)), primaryLabel, secondaryLabel)
        if (b.isEmpty()) return Result(listOf(Segment.Common(a)), primaryLabel, secondaryLabel)
        if (AsrCandidates.normalizeForCompare(a) == AsrCandidates.normalizeForCompare(b)) {
            return Result(listOf(Segment.Common(a)), primaryLabel, secondaryLabel)
        }

        val tokensA = tokenize(a)
        val tokensB = tokenize(b)
        if (tokensA.size.toLong() * tokensB.size.toLong() > MAX_DP_CELLS) {
            return Result(listOf(Segment.Diff(a, b)), primaryLabel, secondaryLabel)
        }

        val n = tokensA.size
        val m = tokensB.size
        // LCS DP table (bottom-up from end so forward trace is simple)
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            val ta = tokensA[i]
            val row = dp[i]
            val nextRow = dp[i + 1]
            for (j in m - 1 downTo 0) {
                row[j] = if (tokensEqual(ta, tokensB[j])) {
                    nextRow[j + 1] + 1
                } else {
                    maxOf(nextRow[j], row[j + 1])
                }
            }
        }

        val rawSegments = ArrayList<Segment>()
        val commonBuf = StringBuilder()
        val diffABuf = StringBuilder()
        val diffBBuf = StringBuilder()

        fun flushCommon() {
            if (commonBuf.isNotEmpty()) {
                rawSegments.add(Segment.Common(commonBuf.toString()))
                commonBuf.setLength(0)
            }
        }

        fun flushDiff() {
            if (diffABuf.isNotEmpty() || diffBBuf.isNotEmpty()) {
                val da = diffABuf.toString()
                val db = diffBBuf.toString()
                diffABuf.setLength(0)
                diffBBuf.setLength(0)
                if (da.trim() == db.trim() && da.trim().isEmpty()) {
                    // pure whitespace difference — keep primary's spacing as common
                    commonBuf.append(da)
                } else {
                    rawSegments.add(Segment.Diff(da, db))
                }
            }
        }

        var i = 0
        var j = 0
        while (i < n && j < m) {
            if (tokensEqual(tokensA[i], tokensB[j])) {
                flushDiff()
                commonBuf.append(tokensA[i])
                i++
                j++
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                flushCommon()
                diffABuf.append(tokensA[i])
                i++
            } else {
                flushCommon()
                diffBBuf.append(tokensB[j])
                j++
            }
        }
        while (i < n) {
            flushCommon()
            diffABuf.append(tokensA[i++])
        }
        while (j < m) {
            flushCommon()
            diffBBuf.append(tokensB[j++])
        }
        flushDiff()
        flushCommon()

        // Merge any adjacent Common segments (can happen if a whitespace-only diff became Common)
        val merged = ArrayList<Segment>(rawSegments.size)
        for (seg in rawSegments) {
            val last = merged.lastOrNull()
            if (seg is Segment.Common && last is Segment.Common) {
                merged[merged.lastIndex] = Segment.Common(last.text + seg.text)
            } else {
                merged.add(seg)
            }
        }

        return Result(merged, primaryLabel, secondaryLabel)
    }

    private fun tokensEqual(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.isBlank() && b.isBlank()) return true
        return a.equals(b, ignoreCase = true) && a.all { it.code < 128 } && b.all { it.code < 128 }
    }

    /**
     * Splits text into diffable tokens:
     * - Contiguous ASCII alphanumeric/apostrophe runs stay together as one English/number word.
     * - Whitespace runs stay together.
     * - CJK characters and punctuation are individual tokens (adjacent diffs merge automatically).
     */
    internal fun tokenize(text: String): List<String> {
        val out = ArrayList<String>(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isWhitespace() -> {
                    val start = i
                    while (i < text.length && text[i].isWhitespace()) i++
                    out.add(text.substring(start, i))
                }
                isAsciiWordChar(c) -> {
                    val start = i
                    while (i < text.length && isAsciiWordChar(text[i])) i++
                    out.add(text.substring(start, i))
                }
                else -> {
                    out.add(c.toString())
                    i++
                }
            }
        }
        return out
    }

    private fun isAsciiWordChar(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '\''
}
