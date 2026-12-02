package com.imperialreader.ui.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalBrowserTest {
    private fun launched(url: String?): Pair<ExternalBrowser.Result, List<String>> {
        val calls = mutableListOf<String>()
        return ExternalBrowser.open(url) { calls += it } to calls
    }

    @Test
    fun opensTheCurrentPageUrl() {
        val (result, calls) = launched("https://example.com/series/1?page=2#top")
        assertEquals(ExternalBrowser.Result.OPENED, result)
        assertEquals(listOf("https://example.com/series/1?page=2#top"), calls)
    }

    @Test
    fun redirectedOrNavigatedUrlIsUsedAsSuppliedNotTheStartUrl() {
        // The activity passes WebView.getUrl(), which already reflects redirects and in-page navigation.
        val (_, calls) = launched("http://redirected.example.org/final")
        assertEquals(listOf("http://redirected.example.org/final"), calls)
    }

    @Test
    fun rejectsUnsafeOrInvalidUrlsWithoutLaunching() {
        for (bad in listOf(
            null, "", "  ", "javascript:alert(1)", "data:text/html,hi", "file:///sdcard/a.html",
            "content://x/y", "intent://x#Intent;end", "about:blank", "ftp://example.com/a",
            "https://", "https://user:pw@example.com/", "not a url", "//example.com/a"
        )) {
            val (result, calls) = launched(bad)
            assertEquals("for $bad", ExternalBrowser.Result.UNSUPPORTED_URL, result)
            assertEquals(emptyList<String>(), calls)
        }
        assertNull(ExternalBrowser.safeUrl("JavaScript:void(0)"))
    }

    @Test
    fun acceptsUppercaseSchemes() {
        assertEquals("HTTPS://Example.com/a", ExternalBrowser.safeUrl("HTTPS://Example.com/a"))
    }

    @Test
    fun launchFailureIsReportedNotThrown() {
        val result = ExternalBrowser.open("https://example.com/") { throw IllegalStateException("No Activity found") }
        assertEquals(ExternalBrowser.Result.NO_BROWSER, result)
    }

    @Test
    fun urlIsNotModifiedSoNoSessionDataIsAdded() {
        val (_, calls) = launched("https://example.com/a?b=c")
        assertEquals("https://example.com/a?b=c", calls.single())
    }
}
