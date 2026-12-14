package com.imperialreader.data.sharing

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

data class SharedChapter(
    val url: String,
    val name: String,
    val chapterNumber: Float = -1f,
    val sourceOrder: Int = 0,
    val read: Boolean = false,
    val bookmark: Boolean = false,
    val lastPageRead: Int = 0,
    val lastRead: Long? = null,
    val downloadedFiles: List<String> = emptyList(),
    val localDirectory: Boolean = false
)

data class SharedEntry(
    val sourceId: String,
    val sourceName: String?,
    val providerId: String,
    val url: String,
    val title: String,
    val contentType: String = "manga",
    val author: String? = null,
    val artist: String? = null,
    val description: String? = null,
    val genre: String? = null,
    val status: Int = 0,
    val coverUrl: String? = null,
    val categoryName: String? = null,
    val chapters: List<SharedChapter> = emptyList()
) {
    val stableId: String get() = "$sourceId\u0000$url"
}

data class SharedCategory(
    val name: String,
    val sortOrder: Int = 0,
    val nameColor: Int? = null,
    val nameFont: String = "system",
    val nameWeight: Int = 400,
    val nameItalic: Boolean = false
)

data class SharedMedia(
    val path: String,
    val entryId: String,
    val chapterUrl: String,
    val size: Long,
    val sha256: String
)

data class SharedSettings(
    val themeMode: String? = null,
    val colorScheme: String? = null,
    val preferences: Map<String, String> = emptyMap()
)

data class ShareBundle(
    val entries: List<SharedEntry>,
    val categories: List<SharedCategory> = emptyList(),
    val settings: SharedSettings? = null,
    val formatVersion: Int = 1,
    val createdAt: Long = System.currentTimeMillis(),
    val media: List<SharedMedia> = emptyList()
)

object SharePayloadCodec {
    const val FORMAT_VERSION = 1
    const val MAX_ENTRIES = 10_000
    const val MAX_CHAPTERS = 200_000
    const val MAX_UNCOMPRESSED_BYTES = 16 * 1024 * 1024
    const val MAX_COMPRESSED_CODE_BYTES = 2 * 1024 * 1024
    const val MAX_MANUAL_PARTS = 1_000
    const val MANUAL_PART_CHARS = 1_400
    const val MAX_QR_CODE_CHARS = 2_500

    private const val SINGLE_PREFIX = "IRLIB1:"
    private const val PART_PREFIX = "IRLIB1/PART:"

