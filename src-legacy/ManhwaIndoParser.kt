package org.koitharu.kotatsu.parsers.site.id.legacy

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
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
import org.koitharu.kotatsu.parsers.util.parseJsonArray
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toRelativeUrl
import java.util.EnumSet
import java.util.Locale

/**
 * Parser for ManhwaIndo (https://www.manhwaindo.my).
 *
 * WordPress site with a custom "bm" theme:
 *  - Browse:  /series/?genre[]={slug}&status={Ongoing|Completed|Hiatus}&type={Manga|Manhua|Manhwa|Comic|Novel}&sort={modified|title|date|views}&title={query}
 *             pagination: /series/page/{N}/
 *  - Search:  GET /wp-admin/admin-ajax.php?action=manga_search&q={query}
 *             -> JSON array [{title, url, thumbnail, chapter}] (single page, no pagination)
 *  - Details: /series/{slug}/  (h1 title, .bm-series__alt, .bm-synopsis,
 *             genres in .bm-chips a.bm-chip, chapters in ul.bm-chlist a.bm-chitem)
 *  - Reader:  /{slug}-chapter-{N}/  (images in .reader-area, CDN imgx-id.gmbr.pro)
 */
public class ManhwaIndoParser(
    context: MangaLoaderContext,
) : PagedMangaParser(
    context = context,
    source = MangaParserSource.MANHWAINDO,
    pageSize = 24,
) {
    override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain(
        "www.manhwaindo.my",
        "manhwaindo.my",
    )

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.ALPHABETICAL,
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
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
            // The AJAX search endpoint returns a single JSON array (no pagination).
            if (page > 1) emptyList() else getSearchList(filter.query!!)
        }
        return list.distinctBy { it.url }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val mangaUrl = manga.url.toAbsoluteUrl(domain).substringBefore("?").removeSuffix("/")
        val document = getHtml(mangaUrl, documentHeaders(mangaUrl))

        val title = document.selectFirst("h1")
            ?.textOrNull()
            ?.takeIf(String::isNotBlank)
            ?: manga.title
        val altTitles = document.selectFirst(".bm-series__alt")
            ?.textOrNull()
            ?.split('\u2022', ',', ';')
            ?.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            ?.toSet()
            .orEmpty()
        val tags = parseDetailTags(document)
        val description = document.selectFirst(".bm-synopsis")?.textOrNull()
        val coverUrl = document.selectFirst(".bm-series__cover img, .bm-poster img, .bm-cover img")
            ?.let(::imageFromElement)
            ?: manga.coverUrl
        val state = parseState(document.select(".bm-chips a.bm-chip, .bm-badge--status, .bm-series__status").text())
        val chapters = document.select(CHAPTER_SELECTOR)
            .mapNotNull(::chapterFromElement)
            .sortedBy { it.number }

        return manga.copy(
            title = title,
            altTitles = altTitles.ifEmpty { manga.altTitles },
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
        val images = document.select(PAGE_IMAGE_SELECTOR)
            .filter { it.closest(".bm-slot, .klan") == null }
            .mapNotNull(::imageFromElement)
            .filter(::isLikelyPageImage)
            .distinct()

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
                MangaState.PAUSED,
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
        val relativeUrl = mangaRelativeUrl(link.encodedPath + "/") ?: return null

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
        return parseSearchList(getJson(url))
    }

    private fun browseUrl(page: Int, order: SortOrder, filter: MangaListFilter): String {
        val path = if (page > 1) "series/page/$page/" else "series/"
        val builder = "${baseUrl()}$path".toHttpUrl().newBuilder()
            .addQueryParameter("sort", sortQuery(order))

        filter.query?.takeIf(String::isNotBlank)?.let { builder.addQueryParameter("title", it) }
        filter.states.firstNotNullOfOrNull(::stateToSite)
            ?.let { builder.addQueryParameter("status", it) }
        filter.types.firstNotNullOfOrNull(::typeToSite)
            ?.let { builder.addQueryParameter("type", it) }
        filter.tags.forEach { tag ->
            builder.addQueryParameter("genre[]", tag.key)
        }
        return builder.build().toString()
    }

    private fun searchApiUrl(query: String): String {
        return "${baseUrl()}wp-admin/admin-ajax.php".toHttpUrl().newBuilder()
            .addQueryParameter("action", "manga_search")
            .addQueryParameter("q", query)
            .build()
            .toString()
    }

    private fun sortQuery(order: SortOrder): String = when (order) {
        SortOrder.UPDATED -> "modified"
        SortOrder.ALPHABETICAL -> "title"
        SortOrder.NEWEST -> "date"
        SortOrder.POPULARITY -> "views"
        SortOrder.RELEVANCE -> "modified"
        else -> "modified"
    }

    private fun stateToSite(state: MangaState): String? = when (state) {
        MangaState.ONGOING -> "Ongoing"
        MangaState.FINISHED -> "Completed"
        MangaState.PAUSED -> "Hiatus"
        else -> null
    }

    private fun typeToSite(type: ContentType): String? = when (type) {
        ContentType.MANGA -> "Manga"
        ContentType.MANHUA -> "Manhua"
        ContentType.MANHWA -> "Manhwa"
        else -> null
    }

    private fun parseMangaList(document: Document): List<Manga> {
        return document.select(MANGA_LIST_SELECTOR).mapNotNull(::parseMangaCard)
    }

    private fun parseMangaCard(element: Element): Manga? {
        val linkElement = if (element.tagName().equals("a", ignoreCase = true)) {
            element.takeIf { mangaRelativeUrl(it.attr("href")) != null }
        } else {
            element.select("a[href]").firstOrNull { mangaRelativeUrl(it.attr("href")) != null }
        } ?: return null
        val relativeUrl = mangaRelativeUrl(linkElement.attr("href")) ?: return null

        val title = element.selectFirst("span.bm-card__title")?.textOrNull()
            ?: linkElement.textOrNull()
            ?: element.selectFirst("img")?.attrOrNull("alt")
            ?: titleFromUrl(relativeUrl)
        val cover = element.selectFirst("span.bm-cover img")?.let(::imageFromElement)
            ?: element.selectFirst("img")?.let(::imageFromElement)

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

    private fun parseSearchList(json: JSONArray): List<Manga> {
        val result = ArrayList<Manga>(json.length())
        for (i in 0 until json.length()) {
            val item = json.optJSONObject(i) ?: continue
            val rawUrl = item.optString("url").takeIf(String::isNotBlank) ?: continue
            val relativeUrl = mangaRelativeUrl(rawUrl) ?: continue
            val title = item.optString("title").takeIf(String::isNotBlank) ?: titleFromUrl(relativeUrl)
            val cover = secureImageUrl(item.optString("thumbnail").takeIf(String::isNotBlank))
            result.add(
                Manga(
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
                ),
            )
        }
        return result
    }

    private fun chapterFromElement(element: Element): MangaChapter? {
        // The site also ships an Alpine <template> chapter list whose anchors use
        // :href (no real href). Never call attrAsAbsoluteUrl on those empty links.
        val link = when {
            element.tagName().equals("a", ignoreCase = true) && element.hasAttr("href") -> element
            else -> element.selectFirst("a[href]") ?: return null
        }
        if (link.attr("href").isBlank()) return null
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
        document.select(".bm-chips a.bm-chip").forEach { a ->
            val title = a.text().trim().takeIf(String::isNotEmpty) ?: return@forEach
            val key = a.attrOrNull("href")
                ?.substringAfter("genre[]=", "")
                ?.substringAfter("/genre/", "")
                ?.substringBefore('&')
                ?.substringBefore('?')
                ?.takeIf(String::isNotBlank)
                ?: title.slugify()
            add(MangaTag(title, key, source))
        }
    }

    private fun parseState(raw: String?): MangaState? {
        val normalized = raw?.lowercase(Locale.ROOT)?.filter { it.isLetterOrDigit() || it.isWhitespace() }?.trim()
            ?: return null
        return when {
            normalized.contains("ongoing") || normalized.contains("berjalan") -> MangaState.ONGOING
            normalized.contains("completed") || normalized.contains("complete") || normalized.contains("finished") || normalized.contains("tamat") -> MangaState.FINISHED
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
        val resolved = base?.resolve(clean)?.toString()
            ?: clean.toHttpUrlOrNull()?.toString()
            ?: clean.takeIf { it.startsWith("http", ignoreCase = true) }
        return secureImageUrl(resolved)
    }

    private fun secureImageUrl(url: String?): String? {
        if (url == null) return null
        // The site emits cleartext http:// image URLs; Android blocks those.
        if (url.startsWith("http://", ignoreCase = true) &&
            (url.contains("gmbr.pro", ignoreCase = true) || url.contains("manhwaindo", ignoreCase = true))
        ) {
            return "https://" + url.substring(7)
        }
        return url
    }

    private fun isLikelyPageImage(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        val parsed = url.toHttpUrlOrNull()
        val host = parsed?.host?.lowercase(Locale.ROOT).orEmpty()
        if (host.contains("88cdn.cloud") || host == "upload.gmbr.pro") {
            return false
        }
        // Check only the filename with token boundaries so paths like /uploads/
        // (contains "ads") or manga slugs (e.g. "avatar", "banner") are not rejected.
        val fileName = parsed?.pathSegments?.lastOrNull()?.lowercase(Locale.ROOT).orEmpty()
        if (AD_FILENAME_REGEX.containsMatchIn(fileName)) {
            return false
        }
        return true
    }

    private fun mangaRelativeUrl(url: String): String? {
        // Detail links look like /series/{slug}/ and may be absolute
        // (https://www.manhwaindo.my/series/{slug}/) or relative.
        val path = url.substringBefore('?').substringBefore('#')
        val segments = if (path.startsWith("http", ignoreCase = true)) {
            path.toHttpUrlOrNull()?.pathSegments?.filter(String::isNotBlank)
        } else {
            path.split('/').filter(String::isNotBlank)
        } ?: return null
        if (segments.size != 2 || segments.first() != SERIES_PATH) return null
        return "/$SERIES_PATH/${segments[1]}/"
    }

    private fun titleFromUrl(url: String): String = url
        .substringBefore('?')
        .trimEnd('/')
        .substringAfterLast('/')
        .replace('-', ' ')
        .split(' ')
        .joinToString(" ") { word -> word.replaceFirstChar { it.titlecase(Locale.ROOT) } }
        .ifBlank { "ManhwaIndo" }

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

    private suspend fun getJson(url: String): JSONArray {
        val request = Request.Builder()
            .url(url)
            .headers(documentHeaders(baseUrl()))
            .addHeader(CommonHeaders.ACCEPT, "application/json, text/plain, */*")
            .tag(MangaSource::class.java, source)
            .get()
            .build()
        val response = execute(request)
        return response.parseJsonArray()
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
            val url = "${baseUrl()}series/"
            val document = getHtml(url, documentHeaders(baseUrl()))
            document.select("input[name='genre[]']").mapNotNull { input ->
                val key = input.attrOrNull("value")?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val title = input.nextElementSibling()?.textOrNull()?.trim()?.takeIf(String::isNotBlank)
                    ?: key.replace('-', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) }
                MangaTag(title, key, source)
            }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
    }

    private fun fallbackTags(): Set<MangaTag> = FALLBACK_GENRES.mapTo(LinkedHashSet()) { (title, key) ->
        MangaTag(title, key, source)
    }

    private companion object {
        private const val SERIES_PATH = "series"
        private const val HTML_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        private const val MANGA_LIST_SELECTOR = "ul.bm-grid li.bm-card-wrap"
        private const val CHAPTER_SELECTOR = "ul.bm-chlist a.bm-chitem[href]"
        private const val PAGE_IMAGE_SELECTOR = ".reader-area img"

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
        private val AD_FILENAME_REGEX = Regex("(^|[^a-z0-9])(ads|iklan|banner|logo|avatar)([^a-z0-9]|$)")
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
