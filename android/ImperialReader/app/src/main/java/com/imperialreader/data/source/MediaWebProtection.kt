package com.imperialreader.data.source

import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale

internal object MediaWebProtection {
    private val advertisingHosts = setOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com"
    )

    fun blocks(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (_: IllegalArgumentException) {
            return false
        } catch (_: java.net.URISyntaxException) {
            return false
        }
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        return advertisingHosts.any { host == it || host.endsWith(".$it") }
    }

    fun blockNavigation(url: String): Boolean {
        val scheme = try {
            URI(url).scheme?.lowercase(Locale.ROOT)
        } catch (_: java.net.URISyntaxException) {
            return true
        }
        return scheme !in setOf("http", "https", "about", "blob") || blocks(url)
    }

    fun navigationHost(url: String): String? = try {
        URI(url).let { uri ->
            if (uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https")) {
                uri.host?.lowercase(Locale.ROOT)?.trimEnd('.')
            } else null
        }
    } catch (_: java.net.URISyntaxException) {
        null
    }

    fun blockCrossHostNavigation(url: String, isMainFrame: Boolean, loadedHost: String?): Boolean {
        if (!isMainFrame || loadedHost == null) return false
        val targetHost = navigationHost(url) ?: return false
        return targetHost != loadedHost
    }

    fun blockedResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
}
