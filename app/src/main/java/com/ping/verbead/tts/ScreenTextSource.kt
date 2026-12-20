package com.ping.verbead.tts

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Finds the text to read aloud: the selection if there is one, otherwise what the screen shows.
 *
 * What it reads is limited on purpose. Password fields, the app's own overlay windows, the status
 * and navigation bars and the keyboard are skipped, and only text the user can currently see counts.
 * It never leaves the device.
 */
class ScreenTextSource(private val ownPackage: String) {

    private val scroller = ScreenScroller(ownPackage)

    enum class Kind { SELECTION, SCREEN, EMPTY }

    /**
     * [lines] are the visible text in reading order with their positions (empty for a selection or no text);
     * [chars] and [coverage] say how much text there is and how much of the screen it covers, which is what
     * decides whether the screen should be recognized as an image instead.
     */
    data class Result(
        val kind: Kind,
        val text: String,
        val pkg: String = "",
        val lines: List<ScreenLine> = emptyList(),
        val chars: Int = text.count { !it.isWhitespace() },
        val coverage: Float = 0f,
        /** The same text as separate items with their boxes (before they are put into lines), for merging with recognized text */
        val items: List<ScreenTextItem> = emptyList(),
    )

    fun read(service: AccessibilityService): Result {
        val windows = runCatching { service.windows }.getOrNull().orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }

        // 1. A selection in any app window.
        for (w in windows) {
            val root = w.root ?: continue
            val sel = findSelection(root, 0, Budget(), ownWindow = w.isActive)
            if (sel != null) return Result(Kind.SELECTION, sel.first, sel.second)
        }

        // 2. The visible text of the window the user is in (every app window when none is marked active).
        val targets = windows.filter { it.isActive }.ifEmpty { windows }
        val items = ArrayList<ScreenTextItem>()
        var pkg = ""
        for (w in targets) {
            val root = w.root ?: continue
            val found = ArrayList<ScreenTextItem>()
            collect(root, 0, found, HashSet(), Budget(), ownWindow = w.isActive)
            // what is read is the area that scrolls (what the reader scrolls too); the app's chrome around it is not
            val bounds = Rect().also { w.getBoundsInScreen(it) }
            val region = ReadingRegion.of(
                scroller.scrollAreaBounds(root, ownWindow = w.isActive),
                intArrayOf(bounds.left, bounds.top, bounds.right, bounds.bottom)
            )
            val kept = region?.filter(found) ?: found
            items += kept
            if (kept.isNotEmpty() && pkg.isEmpty()) pkg = root.packageName?.toString() ?: ""
        }
        val lines = ReadingOrder.toLines(items)
        val text = lines.joinToString("\n") { it.text }
        val dm = service.resources.displayMetrics
        val coverage = OcrFallbackPolicy.coverage(items, dm.widthPixels, dm.heightPixels)
        return if (text.isBlank()) Result(Kind.EMPTY, "", coverage = 0f)
        else Result(Kind.SCREEN, text, pkg, lines = lines, coverage = coverage, items = items)
    }

    /** Stops a pathological tree (or a loop in a broken one) from running forever. */
    private class Budget(var nodes: Int = MAX_NODES, var charCalls: Int = MAX_CHAR_CALLS) {
        fun take(): Boolean = nodes-- > 0
    }

    private fun findSelection(node: AccessibilityNodeInfo?, depth: Int, budget: Budget, ownWindow: Boolean): Pair<String, String>? {
        if (node == null || depth > MAX_DEPTH || !budget.take()) return null
        val pkg = node.packageName?.toString() ?: ""
        if ((pkg != ownPackage || ownWindow) && !node.isPassword) {
            val s = node.textSelectionStart
            val e = node.textSelectionEnd
            val text = node.text?.toString().orEmpty()
            if (s >= 0 && e >= 0 && s != e && text.isNotEmpty()) {
                val lo = minOf(s, e).coerceIn(0, text.length)
                val hi = maxOf(s, e).coerceIn(0, text.length)
                if (hi > lo) return text.substring(lo, hi) to pkg
            }
        }
        for (i in 0 until node.childCount) {
            findSelection(node.getChild(i), depth + 1, budget, ownWindow)?.let { return it }
        }
        return null
    }

    private fun collect(
        node: AccessibilityNodeInfo?,
        depth: Int,
        out: MutableList<ScreenTextItem>,
        seen: MutableSet<String>,
        budget: Budget,
        ownWindow: Boolean
    ) {
        if (node == null || depth > MAX_DEPTH || !budget.take()) return
        val pkg = node.packageName?.toString() ?: ""
        // our own overlays (the bubble, this player) are never read; our own app is, when the user is looking at it
        if (node.isPassword || (pkg == ownPackage && !ownWindow)) return
        if (node.isVisibleToUser) {
            val rect = Rect().also { node.getBoundsInScreen(it) }
            // Text always counts; a description only on a leaf (containers repeat what their children say).
            val label = node.text?.toString()?.takeIf { it.isNotBlank() }
                ?: if (node.childCount == 0) node.contentDescription?.toString().orEmpty() else ""
            if (label.isNotBlank() && !rect.isEmpty) {
                // a node that wraps over several lines is cut into its lines, so it lines up with the pieces beside it
                val lines = if (!node.text.isNullOrBlank() && budget.charCalls > 0 &&
                    LineSplitter.looksMultiLine(label, rect.width(), rect.height())
                ) {
                    budget.charCalls--
                    splitByCharacterBoxes(node, label)
                } else null
                if (lines != null) {
                    for (item in lines) if (seen.add("${item.left},${item.top},${item.right},${item.bottom}|${item.text}")) out += item
                } else if (seen.add("${rect.flattenToString()}|$label")) {
                    out += ScreenTextItem(rect.left, rect.top, rect.right, rect.bottom, label)
                }
            }
        }
        for (i in 0 until node.childCount) collect(node.getChild(i), depth + 1, out, seen, budget, ownWindow)
    }

    /** The lines [node] is drawn in, from where the screen says each character is; null when it cannot say (or it is one line). */
    @Suppress("DEPRECATION")
    private fun splitByCharacterBoxes(node: AccessibilityNodeInfo, text: String): List<ScreenTextItem>? {
        if (text.length > MAX_SPLIT_CHARS) return null
        val n = text.length
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0)
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, n)
        }
        if (!node.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY, args)) return null
        val raw = node.extras.getParcelableArray(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY) ?: return null
        val boxes = raw.map { r ->
            (r as? RectF)?.let { CharBox(it.left.toInt(), it.top.toInt(), it.right.toInt(), it.bottom.toInt()) }
        }
        return LineSplitter.split(text, boxes)
    }

    private companion object {
        const val MAX_DEPTH = 60
        const val MAX_NODES = 6000

        /** How many nodes per reading may be asked for their character boxes (each is a round trip to the app). */
        const val MAX_CHAR_CALLS = 60
        const val MAX_SPLIT_CHARS = 1500
    }
}
