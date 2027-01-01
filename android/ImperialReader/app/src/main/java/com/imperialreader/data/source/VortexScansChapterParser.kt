package com.imperialreader.data.source

import org.jsoup.Jsoup
import java.io.IOException
import java.net.URI
import java.time.Instant

internal object VortexScansChapterParser {
    private val chapterRecordStart = Regex("""\${'$'}R\[\d+]=\{""")
    private val stringProperty = Regex("([A-Za-z][A-Za-z0-9]*):\"((?:\\\\.|[^\"\\\\])*)\"")
    private val numberProperty = Regex("""number:(-?\d+(?:\.\d+)?)""")
    private val genresArrayStart = Regex("""genres:(?:\${'$'}R\[\d+]=)?\[""")

    fun featuredImage(html: String, mangaUrl: String): String? {
        val slug = URI(mangaUrl).path.trimEnd('/').substringAfterLast('/')
        if (slug.isBlank()) return null
        val document = Jsoup.parse(html, mangaUrl)
        val script = document.select("script")
            .firstOrNull { it.data().contains("initialChapters:") }
            ?.data()
            ?: return null
        val postMarker = Regex("slug:\"${Regex.escape(slug)}\",post:\\\$R\\[\\d+]=\\{")
            .find(script) ?: return null
        val openingBrace = postMarker.range.last
        val closingBrace = findObjectEnd(script, openingBrace) ?: return null
        val post = script.substring(openingBrace + 1, closingBrace)
        val image = stringProperty.findAll(post)
            .firstOrNull { it.groupValues[1] == "featuredImage" }
            ?.groupValues?.get(2)
            ?.let(::decodeJsString)
            ?.takeIf(String::isNotBlank)
            ?: return null
        val imageUri = runCatching { URI(mangaUrl).resolve(image) }.getOrNull() ?: return null
        return imageUri.toString().takeIf { imageUri.scheme in setOf("http", "https") && imageUri.host != null }
    }

    fun parseSeriesCards(html: String, baseUrl: String): List<SManga> {
        val document = Jsoup.parse(html, baseUrl)
        val cards = document.select("script").asSequence()
            .flatMap { script ->
                val source = script.data()
                chapterRecordStart.findAll(source).map { match ->
                    val openingBrace = match.range.last
                    val closingBrace = findObjectEnd(source, openingBrace) ?: return@map null
                    val record = source.substring(openingBrace + 1, closingBrace)
                    val genresMarker = genresArrayStart.find(record)
                        ?: return@map null
                    val prefix = record.substring(0, genresMarker.range.first)
                    val fields = stringProperty.findAll(prefix)
                        .associate { it.groupValues[1] to decodeJsString(it.groupValues[2]) }
                    val slug = fields["slug"]?.takeIf { it.matches(Regex("""[A-Za-z0-9._'-]+""")) }
                        ?: return@map null
                    val title = fields["postTitle"]?.takeIf(String::isNotBlank) ?: return@map null
                    val arrayStart = genresMarker.range.last
                    val arrayEnd = findArrayEnd(record, arrayStart) ?: return@map null
                    val genreNames = chapterRecords(record.substring(arrayStart + 1, arrayEnd))
                        .mapNotNull { genre ->
                            stringProperty.findAll(genre)
                                .firstOrNull { it.groupValues[1] == "name" }
                                ?.groupValues?.get(2)
                                ?.let(::decodeJsString)
                                ?.takeIf(String::isNotBlank)
                        }
                        .distinct()
                    val cover = fields["featuredImage"]?.let { image ->
                        runCatching { URI(baseUrl).resolve(image) }.getOrNull()
                            ?.takeIf { it.scheme in setOf("http", "https") && it.host != null }
                            ?.toString()
                    }
                    val url = runCatching { URI(baseUrl).resolve("/series/$slug").toString() }.getOrNull()
                        ?: return@map null
                    SManga(url, title, thumbnailUrl = cover, genre = genreNames.joinToString(", ").ifBlank { null })
                }
            }
            .filterNotNull()
            .distinctBy { it.url }
            .toList()
        return cards
    }

