package com.imperialreader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class FloatingControlPositionTest {
    @Test
    fun boundsKeepControlsClearOfInsetsAndReaderBars() {
        assertEquals(
            FloatingControlBounds(minX = 20, minY = 68, maxX = 332, maxY = 664),
            floatingControlBounds(
                pageWidth = 400,
                pageHeight = 800,
                elementWidth = 48,
                elementHeight = 48,
                insets = FloatingControlInsets(left = 12, top = 24, right = 12, bottom = 24),
                topBarHeight = 60,
                bottomBarHeight = 80,
                margin = 8
            )
        )
    }

    @Test
    fun draggedPositionClampsAndSnapsToTheNearestEdge() {
        val bounds = FloatingControlBounds(minX = 10, minY = 20, maxX = 270, maxY = 450)

        assertEquals(FloatingControlPoint(270, 20), clampFloatingControlPoint(FloatingControlPoint(400, -4), bounds))
        assertEquals(FloatingControlPoint(10, 180), snapFloatingControlToEdge(FloatingControlPoint(80, 180), bounds))
        assertEquals(FloatingControlPoint(270, 300), snapFloatingControlToEdge(FloatingControlPoint(210, 300), bounds))
    }

    @Test
    fun savedFractionsRestoreWithinNewPageBounds() {
        val saved = floatingControlFractions(FloatingControlPoint(360, 300), pageWidth = 400, pageHeight = 800)
        val restored = floatingControlPoint(
            saved,
            pageWidth = 800,
            pageHeight = 400,
            bounds = FloatingControlBounds(minX = 8, minY = 40, maxX = 740, maxY = 340)
        )

        assertEquals(FloatingControlPoint(720, 150), restored)
    }
}
