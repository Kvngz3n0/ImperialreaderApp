package com.imperialreader.ui.reader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterNavigationGateTest {
    @Test
    fun blocksRepeatedNavigationUntilLoadFinishes() {
        val gate = ChapterNavigationGate()

        assertTrue(gate.tryStart())
        assertTrue(gate.isActive)
        assertFalse(gate.tryStart())

        gate.finish()

        assertFalse(gate.isActive)
        assertTrue(gate.tryStart())
    }
}
