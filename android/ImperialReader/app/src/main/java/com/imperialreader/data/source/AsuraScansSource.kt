package com.imperialreader.data.source

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.IOException
import java.net.URI

open class AsuraScansSource : HttpSource() {
    override val id = "wp_asurascans_com"
    override val name = "AsuraScans"
    override val lang = "en"
    override val baseUrl = "https://asurascans.com"

    override suspend fun getPopular(page: Int): MangasPage = list("popular", page)

    override suspend fun getLatest(page: Int): MangasPage = list("latest", page)

    override suspend fun search(query: String, page: Int): MangasPage = list("latest", page, query)

    private suspend fun list(sort: String, page: Int, query: String = ""): MangasPage {
        val safePage = page.coerceAtLeast(1)
        val offset = (safePage - 1L) * PAGE_SIZE
        if (offset > Int.MAX_VALUE) return MangasPage(emptyList(), false)

        val params = buildList {
            add("sort=$sort")
            add("order=desc")
            add("limit=$PAGE_SIZE")
            add("offset=$offset")
            query.trim().takeIf(String::isNotEmpty)?.let { add("search=${enc(it)}") }
        }.joinToString("&")
        val response = getJson("$API_BASE_URL/series?$params")
        val data = response.optJSONArray("data")
            ?: throw IOException("AsuraScans returned an invalid series list")
        val total = response.optJSONObject("meta")?.optInt("total", data.length())
            ?: throw IOException("AsuraScans returned no series count")
        if (total < 0) throw IOException("AsuraScans returned an invalid series count")

        val mangas = data.mapNotNullItems { item ->
            val series = item as? JSONObject ?: return@mapNotNullItems null
            val title = series.text("title") ?: return@mapNotNullItems null
            val url = series.text("public_url")?.let(::comicUrl) ?: return@mapNotNullItems null
            SManga(
                url = url,
                title = title,
                thumbnailUrl = series.text("cover")?.let(::coverUrl)
            )
        }.distinctBy { it.url }

        if (data.length() > 0 && mangas.isEmpty()) {
            throw IOException("AsuraScans returned no usable series")
        }
        return MangasPage(mangas, offset + data.length() < total && mangas.isNotEmpty())
    }

    override suspend fun getMangaDetails(manga: SManga): SManga {
        val apiUrl = seriesApiUrl(manga.url)
        val response = getJson(apiUrl)
        val series = response.optJSONObject("series")
            ?: throw IOException("AsuraScans returned no comic details")

        manga.title = series.text("title") ?: manga.title
        manga.thumbnailUrl = series.text("cover")?.let(::coverUrl) ?: manga.thumbnailUrl
        manga.description = series.text("description")
            ?.let { Jsoup.parse(it).text() }
            ?.ifBlank { null }
            ?: manga.description
        manga.author = series.text("author") ?: manga.author
        manga.artist = series.text("artist") ?: manga.artist
        manga.genre = series.optJSONArray("genres")?.let(::genres)?.ifBlank { null } ?: manga.genre
        manga.status = when (series.text("status")?.lowercase()) {
            "ongoing" -> 1
            "completed" -> 2
            "hiatus" -> 3
            "dropped", "axed" -> 4
            else -> manga.status
        }
        return manga
    }

    override suspend fun getChapters(manga: SManga): List<SChapter> {
        val seriesUri = comicUri(manga.url)
        val seriesPath = seriesUri.path.trimEnd('/')
        val params = "search=${enc(manga.title)}&sort=latest&order=desc&limit=$PAGE_SIZE&offset=0"
        val lookup = getJson("$API_BASE_URL/series?$params")
        val seriesResults = lookup.optJSONArray("data")
            ?: throw IOException("AsuraScans returned no series for chapter lookup")
        val series = seriesResults.mapNotNullItems { item ->
            val result = item as? JSONObject ?: return@mapNotNullItems null
            val publicUrl = result.text("public_url")?.let(::comicUrl) ?: return@mapNotNullItems null
            result.takeIf { runCatching { URI(publicUrl).path.trimEnd('/') == seriesPath }.getOrDefault(false) }
        }.firstOrNull() ?: throw IOException("AsuraScans could not match this comic to its chapter list")

        val latestChapter = series.optJSONArray("latest_chapters")?.optJSONObject(0)
            ?: throw IOException("AsuraScans returned no chapter identifier for this comic")
        val latestNumber = chapterNumberText(latestChapter.opt("number"))
            ?: throw IOException("AsuraScans returned an invalid latest chapter number")
        val seriesSlug = seriesPath.substringAfterLast('/')
        val response = getJson("$API_BASE_URL/series/$seriesSlug/chapters/$latestNumber")
        val chapterList = response.optJSONObject("data")?.optJSONArray("chapter_list")
            ?: throw IOException("AsuraScans returned no chapter list")

        val chapters = chapterList.mapNotNullItems { item ->
            val chapter = item as? JSONObject ?: return@mapNotNullItems null
            val numberText = chapterNumberText(chapter.opt("number")) ?: return@mapNotNullItems null
            val number = numberText.toFloatOrNull() ?: return@mapNotNullItems null
            SChapter(
                url = "$baseUrl$seriesPath/chapter/$numberText",
                name = "Chapter $numberText",
                dateUpload = parseSiteDate(chapter.text("published_at") ?: chapter.text("created_at").orEmpty()),
                chapterNumber = number
            )
        }.distinctBy { it.url }

        if (chapters.isEmpty()) throw IOException("AsuraScans returned no valid chapters for this comic")
        return chapters.sortedByDescending { it.chapterNumber }
    }

