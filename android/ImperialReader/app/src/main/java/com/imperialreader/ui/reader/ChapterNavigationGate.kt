package com.imperialreader.ui.reader

internal class ChapterNavigationGate {
    var isActive: Boolean = false
        private set

    fun tryStart(): Boolean {
        if (isActive) return false
        isActive = true
        return true
    }

    fun finish() {
        isActive = false
    }
}
