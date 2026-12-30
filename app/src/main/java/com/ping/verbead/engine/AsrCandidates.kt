package com.ping.verbead.engine

/** One speech recognition candidate shown to the user when multiple engines disagree. */
data class AsrCandidate(
    val text: String,
    val label: String,
)

/** Deduplicates and normalizes candidate recognition results while preserving priority order. */
object AsrCandidates {

    private val whitespaceRegex = Regex("\\s+")

    /**
     * Removes blank entries and duplicates whose trimmed, whitespace-collapsed text matches an
     * earlier (higher-priority) candidate.
     */
    fun deduplicate(raw: List<AsrCandidate>): List<AsrCandidate> {
        if (raw.isEmpty()) return emptyList()
        val seen = HashSet<String>(raw.size)
        val out = ArrayList<AsrCandidate>(raw.size)
        for (item in raw) {
            val trimmed = item.text.trim()
            if (trimmed.isEmpty()) continue
            val key = normalizeForCompare(trimmed)
            if (seen.add(key)) {
                out.add(item.copy(text = trimmed))
            }
        }
        return out
    }

    internal fun normalizeForCompare(text: String): String =
        text.trim().replace(whitespaceRegex, " ").lowercase()
}
