package com.imperialreader.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.OutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Downloads an HLS (.m3u8) episode into ONE file: picks the best variant of a master playlist, fetches every
 * segment (decrypting AES-128 when the playlist asks for it) and appends them in order. Plain MPEG-TS segments
 * give a .ts file, fragmented-MP4 playlists (EXT-X-MAP) give a .mp4; both play in the anime player.
 */
internal object HlsDownloader {

    internal data class SubtitleRendition(val url: String, val label: String, val language: String?)
    internal data class DownloadedSubtitle(val index: Int, val label: String, val language: String?, val bytes: ByteArray)

    private data class Variant(val url: String, val subtitleGroup: String?)
    private data class SubtitleSegment(val url: String, val durationMs: Long, val offsetMs: Long)

    fun isHlsUrl(url: String): Boolean =
        url.substringBefore('?').substringBefore('#').endsWith(".m3u8", ignoreCase = true)

    private class Key(val method: String, val uri: String?, val iv: String?)
    private class Segment(val url: String, val key: Key?, val sequence: Long)

    private val attrRegex = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    private fun attrs(line: String): Map<String, String> =
        attrRegex.findAll(line).associate { it.groupValues[1] to it.groupValues[2].trim().trim('"') }

    private fun resolve(base: String, ref: String): String =
        runCatching { base.toHttpUrl().resolve(ref)?.toString() }.getOrNull() ?: ref

