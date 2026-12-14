package com.imperialreader.data.source

import android.graphics.BitmapFactory
import com.imperialreader.App
import com.imperialreader.data.network.CloudflareException
import com.imperialreader.data.network.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

open class ToonkotsuSource : HttpSource() {
    override val id = "toonkotsu_com"
    override val name = "Toonkotsu"
    override val lang = "en"
    override val baseUrl = BASE

    override suspend fun getPopular(page: Int) = browse("follows", page)

    override suspend fun getLatest(page: Int): MangasPage {
        require(page > 0)
        val response = getJson("$BASE/cdn/v1/latest?limit=$PAGE_SIZE&page=$page&sfw=1")
        val items = response.optJSONArray("items") ?: throw IOException("Toonkotsu returned an invalid latest feed")
        val series = JSONArray()
        for (index in 0 until items.length()) {
            items.optJSONObject(index)?.optJSONObject("series")?.let { series.put(it) }
        }
        val hasNext = response.optBoolean("hasNextPage", items.length() >= PAGE_SIZE)
        return parseCatalog(JSONObject().put("items", series).put("hasNextPage", hasNext), page)
    }

    override suspend fun search(query: String, page: Int): MangasPage =
        if (query.isBlank()) MangasPage(emptyList(), false) else browse("relevance", page, query.trim())

    private suspend fun browse(sort: String, page: Int, query: String = ""): MangasPage {
        require(page > 0)
        val params = buildList {
            add("rating=${enc("safe,suggestive")}")
            add("sort=$sort")
            if (page > 1) add("page=${page - 1}")
            query.takeIf(String::isNotBlank)?.let { add("q=${enc(it)}") }
        }.joinToString("&")
        return parseCatalog(getJson("$BASE/api/browse?$params"), page)
    }

    private fun seriesCode(url: String): String {
        val uri = URI(url)
        val match = SERIES.matchEntire(uri.path.orEmpty())
            ?: MANGA.matchEntire(uri.path.orEmpty())
        if (uri.scheme != "https" || uri.host !in SITE_HOSTS || match == null) {
            throw IOException("Invalid Toonkotsu title URL")
        }
        return match.groupValues[1]
    }

    private suspend fun series(url: String): JSONObject =
        getJson("$BASE/cdn/v1/series/${seriesCode(url)}")

    private suspend fun getJson(url: String): JSONObject = try {
        JSONObject(getString(url, apiHeaders()))
    } catch (e: org.json.JSONException) {
        throw IOException("Toonkotsu returned invalid JSON", e)
    }

    override suspend fun getMangaDetails(manga: SManga): SManga {
        val currentId = currentMangaId(manga.url)
        if (currentId != null) {
            val items = getJson("$BASE/api/titles?ids=${enc(currentId)}").optJSONArray("items")
                ?: throw IOException("Toonkotsu did not return title details")
            val item = items.optJSONObject(0) ?: throw IOException("Toonkotsu did not return this title")
            item.optString("title").takeIf(String::isNotBlank)?.let { manga.title = it }
            manga.thumbnailUrl = catalogCover(item, currentId) ?: manga.thumbnailUrl
            manga.author = stringList(item.optJSONArray("authors"))
            manga.artist = stringList(item.optJSONArray("artists"))
            manga.genre = stringList(item.optJSONArray("tagNames"))
            manga.status = statusFromText(item.optString("status"))
            return manga
        }
        val item = series(manga.url).optJSONObject("series") ?: throw IOException("Toonkotsu did not return title details")
        item.optString("title").takeIf(String::isNotBlank)?.let { manga.title = it }
        item.optString("description").takeIf(String::isNotBlank)?.let { manga.description = it }
        manga.thumbnailUrl = imageUrl(item.optString("cover")) ?: manga.thumbnailUrl
        manga.author = stringList(item.optJSONArray("authors"))
        manga.genre = stringList(item.optJSONArray("tags"))
        manga.status = statusFromText(item.optString("status"))
        return manga
    }

    override suspend fun getChapters(manga: SManga): List<SChapter> {
        val currentId = currentMangaId(manga.url)
        if (currentId != null) {
            val data = getJson("$BASE/api/chapters/$currentId").optJSONArray("chapters")
                ?: throw IOException("Toonkotsu did not return a chapter list")
            return parseApiChapters(data, currentId).also {
                if (it.isEmpty()) throw IOException("Toonkotsu returned no chapters for ${manga.title}")
            }
        }
        val data = series(manga.url).optJSONArray("chapters") ?: throw IOException("Toonkotsu did not return chapters")
        return parseChapters(data).also {
            if (it.isEmpty()) throw IOException("Toonkotsu returned no chapters for ${manga.title}")
        }
    }