    fun toJson(bundle: ShareBundle): ByteArray {
        validateBundle(bundle)
        val root = JSONObject()
            .put("format", "imperial-reader-share")
            .put("version", FORMAT_VERSION)
            .put("createdAt", bundle.createdAt)
            .put("entries", JSONArray().apply { bundle.entries.forEach { put(it.toJson()) } })
            .put("categories", JSONArray().apply {
                bundle.categories.forEach { category ->
                    put(
                        JSONObject()
                            .put("name", category.name)
                            .put("sortOrder", category.sortOrder)
                            .putNullable("nameColor", category.nameColor)
                            .put("nameFont", category.nameFont)
                            .put("nameWeight", category.nameWeight)
                            .put("nameItalic", category.nameItalic)
                    )
                }
            })
            .put("media", JSONArray().apply {
                bundle.media.forEach { item ->
                    put(
                        JSONObject()
                            .put("path", item.path)
                            .put("entryId", item.entryId)
                            .put("chapterUrl", item.chapterUrl)
                            .put("size", item.size)
                            .put("sha256", item.sha256)
                    )
                }
            })
        bundle.settings?.let { settings ->
            root.put(
                "settings",
                JSONObject()
                    .putNullable("themeMode", settings.themeMode)
                    .putNullable("colorScheme", settings.colorScheme)
                    .put("preferences", JSONObject().apply {
                        settings.preferences.toSortedMap().forEach { (key, value) -> put(key, value) }
                    })
            )
        }
        val bytes = root.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_UNCOMPRESSED_BYTES) throw IOException("Share data exceeds the size limit")
        return bytes
    }

    fun fromJson(bytes: ByteArray): ShareBundle {
        if (bytes.size > MAX_UNCOMPRESSED_BYTES) throw IOException("Share data exceeds the size limit")
        val root = try {
            JSONObject(bytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw IOException("Invalid share data", e)
        }
        return try {
            if (root.optString("format") != "imperial-reader-share") {
                throw IOException("This is not an Imperial Reader share")
            }
            val version = root.optInt("version", -1)
            if (version != FORMAT_VERSION) throw IOException("Unsupported share format version: $version")
            val rawEntries = root.optJSONArray("entries") ?: throw IOException("Share data has no entries")
            if (rawEntries.length() > MAX_ENTRIES) throw IOException("Share contains too many entries")
            val entries = ArrayList<SharedEntry>(rawEntries.length())
            var chapterCount = 0
            var downloadedFileReferences = 0
            for (index in 0 until rawEntries.length()) {
                val rawEntry = rawEntries.optJSONObject(index)
                    ?: throw IOException("Invalid entry at position ${index + 1}")
                val rawChapters = rawEntry.optJSONArray("chapters") ?: JSONArray()
                chapterCount += rawChapters.length()
                if (chapterCount > MAX_CHAPTERS) throw IOException("Share contains too many chapters")
                for (chapterIndex in 0 until rawChapters.length()) {
                    downloadedFileReferences += rawChapters.optJSONObject(chapterIndex)
                        ?.optJSONArray("downloadedFiles")?.length() ?: 0
                    if (downloadedFileReferences > ShareArchive.MAX_MEDIA_FILES) {
                        throw IOException("Share contains too many downloaded files")
                    }
                }
                entries += rawEntry.toSharedEntry()
            }
            val rawCategories = root.optJSONArray("categories") ?: JSONArray()
            val categories = (0 until rawCategories.length()).map { index ->
                val category = rawCategories.optJSONObject(index)
                    ?: throw IOException("Invalid category at position ${index + 1}")
                SharedCategory(
                    name = category.optString("name"),
                    sortOrder = category.optInt("sortOrder"),
                    nameColor = category.optNullableInt("nameColor"),
                    nameFont = category.optString("nameFont", "system"),
                    nameWeight = category.optInt("nameWeight", 400),
                    nameItalic = category.optBoolean("nameItalic")
                )
            }
            val rawMedia = root.optJSONArray("media") ?: JSONArray()
            val media = (0 until rawMedia.length()).map { index ->
                val item = rawMedia.optJSONObject(index)
                    ?: throw IOException("Invalid media record at position ${index + 1}")
                SharedMedia(
                    path = item.optString("path"),
                    entryId = item.optString("entryId"),
                    chapterUrl = item.optString("chapterUrl"),
                    size = item.optLong("size", -1L),
                    sha256 = item.optString("sha256")
                )
            }
            val settingsObject = root.optJSONObject("settings")
            val settings = settingsObject?.let { obj ->
                val values = obj.optJSONObject("preferences") ?: JSONObject()
                val preferences = buildMap {
                    val keys = values.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = values.optString(key, "")
                        if (key in SAFE_PREFERENCE_KEYS && value.length <= 1_024) put(key, value)
                    }
                }
                SharedSettings(
                    themeMode = obj.optNullableString("themeMode"),
                    colorScheme = obj.optNullableString("colorScheme"),
                    preferences = preferences
                )
            }
            val bundle = ShareBundle(
                entries = entries,
                categories = categories,
                settings = settings,
                formatVersion = version,
                createdAt = root.optLong("createdAt", 0L),
                media = media
            )
            validateBundle(bundle)
            bundle
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Invalid share data", e)
        }
    }

    fun encodeManualCodes(bundle: ShareBundle): List<String> {
        if (bundle.media.isNotEmpty() ||
            bundle.entries.any { entry -> entry.chapters.any { it.downloadedFiles.isNotEmpty() } }
        ) {
            throw IOException("Downloaded content requires a portable package or local transfer")
        }
        val compressed = gzip(toJson(bundle))
        if (compressed.size > MAX_COMPRESSED_CODE_BYTES) {
            throw IOException("This selection is too large for sharing codes; use a package or local transfer")
        }
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(compressed)
        val checksum = sha256(compressed)
        if (encoded.length <= MANUAL_PART_CHARS) return listOf("$SINGLE_PREFIX$checksum:$encoded")
        val count = (encoded.length + MANUAL_PART_CHARS - 1) / MANUAL_PART_CHARS
        if (count > MAX_MANUAL_PARTS) throw IOException("Share code has too many parts")
        return (0 until count).map { part ->
            val start = part * MANUAL_PART_CHARS
            val end = (start + MANUAL_PART_CHARS).coerceAtMost(encoded.length)
            "$PART_PREFIX${part + 1}/$count:$checksum:${encoded.substring(start, end)}"
        }
    }

    fun decodeManualCodes(input: String): ShareBundle {
        if (input.length > MAX_COMPRESSED_CODE_BYTES * 2) throw IOException("Share code exceeds the size limit")
        val lines = mutableListOf<String>()
        input.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isNotEmpty()) {
                if (lines.size >= MAX_MANUAL_PARTS) throw IOException("Share code has too many parts")
                lines += line
            }
        }
        if (lines.isEmpty()) throw IOException("Enter a share code")
        val compressed: ByteArray
        val expectedChecksum: String
        if (lines.size == 1 && lines[0].startsWith(SINGLE_PREFIX)) {
            val value = lines[0].removePrefix(SINGLE_PREFIX)
            val separator = value.indexOf(':')
            if (separator <= 0) throw IOException("Malformed share code")
            expectedChecksum = value.substring(0, separator)
            compressed = decodeBase64(value.substring(separator + 1))
        } else {
            val parts = lines.map { line ->
                val match = PART_PATTERN.matchEntire(line) ?: throw IOException("Malformed share-code part")
                ManualPart(
                    number = match.groupValues[1].toIntOrNull() ?: throw IOException("Invalid part number"),
                    total = match.groupValues[2].toIntOrNull() ?: throw IOException("Invalid part count"),
                    checksum = match.groupValues[3],
                    data = match.groupValues[4]
                )
            }
            val total = parts.first().total
            expectedChecksum = parts.first().checksum
            if (total !in 2..MAX_MANUAL_PARTS || parts.size != total) {
                throw IOException("Share code is incomplete: expected $total parts, received ${parts.size}")
            }
            if (parts.any { it.total != total || it.checksum != expectedChecksum }) {
                throw IOException("Share-code parts belong to different transfers")
            }
            if (parts.any { it.data.length !in 1..MANUAL_PART_CHARS }) {
                throw IOException("Share-code part exceeds the size limit")
            }
            if (parts.map { it.number }.toSet().size != total) throw IOException("Duplicate share-code part")
            if (parts.indices.any { parts[it].number != it + 1 }) {
                throw IOException("Share-code parts are out of order or missing")
            }
            compressed = decodeBase64(parts.joinToString("") { it.data })
        }
        if (compressed.size > MAX_COMPRESSED_CODE_BYTES) throw IOException("Share code exceeds the size limit")
        if (!constantTimeEquals(expectedChecksum, sha256(compressed))) {
            throw IOException("Share-code integrity check failed")
        }
        return fromJson(gunzipBounded(compressed))
    }

    fun isQrSized(code: String): Boolean = code.length <= MAX_QR_CODE_CHARS

    private fun JSONObject.toSharedEntry(): SharedEntry {
        val rawChapters = optJSONArray("chapters") ?: JSONArray()
        if (rawChapters.length() > MAX_CHAPTERS) throw IOException("Entry contains too many chapters")
        val chapters = (0 until rawChapters.length()).map { index ->
            val chapter = rawChapters.optJSONObject(index)
                ?: throw IOException("Invalid chapter at position ${index + 1}")
            val files = chapter.optJSONArray("downloadedFiles") ?: JSONArray()
            SharedChapter(
                url = chapter.optString("url"),
                name = chapter.optString("name"),
                chapterNumber = chapter.optDouble("chapterNumber", -1.0).toFloat(),
                sourceOrder = chapter.optInt("sourceOrder"),
                read = chapter.optBoolean("read"),
                bookmark = chapter.optBoolean("bookmark"),
                lastPageRead = chapter.optInt("lastPageRead").coerceAtLeast(0),
                lastRead = chapter.optNullableLong("lastRead"),
                downloadedFiles = (0 until files.length()).map { files.getString(it) },
                localDirectory = chapter.optBoolean("localDirectory")
            )
        }
        return SharedEntry(
            sourceId = optString("sourceId"),
            sourceName = optNullableString("sourceName"),
            providerId = optString("providerId"),
            url = optString("url"),
            title = optString("title"),
            contentType = optString("contentType", "manga"),
            author = optNullableString("author"),
            artist = optNullableString("artist"),
            description = optNullableString("description"),
            genre = optNullableString("genre"),
            status = optInt("status"),
            coverUrl = optNullableString("coverUrl"),
            categoryName = optNullableString("categoryName"),
            chapters = chapters
        )
    }

    private fun SharedEntry.toJson(): JSONObject =
        JSONObject()
            .put("sourceId", sourceId)
            .putNullable("sourceName", sourceName)
            .put("providerId", providerId)
            .put("url", url)
            .put("title", title)
            .put("contentType", contentType)
            .putNullable("author", author)
            .putNullable("artist", artist)
            .putNullable("description", description)
            .putNullable("genre", genre)
            .put("status", status)
            .putNullable("coverUrl", coverUrl)
            .putNullable("categoryName", categoryName)
            .put("chapters", JSONArray().apply {
                chapters.forEach { chapter ->
                    put(
                        JSONObject()
                            .put("url", chapter.url)
                            .put("name", chapter.name)
                            .put("chapterNumber", chapter.chapterNumber.toDouble())
                            .put("sourceOrder", chapter.sourceOrder)
                            .put("read", chapter.read)
                            .put("bookmark", chapter.bookmark)
                            .put("lastPageRead", chapter.lastPageRead.coerceAtLeast(0))
                            .putNullable("lastRead", chapter.lastRead)
                            .put("downloadedFiles", JSONArray(chapter.downloadedFiles))
                            .put("localDirectory", chapter.localDirectory)
                    )
                }
            })

    private fun validateBundle(bundle: ShareBundle) {
        if (bundle.formatVersion != FORMAT_VERSION) throw IOException("Unsupported share format version")
        if (bundle.entries.size > MAX_ENTRIES) throw IOException("Share contains too many entries")
        if (bundle.entries.any {
                it.sourceId.isBlank() || it.sourceId.length > 200 ||
                    it.url.isBlank() || it.url.length > 8_192 ||
                    it.title.isBlank() || it.title.length > 4_096 ||
                    it.providerId.length > 8_192 ||
                    it.contentType.length > 80 ||
                    listOfNotNull(it.sourceName, it.author, it.artist, it.description, it.genre, it.coverUrl, it.categoryName)
                        .any { value -> value.length > 32_768 } ||
                    it.chapters.size > MAX_CHAPTERS
            }
        ) throw IOException("Share data contains invalid entry metadata")
        if (bundle.entries.any { entry ->
                entry.chapters.any { chapter ->
                    chapter.url.isBlank() || chapter.url.length > 8_192 ||
                        chapter.name.length > 4_096 || chapter.lastPageRead < 0 ||
                        chapter.downloadedFiles.size > 10_000 ||
                        chapter.downloadedFiles.any { path -> !isSafeMediaPath(path) }
                }
            }
        ) throw IOException("Share data contains invalid chapter metadata")
        val totalChapters = bundle.entries.sumOf { it.chapters.size.toLong() }
        if (totalChapters > MAX_CHAPTERS) throw IOException("Share contains too many chapters")
        if (bundle.categories.size > 10_000 || bundle.categories.any {
                it.name.isBlank() || it.name.length > 200 || it.nameFont.length > 80
            }
        ) throw IOException("Share contains invalid categories")
        if (bundle.media.size > ShareArchive.MAX_MEDIA_FILES) {
            throw IOException("Share contains too many media records")
        }
        if (bundle.media.any {
                !isSafeMediaPath(it.path) || it.entryId.length > 8_393 || it.chapterUrl.length > 8_192 ||
                    it.size !in 0L..ShareArchive.MAX_MEDIA_FILE_BYTES ||
                    !Regex("[a-f0-9]{64}").matches(it.sha256)
            }
        ) throw IOException("Share contains invalid media metadata")
        val mediaByPath = bundle.media.associateBy { it.path }
        if (mediaByPath.size != bundle.media.size) throw IOException("Share contains duplicate media paths")
        val referencedMedia = mutableSetOf<String>()
        bundle.entries.forEach { entry ->
            entry.chapters.forEach { chapter ->
                chapter.downloadedFiles.forEach { path ->
                    val media = mediaByPath[path] ?: throw IOException("Share references missing downloaded content")
                    if (media.entryId != entry.stableId || media.chapterUrl != chapter.url ||
                        !referencedMedia.add(path)
                    ) throw IOException("Share media belongs to a different entry or chapter")
                }
            }
        }
        if (referencedMedia.size != mediaByPath.size) throw IOException("Share contains unreferenced media")
        if (bundle.settings?.preferences?.any { (key, value) ->
                key !in SAFE_PREFERENCE_KEYS || value.length > 1_024
            } == true
        ) throw IOException("Share contains unsupported settings")
    }

    private fun isSafeMediaPath(path: String): Boolean {
        if (path.length !in 7..512 || !path.startsWith("media/") || path.startsWith('/') ||
            path.contains('\\') ||
            path.split('/').any { it.isBlank() || it == "." || it == ".." } ||
            path.any { it.code < 0x20 }
        ) return false
        val filename = path.substringAfterLast('/').substringAfter('_', "")
        return filename.isNotBlank() && filename != "." && filename != ".."
    }

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().use { output ->
        GZIPOutputStream(output).use { it.write(bytes) }
        output.toByteArray()
    }

    private fun gunzipBounded(bytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > MAX_UNCOMPRESSED_BYTES) throw IOException("Expanded share data exceeds the size limit")
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    private fun decodeBase64(encoded: String): ByteArray = try {
        Base64.getUrlDecoder().decode(encoded)
    } catch (e: IllegalArgumentException) {
        throw IOException("Share code contains invalid characters", e)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))

    private fun JSONObject.putNullable(name: String, value: Any?): JSONObject =
        put(name, value ?: JSONObject.NULL)

    private fun JSONObject.optNullableString(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf(String::isNotBlank)

    private fun JSONObject.optNullableInt(name: String): Int? =
        if (isNull(name) || !has(name)) null else optInt(name)

    private fun JSONObject.optNullableLong(name: String): Long? =
        if (isNull(name) || !has(name)) null else optLong(name)

    private data class ManualPart(val number: Int, val total: Int, val checksum: String, val data: String)

    private val PART_PATTERN =
        Regex("""IRLIB1/PART:(\d{1,4})/(\d{1,4}):([a-f0-9]{64}):([A-Za-z0-9_-]+)""")

    private val SAFE_PREFERENCE_KEYS = setOf(
        "reader_mode",
        "keep_screen_on",
        "fullscreen",
        "tap_navigation",
        "volume_keys",
        "skip_duplicate_chapters_and_gaidens",
        "library_columns",
        "library_transitions_enabled",
        "library_transition_style",
        "search_combine",
        "show_browse_entry_count"
    )
}
