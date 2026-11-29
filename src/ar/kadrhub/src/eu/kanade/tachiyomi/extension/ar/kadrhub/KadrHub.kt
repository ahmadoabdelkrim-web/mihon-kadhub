package eu.kanade.tachiyomi.extension.ar.kadrhub

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.util.Base64
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale

@Source
abstract class KadrHub : KeiSource() {

    override suspend fun getPopularManga(page: Int): MangasPage = browse("series", page)

    override suspend fun getLatestUpdates(page: Int): MangasPage = browse("latest", page)

    override val supportsFilterFetching = true

    override suspend fun fetchFilterData(): JsonElement {
        val document = client.get("$baseUrl/genres", Fetch.DOCUMENT).asJsoup()
        val genres = document.select("a[href*='/genres/']").mapNotNull { element ->
            val url = runCatching { element.absUrl("href").toHttpUrl() }.getOrNull()
                ?: return@mapNotNull null
            val slug = url.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val name = element.text().replace(GENRE_COUNT_REGEX, "").trim()
            if (name.isBlank()) null else GenreData(name, slug)
        }.distinctBy { it.slug }

        return genres.toJsonElement()
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val genres = data?.parseAs<List<GenreData>>().orEmpty()
        return FilterList(
            TypeFilter(),
            StatusFilter(),
            GenreFilter(genres.map { GenreOption(it.name, it.slug) }),
        )
    }