    override suspend fun getPages(chapter: SChapter): List<String> {
        val uri = URI(chapter.url)
        val chapterRef = chapterReference(uri)
        val mangaId = chapterRef.mangaId
        if (mangaId != null) {
            val chapters = getJson("$BASE/api/chapters/$mangaId").optJSONArray("chapters")
                ?: throw IOException("Toonkotsu did not return a chapter list")
            val entry = (0 until chapters.length())
                .mapNotNull(chapters::optJSONObject)
                .firstOrNull { it.optString("id") == chapterRef.id }
                ?: throw IOException("Toonkotsu no longer lists this chapter")
            val pageCount = entry.optInt("pages")
            if (pageCount <= 0) throw IOException("Toonkotsu did not return this chapter's page count")
            val firstPageUrl = pageDataUrl(chapterRef.id, 0)
            var firstFailure: IOException? = null
            val firstStatus = try {
                probePage(firstPageUrl)
            } catch (e: CloudflareException) {
                throw e
            } catch (e: IOException) {
                firstFailure = e
                null
            }
            val useDirectRoute = firstStatus == null || firstStatus !in 200..299
            if (useDirectRoute) {
                val directPageUrl = pageDataUrl(chapterRef.id, 0, direct = true)
                val directStatus = try {
                    probePage(directPageUrl)
                } catch (e: CloudflareException) {
                    firstFailure?.let(e::addSuppressed)
                    throw e
                } catch (e: IOException) {
                    firstFailure?.let(e::addSuppressed)
                    throw IOException("Toonkotsu page image retry failed", e)
                }
                if (directStatus !in 200..299) {
                    val error = HttpStatusException(directStatus, directPageUrl)
                    firstFailure?.let(error::addSuppressed)
                    throw error
                }
            }
            return (0 until pageCount).map { index ->
                pageDataUrl(chapterRef.id, index, direct = useDirectRoute)
            }
        }

        val chapterId = chapterRef.id
        val response = getJson("$BASE/api/manga/chapter/$chapterId")
        if (response.optString("wrap").isNotBlank()) {
            throw IOException("Toonkotsu requires a verified reader session for this chapter")
        }
        val data = response.optJSONObject("chapter") ?: throw IOException("Toonkotsu did not return chapter data")
        val pages = parsePages(data)
        val created = mutableListOf<File>()
        try {
            return pages.map { page ->
                if (page.key == null) page.url else {
                    val file = downloadPage(page)
                    created += file
                    file.toURI().toString()
                }
            }
        } catch (e: Exception) {
            created.forEach { it.delete() }
            throw e
        }
    }

    protected open suspend fun probePage(url: String): Int {
        val request = Request.Builder()
            .url(url)
            .header("Referer", "$BASE/")
            .head()
            .build()
        return client.await(request).use { it.code }
    }