    fun parse(html: String, mangaUrl: String): List<SChapter> {
        val document = Jsoup.parse(html, mangaUrl)
        val script = document.select("script")
            .firstOrNull { it.data().contains("initialChapters:") }
            ?.data()
            ?: throw IOException("VortexScans did not include its chapter data")
        val start = script.indexOf("initialChapters:")
        val arrayStart = script.indexOf("]=[", start)
        if (arrayStart < 0) throw IOException("VortexScans returned an invalid chapter list")
        val contentStart = arrayStart + 2
        val contentEnd = findArrayEnd(script, contentStart)
            ?: throw IOException("VortexScans returned an incomplete chapter list")
        val contents = script.substring(contentStart + 1, contentEnd)
        val chapters = chapterRecords(contents).mapNotNull { record ->
            val fields = stringProperty.findAll(record)
                .associate { it.groupValues[1] to decodeJsString(it.groupValues[2]) }
            val slug = fields["slug"]?.takeIf { it.matches(Regex("""[A-Za-z0-9._-]+""")) }
                ?: return@mapNotNull null
            val numberText = numberProperty.find(record)?.groupValues?.get(1)
            val chapterNumber = numberText?.toFloatOrNull() ?: -1f
            val displayNumber = chapterNumber.takeIf { it >= 0f }?.let {
                if (it % 1f == 0f) it.toInt().toString() else it.toString()
            } ?: slug.substringAfterLast('-')
            val title = fields["title"].orEmpty().trim()
            val name = when {
                title.isBlank() -> "Chapter $displayNumber"
                Regex("""(?i)\b(?:chapter|ch\.?)\s*${Regex.escape(displayNumber)}\b""").containsMatchIn(title) -> title
                else -> "Chapter $displayNumber: $title"
            }
            val chapterPath = "${URI(mangaUrl).path.trimEnd('/')}/$slug"
            val url = URI(mangaUrl).resolve(chapterPath).toString()
            val dateUpload = sequenceOf(fields["updatedAt"], fields["createdAt"])
                .filterNotNull()
                .mapNotNull { value -> runCatching { Instant.parse(value).toEpochMilli() }.getOrNull() }
                .firstOrNull() ?: 0L
            SChapter(url, name, dateUpload, chapterNumber)
        }.distinctBy { it.url }.toList()

        if (chapters.isEmpty()) throw IOException("VortexScans returned no readable chapters")
        val expected = Regex("""totalChapterCount:(\d+)""")
            .find(script.substring(contentEnd))
            ?.groupValues?.get(1)?.toIntOrNull()
        if (expected != null && chapters.size < expected) {
            throw IOException("VortexScans returned ${chapters.size} of $expected chapters")
        }
        return chapters.sortedWith(
            compareByDescending<SChapter> { it.chapterNumber >= 0f }
                .thenByDescending { it.chapterNumber }
        )
    }

    private fun findArrayEnd(source: String, openingBracket: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (index in openingBracket until source.length) {
            val char = source[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
                continue
            }
            when (char) {
                '"' -> inString = true
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }
        return null
    }

    private fun chapterRecords(source: String): Sequence<String> = sequence {
        for (match in chapterRecordStart.findAll(source)) {
            val openingBrace = match.range.last
            val closingBrace = findObjectEnd(source, openingBrace) ?: continue
            yield(source.substring(openingBrace + 1, closingBrace))
        }
    }

    private fun findObjectEnd(source: String, openingBrace: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (index in openingBrace until source.length) {
            val char = source[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
                continue
            }
            when (char) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }
        return null
    }

    private fun decodeJsString(value: String): String = buildString(value.length) {
        var index = 0
        while (index < value.length) {
            val char = value[index++]
            if (char != '\\' || index == value.length) {
                append(char)
                continue
            }
            when (val escaped = value[index++]) {
                'n' -> append('\n')
                'r' -> append('\r')
                't' -> append('\t')
                'b' -> append('\b')
                'f' -> append('\u000c')
                '\\', '"', '/' -> append(escaped)
                'x' -> {
                    val hex = value.substring(index, (index + 2).coerceAtMost(value.length))
                    append(hex.toIntOrNull(16)?.toChar() ?: "x$hex")
                    index = (index + 2).coerceAtMost(value.length)
                }
                'u' -> {
                    val hex = value.substring(index, (index + 4).coerceAtMost(value.length))
                    append(hex.toIntOrNull(16)?.toChar() ?: "u$hex")
                    index = (index + 4).coerceAtMost(value.length)
                }
                else -> append(escaped)
            }
        }
    }
}