    /**
     * Text chapters are rendered to PNG pages locally by this interceptor.
     * The pseudo host is never sent to the internet.
     */
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor { chain ->
        val request = chain.request()
        if (request.url.host != NOVEL_PAGE_HOST) {
            chain.proceed(request)
        } else {
            val encodedText = request.url.queryParameter("text")
                ?: return@addInterceptor chain.proceed(request)

            val pageText = runCatching {
                String(
                    Base64.decode(encodedText, Base64.URL_SAFE or Base64.NO_WRAP),
                    Charsets.UTF_8,
                )
            }.getOrNull() ?: ""

            val png = renderNovelPage(pageText)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "image/png")
                .body(png.toResponseBody("image/png".toMediaType()))
                .build()
        }
    }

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
        val type = filters.firstInstanceOrNull<TypeFilter>()?.selected.orEmpty()
        val status = filters.firstInstanceOrNull<StatusFilter>()?.selected.orEmpty()
        val genreFilter = filters.firstInstanceOrNull<GenreFilter>()
        val includedGenres = genreFilter?.included.orEmpty()
        val excludedGenres = genreFilter?.excluded.orEmpty()
        val firstIncluded = genreFilter?.includedOptions?.firstOrNull()
        val base = baseUrl.toHttpUrl()

        val listingPath = when {
            firstIncluded != null -> "genres/" + firstIncluded.slug
            type == "رواية" -> "novels"
            else -> "series"
        }

        if (query.isBlank()) {
            val url = base.newBuilder()
                .apply {
                    listingPath.split('/').forEach(::addPathSegment)
                    if (page > 1) addQueryParameter("page", page.toString())
                }
                .build()
            val document = client.get(url, Fetch.DOCUMENT).asJsoup()
            val mangas = filterMangaList(
                parseMangaList(document),
                type,
                status,
                includedGenres,
                excludedGenres,
                firstIncluded?.name,
            )
            return MangasPage(mangas, hasNextPage(document, page))
        }

        val searchUrls = listOf(
            base.newBuilder()
                .addPathSegment("search")
                .addQueryParameter("q", query)
                .apply { if (page > 1) addQueryParameter("page", page.toString()) }
                .build(),
            base.newBuilder()
                .addPathSegment("search")
                .addQueryParameter("query", query)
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
        )

        for (url in searchUrls) {
            val document = runCatching {
                client.get(url, Fetch.DOCUMENT).asJsoup()
            }.getOrNull() ?: continue

            val mangas = parseMangaList(document)
            if (mangas.isNotEmpty()) {
                val filtered = filterMangaList(mangas, type, status, includedGenres, excludedGenres)
                if (filtered.isNotEmpty() || (type.isBlank() && includedGenres.isEmpty() && excludedGenres.isEmpty())) {
                    return MangasPage(filtered, hasNextPage(document, page))
                }
            }
        }

        // Fallback for search routes that are unavailable or have changed.
        val matches = linkedMapOf<String, SManga>()
        for (libraryPage in page..(page + 4)) {
            val url = base.newBuilder()
                .apply {
                    listingPath.split('/').forEach(::addPathSegment)
                    if (libraryPage > 1) addQueryParameter("page", libraryPage.toString())
                }
                .build()

            val document = runCatching {
                client.get(url, Fetch.DOCUMENT).asJsoup()
            }.getOrNull() ?: break

            filterMangaList(
                parseMangaList(document),
                type,
                status,
                includedGenres,
                excludedGenres,
                firstIncluded?.name,
            )
                .filter { it.title.contains(query, ignoreCase = true) }
                .forEach { matches[it.url] = it }

            if (!hasNextPage(document, libraryPage)) break
        }

        return MangasPage(matches.values.toList(), false)
    }

    private fun filterMangaList(
        mangas: List<SManga>,
        type: String,
        status: String,
        includedGenres: List<String>,
        excludedGenres: List<String>,
        serverIncludedGenre: String? = null,
    ): List<SManga> = mangas.filter { manga ->
        val metadata = manga.genre.orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotBlank() }

        val typeMatches = type.isBlank() || type == "الكل" ||
            metadata.any { it.equals(type, ignoreCase = true) }
        val statusMatches = status.isBlank() || status == "الكل" ||
            manga.status == toMangaStatus(status)
        val remainingIncludes = includedGenres.filterNot {
            it.equals(serverIncludedGenre, ignoreCase = true)
        }
        val includesMatch = remainingIncludes.all { genre ->
            metadata.any { it.equals(genre, ignoreCase = true) }
        }
        val excludesMatch = excludedGenres.none { genre ->
            metadata.any { it.equals(genre, ignoreCase = true) }
        }

        typeMatches && statusMatches && includesMatch && excludesMatch
    }

    private fun toMangaStatus(label: String?): Int = when (label) {
        "مستمر" -> SManga.ONGOING
        "مكتمل" -> SManga.COMPLETED
        "متوقف" -> SManga.ON_HIATUS
        "ملغى" -> SManga.CANCELLED
        else -> SManga.UNKNOWN
    }

    private fun hasLabel(text: String, label: String): Boolean =
        Regex("(^|\\s)" + Regex.escape(label) + "(\\s|$)").containsMatchIn(text)

    private fun findStatusLabel(text: String): String? =
        STATUS_LABELS.firstOrNull { hasLabel(text, it) }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        if (url.pathSegments.firstOrNull() != "series" || url.pathSegments.size != 2) return null

        val manga = SManga.create().apply { setUrlWithoutDomain(url.encodedPath) }
        return fetchMangaUpdate(
            manga,
            emptyList(),
            fetchDetails = true,
            fetchChapters = false,
        ).manga()
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()

        val mangaUpdate = if (fetchDetails) {
            parseMangaDetails(document).apply { setUrlWithoutDomain(manga.url) }
        } else {
            manga
        }

        val chapterUpdate = if (fetchChapters) {
            parseChapterList(document, chapters)
        } else {
            chapters
        }

        return SMangaUpdate(mangaUpdate, chapterUpdate)
    }

    private fun parseChapterList(document: Document, knownChapters: List<SChapter>): List<SChapter> {
        val knownDates = knownChapters.associate { it.url to it.date_upload }

        return document.select("a[href*='/chapter-']")
            .mapNotNull { element ->
                val href = element.absUrl("href").ifBlank { element.attr("href") }
                val chapterUrl = runCatching { href.toHttpUrl() }.getOrNull() ?: return@mapNotNull null

                if (chapterUrl.host != baseUrl.toHttpUrl().host) return@mapNotNull null
                if (chapterUrl.pathSegments.firstOrNull() != "series" || chapterUrl.pathSegments.size < 3) {
                    return@mapNotNull null
                }

                val rawName = element.selectFirst(
                    "[class*=chapter-title], [class*=chapter_name], [class*=title], h1, h2, h3",
                )?.text()?.takeIf { it.isNotBlank() } ?: element.text()
                val chapterName = cleanChapterName(rawName, chapterUrl)

                val relativeUrl = chapterUrl.encodedPath
                SChapter.create().apply {
                    setUrlWithoutDomain(relativeUrl)
                    name = chapterName
                    chapter_number = parseChapterNumber(chapterName, chapterUrl.pathSegments.last())
                    date_upload = parseDate(
                        element.selectFirst("time[datetime]")?.attr("datetime")
                            ?: element.parent()?.selectFirst("time[datetime]")?.attr("datetime"),
                    ).takeIf { it != 0L } ?: knownDates[relativeUrl] ?: 0L
                }
            }
            .distinctBy { it.url }
            .sortedByDescending { it.chapter_number }
    }

    private fun cleanChapterName(value: String, url: HttpUrl): String {
        val normalized = value.replace(WHITESPACE_REGEX, " ").trim()
        val metadataStart = METADATA_REGEX.find(normalized)?.range?.first
        val withoutMetadata = metadataStart?.let(normalized::substring)?.trim() ?: normalized
        return withoutMetadata.ifBlank { url.pathSegments.last() }
    }

    private fun parseChapterNumber(name: String, slug: String): Float {
        val normalized = normalizeDigits("$name $slug")
        val number = CHAPTER_NUMBER_REGEX.find(normalized)?.groupValues?.get(1)
            ?: SLUG_NUMBER_REGEX.find(normalized)?.groupValues?.get(1)
            ?: return -1F

        return number.replace(',', '.').toFloatOrNull() ?: -1F
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()

        val explicitPages = document.select(
            "img[alt*=صفحة], img[alt*=page], img[data-page]",
        )
        val candidates = if (explicitPages.isNotEmpty()) {
            explicitPages
        } else {
            document.select(
                "[id*=reader] img, [class*=reader] img, [class*=chapter-content] img, " +
                    "[class*=chapter-reader] img, main article img",
            )
        }

        val extracted = candidates.mapIndexedNotNull { index, image ->
            val imageUrl = image.imageUrl() ?: return@mapIndexedNotNull null
            val pageNumber = PAGE_NUMBER_REGEX.find(normalizeDigits(image.attr("alt")))
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: image.attr("data-page").toIntOrNull()
            Triple(index, pageNumber, imageUrl)
        }.distinctBy { it.third }

        // A novel may contain a cover or a decorative image, but its main content is text.
        val novelText = if (extracted.size <= 1) extractNovelText(document) else ""
        if (novelText.length >= MIN_NOVEL_TEXT_LENGTH) {
            return createNovelPages(novelText, document.selectFirst("h1")?.text().orEmpty())
        }

        val ordered = if (extracted.any { it.second != null }) {
            extracted.sortedWith(compareBy({ it.second ?: Int.MAX_VALUE }, { it.first }))
        } else {
            extracted
        }

        if (ordered.isNotEmpty()) {
            return ordered.mapIndexed { index, item ->
                Page(index, imageUrl = item.third)
            }
        }

        // Keep support for short text-only chapters as well.
        return if (novelText.isNotBlank()) {
            createNovelPages(novelText, document.selectFirst("h1")?.text().orEmpty())
        } else {
            emptyList()
        }
    }

    private fun extractNovelText(document: Document): String {
        val candidates = document.select(
            "article, main, [class*=novel-content], [class*=chapter-content], " +
                "[class*=reader-content], [class*=chapter-text], [class*=prose], " +
                "[id*=chapter-content], [id*=reader]",
        )

        return candidates
            .mapNotNull { element ->
                val content = element.clone()
                content.select(
                    "script, style, noscript, nav, aside, header, footer, button, form, " +
                        "[class*=comment], [id*=comment], [class*=related], [class*=share], " +
                        "[class*=breadcrumb], [class*=pagination], [class*=toolbar], [class*=advert]",
                ).remove()

                val paragraphs = content.select("p")
                    .map { it.text().trim() }
                    .filter { it.isNotBlank() }

                val rawText = if (paragraphs.isNotEmpty()) {
                    paragraphs.joinToString("\n\n")
                } else {
                    content.wholeText()
                }

                rawText
                    .replace('\u00A0', ' ')
                    .replace(Regex("[ \\t]+\\n"), "\n")
                    .replace(Regex("\\n{3,}"), "\n\n")
                    .trim()
                    .takeIf { it.length >= MIN_SHORT_NOVEL_TEXT_LENGTH }
            }
            .maxByOrNull { it.length }
            ?: ""
    }

    private fun createNovelPages(novelText: String, chapterTitle: String): List<Page> {
        val textPages = paginateNovel(novelText)
        if (textPages.isEmpty()) return emptyList()

        return textPages.mapIndexed { index, textPage ->
            val pageText = if (index == 0 && chapterTitle.isNotBlank()) {
                "$chapterTitle\n\n$textPage"
            } else {
                textPage
            }

            val encoded = Base64.encodeToString(
                pageText.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            )
            val imageUrl = "https://$NOVEL_PAGE_HOST/render.png?text=$encoded"
            Page(index, imageUrl = imageUrl)
        }
    }

    private fun paginateNovel(text: String): List<String> {
        val normalized = text.trim()
        if (normalized.isEmpty()) return emptyList()

        val pages = mutableListOf<String>()
        var start = 0
        while (start < normalized.length) {
            var end = (start + MAX_NOVEL_PAGE_CHARS).coerceAtMost(normalized.length)
            if (end < normalized.length) {
                val split = normalized.lastIndexOfAny(
                    charArrayOf(' ', '\n', '\t'),
                    end,
                )
                if (split > start + MAX_NOVEL_PAGE_CHARS / 2) {
                    end = split + 1
                }
            }

            pages += normalized.substring(start, end).trim()
            start = end
        }

        return pages.filter { it.isNotBlank() }
    }

    private fun renderNovelPage(text: String): ByteArray {
        val bitmap = Bitmap.createBitmap(
            NOVEL_PAGE_WIDTH,
            NOVEL_PAGE_HEIGHT,
            Bitmap.Config.ARGB_8888,
        )

        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)

            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(35, 35, 35)
                textSize = 39F
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                textLocale = Locale("ar")
            }

            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, paint, NOVEL_PAGE_WIDTH - 2 * NOVEL_PAGE_PADDING)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setTextDirection(TextDirectionHeuristics.RTL)
                .setLineSpacing(11F, 1.08F)
                .setIncludePad(true)
                .build()

            canvas.save()
            canvas.translate(NOVEL_PAGE_PADDING.toFloat(), NOVEL_PAGE_PADDING.toFloat())
            layout.draw(canvas)
            canvas.restore()

            return ByteArrayOutputStream().use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun parseMangaList(document: Document): List<SManga> {
        val result = linkedMapOf<String, SManga>()

        document.select("a[href*='/series/']").forEach { anchor ->
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            val url = runCatching { href.toHttpUrl() }.getOrNull() ?: return@forEach

            if (url.host != baseUrl.toHttpUrl().host) return@forEach
            if (url.pathSegments.firstOrNull() != "series" || url.pathSegments.size < 2) return@forEach

            // Latest chapter cards can link to a chapter; Mihon stores the parent series.
            val seriesUrl = baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("series")
                .addPathSegment(url.pathSegments[1])
                .build()

            val containers = listOfNotNull(
                anchor,
                anchor.parent(),
                anchor.parent()?.parent(),
                anchor.parent()?.parent()?.parent(),
            )

            val metadataContainer = containers.firstOrNull { container ->
                val text = container.text()
                container.select("a[href*='/genres/']").isNotEmpty() ||
                    (
                        TYPE_LABELS.any { hasLabel(text, it) } &&
                            (
                                STATUS_LABELS.any { hasLabel(text, it) } ||
                                    CHAPTER_GENRES_REGEX.containsMatchIn(text)
                                )
                        )
            } ?: containers.last()

            val cardText = metadataContainer.text()
            val rawName = anchor.selectFirst(
                "[class*=chapter-title], [class*=chapter_name], [class*=title], h1, h2, h3",
            )?.text()?.takeIf { it.isNotBlank() } ?: anchor.text()

            val title = sequenceOf(
                rawName,
                anchor.selectFirst("img[alt]")?.attr("alt")?.removeCoverPrefix(),
                containers.drop(1).firstNotNullOfOrNull { container ->
                    container.selectFirst(
                        "[class*=series-title], [class*=manga-title], [class*=card-title], h2, h3",
                    )?.text()
                },
            ).filterNotNull()
                .map { it.trim().replace(WHITESPACE_REGEX, " ").removeCoverPrefix() }
                .firstOrNull { it.isNotBlank() }
                ?: return@forEach

            val image = containers.firstNotNullOfOrNull { container ->
                container.selectFirst("img")?.imageUrl()
            }

            val linkedGenres = metadataContainer.select("a[href*='/genres/']")
                .map { it.text().trim() }
                .filter { it.isNotBlank() }
            val textGenres = CHAPTER_GENRES_REGEX.find(cardText)
                ?.groupValues?.getOrNull(1)
                ?.replace(RATING_SUFFIX_REGEX, "")
                ?.split(',', '،')
                ?.map { it.trim() }
                ?.filter { it.isNotBlank() }
                .orEmpty()
            val genres = (linkedGenres.ifEmpty { textGenres }).distinct()
            val contentType = TYPE_LABELS.firstOrNull { hasLabel(cardText, it) }
            val statusLabel = findStatusLabel(cardText)

            result[seriesUrl.encodedPath] = SManga.create().apply {
                setUrlWithoutDomain(seriesUrl.encodedPath)
                this.title = title
                thumbnail_url = image
                genre = (listOfNotNull(contentType) + genres).distinct().joinToString()
                status = toMangaStatus(statusLabel)
            }
        }

        return result.values.toList()
    }

    private fun parseMangaDetails(document: Document): SManga {
        val pageText = document.text()
        val title = document.selectFirst("h1")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()

        val cover = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: document.selectFirst("main img, article img, img[alt]")?.imageUrl()

        val description = document.selectFirst(
            "[class*=description], [class*=synopsis], [class*=summary], meta[name=description]",
        )?.let { element ->
            if (element.tagName() == "meta") element.attr("content") else element.text()
        }?.takeIf { it.isNotBlank() }

        val genres = document.select(
            "[class*=genre] a, [class*=tag] a, a[href*='/genres/'], a[href*='/genre/']",
        )
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        return SManga.create().apply {
            this.title = title.ifBlank { document.title() }.removeCoverPrefix()
            thumbnail_url = cover
            this.description = description
            genre = genres.joinToString()
            status = toMangaStatus(findStatusLabel(pageText))
        }
    }

    private fun hasNextPage(document: Document, currentPage: Int): Boolean {
        val nextPage = currentPage + 1
        return document.selectFirst(
            "a[rel=next], a[aria-label*=التالي], a[href*='page=$nextPage'], " +
                "a[href*='/page/$nextPage'], a[href*='/page-$nextPage']",
        ) != null
    }

    private fun parseDate(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        return runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrDefault(0L)
    }

    private fun normalizeDigits(value: String): String = buildString {
        value.forEach { char ->
            when (char) {
                in '٠'..'٩' -> append(('0'.code + char.code - '٠'.code).toChar())
                in '۰'..'۹' -> append(('0'.code + char.code - '۰'.code).toChar())
                else -> append(char)
            }
        }
    }

    private fun String.removeCoverPrefix(): String = replace(COVER_PREFIX_REGEX, "").trim()

    private fun Element.imageUrl(): String? {
        val attributes = listOf(
            "data-original",
            "data-src",
            "data-lazy-src",
            "data-zoom-image",
            "data-full",
            "data-url",
            "src",
        )

        for (attribute in attributes) {
            val value = absUrl(attribute).ifBlank { attr(attribute) }
            if (value.startsWith("https://") || value.startsWith("http://")) return value
        }

        return attr("srcset")
            .split(",")
            .mapNotNull { candidate ->
                val parts = candidate.trim().split(WHITESPACE_REGEX)
                val url = parts.firstOrNull()?.takeIf {
                    it.startsWith("https://") || it.startsWith("http://")
                } ?: return@mapNotNull null
                val quality = parts.getOrNull(1)?.removeSuffix("w")?.removeSuffix("x")
                    ?.toFloatOrNull() ?: 0F
                url to quality
            }
            .maxByOrNull { it.second }
            ?.first
    }

    @Serializable
    private data class GenreData(val name: String, val slug: String)

    private class TypeFilter : Filter.Select<String>("النوع", TYPE_OPTIONS) {
        val selected: String get() = TYPE_OPTIONS.getOrElse(state) { "الكل" }
    }

    private class StatusFilter : Filter.Select<String>("حالة العمل", STATUS_OPTIONS) {
        val selected: String get() = STATUS_OPTIONS.getOrElse(state) { "الكل" }
    }

    private class GenreOption(name: String, val slug: String) : Filter.TriState(name)

    private class GenreFilter(options: List<GenreOption>) : Filter.Group<GenreOption>("التصنيفات", options) {
        val includedOptions get() = state.filter { it.isIncluded() }
        val included get() = includedOptions.map { it.name }
        val excluded get() = state.filter { it.isExcluded() }.map { it.name }
    }

    companion object {
        private val TYPE_OPTIONS = arrayOf("الكل", "رواية", "مانهوا", "مانجا", "مانها", "كوميك", "ون شوت")
        private val TYPE_LABELS = TYPE_OPTIONS.drop(1).sortedByDescending { it.length }
        private val STATUS_OPTIONS = arrayOf("الكل", "مستمر", "مكتمل", "متوقف", "ملغى")
        private val STATUS_LABELS = STATUS_OPTIONS.drop(1)
        private val GENRE_COUNT_REGEX = Regex("""\s+[\d,٬،.]+\s+عمل.*$""")
        private val CHAPTER_GENRES_REGEX = Regex("""(?:فصل|الفصل|Chapter)\s*[٠-٩0-9۰-۹]+(?:[.,٫][٠-٩0-9۰-۹]+)?\s*(.+)$""", RegexOption.IGNORE_CASE)
        private val RATING_SUFFIX_REGEX = Regex("""\s+\d+(?:[.,]\d+)?\s*[★⭐].*$""")
        private const val NOVEL_PAGE_HOST = "novel-pages.kadrhub.invalid"
        private const val NOVEL_PAGE_WIDTH = 1080
        private const val NOVEL_PAGE_HEIGHT = 1600
        private const val NOVEL_PAGE_PADDING = 82
        private const val MAX_NOVEL_PAGE_CHARS = 900
        private const val MIN_SHORT_NOVEL_TEXT_LENGTH = 120
        private const val MIN_NOVEL_TEXT_LENGTH = 650

        private val WHITESPACE_REGEX = Regex("\\s+")
        private val METADATA_REGEX = Regex("""\s+(?:منذ\s+|قبل\s+|فريق\s+كادر|مشاهدة\s+)""")
        private val CHAPTER_NUMBER_REGEX = Regex(
            """(?:الفصل|فصل|chapter|ch\.?)\s*([0-9]+(?:[.,][0-9]+)?)""",
            RegexOption.IGNORE_CASE,
        )
        private val SLUG_NUMBER_REGEX = Regex(
            """(?:chapter|ch)[-_ ]*([0-9]+(?:[.,][0-9]+)?)""",
            RegexOption.IGNORE_CASE,
        )
        private val PAGE_NUMBER_REGEX = Regex("""(?:صفحة|page)\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val COVER_PREFIX_REGEX = Regex("""^غلاف\s+(?:مانجا|مانهوا|مانها|رواية)\s*""")
    }
}