    private suspend fun downloadPage(page: ReaderPage): File = withContext(Dispatchers.IO) {
        val directory = File(App.instance.cacheDir, PAGE_CACHE_DIRECTORY)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Could not create the Toonkotsu page cache")
        }
        val file = File.createTempFile("page-", ".img", directory)
        try {
            val request = Request.Builder().url(page.url).header("Referer", "$BASE/").build()
            client.await(request).use { response ->
                if (!response.isSuccessful) throw HttpStatusException(response.code, page.url)
                val body = response.body ?: throw IOException("Toonkotsu returned an empty image")
                val cipher = pageCipher(page.key!!, page.nonce!!)
                CipherInputStream(body.byteStream(), cipher).use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
            }
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, options)
            if (options.outWidth <= 0 || options.outHeight <= 0 || options.outMimeType == null) {
                throw IOException("Toonkotsu returned an invalid decrypted image")
            }
            file
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    companion object {
        internal const val PAGE_CACHE_DIRECTORY = "toonkotsu-pages"
        private const val PAGE_SIZE = 42
        private const val BROWSE_PAGE_SIZE = 36
        private const val HOST = "toonkotsu.com"
        private const val BASE = "https://$HOST"
        private const val IMAGE_BASE = "https://img.toonkotsu.com"
        private val SITE_HOSTS = setOf(HOST, "www.$HOST")
        private val SERIES = Regex("""^/title/([A-Za-z0-9]+)(?:-[A-Za-z0-9-]+)?/?$""")
        private val MANGA = Regex("""^/manga/([A-Za-z0-9_-]+)/?$""")
        private val CHAPTER = Regex("""^/title/[A-Za-z0-9-]+/(\d+)-chapter-[A-Za-z0-9.-]+/?$""")
        private val READER_CHAPTER = Regex("""^/(?:chapter|read)/([A-Za-z0-9._~-]+)/?$""")
        private val CHAPTER_ID = Regex("""^[A-Za-z0-9._~-]+$""")
        private val SERIES_HID = Regex("""^[A-Za-z0-9]+$""")

        private fun apiHeaders() = mapOf("Accept" to "application/json")

        private fun imageUrl(value: String): String? {
            val url = if (value.startsWith("/") && !value.startsWith("//")) BASE + value else value
            val uri = runCatching { URI(url) }.getOrNull()
            return url.takeIf { uri?.scheme == "https" && !uri.host.isNullOrBlank() }
        }

        private fun currentMangaId(url: String): String? {
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            if (uri.scheme != "https" || uri.host !in SITE_HOSTS) return null
            return MANGA.matchEntire(uri.path.orEmpty())?.groupValues?.get(1)
        }

        private fun pageDataUrl(chapterId: String, index: Int, direct: Boolean = false): String =
            "$IMAGE_BASE/api/page/$chapterId/data/$index" + if (direct) "?r=1" else ""

        private data class ChapterReference(val id: String, val mangaId: String? = null)

        private fun chapterReference(uri: URI): ChapterReference {
            val match = READER_CHAPTER.matchEntire(uri.path.orEmpty())
                ?: CHAPTER.matchEntire(uri.path.orEmpty())
            if (uri.scheme != "https" || uri.host !in SITE_HOSTS || match == null) {
                throw IOException("Invalid Toonkotsu chapter URL")
            }
            val mangaId = uri.query
                ?.split("&")
                ?.firstOrNull { it.startsWith("manga=") }
                ?.substringAfter("manga=")
                ?.takeIf { it.matches(Regex("""[A-Za-z0-9_-]+""")) }
            return ChapterReference(match.groupValues[1], mangaId)
        }

        private fun catalogCover(item: JSONObject, id: String): String? {
            val editions = item.optJSONObject("editions")
            val edition = editions?.optString("e")?.takeIf(String::isNotBlank)
            val cover = edition?.let { "ed-e-$it.webp" }
                ?: item.optString("cover").takeIf(String::isNotBlank)
                ?: return null
            if (cover.startsWith("https://") || cover.startsWith("/")) return imageUrl(cover)
            val encodedCover = java.net.URLEncoder.encode(cover, "UTF-8").replace("+", "%20")
            return "$IMAGE_BASE/api/cover/$id/$encodedCover?s=512"
        }

        private fun stringList(values: JSONArray?): String? = values?.let { a ->
            (0 until a.length()).map { a.optString(it) }.filter(String::isNotBlank).joinToString(", ").ifBlank { null }
        }

        fun parseCatalog(data: JSONObject, page: Int): MangasPage {
            val list = data.optJSONArray("items") ?: throw IOException("Toonkotsu returned an invalid catalog")
            val entries = (0 until list.length()).mapNotNull { i ->
                val item = list.optJSONObject(i) ?: return@mapNotNull null
                if (item.optBoolean("adult", false)) return@mapNotNull null
                val title = item.optString("title").takeIf(String::isNotBlank) ?: return@mapNotNull null
                val id = item.optString("id").takeIf { it.matches(Regex("""[A-Za-z0-9_-]+""")) }
                if (id != null) {
                    return@mapNotNull SManga(
                        "$BASE/manga/$id",
                        title,
                        thumbnailUrl = catalogCover(item, id)
                    )
                }
                val hid = (item.optString("hid").takeIf(String::isNotBlank)
                    ?: item.optString("code").takeIf(String::isNotBlank))
                    ?.takeIf(SERIES_HID::matches) ?: return@mapNotNull null
                val slug = item.optString("slug").takeIf { it.matches(Regex("""[A-Za-z0-9-]+""")) }
                val path = if (slug == null) "/title/$hid" else "/title/$hid-$slug"
                SManga("$BASE$path", title, thumbnailUrl = imageUrl(item.optString("cover")))
            }.distinctBy { it.url }
            val next = if (data.has("pages") && !data.isNull("pages")) page < data.optInt("pages")
                else if (data.has("hasNextPage")) data.optBoolean("hasNextPage")
                else if (data.has("total")) page.toLong() * data.optInt("limit", PAGE_SIZE) < data.optLong("total")
                else list.length() >= BROWSE_PAGE_SIZE
            return MangasPage(entries, next)
        }

        fun parseChapters(data: JSONArray): List<SChapter> =
            buildList {
                for (index in 0 until data.length()) {
                    val item = data.optJSONObject(index) ?: continue
                    parseChapter(item)?.let(::add)
                    val alternatives = item.optJSONArray("alts") ?: continue
                    for (altIndex in 0 until alternatives.length()) {
                        val alt = alternatives.optJSONObject(altIndex) ?: continue
                        parseChapter(alt, item.opt("n"))?.let(::add)
                    }
                }
            }.distinctBy { it.url }.sortedByDescending { it.chapterNumber }

        private fun parseApiChapters(data: JSONArray, mangaId: String): List<SChapter> =
            buildList {
                for (index in 0 until data.length()) {
                    val item = data.optJSONObject(index) ?: continue
                    val id = item.optString("id").takeIf(CHAPTER_ID::matches) ?: continue
                    val numberText = item.opt("number")
                        ?.takeUnless { it == JSONObject.NULL }
                        ?.toString()
                    val number = numberText?.toFloatOrNull()?.takeIf(Float::isFinite) ?: -1f
                    val numberLabel = number.takeIf { it >= 0f }?.let {
                        if (it % 1f == 0f) it.toInt().toString() else it.toString()
                    }
                    val title = item.optString("title").takeIf(String::isNotBlank)
                    val chapterName = when {
                        numberLabel != null -> "Chapter $numberLabel"
                        title != null -> title
                        else -> "Oneshot"
                    }
                    val volume = item.opt("volume")
                        ?.takeUnless { it == JSONObject.NULL }
                        ?.toString()
                        ?.takeIf(String::isNotBlank)
                    val name = buildString {
                        if (volume != null) append("Vol. ").append(volume).append(' ')
                        append(chapterName)
                        if (numberLabel != null && title != null) append(" - ").append(title)
                    }
                    val groups = item.optJSONArray("groups")?.let { values ->
                        (0 until values.length()).map { values.optString(it) }
                            .filter(String::isNotBlank)
                            .joinToString(" & ")
                    }.orEmpty()
                    val date = item.optString("date").takeIf(String::isNotBlank)
                        ?: item.optString("added").takeIf(String::isNotBlank)
                    val uploadedAt = date?.let {
                        runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
                    } ?: 0L

                    add(
                        SChapter(
                            "$BASE/read/$id?manga=$mangaId",
                            name,
                            dateUpload = uploadedAt,
                            chapterNumber = number,
                            scanlator = groups.ifBlank { null }
                        )
                    )
                }
            }.distinctBy { it.url }.sortedByDescending { it.chapterNumber }

        internal data class ReaderPage(val url: String, val key: String?, val nonce: String?)

        private fun parseChapter(item: JSONObject, fallbackNumber: Any? = null): SChapter? {
            val id = item.opt("id")?.toString()?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            val n = (item.opt("n")?.takeUnless { it == JSONObject.NULL } ?: fallbackNumber)
                ?.toString()?.toFloatOrNull() ?: -1f
            val number = if (n >= 0f) n.toString().removeSuffix(".0") else null
            val label = item.optString("label").takeIf(String::isNotBlank)
                ?: "Chapter ${number ?: "?"}"
            val dateUpload = item.optLong("at").takeIf { it > 0L } ?: 0L
            val group = item.optJSONObject("group")?.optString("name")?.takeIf(String::isNotBlank)
            return SChapter(
                "https://$HOST/chapter/$id",
                label,
                dateUpload = dateUpload,
                chapterNumber = n,
                scanlator = group
            )
        }

        internal fun pageCipher(key: String, nonce: String): Cipher {
            val keyBytes: ByteArray
            val nonceBytes: ByteArray
            try {
                keyBytes = Base64.getUrlDecoder().decode(key)
                nonceBytes = Base64.getUrlDecoder().decode(nonce)
            } catch (e: IllegalArgumentException) {
                throw IOException("Toonkotsu returned invalid encryption metadata", e)
            }
            if (keyBytes.size !in listOf(16, 24, 32) || nonceBytes.isEmpty() || nonceBytes.size > 16) {
                throw IOException("Toonkotsu returned invalid encryption metadata")
            }
            return Cipher.getInstance("AES/CTR/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(nonceBytes.copyOf(16)))
            }
        }

        internal fun parsePages(chapter: JSONObject): List<ReaderPage> {
            val pages = chapter.optJSONArray("pages") ?: throw IOException("Toonkotsu did not return reader pages")
            return (0 until pages.length()).map { index ->
                val page = pages.optJSONObject(index) ?: throw IOException("Toonkotsu returned an invalid page")
                val url = imageUrl(page.optString("src")) ?: throw IOException("Toonkotsu returned an invalid image URL")
                val key = page.optString("k").takeIf(String::isNotBlank)
                val nonce = page.optString("n").takeIf(String::isNotBlank)
                if ((key == null) != (nonce == null)) throw IOException("Toonkotsu returned incomplete encryption metadata")
                if (key != null) {
                    val uri = URI(url)
                    if (uri.host != HOST || !uri.path.startsWith("/cdn/e/")) {
                        throw IOException("Toonkotsu returned an invalid encrypted image URL")
                    }
                }
                ReaderPage(url, key, nonce)
            }.also { if (it.isEmpty()) throw IOException("Toonkotsu returned no reader pages") }
        }
    }
}