    suspend fun download(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        openOutput: (extension: String) -> OutputStream,
        beforeSegment: suspend () -> Unit,
        onProgress: (Int) -> Unit,
        onSubtitle: (DownloadedSubtitle) -> Unit = {}
    ) {
        var playlistUrl = url
        var text = fetchBytes(client, playlistUrl, headers).toString(Charsets.UTF_8)
        if (!text.trimStart().startsWith("#EXTM3U")) throw IOException("Not an HLS playlist")
        var subtitles = emptyList<SubtitleRendition>()
        if (text.contains("#EXT-X-STREAM-INF")) {
            val master = text
            val variant = bestVariant(master, playlistUrl)
            playlistUrl = variant.url
            subtitles = parseSubtitleRenditions(master, url, variant.subtitleGroup)
            text = fetchBytes(client, playlistUrl, headers).toString(Charsets.UTF_8)
        }

        var initUrl: String? = null
        var key: Key? = null
        var sequence = 0L
        val segments = ArrayList<Segment>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> {}
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-KEY:") -> {
                    val a = attrs(line.substringAfter(':'))
                    val method = a["METHOD"].orEmpty()
                    key = if (method.equals("NONE", ignoreCase = true)) null else Key(method, a["URI"], a["IV"])
                }
                line.startsWith("#EXT-X-MAP:") -> initUrl = attrs(line.substringAfter(':'))["URI"]?.let { resolve(playlistUrl, it) }
                line.startsWith("#") -> {}
                else -> {
                    segments += Segment(resolve(playlistUrl, line), key, sequence)
                    sequence++
                }
            }
        }
        if (segments.isEmpty()) throw IOException("The playlist has no segments")

        val keyCache = HashMap<String, ByteArray>()
        openOutput(if (initUrl != null) "mp4" else "ts").use { out ->
            initUrl?.let { out.write(fetchBytes(client, it, headers)) }
            segments.forEachIndexed { index, seg ->
                beforeSegment()
                var data = fetchBytes(client, seg.url, headers)
                val k = seg.key
                if (k != null) {
                    if (!k.method.equals("AES-128", ignoreCase = true)) {
                        throw IOException("Unsupported HLS encryption: ${k.method}")
                    }
                    val keyUri = k.uri ?: throw IOException("HLS key without a URI")
                    val keyBytes = keyCache.getOrPut(keyUri) { fetchBytes(client, resolve(playlistUrl, keyUri), headers) }
                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes(k.iv, seg.sequence)))
                    data = cipher.doFinal(data)
                }
                out.write(data)
                onProgress((index + 1) * 100 / segments.size)
            }
        }
        subtitles.forEachIndexed { index, subtitle ->
            try {
                val bytes = downloadSubtitle(client, subtitle.url, headers)
                if (bytes.isEmpty()) throw IOException("Subtitle is empty")
                onSubtitle(DownloadedSubtitle(index + 1, subtitle.label, subtitle.language, bytes))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IOException("Could not download subtitle ${subtitle.label}", e)
            }
        }
    }

    internal fun parseSubtitleRenditions(master: String, base: String, group: String?): List<SubtitleRendition> {
        if (group.isNullOrBlank()) return emptyList()
        return master.lineSequence().mapNotNull { raw ->
            val line = raw.trim()
            if (!line.startsWith("#EXT-X-MEDIA:")) return@mapNotNull null
            val values = attrs(line.substringAfter(':'))
            if (!values["TYPE"].equals("SUBTITLES", ignoreCase = true) || values["GROUP-ID"] != group) {
                return@mapNotNull null
            }
            val rawUrl = values["URI"]?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val language = values["LANGUAGE"]?.takeIf(String::isNotBlank)
            val label = values["NAME"]?.takeIf(String::isNotBlank) ?: language ?: "Subtitle"
            SubtitleRendition(resolve(base, rawUrl), label, language)
        }.distinctBy { it.url }.toList()
    }

    internal fun mergeWebVttSegments(segments: List<Pair<Long, String>>): ByteArray {
        val output = StringBuilder("WEBVTT\n\n")
        var cueCount = 0
        for ((playlistOffset, source) in segments) {
            val timestampMap = Regex("""X-TIMESTAMP-MAP=LOCAL:([^,\s]+),MPEGTS:(\d+)""")
                .find(source)
            val offset = timestampMap?.let { match ->
                val local = parseVttTime(match.groupValues[1]) ?: 0L
                (match.groupValues[2].toLongOrNull() ?: 0L) * 1000L / 90_000L - local
            } ?: playlistOffset
            val lines = source.replace("\r", "").lines()
            var index = 0
            while (index < lines.size) {
                if ("-->" !in lines[index]) {
                    index++
                    continue
                }
                val timing = lines[index].split("-->", limit = 2)
                if (timing.size != 2) {
                    index++
                    continue
                }
                val startText = timing[0].trim()
                val endAndSettings = timing[1].trim()
                val endText = endAndSettings.substringBefore(' ')
                val startMs = parseVttTime(startText)
                val endMs = parseVttTime(endText)
                if (startMs == null || endMs == null) {
                    index++
                    continue
                }
                val cueStart = (startMs + offset).coerceAtLeast(0L)
                val cueEnd = (endMs + offset).coerceAtLeast(cueStart)
                output.append(formatVttTime(cueStart)).append(" --> ").append(formatVttTime(cueEnd))
                endAndSettings.substringAfter(' ', "").takeIf(String::isNotBlank)?.let { output.append(' ').append(it) }
                output.append('\n')
                cueCount++
                index++
                while (index < lines.size && lines[index].isNotBlank()) {
                    output.append(lines[index]).append('\n')
                    index++
                }
                output.append('\n')
            }
        }
        return if (cueCount == 0) ByteArray(0) else output.toString().toByteArray(Charsets.UTF_8)
    }

    private fun parseVttTime(value: String): Long? {
        val parts = value.split(':')
        if (parts.size !in 2..3) return null
        val seconds = parts.last().split('.', limit = 2)
        val wholeSeconds = seconds[0].toLongOrNull() ?: return null
        val millis = seconds.getOrNull(1)?.padEnd(3, '0')?.take(3)?.toLongOrNull() ?: 0L
        val minutes = parts[parts.lastIndex - 1].toLongOrNull() ?: return null
        val hours = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L
        return ((hours * 60L + minutes) * 60L + wholeSeconds) * 1000L + millis
    }

    private fun formatVttTime(milliseconds: Long): String {
        val hours = milliseconds / 3_600_000L
        val minutes = milliseconds / 60_000L % 60L
        val seconds = milliseconds / 1_000L % 60L
        val millis = milliseconds % 1_000L
        return "%02d:%02d:%02d.%03d".format(hours, minutes, seconds, millis)
    }

    internal suspend fun downloadSubtitle(client: OkHttpClient, url: String, headers: Map<String, String>): ByteArray {
        val playlist = fetchBytes(client, url, headers).toString(Charsets.UTF_8)
        if (!playlist.trimStart().startsWith("#EXTM3U")) return playlist.toByteArray(Charsets.UTF_8)
        var nextDuration = 0L
        var offset = 0L
        val segments = mutableListOf<SubtitleSegment>()
        for (raw in playlist.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF:") -> {
                    nextDuration = (line.substringAfter(':').substringBefore(',').toDoubleOrNull()?.times(1000))?.toLong() ?: 0L
                }
                line.isNotBlank() && !line.startsWith("#") -> {
                    segments += SubtitleSegment(resolve(url, line), nextDuration, offset)
                    offset += nextDuration
                    nextDuration = 0L
                }
            }
        }
        if (segments.isEmpty()) return ByteArray(0)
        val contents = segments.map { segment ->
            segment.offsetMs to fetchBytes(client, segment.url, headers).toString(Charsets.UTF_8)
        }
        return mergeWebVttSegments(contents)
    }

    private fun bestVariant(master: String, base: String): Variant {
        val lines = master.lines().map { it.trim() }
        var bestBandwidth = -1L
        var best: Variant? = null
        for (i in lines.indices) {
            if (!lines[i].startsWith("#EXT-X-STREAM-INF:")) continue
            val variant = attrs(lines[i].substringAfter(':'))
            val bandwidth = variant["BANDWIDTH"]?.toLongOrNull() ?: 0L
            val uri = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: continue
            if (bandwidth > bestBandwidth) {
                bestBandwidth = bandwidth
                best = Variant(resolve(base, uri), variant["SUBTITLES"])
            }
        }
        return best ?: throw IOException("No playable variant in the master playlist")
    }

    private fun ivBytes(iv: String?, sequence: Long): ByteArray {
        if (iv != null) {
            val hex = iv.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
            return ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        val out = ByteArray(16)
        for (i in 0 until 8) out[15 - i] = (sequence shr (8 * i)).toByte()
        return out
    }

    private suspend fun fetchBytes(client: OkHttpClient, url: String, headers: Map<String, String>): ByteArray {
        var last: Exception? = null
        repeat(3) { attempt ->
            try {
                return withContext(Dispatchers.IO) {
                    val request = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
                    client.newCall(request).execute().use { resp ->
                        if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                        resp.body!!.bytes()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                delay(800L * (attempt + 1))
            }
        }
        throw last ?: IOException("Download failed")
    }
}
