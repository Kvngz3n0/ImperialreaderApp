package com.imperialreader.data.source

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.IOException
import java.net.URI

open class MangaBallSource : HttpSource() {
    override val id = "mangaball_com"
    override val name = "MangaBall"
    override val lang = "en"
    override val baseUrl = BASE
    private val xhr = mapOf("X-Requested-With" to "XMLHttpRequest")

    override suspend fun getPopular(page: Int) = catalog("sort_by=views&sort_order=desc", page)
    override suspend fun getLatest(page: Int) = catalog("sort_by=lastupdate&sort_order=desc", page)
    override suspend fun search(query: String, page: Int): MangasPage =
        if (query.isBlank()) MangasPage(emptyList(), false) else catalog("keyword=${enc(query.trim())}", page)

    private suspend fun catalog(filter: String, page: Int): MangasPage {
        require(page > 0)
        val url = "$BASE/api/v1/title/search-advanced?page=$page&limit=24&tag_mode=AND&adult_mode=no_18&chapterLanguage=en&$filter"
        return parseCatalog(JSONObject(getString(url, xhr)))
    }

    private fun id(url: String, prefix: String): String {
        val uri = URI(url)
        val match = Regex("^/$prefix/([A-Za-z0-9_-]+)/?$").matchEntire(uri.path.orEmpty())
        if (uri.scheme != "https" || uri.host !in HOSTS || match == null) throw IOException("Invalid MangaBall URL")
        return match.groupValues[1]
    }

    private suspend fun details(url: String): JSONObject =
        JSONObject(getString("$BASE/api/v1/title/detail/${id(url, "title-detail")}", xhr))
            .optJSONObject("data") ?: throw IOException("MangaBall did not return title details")

    override suspend fun getMangaDetails(manga: SManga): SManga {
        val item = details(manga.url)
        item.optString("name").takeIf(String::isNotBlank)?.let { manga.title = it }
        cover(item)?.let { manga.thumbnailUrl = it }
        manga.description = strings(item.optJSONArray("description"))
        manga.author = names(item.optJSONArray("author"))
        manga.genre = names(item.optJSONArray("tags"))
        manga.status = statusFromText(item.optString("status"))
        return manga
    }

    override suspend fun getChapters(manga: SManga): List<SChapter> {
        val titleId = details(manga.url).optString("id").takeIf { it.matches(IDENTIFIER) }
            ?: throw IOException("MangaBall returned an invalid title ID")
        val headers = xhr + mapOf("Accept" to "application/json", "Referer" to "$BASE/", "Origin" to BASE)
        val response = try {
            postChapterJson("$BASE/api/v1/chapter/chapter-listing-by-title-id", JSONObject().put("title_id", titleId).toString(), headers)
                .let(::parseChapterResponse)
        } catch (e: HttpStatusException) {
            if (e.code !in LEGACY_FALLBACK_CODES) throw e
            null
        } ?: legacyChapterResponse(titleId, headers)
        return chaptersOrError(response, manga.title)
    }

    /** Older deployments accepted a CSRF-protected form post instead of a JSON body. */
    private suspend fun legacyChapterResponse(titleId: String, headers: Map<String, String>): JSONArray {
        val token = Jsoup.parse(getString("$BASE/")).selectFirst("meta[name=csrf-token]")?.attr("content")
            ?.takeIf(String::isNotBlank) ?: throw IOException("MangaBall did not provide a session token; open the site in WebView and retry")
        val text = postChapterForm(
            "$BASE/api/v1/chapter/chapter-listing-by-title-id/",
            mapOf("title_id" to titleId),
            headers + ("X-CSRF-TOKEN" to token)
        )
        return parseChapterResponse(text) ?: throw IOException("MangaBall returned an unrecognised chapter response")
    }

    private fun chaptersOrError(rows: JSONArray, title: String): List<SChapter> {
        if (rows.length() == 0) throw IOException("MangaBall lists no chapters for $title")
        return parseChapters(rows).ifEmpty { throw IOException("MangaBall returned no English chapters for $title") }
    }

    protected open suspend fun postChapterJson(url: String, json: String, headers: Map<String, String>): String =
        postJsonString(url, json, headers)

    protected open suspend fun postChapterForm(
        url: String,
        form: Map<String, String>,
        headers: Map<String, String>
    ): String = postString(url, form, headers)

    override suspend fun getPages(chapter: SChapter): List<String> {
        val chapterId = id(chapter.url, "chapter-detail")
        val data = try {
            JSONObject(getString("$BASE/api/v1/chapter-detail?chapter_id=$chapterId", xhr))
            .optJSONObject("data")?.optJSONObject("chapter")?.optJSONArray("pages")
        } catch (e: HttpStatusException) {
            if (e.code != 404 && e.code != 405) throw e
            null
        }
        if (data == null) {
            val html = getString("$BASE/chapter-detail/$chapterId/")
            return parsePageHtml(html)
        }
        return (0 until data.length()).map { index ->
            val url = data.optString(index)
            val uri = runCatching { URI(url) }.getOrNull()
            if (uri?.scheme != "https" || uri.host.isNullOrBlank()) throw IOException("MangaBall returned an invalid image URL")
            url
        }.also { if (it.isEmpty()) throw IOException("MangaBall returned no reader images") }
    }

