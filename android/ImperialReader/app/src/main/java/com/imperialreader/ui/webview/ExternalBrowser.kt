package com.imperialreader.ui.webview

import java.net.URI

/** Validates a page URL and hands it to the system browser without touching the WebView or its session. */
object ExternalBrowser {
    enum class Result { OPENED, UNSUPPORTED_URL, NO_BROWSER }

    /** Returns [raw] when it is a plain http(s) URL with a host and no embedded credentials, otherwise null. */
    fun safeUrl(raw: String?): String? {
        val url = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        return url.takeIf { (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank() && uri.userInfo == null }
    }

    /** [launch] receives only a validated URL; any launch failure is reported instead of thrown. */
    fun open(rawUrl: String?, launch: (String) -> Unit): Result {
        val url = safeUrl(rawUrl) ?: return Result.UNSUPPORTED_URL
        return try {
            launch(url)
            Result.OPENED
        } catch (_: RuntimeException) {
            Result.NO_BROWSER
        }
    }
}
