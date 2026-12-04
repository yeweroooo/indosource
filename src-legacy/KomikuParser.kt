package org.koitharu.kotatsu.parsers.site.id.legacy

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.network.CommonHeaders
import org.koitharu.kotatsu.parsers.util.attrAsAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.attrOrNull
import org.koitharu.kotatsu.parsers.util.await
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toRelativeUrl
import java.util.EnumSet
import java.util.Locale

/**
 * Parser for Komiku (https://komiku.org).
 *
 * Server-rendered site (Komikindo-style theme):
 *  - Browse:  /pustaka/?tipe={manga|manhua|manhwa}&genre={slug}&status={ongoing|end}&orderby={modified|date|rand|title}&page=N
 *  - Search:  https://api.komiku.org/?s={query}  -> HTML fragment of div.bge cards (single page)
 *  - Details: /manga/{slug}/  (chapters in table#Daftar_Chapter, no pagination)
 *  - Reader:  /{slug}-chapter-{N}/  (images in div#Baca_Komik, ordered by img id attribute)
 */
public class KomikuParser(
    context: MangaLoaderContext,
) : PagedMangaParser(
    context = context,
    source = MangaParserSource.KOMIKU,
    pageSize = 24,
) {
    override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain(
        "komiku.org",
    )

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.ALPHABETICAL,
        SortOrder.NEWEST,
        SortOrder.RATING,
        SortOrder.RELEVANCE,
    )

    override val filterCapabilities: MangaListFilterCapabilities = MangaListFilterCapabilities(
        isMultipleTagsSupported = true,
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
    )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add(CommonHeaders.USER_AGENT, config[userAgentKey])
        .add(CommonHeaders.REFERER, baseUrl())
        .add(CommonHeaders.ACCEPT_LANGUAGE, "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7")
        .build()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host.endsWith(domain, ignoreCase = true)) {
            return chain.proceed(
                request.newBuilder()
                    .header(CommonHeaders.SEC_FETCH_DEST, "document")
                    .header(CommonHeaders.SEC_FETCH_MODE, "navigate")
                    .header(CommonHeaders.SEC_FETCH_SITE, "same-origin")
                    .header(CommonHeaders.UPGRADE_INSECURE_REQUESTS, "1")
                    .build(),
            )
        }
        return chain.proceed(request)
    }

    override suspend fun getListPage(
        page: Int,
        order: SortOrder,
        filter: MangaListFilter,
    ): List<Manga> {
        val list = if (filter.query.isNullOrBlank()) {
            getBrowseList(page, order, filter)
        } else {
            // The search API returns a single HTML fragment (no pagination).
            if (page > 1) emptyList() else getSearchList(filter.query!!)
        }
        return list.distinctBy { it.url }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val mangaUrl = manga.url.toAbsoluteUrl(domain).substringBefore("?").removeSuffix("/")
        val document = try {
            getHtml(mangaUrl, documentHeaders(mangaUrl))
        } catch (e: HttpStatusException) {
            if (e.statusCode != 404) throw e
            val fallback = findByTitle(manga.title) ?: throw e
            if (fallback.url == manga.url) throw e
            return getDetails(fallback)
        }

        val title = document.selectFirst("h1")
            ?.textOrNull()
            ?.takeIf(String::isNotBlank)
            ?: manga.title
        val tags = parseDetailTags(document)
        val description = document.selectFirst("p.desc")?.textOrNull()
            ?: document.selectFirst(".sinopsis")?.textOrNull()
        val coverUrl = portraitCover(
            document.selectFirst("meta[property=og:image]")
                ?.attrOrNull("content")
                ?.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: document.selectFirst("section#Informasi div.ims img, img[itemprop=image]")
                    ?.let(::imageFromElement)
                ?: document.selectFirst("div.thumb img, .cover img")
                    ?.let(::imageFromElement)
                ?: manga.coverUrl,
        )
        val state = parseState(document.select("div.infox .spe span")
            .firstOrNull { it.text().contains("Status", ignoreCase = true) }
            ?.text())
        val chapters = document.select(CHAPTER_SELECTOR)
            .mapNotNull(::chapterFromElement)
            .sortedBy { it.number }

        return manga.copy(
            title = title,
            altTitles = manga.altTitles,
            rating = manga.rating,
            contentRating = sourceContentRating,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            tags = tags.ifEmpty { manga.tags },
            state = state ?: manga.state,
            authors = emptySet(),
            description = description ?: manga.description,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterUrl = chapter.url.toAbsoluteUrl(domain)
        val document = getHtml(chapterUrl, documentHeaders(chapterUrl))
        // Real pages carry a numeric id (and "gambar N" alt); promos/ads inside
        // #Baca_Komik have neither, so prefer marked images and only fall back
        // to every image when a chapter has no markers at all.
        val images = selectPageImages(document, requireComicMarker = true)
            .ifEmpty { selectPageImages(document, requireComicMarker = false) }

        return images.mapIndexed { index, url ->
            MangaPage(
                id = generateUid(source, "${chapter.url}#$index:$url"),
                url = url,
                preview = url,
                source = source,
            )
        }
    }

    override suspend fun getPageUrl(page: MangaPage): String = page.url.toAbsoluteUrl(domain)

    @Volatile
    private var cachedRemoteTags: Set<MangaTag>? = null

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val cached = cachedRemoteTags
        val tags = cached ?: fetchRemoteGenres().also { if (it.isNotEmpty()) cachedRemoteTags = it }
        return MangaListFilterOptions(
            availableTags = tags.ifEmpty { fallbackTags() },
            availableStates = EnumSet.of(
                MangaState.ONGOING,
                MangaState.FINISHED,
            ),
            availableContentTypes = EnumSet.of(
                ContentType.MANGA,
                ContentType.MANHUA,
                ContentType.MANHWA,
            ),
            availableContentRating = EnumSet.of(ContentRating.SAFE, ContentRating.SUGGESTIVE),
            availableLocales = setOf(Locale("id")),
        )
    }

    override suspend fun resolveLink(link: HttpUrl): Manga? {
        if (!link.host.endsWith(domain, ignoreCase = true)) return null
        val segments = link.pathSegments.filter(String::isNotBlank)
        val mangaSlug = when {
            segments.size == 2 && segments.first() == MANGA_PATH -> segments[1]
            // Chapter links live at the site root: /{slug}-chapter-{N}/
            segments.size == 1 && segments.first().contains("-chapter-") ->
                segments.first().substringBefore("-chapter-")
            else -> null
        } ?: return null

        val relativeUrl = "/$MANGA_PATH/$mangaSlug/"
        val seed = Manga(
            id = generateUid(source, relativeUrl),
            title = titleFromUrl(relativeUrl),
            altTitles = emptySet(),
            url = relativeUrl,
            publicUrl = relativeUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = sourceContentRating,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
        return getDetails(seed)
    }

    private suspend fun getBrowseList(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = browseUrl(page, order, filter)
        return parseMangaList(getHtml(url, documentHeaders(url)))
    }

    private suspend fun getSearchList(query: String): List<Manga> {
        val url = searchApiUrl(query)
        return parseSearchList(getHtml(url, documentHeaders(baseUrl())))
    }

    private fun browseUrl(page: Int, order: SortOrder, filter: MangaListFilter): String {
        val builder = if (page <= 1) {
            "https://$API_HOST/manga/".toHttpUrl().newBuilder()
        } else {
            "https://$API_HOST/manga/page/$page/".toHttpUrl().newBuilder()
        }
        builder.addQueryParameter("orderby", orderByQuery(order))

        filter.types.firstNotNullOfOrNull(::typeToSite)
            ?.let { builder.addQueryParameter("tipe", it) }
        filter.states.firstNotNullOfOrNull(::stateToSite)
            ?.let { builder.addQueryParameter("status", it) }
        filter.tags.forEach { tag ->
            builder.addQueryParameter("genre", tag.key)
        }
        return builder.build().toString()
    }

    private fun searchApiUrl(query: String): String {
        return "https://$API_HOST/".toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .addQueryParameter("post_type", "manga")
            .build()
            .toString()
    }

    private fun orderByQuery(order: SortOrder): String = when (order) {
        SortOrder.UPDATED -> "modified"
        SortOrder.NEWEST -> "date"
        SortOrder.ALPHABETICAL -> "title"
        SortOrder.POPULARITY -> "popular"
        SortOrder.RATING -> "rating"
        SortOrder.RELEVANCE -> "modified"
        else -> "modified"
    }

    private fun stateToSite(state: MangaState): String? = when (state) {
        MangaState.ONGOING -> "ongoing"
        MangaState.FINISHED -> "end"
        else -> null
    }

    private fun typeToSite(type: ContentType): String? = when (type) {
        ContentType.MANGA -> "manga"
        ContentType.MANHUA -> "manhua"
        ContentType.MANHWA -> "manhwa"
        else -> null
    }

    private fun parseMangaList(document: Document): List<Manga> {
        return document.select("$MANGA_LIST_SELECTOR, $SEARCH_CARD_SELECTOR").mapNotNull(::parseCard)
    }

    private fun parseSearchList(document: Document): List<Manga> {
        return document.select(SEARCH_CARD_SELECTOR).mapNotNull(::parseCard)
    }

    private fun parseCard(element: Element): Manga? {
        // article.ls2 nests <h3><a>, while div.bge nests <a><h3>.
        val linkElement = element.selectFirst("h3 a[href]")
            ?: element.selectFirst("a[href]:has(h3)")
            ?: element.select("a[href]").firstOrNull { mangaRelativeUrl(it.attr("href")) != null }
            ?: return null
        val relativeUrl = mangaRelativeUrl(linkElement.attr("href")) ?: return null

        val title = linkElement.textOrNull()
            ?: element.selectFirst("img")?.attrOrNull("alt")
            ?: titleFromUrl(relativeUrl)
        val cover = portraitCover(element.selectFirst("img")?.let(::imageFromElement))

        return Manga(
            id = generateUid(source, relativeUrl),
            title = title,
            altTitles = emptySet(),
            url = relativeUrl,
            publicUrl = relativeUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = sourceContentRating,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    private fun chapterFromElement(element: Element): MangaChapter? {
        val link = element.selectFirst("a[href]") ?: return null
        val absoluteUrl = link.attrAsAbsoluteUrl("href") ?: return null
        // Chapter pages live at the site root: /{slug}-chapter-{N}/
        val relativeUrl = absoluteUrl.substringBefore("?").toRelativeUrl(domain)
        val title = link.textOrNull() ?: titleFromUrl(relativeUrl)
        val number = parseChapterNumber(relativeUrl, title)

        return MangaChapter(
            id = generateUid(source, relativeUrl),
            title = title,
            number = number,
            volume = 0,
            url = relativeUrl,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
    }

    private fun parseDetailTags(document: Document): Set<MangaTag> = buildSet {
        document.select("a[href^='/genre/'], a[href*='/genre/']").forEach { a ->
            val title = a.text().trim().takeIf(String::isNotEmpty) ?: return@forEach
            val key = a.attr("href")
                .substringAfter("/genre/")
                .substringBefore('/')
                .substringBefore('?')
                .takeIf(String::isNotBlank)
                ?: title.slugify()
            add(MangaTag(title, key, source))
        }
    }

    private fun parseState(raw: String?): MangaState? {
        val normalized = raw?.lowercase(Locale.ROOT)?.filter { it.isLetterOrDigit() || it.isWhitespace() }?.trim()
            ?: return null
        return when {
            normalized.contains("ongoing") || normalized.contains("berjalan") -> MangaState.ONGOING
            normalized.contains("end") || normalized.contains("complete") || normalized.contains("finished") || normalized.contains("tamat") -> MangaState.FINISHED
            normalized.contains("hiatus") || normalized.contains("pause") || normalized.contains("hold") -> MangaState.PAUSED
            normalized.contains("cancel") || normalized.contains("dropped") -> MangaState.ABANDONED
            else -> null
        }
    }

    private fun parseChapterNumber(url: String, title: String): Float {
        URL_CHAPTER_NUMBER_REGEX.find(url)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let { return it }
        return CHAPTER_NUMBER_REGEX.find(title)
            ?.groupValues
            ?.getOrNull(1)
            ?.toFloatOrNull()
            ?: 0f
    }

    private fun imageFromElement(image: Element): String? {
        for (attribute in IMAGE_ATTRIBUTES) {
            val raw = image.attrOrNull(attribute) ?: continue
            if (raw.startsWith("data:", ignoreCase = true)) continue
            val src = if (attribute.contains("srcset", ignoreCase = true)) {
                bestFromSrcSet(raw, image.baseUri())
            } else {
                resolveUrl(raw, image.baseUri())
            }
            if (!src.isNullOrBlank()) return src
        }
        return null
    }

    private fun bestFromSrcSet(srcSet: String, baseUri: String): String? {
        return srcSet.split(',')
            .mapNotNull { candidate ->
                val parts = candidate.trim().split(WHITESPACE_REGEX, limit = 2)
                val url = parts.firstOrNull()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val weight = parts.getOrNull(1)?.filter { it.isDigit() || it == '.' }?.toFloatOrNull() ?: 0f
                resolveUrl(url, baseUri)?.let { it to weight }
            }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun resolveUrl(raw: String, baseUri: String): String? {
        val clean = raw.trim().substringBefore(' ').takeIf(String::isNotBlank) ?: return null
        if (clean.startsWith("data:", ignoreCase = true)) return null
        if (clean.startsWith("//")) return "https:$clean"
        val base = baseUri.toHttpUrlOrNull()
        return base?.resolve(clean)?.toString()
            ?: clean.toHttpUrlOrNull()?.toString()
            ?: clean.takeIf { it.startsWith("http", ignoreCase = true) }
    }

    private fun selectPageImages(document: Document, requireComicMarker: Boolean): List<String> =
        document.select(PAGE_IMAGE_SELECTOR)
            .mapNotNull { img ->
                val url = imageFromElement(img) ?: return@mapNotNull null
                if (requireComicMarker && !isComicPageImage(img, url)) return@mapNotNull null
                val order = img.attr("id").toIntOrNull() ?: Int.MAX_VALUE
                order to url
            }
            .sortedBy { it.first }
            .map { it.second }
            .filter(::isLikelyPageImage)
            .distinct()

    private fun isComicPageImage(img: Element, url: String): Boolean {
        if (img.attrOrNull("id")?.toIntOrNull() != null) return true
        if (img.attr("alt").contains("gambar", ignoreCase = true)) return true
        // Real pages are served from the image CDN; promos come from komiku.org/asset.
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("img.komiku.org") || lower.contains("/upload")
    }

    private fun isLikelyPageImage(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (lower.contains("/asset/img/") ||
            lower.contains("promoindo") ||
            lower.contains("opening.webp") ||
            lower.contains("lazy.jpg")
        ) {
            return false
        }
        if (lower.contains("banner") || lower.contains("logo") || lower.contains("avatar") || lower.contains("ads")) {
            return false
        }
        return true
    }

    private fun mangaRelativeUrl(url: String): String? {
        // Card links may be relative (/manga/{slug}/) or absolute
        // (https://komiku.org/manga/{slug}/); normalize both.
        val path = url.substringBefore('?').substringBefore('#')
        val segments = if (path.startsWith("http", ignoreCase = true)) {
            path.toHttpUrlOrNull()?.pathSegments?.filter(String::isNotBlank)
        } else {
            path.split('/').filter(String::isNotBlank)
        } ?: return null
        if (segments.size != 2 || segments.first() != MANGA_PATH) return null
        return "/$MANGA_PATH/${segments[1]}/"
    }

    private fun titleFromUrl(url: String): String = url
        .substringBefore('?')
        .trimEnd('/')
        .substringAfterLast('/')
        .replace('-', ' ')
        .split(' ')
        .joinToString(" ") { word -> word.replaceFirstChar { it.titlecase(Locale.ROOT) } }
        .ifBlank { "Komiku" }

    private fun String.slugify(): String = lowercase(Locale.ROOT)
        .replace(NON_ALNUM_REGEX, "-")
        .trim('-')

    private fun baseUrl(): String = "https://$domain/"

    private fun documentHeaders(referer: String): Headers = Headers.Builder()
        .add(CommonHeaders.ACCEPT, HTML_ACCEPT)
        .add(CommonHeaders.REFERER, referer)
        .add(CommonHeaders.SEC_FETCH_DEST, "document")
        .add(CommonHeaders.SEC_FETCH_MODE, "navigate")
        .add(CommonHeaders.SEC_FETCH_SITE, "same-origin")
        .add(CommonHeaders.UPGRADE_INSECURE_REQUESTS, "1")
        .build()

    private suspend fun getHtml(url: String, headers: Headers): Document {
        val request = Request.Builder()
            .url(url)
            .headers(headers)
            .tag(MangaSource::class.java, source)
            .get()
            .build()
        return execute(request).parseHtml()
    }

    private suspend fun execute(request: Request): Response {
        val response = context.httpClient.newCall(request).await()
        if (response.code in 400..599) {
            val exception = HttpStatusException(response.message, response.code, response.request.url.toString())
            response.close()
            throw exception
        }
        return response
    }

    private suspend fun fetchRemoteGenres(): Set<MangaTag> {
        return try {
            val url = "${baseUrl()}p/daftar-genre/"
            val document = getHtml(url, documentHeaders(baseUrl()))
            document.select("a[href*='/genre/']").mapNotNull { a ->
                val title = a.text().trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
                val key = a.attr("href")
                    .substringAfter("/genre/")
                    .substringBefore('/')
                    .substringBefore('?')
                    .takeIf(String::isNotBlank) ?: return@mapNotNull null
                MangaTag(title, key, source)
            }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
    }

    private suspend fun findByTitle(title: String): Manga? {
        if (title.isBlank()) return null
        val url = "https://$API_HOST/".toHttpUrl().newBuilder()
            .addQueryParameter("s", title)
            .addQueryParameter("post_type", "manga")
            .build()
            .toString()
        val document = getHtml(url, documentHeaders(baseUrl()))
        val cards = document.select(SEARCH_CARD_SELECTOR).mapNotNull(::parseCard)
        return cards.firstOrNull { it.title.equals(title, ignoreCase = true) }
            ?: cards.firstOrNull { it.title.contains(title, ignoreCase = true) }
            ?: cards.firstOrNull()
    }

    private fun portraitCover(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val query = url.substringAfter('?', "")
        if (query.isEmpty()) return url
        // The site crops the portrait cover with ?resize=W,H / ?quality=.. / ?w=..
        // Strip those params to get the full portrait image (avoids zoom/crop).
        val cropped = query.split('&').any { part ->
            part.startsWith("resize=") || part.startsWith("quality=") || part.startsWith("w=")
        }
        return if (cropped) url.substringBefore('?') else url
    }

    private fun fallbackTags(): Set<MangaTag> = FALLBACK_GENRES.mapTo(LinkedHashSet()) { (title, key) ->
        MangaTag(title, key, source)
    }

    private companion object {
        private const val MANGA_PATH = "manga"
        private const val API_HOST = "api.komiku.org"
        private const val HTML_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        private const val MANGA_LIST_SELECTOR = "article.ls2"
        private const val SEARCH_CARD_SELECTOR = "div.bge"
        private const val CHAPTER_SELECTOR = "table#Daftar_Chapter td.judulseries"
        private const val PAGE_IMAGE_SELECTOR = "div#Baca_Komik img"

        private val IMAGE_ATTRIBUTES = arrayOf(
            "data-src",
            "data-lazy-src",
            "data-original",
            "data-original-src",
            "data-cfsrc",
            "data-srcset",
            "srcset",
            "src",
        )
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val CHAPTER_NUMBER_REGEX = Regex("(?:chapter|chap|ch\\.?|episode|ep\\.?)\\s*([0-9]+(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE)
        private val URL_CHAPTER_NUMBER_REGEX = Regex("-chapter-([0-9]+(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE)
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
        private val FALLBACK_GENRES = listOf(
            "Action" to "action",
            "Adventure" to "adventure",
            "Comedy" to "comedy",
            "Drama" to "drama",
            "Ecchi" to "ecchi",
            "Fantasy" to "fantasy",
            "Harem" to "harem",
            "Historical" to "historical",
            "Horror" to "horror",
            "Isekai" to "isekai",
            "Josei" to "josei",
            "Martial Arts" to "martial-arts",
            "Mature" to "mature",
            "Mystery" to "mystery",
            "Psychological" to "psychological",
            "Romance" to "romance",
            "School Life" to "school-life",
            "Sci-fi" to "sci-fi",
            "Seinen" to "seinen",
            "Shoujo" to "shoujo",
            "Shounen" to "shounen",
            "Slice of Life" to "slice-of-life",
            "Sports" to "sports",
            "Supernatural" to "supernatural",
            "Thriller" to "thriller",
            "Tragedy" to "tragedy",
        )
    }
}
