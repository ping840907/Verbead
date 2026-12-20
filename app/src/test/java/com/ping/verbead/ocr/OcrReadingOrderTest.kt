package com.ping.verbead.ocr

import android.graphics.RectF
import org.junit.Assert.assertEquals
import org.junit.Test

class OcrReadingOrderTest {

    private fun rect(left: Float, top: Float, right: Float, bottom: Float): RectF =
        RectF().apply {
            this.left = left
            this.top = top
            this.right = right
            this.bottom = bottom
        }

    @Test
    fun horizontalHighResRowsWithJitterAcrossMultiplesOf25StayLeftToRight() {
        // Simulate a 2400px screenshot where line 1 sits right around y=250 (251 on left, 247 on right).
        // Fixed top/25 bucketing wrongly places index 1 (y=247) before index 0 (y=251).
        val rects = listOf(
            rect(left = 100f, top = 251f, right = 400f, bottom = 311f), // Row 1, Left
            rect(left = 450f, top = 247f, right = 800f, bottom = 307f), // Row 1, Right
            rect(left = 100f, top = 400f, right = 420f, bottom = 460f), // Row 2, Left
            rect(left = 460f, top = 398f, right = 780f, bottom = 458f)  // Row 2, Right
        )
        val ordered = OcrBoxesOverlayView.sortRectIndicesInReadingOrder(rects, listOf(3, 1, 2, 0))
        assertEquals(listOf(0, 1, 2, 3), ordered)
    }

    @Test
    fun verticalColumnsOrderRightToLeftTopToBottom() {
        val rects = listOf(
            rect(left = 600f, top = 100f, right = 660f, bottom = 300f), // Right column, top
            rect(left = 595f, top = 340f, right = 655f, bottom = 540f), // Right column, bottom
            rect(left = 400f, top = 105f, right = 460f, bottom = 310f), // Left column, top
            rect(left = 402f, top = 345f, right = 462f, bottom = 550f)  // Left column, bottom
        )
        val ordered = OcrBoxesOverlayView.sortRectIndicesInReadingOrder(rects, listOf(3, 2, 1, 0))
        assertEquals(listOf(0, 1, 2, 3), ordered)
    }
}