    override suspend fun getPages(chapter: SChapter): List<String> {
        val response = getJson(chapterApiUrl(chapter.url))
        val data = response.optJSONObject("data")
            ?: throw IOException("AsuraScans returned invalid chapter data")
        if (data.optBoolean("is_locked")) throw IOException("AsuraScans chapter is locked")
        val pages = data.optJSONObject("chapter")?.optJSONArray("pages")
            ?: throw IOException("AsuraScans returned no chapter pages")
        val imageUrls = pages.mapNotNullItems { page ->
            (page as? JSONObject)?.text("url")?.let(::chapterImageUrl)
        }.distinct()
        if (imageUrls.isEmpty()) throw IOException("AsuraScans returned no readable pages for this chapter")
        return imageUrls
    }

    private fun seriesApiUrl(url: String): String {
        val uri = comicUri(url)
        val slug = uri.path.trimEnd('/').substringAfterLast('/')
        return "$API_BASE_URL/series/$slug"
    }

    private suspend fun getJson(url: String): JSONObject = try {
        JSONObject(getString(url, mapOf("Accept" to "application/json")))
    } catch (e: JSONException) {
        throw IOException("AsuraScans returned invalid JSON", e)
    }

    private fun chapterApiUrl(url: String): String {
        val uri = siteUri(url)
        val match = CHAPTER_PATH.matchEntire(uri.path.trimEnd('/'))
            ?: throw IOException("AsuraScans returned an invalid chapter address")
        return "$API_BASE_URL/series/${match.groupValues[1]}/chapters/${match.groupValues[2]}"
    }

    private fun comicUri(url: String): URI {
        val uri = siteUri(url)
        if (!COMIC_PATH.matches(uri.path.trimEnd('/'))) {
            throw IOException("AsuraScans returned an invalid comic address")
        }
        return uri
    }

    private fun siteUri(url: String): URI {
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw IOException("AsuraScans returned an invalid comic address")
        if (uri.scheme != "https" || uri.host != SITE_HOST) {
            throw IOException("AsuraScans returned an invalid comic address")
        }
        return uri
    }

    private fun comicUrl(url: String): String? {
        val uri = runCatching { URI(baseUrl).resolve(url) }.getOrNull() ?: return null
        return uri.toString().takeIf {
            uri.scheme == "https" && uri.host == SITE_HOST && COMIC_PATH.matches(uri.path.trimEnd('/'))
        }
    }

    private fun coverUrl(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        return uri.toString().takeIf {
            uri.scheme == "https" && uri.host == CDN_HOST && uri.path.startsWith("/asura-images/covers/")
        }
    }

    private fun chapterImageUrl(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        return uri.toString().takeIf {
            uri.scheme == "https" && uri.host == CDN_HOST &&
                uri.path.startsWith("/asura-images/chapters/")
        }
    }

    private fun genres(values: JSONArray): String = values.mapNotNullItems { value ->
        when (value) {
            is JSONObject -> value.text("name")
            is String -> value.takeIf(String::isNotBlank)
            else -> null
        }
    }.distinct().joinToString(", ")

    private fun JSONObject.text(key: String): String? =
        optString(key).takeUnless { it.isBlank() || it == "null" }

    private fun chapterNumberText(value: Any?): String? {
        val raw = (value as? Number)?.toString() ?: (value as? String) ?: return null
        if (!CHAPTER_NUMBER.matches(raw)) return null
        return raw.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString()
    }

    private fun <T> JSONArray.mapNotNullItems(transform: (Any?) -> T?): List<T> =
        buildList {
            for (index in 0 until length()) {
                transform(opt(index))?.let(::add)
            }
        }

    private companion object {
        const val API_BASE_URL = "https://api.asurascans.com/api"
        const val SITE_HOST = "asurascans.com"
        const val CDN_HOST = "cdn.asurascans.com"
        const val PAGE_SIZE = 20
        val COMIC_PATH = Regex("""^/comics/[A-Za-z0-9._~-]+$""")
        val CHAPTER_PATH = Regex("""^/comics/([A-Za-z0-9._~-]+)/chapter/(\d+(?:\.\d+)?)$""")
        val CHAPTER_NUMBER = Regex("""^\d+(?:\.\d+)?$""")
    }
}
