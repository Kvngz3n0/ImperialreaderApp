package com.imperialreader.data.source

import com.imperialreader.data.network.CloudflareException
import org.jsoup.Jsoup
import java.io.IOException
import java.net.URI

/**
 * A site whose engine we don't know in advance. On first use it looks at the home page and picks the
 * Madara engine, the MangaThemesia engine, or (for everything else, any domain) the pattern-based GenericSource,
 * then forwards every call to it.
 */
class WordPressSource(
    override val name: String,
    override val baseUrl: String,
    override val lang: String = "en",
    override val nsfw: Boolean = false,
    idOverride: String? = null
) : HttpSource() {

    override val id: String = idOverride ?: "wp_" + hostId(baseUrl, name)

    @Volatile
    private var cached: Source? = null

    private suspend fun engine(): Source {
        cached?.let { return it }
        val html = try {
            getString("$baseUrl/")
        } catch (e: CloudflareException) {
            throw e
        } catch (e: Exception) {
            ""
        }
        val lower = html.lowercase()
        val madara = "wp-manga" in lower || "madara" in lower
        val themesia = !madara && ("themesia" in lower || "ts_reader" in lower || "class=\"bsx\"" in lower || "listupd" in lower)
        val chosen: Source = when {
            madara -> MadaraSource(name, baseUrl, lang)
            themesia -> MangaThemesiaSource(name, baseUrl, lang)
            else -> GenericSource(name, baseUrl, lang, nsfw)
        }
        if (html.isNotBlank()) cached = chosen
        return chosen
    }

    override fun imageHeaders(): Map<String, String> = cached?.imageHeaders() ?: extraHeaders

    override suspend fun getPopular(page: Int) = engine().getPopular(page)
    override suspend fun getLatest(page: Int) = engine().getLatest(page)
    override suspend fun search(query: String, page: Int): MangasPage {
        val host = runCatching { URI(baseUrl).host?.removePrefix("www.") }.getOrNull()
        if (host != "vortexscans.org") return engine().search(query, page)

        val terms = Regex("""[\p{L}\p{N}]+""").findAll(query.lowercase())
            .map { normalizeTitle(it.value) }
            .filter(String::isNotBlank)
            .distinct()
            .toList()
        if (terms.isEmpty()) return MangasPage(emptyList(), false)

        val html = getString(
            "${baseUrl.trimEnd('/')}/series?searchTerm=${enc(query)}&page=$page"
        )
        val cards = VortexScansChapterParser.parseSeriesCards(html, baseUrl)
        val matches = cards.filter { manga ->
            val title = normalizeTitle(manga.title)
            terms.all(title::contains)
        }
        return MangasPage(matches, cards.isNotEmpty())
    }

    override suspend fun searchByGenre(query: String, page: Int): MangasPage {
        val host = runCatching { URI(baseUrl).host?.removePrefix("www.") }.getOrNull()
        if (host != "vortexscans.org") return engine().searchByGenre(query, page)
        val normalizedQuery = normalizeTitle(query)
        if (normalizedQuery.isBlank()) return MangasPage(emptyList(), false)

        val html = getString("${baseUrl.trimEnd('/')}/series?sort=popular&page=$page")
        val cards = VortexScansChapterParser.parseSeriesCards(html, baseUrl)
        if (cards.isEmpty()) throw IOException("VortexScans did not include catalog genre data")
        val matches = cards.filter { manga ->
            normalizeTitle(manga.genre.orEmpty()).contains(normalizedQuery)
        }
        return MangasPage(matches, cards.isNotEmpty())
    }
    override suspend fun getMangaDetails(manga: SManga): SManga {
        val source = engine()
        val host = runCatching { URI(baseUrl).host?.removePrefix("www.") }.getOrNull()
        val generic = source as? GenericSource
        if (host != "vortexscans.org" || generic == null) {
            return source.getMangaDetails(manga)
        }

        val html = getString(manga.url)
        val details = generic.getMangaDetails(manga, Jsoup.parse(html, manga.url))
        VortexScansChapterParser.featuredImage(html, manga.url)?.let { details.thumbnailUrl = it }
        return details
    }
    override suspend fun getChapters(manga: SManga): List<SChapter> {
        val host = runCatching { URI(baseUrl).host?.removePrefix("www.") }.getOrNull()
        return if (host == "vortexscans.org") {
            // The page exposes only its latest 25 chapters as links; its serialized payload has the full list.
            VortexScansChapterParser.parse(getString(manga.url), manga.url)
        } else {
            engine().getChapters(manga)
        }
    }
    override suspend fun getPages(chapter: SChapter) = engine().getPages(chapter)
}
