package com.imperialreader.data.network

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import com.imperialreader.data.book.isNovelChallenge
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudflareChallengeDetectionTest {
    @Test
    fun requiresChallengeAndRecognizedCloudflareServerHeaders() {
        assertTrue(isChallenge("challenge", "cloudflare"))
        assertTrue(isChallenge("challenge", "cloudflare-nginx"))
        assertFalse(isChallenge(null, "cloudflare"))
        assertFalse(isChallenge("challenge", null))
        assertFalse(isChallenge("challenge", "nginx"))
    }

    @Test
    fun ordinaryHttpStatusesAreNotClassifiedAsChallenges() {
        assertFalse(isChallenge(null, "cloudflare", 403))
        assertFalse(isChallenge(null, "cloudflare", 404))
        assertFalse(isChallenge(null, "cloudflare", 429))
        assertFalse(isChallenge(null, "cloudflare", 500))
    }

    @Test
    fun novelHttpBlockWithoutChallengeIsNotMisclassified() {
        val response = Response.Builder()
            .request(Request.Builder().url("https://www.scribblehub.com/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(403)
            .message("Forbidden")
            .header("Server", "cloudflare")
            .header("cf-ray", "example")
            .build()
        assertFalse(isNovelChallenge(response, "<title>Attention Required!</title>"))
        assertTrue(isNovelChallenge(response, "<title>Just a moment...</title>"))
    }

    private fun isChallenge(challenge: String?, server: String?, code: Int = 403): Boolean {
        val builder = Response.Builder()
            .request(Request.Builder().url("https://comick.live/api/search").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
        challenge?.let { builder.header("cf-mitigated", it) }
        server?.let { builder.header("Server", it) }
        return CloudflareInterceptor.isCloudflareChallenge(builder.build())
    }
}
