package com.imperialreader.data.book

import com.imperialreader.data.source.normalizeTitle
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.safety.Safelist
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

class WattpadSource : BookSource {
    override val id = "novel_wattpad_com"
    override val name = "Wattpad"
    override val webUrl = BASE
    override val description = "Web novel • Wattpad"
    override val isWebNovel = true

    override suspend fun popular(page: Int): List<BookItem> =
        stories("$API/stories?filter=hot&limit=$PAGE_SIZE&offset=${offset(page)}")

    override suspend fun search(query: String, page: Int): List<BookItem> {
        if (query.isBlank()) return emptyList()
        return stories("$API/stories?query=${enc(query.trim())}&limit=$PAGE_SIZE&offset=${offset(page)}")
    }

    override suspend fun details(item: BookItem): BookItem {
        val id = item.id.toLongOrNull() ?: throw IOException("Invalid Wattpad story ID")
        val story = JSONObject(fetchText("$API/stories/$id"))
        return story.toBookItem() ?: throw IOException("Wattpad returned invalid story details")
    }

    override suspend fun chapters(item: BookItem): List<NovelChapter> {
        val id = item.id.toLongOrNull() ?: throw IOException("Invalid Wattpad story ID")
        val story = JSONObject(fetchText("$API/stories/$id"))
        return parseParts(story.optJSONArray("parts"), BASE).also {
            if (it.isEmpty()) throw IOException("Wattpad returned no published chapters for ${item.title}")
        }
    }

    override suspend fun chapterHtml(chapter: NovelChapter): String {
        val uri = runCatching { URI(chapter.url) }.getOrNull()
            ?: throw IOException("Invalid Wattpad chapter URL")
        if (uri.scheme != "https" || uri.host != HOST) throw IOException("Invalid Wattpad chapter URL")
        return parseChapterContent(fetchHtml(chapter.url))
    }

    private suspend fun stories(url: String): List<BookItem> {
        val root = JSONObject(fetchText(url))
        val stories = root.optJSONArray("stories") ?: throw IOException("Wattpad returned no stories")
        return parseStories(stories)
    }

    companion object {
        private const val HOST = "www.wattpad.com"
        private const val BASE = "https://$HOST"
        private const val API = "$BASE/api/v3"
        private const val PAGE_SIZE = 20

        private fun offset(page: Int): Int = ((page.coerceAtLeast(1) - 1) * PAGE_SIZE)

        private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

        private fun JSONObject.toBookItem(): BookItem? {
            val id = optString("id").takeIf { it.toLongOrNull() != null } ?: return null
            val title = optString("title").trim().takeIf(String::isNotBlank) ?: return null
            val author = optJSONObject("user")?.optString("name")?.takeIf(String::isNotBlank)
            val cover = optString("cover").takeIf { it.startsWith("https://") }
            return BookItem(
                sourceId = "novel_wattpad_com",
                sourceName = "Wattpad",
                id = id,
                title = title,
                author = author,
                coverUrl = cover,
                epubUrl = null,
                description = optString("description").takeIf { it.isNotBlank() && it != "null" }
            )
        }

        internal fun parseStories(stories: JSONArray): List<BookItem> =
            (0 until stories.length()).mapNotNull { stories.optJSONObject(it)?.toBookItem() }
                .distinctBy { it.id }

        internal fun parseParts(parts: JSONArray?, baseUrl: String = BASE): List<NovelChapter> {
            val values = parts ?: return emptyList()
            return (0 until values.length()).mapNotNull { index ->
                val part = values.optJSONObject(index) ?: return@mapNotNull null
                if (part.optBoolean("draft")) return@mapNotNull null
                val url = part.optString("url").takeIf(String::isNotBlank) ?: return@mapNotNull null
                val resolved = runCatching { URI(baseUrl).resolve(url).toString() }.getOrNull()
                    ?: return@mapNotNull null
                val uri = runCatching { URI(resolved) }.getOrNull() ?: return@mapNotNull null
                if (uri.scheme != "https" || uri.host != HOST) return@mapNotNull null
                val title = part.optString("title").trim().takeIf(String::isNotBlank) ?: "Chapter ${index + 1}"
                NovelChapter(title, resolved)
            }.distinctBy { it.url }
        }

        internal fun parseChapterContent(html: String): String {
            val doc = Jsoup.parse(html)
            val content = doc.selectFirst("article.story-part .text")
                ?: throw IOException("Wattpad chapter content was not present in the page")
            content.select("script,style,iframe,form").remove()
            val clean = Jsoup.clean(content.html(), Safelist.basicWithImages())
            if (normalizeTitle(Jsoup.parse(clean).text()).isBlank()) {
                throw IOException("Wattpad chapter content was empty")
            }
            return clean
        }
    }
}