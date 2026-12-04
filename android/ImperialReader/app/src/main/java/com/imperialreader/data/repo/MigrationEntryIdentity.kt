package com.imperialreader.data.repo

import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.source.CombinedSource
import com.imperialreader.data.source.PawchiveSource
import com.imperialreader.data.source.SManga
import java.net.URI
import java.net.IDN
import java.util.Locale

internal object MigrationEntryIdentity {
    private val escapedByte = Regex("""%([0-9a-fA-F]{2})""")

    fun canonicalUrl(value: String): String {
        val raw = value.trim()
        val uri = runCatching { URI(raw).normalize() }.getOrNull()
        val host = uri?.host?.takeIf { it.isNotBlank() } ?: return "id:${raw.trimEnd('/')}"
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val hostName = runCatching { IDN.toASCII(host.lowercase(Locale.ROOT).removePrefix("www.")) }
            .getOrDefault(host.lowercase(Locale.ROOT).removePrefix("www."))
        val port = uri.port.takeUnless {
            it == -1 || (scheme == "http" && it == 80) || (scheme == "https" && it == 443)
        }
        val path = normalizeEscapes(uri.rawPath.orEmpty()).trimEnd('/')
        val query = uri.rawQuery.orEmpty().split('&').filter(String::isNotBlank)
            .filterNot { parameter ->
                val name = parameter.substringBefore('=').lowercase(Locale.ROOT)
                name.startsWith("utm_") || name in TRACKING_PARAMETERS
            }
            .joinToString("&")
            .takeIf(String::isNotEmpty)
            ?.let(::normalizeEscapes)
        val authority = if (':' in hostName && !hostName.startsWith("[")) "[$hostName]" else hostName
        val type = if (scheme == "http" || scheme == "https") "web" else scheme ?: "unknown"
        return buildString {
            append(type).append("://").append(authority)
            if (port != null) append(':').append(port)
            append(path)
            query?.let { append('?').append(it) }
        }
    }

    fun matches(sourceId: String, candidate: SManga, existing: MangaEntity): Boolean {
        if (existing.source != sourceId) return false
        if (canonicalUrl(candidate.url) == canonicalUrl(existing.url)) return true
        if (sourceId == PawchiveSource.ID) return false
        val title = MigrationMatcher.normalize(candidate.title)
        if (title.isBlank() || title != MigrationMatcher.normalize(existing.title)) return false
        val candidateHost = runCatching { URI(candidate.url).host?.lowercase(Locale.ROOT)?.removePrefix("www.") }.getOrNull()
        val existingHost = runCatching { URI(existing.url).host?.lowercase(Locale.ROOT)?.removePrefix("www.") }.getOrNull()
        if (candidateHost == null || candidateHost != existingHost) return false
        val creators = listOf(candidate.author to existing.author, candidate.artist to existing.artist)
        val known = creators.filter { !it.first.isNullOrBlank() && !it.second.isNullOrBlank() }
        return known.isNotEmpty() && creators.none {
            !it.first.isNullOrBlank() && !it.second.isNullOrBlank() &&
                MigrationMatcher.normalize(it.first.orEmpty()) != MigrationMatcher.normalize(it.second.orEmpty())
        } && known.all {
            MigrationMatcher.normalize(it.first.orEmpty()) == MigrationMatcher.normalize(it.second.orEmpty())
        }
    }

    fun memberKey(member: CombinedSource.Member): String =
        "${member.sourceId}\u0000${canonicalUrl(member.url)}"

    private fun normalizeEscapes(value: String): String =
        escapedByte.replace(value) { match ->
            val char = match.groupValues[1].toInt(16).toChar()
            if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~") char.toString()
            else "%${match.groupValues[1].uppercase(Locale.ROOT)}"
        }

    private val TRACKING_PARAMETERS = setOf("fbclid", "gclid", "mc_cid", "mc_eid")
}
