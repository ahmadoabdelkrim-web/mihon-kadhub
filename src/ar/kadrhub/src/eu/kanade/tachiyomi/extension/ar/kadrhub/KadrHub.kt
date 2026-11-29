package eu.kanade.tachiyomi.extension.ar.kadrhub

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.Instant
import java.time.OffsetDateTime

@Source
abstract class KadrHub : KeiSource() {

    override suspend fun getPopularManga(page: Int): MangasPage =
        browse("series", page)

    override suspend fun getLatestUpdates(page: Int): MangasPage =
        browse("latest", page)

    private suspend fun browse(path: String, page: Int): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment(path)
            .apply {
                if (page > 1) addQueryParameter("page", page.toString())
            }
            .build()

        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseMangaList(document), hasNextPage(document, page))
    }

    override suspend fun getSearchMangaList(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        val base = baseUrl.toHttpUrl()
        val searchUrls = listOf(
            base.newBuilder()
                .addPathSegment("search")
                .addQueryParameter("q", query)
                .apply { if (page > 1) addQueryParameter("page", page.toString()) }
                .build(),
            base.newBuilder()
                .addPathSegment("series")
                .addQueryParameter("search", query)
                .apply { if (page > 1) addQueryParameter("page", page.toString()) }
                .build(),
            base.newBuilder()
                .addPathSegment("series")
                .addQueryParameter("q", query)
                .apply { if (page > 1) addQueryParameter("page", page.toString()) }
                .build(),
            base.newBuilder()
                .addPathSegment("search")
                .addQueryParameter("query", query)
                .apply { if (page > 1) addQueryParameter("page", page.toString()) }
                .build(),
        )

        for (url in searchUrls) {
            val document = runCatching {
                client.get(url, Fetch.DOCUMENT).asJsoup()
            }.getOrNull() ?: continue

            val mangas = parseMangaList(document)
            if (mangas.isNotEmpty()) {
                return MangasPage(mangas, hasNextPage(document, page))
            }
        }

        // Fallback for sites/search routes that change: inspect the first few library pages.
        val matches = linkedMapOf<String, SManga>()
        for (libraryPage in 1..5) {
            val url = base.newBuilder()
                .addPathSegment("series")
                .apply {
                    if (libraryPage > 1) addQueryParameter("page", libraryPage.toString())
                }
                .build()

            val document = runCatching {
                client.get(url, Fetch.DOCUMENT).asJsoup()
            }.getOrNull() ?: break

            parseMangaList(document)
                .filter { it.title.contains(query, ignoreCase = true) }
                .forEach { matches[it.url] = it }

            if (!hasNextPage(document, libraryPage)) break
        }

        return MangasPage(matches.values.toList(), false)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        if (url.pathSegments.firstOrNull() != "series" || url.pathSegments.size != 2) return null

        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return parseMangaDetails(document).apply {
            setUrlWithoutDomain(url.encodedPath)
        }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()

        return document.select("a[href*='/chapter-']")
            .mapNotNull { element ->
                val href = element.absUrl("href").ifBlank { element.attr("href") }
                val chapterUrl = runCatching { href.toHttpUrl() }.getOrNull() ?: return@mapNotNull null
                if (chapterUrl.host != baseUrl.toHttpUrl().host) return@mapNotNull null

                val name = element.selectFirst("h1, h2, h3, [class*=title]")?.text()
                    ?.takeIf { it.isNotBlank() }
                    ?: element.text().trim().ifBlank { chapterUrl.pathSegments.last() }

                SChapter.create().apply {
                    setUrlWithoutDomain(chapterUrl.encodedPath)
                    this.name = name
                    date_upload = parseDate(
                        element.selectFirst("time[datetime]")?.attr("datetime")
                            ?: element.parent()?.selectFirst("time[datetime]")?.attr("datetime"),
                    )
                }
            }
            .distinctBy { it.url }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()

        // The site's chapter-page image alt text includes the Arabic word "صفحة".
        // Prefer those explicit page images to avoid collecting covers and UI images.
        val explicitPages = document.select("img").filter { image ->
            val alt = image.attr("alt")
            alt.contains("صفحة", ignoreCase = true) ||
                alt.contains("page", ignoreCase = true) ||
                image.hasAttr("data-page")
        }

        val candidates = if (explicitPages.isNotEmpty()) {
            explicitPages
        } else {
            document.select("main img, article img, [class*=reader] img, [class*=chapter] img")
        }

        return candidates
            .mapNotNull { it.imageUrl() }
            .distinct()
            .mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
    }

    private fun parseMangaList(document: Document): List<SManga> {
        val result = linkedMapOf<String, SManga>()

        document.select("a[href*='/series/']").forEach { anchor ->
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            val url = runCatching { href.toHttpUrl() }.getOrNull() ?: return@forEach

            if (url.host != baseUrl.toHttpUrl().host) return@forEach
            if (url.pathSegments.size != 2 || url.pathSegments.firstOrNull() != "series") return@forEach

            val containers = listOfNotNull(anchor, anchor.parent(), anchor.parent()?.parent())
            val title = containers.firstNotNullOfOrNull { container ->
                container.selectFirst("h1, h2, h3, [class*=title]")
                    ?.text()
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            } ?: anchor.selectFirst("img[alt]")?.attr("alt")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: anchor.text().trim().lineSequence().firstOrNull()?.trim().orEmpty()

            if (title.isBlank()) return@forEach

            val image = containers.firstNotNullOfOrNull { container ->
                container.selectFirst("img")?.imageUrl()
            }

            result[url.encodedPath] = SManga.create().apply {
                setUrlWithoutDomain(url.encodedPath)
                this.title = title
                thumbnail_url = image
            }
        }

        return result.values.toList()
    }

    private fun parseMangaDetails(document: Document): SManga {
        val pageText = document.text()
        val title = document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()

        val cover = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.startsWith("http") }
            ?: document.selectFirst("main img, article img, img[alt]")?.imageUrl()

        val description = document.selectFirst(
            "[class*=description], [class*=synopsis], [class*=summary], meta[name=description]",
        )?.let { element ->
            if (element.tagName() == "meta") element.attr("content") else element.text()
        }?.takeIf { it.isNotBlank() }

        val genres = document.select("a[href*='/genres/']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        return SManga.create().apply {
            this.title = title.ifBlank { document.title() }
            thumbnail_url = cover
            this.description = description
            genre = genres.joinToString()
            status = when {
                pageText.contains("مكتمل") || pageText.contains("مكتملة") -> SManga.COMPLETED
                pageText.contains("مستمر") || pageText.contains("مستمرة") -> SManga.ONGOING
                else -> SManga.UNKNOWN
            }
        }
    }

    private fun hasNextPage(document: Document, currentPage: Int): Boolean {
        val nextPage = currentPage + 1
        return document.selectFirst(
            "a[rel=next], a[aria-label*=التالي], a[href*='page=$nextPage']",
        ) != null
    }

    private fun parseDate(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        return runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrDefault(0L)
    }

    private fun Element.imageUrl(): String? {
        val attributes = listOf("data-src", "data-lazy-src", "data-original", "data-url", "src")
        for (attribute in attributes) {
            val value = absUrl(attribute).ifBlank { attr(attribute) }
            if (value.startsWith("https://") || value.startsWith("http://")) {
                if (!value.startsWith("data:")) return value
            }
        }

        val srcset = attr("srcset").substringBefore(",").substringBefore(" ").trim()
        return srcset.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    }
}