    companion object {
        private const val HOST = "mangaball.net"
        private val HOSTS = setOf(HOST, "mangaball.com")
        private const val BASE = "https://$HOST"
        // Keep stored identities stable across the provider's domain redirect.
        private const val IDENTITY_BASE = "https://mangaball.com"
        private val LEGACY_FALLBACK_CODES = setOf(400, 404, 405, 415, 419, 422)
        private val IDENTIFIER = Regex("""[A-Za-z0-9_-]+""")

        private fun strings(a: JSONArray?): String? = a?.let {
            (0 until it.length()).map { i -> it.optString(i) }.filter(String::isNotBlank).joinToString("\n\n").ifBlank { null }
        }
        private fun names(a: JSONArray?): String? = a?.let {
            (0 until it.length()).mapNotNull { i -> it.optJSONObject(i)?.optString("name")?.takeIf(String::isNotBlank) }
                .joinToString(", ").ifBlank { null }
        }
        private fun cover(item: JSONObject): String? {
            val image = item.optJSONObject("image") ?: return null
            val path = image.optJSONObject("cover")?.optString("path")?.replace('\\', '/')
            val url = if (!path.isNullOrBlank()) {
                if (path.startsWith("https://")) path else "https://bulbasaur.poke-black-and-white.net/covers/$path"
            } else listOf("file", "cdn_mangadex", "cdn_mangaupdate", "cdn_mangaupdates")
                .map { image.optString(it) }.firstOrNull(String::isNotBlank)
            val uri = runCatching { URI(url ?: return null) }.getOrNull()
            return url.takeIf { uri?.scheme == "https" && !uri.host.isNullOrBlank() }
        }

        fun parseCatalog(data: JSONObject): MangasPage {
            val list = data.optJSONArray("data") ?: throw IOException("MangaBall returned an invalid catalog")
            val pagination = data.optJSONObject("pagination") ?: throw IOException("MangaBall returned invalid pagination")
            if (!pagination.has("page") || !pagination.has("total_pages")) throw IOException("MangaBall returned invalid pagination")
            val entries = (0 until list.length()).mapNotNull { i ->
                val item = list.optJSONObject(i) ?: return@mapNotNull null
                val id = item.optString("id").takeIf { it.matches(IDENTIFIER) } ?: return@mapNotNull null
                val title = item.optString("name").takeIf(String::isNotBlank) ?: return@mapNotNull null
                SManga("$IDENTITY_BASE/title-detail/$id", title, thumbnailUrl = cover(item))
            }.distinctBy { it.url }
            return MangasPage(entries, pagination.optInt("page") < pagination.optInt("total_pages"))
        }

        /** Returns the chapter rows from either the current (`data`) or legacy (`ALL_CHAPTERS`) shape, or null if neither is present. */
        internal fun parseChapterResponse(text: String): JSONArray? {
            val json = runCatching { JSONObject(text) }.getOrNull() ?: throw IOException("MangaBall returned a non-JSON chapter response")
            return json.optJSONArray("data") ?: json.optJSONArray("ALL_CHAPTERS")
        }

        fun parseChapters(data: JSONArray): List<SChapter> =
            (0 until data.length()).mapNotNull { index ->
                val item = data.optJSONObject(index) ?: return@mapNotNull null
                val translations = item.optJSONArray("translations")
                val translation = if (translations != null) {
                    (0 until translations.length()).mapNotNull(translations::optJSONObject)
                        .firstOrNull { it.optString("language").equals("en", true) }
                } else item.takeIf { it.optString("lang").equals("en", true) }
                if (translation == null) return@mapNotNull null
                val id = translation.optString("id").takeIf { it.matches(IDENTIFIER) } ?: return@mapNotNull null
                val number = item.optString("number_float").toFloatOrNull()
                    ?: item.optString("number").toFloatOrNull() ?: -1f
                val label = translation.optString("name").takeIf(String::isNotBlank)
                val name = listOf(if (number >= 0) "Chapter ${number.toString().removeSuffix(".0")}" else "Chapter", label)
                    .filterNotNull().joinToString(" - ")
                SChapter("$IDENTITY_BASE/chapter-detail/$id", name, chapterNumber = number,
                    scanlator = translation.optJSONObject("group")?.optString("name")?.takeIf(String::isNotBlank))
            }.distinctBy { it.url }.sortedByDescending { it.chapterNumber }

        internal fun parsePageHtml(html: String): List<String> =
            Jsoup.parse(html).select("img[src]").mapNotNull { image ->
                val url = image.attr("src")
                val uri = runCatching { URI(url) }.getOrNull()
                val host = uri?.host.orEmpty()
                url.takeIf {
                    uri?.scheme == "https" &&
                        (host.endsWith(".poke-black-and-white.net") || host.endsWith(".red-and-blue.net")) &&
                        uri.path.orEmpty().startsWith("/storage/")
                }
            }.distinct().also { if (it.isEmpty()) throw IOException("MangaBall did not return reader images") }
    }
}
