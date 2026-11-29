package org.koitharu.kotatsu.parsers.site.id.legacy

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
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
 * Parser for SekteKomik (https://sektekomik.id).
 *
 * CATATAN: sektekomik.id di depan ada Cloudflare Managed Challenge — semua
 * request non-browser kena 403. Parser ini ditulis dengan asumsi app memakai
 * Cronet / webview (cookie + TLS fingerprint browser) sehingga request dari
 * parser terlihat seperti browser dan lolos challenge.
 *
 * Struktur site (WordPress, gambar via CDN i2.wp.com / Photon):
 *  - Browse:  /manga?page=N&categorie={genre}&type={all|manga|manhwa|manhua}&sort={default|updated|published|view}&search={q}
 *  - Search:  POST /search  body JSON {"search":"..."} -> [{slug,title,thumb,categories}] (tanpa pagination)
 *  - Details: /manga/{slug}/  (chapter di #chapterList, tanpa pagination)
 *  - Reader:  /manga/{slug}/ch/{n}/  (gambar di .read-img img, urut sesuai urutan img di HTML)
 *
 * Nomor chapter bisa desimal (68.5) dan leading zero (02) — dinormalisasi
 * saat parsing/sorting.
 */
public class SekteKomikParser(
    context: MangaLoaderContext,
) : PagedMangaParser(
    context = context,
    source = MangaParserSource.SEKTEKOMIK,
    pageSize = 24,
) {
    override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain(
        "sektekomik.id",
    )

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
        SortOrder.ALPHABETICAL,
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
            // Search API mengembalikan satu array JSON (tanpa pagination).
            if (page > 1) emptyList() else getSearchList(filter.query!!)
        }
        return list.distinctBy { it.url }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val mangaUrl = manga.url.toAbsoluteUrl(domain).substringBefore("?").removeSuffix("/")
        val document = getHtml(mangaUrl, documentHeaders(mangaUrl))

        val title = document.selectFirst(".anime__details__title h3")
            ?.textOrNull()
            ?.takeIf(String::isNotBlank)
            ?: manga.title
        val tags = parseDetailTags(document)
        val description = document.selectFirst(".anime__details__text p")?.textOrNull()
        val coverUrl = document.selectFirst(".anime__details__pic.set-bg")
            ?.let(::imageFromElement)
            ?: manga.coverUrl
        val state = parseState(parseInfoValue(document, "Status") ?: parseInfoValue(document, "Status\u00a0"))
        val chapters = document.select(CHAPTER_SELECTOR)
            .mapNotNull(::chapterFromElement)
            // Normalisasi nomor chapter (desimal 68.5, leading zero 02 -> float murni).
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
        // Semua gambar langsung ada di HTML; urutan baca = urutan img di dokumen.
        val images = document.select(PAGE_IMAGE_SELECTOR)
            .mapNotNull { img -> imageFromElement(img) }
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
        if (segments.size != 2 || segments.first() != MANGA_PATH) return null
        val relativeUrl = "/$MANGA_PATH/${segments[1]}/"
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
        val body = JSONObject().put("search", query)
        return parseSearchList(postJson("${baseUrl()}search", body))
    }

    private fun browseUrl(page: Int, order: SortOrder, filter: MangaListFilter): String {
        val builder = "${baseUrl()}manga".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("sort", sortQuery(order))

        filter.types.firstNotNullOfOrNull(::typeToSite)
            ?.let { builder.addQueryParameter("type", it) }
        filter.tags.forEach { tag ->
            builder.addQueryParameter("categorie", tag.key)
        }
        return builder.build().toString()
    }

    private fun sortQuery(order: SortOrder): String = when (order) {
        SortOrder.UPDATED -> "updated"
        SortOrder.NEWEST -> "published"
        SortOrder.POPULARITY -> "view"
        SortOrder.ALPHABETICAL -> "default"
        SortOrder.RELEVANCE -> "default"
        else -> "default"
    }

    private fun typeToSite(type: ContentType): String? = when (type) {
        ContentType.MANGA -> "manga"
        ContentType.MANHUA -> "manhua"
        ContentType.MANHWA -> "manhwa"
        else -> null
    }

    private fun parseMangaList(document: Document): List<Manga> {
        return document.select(MANGA_LIST_SELECTOR).mapNotNull(::parseMangaCard)
    }

    private fun parseSearchList(json: JSONArray): List<Manga> {
        return (0 until json.length()).mapNotNull { i ->
            val item = json.optJSONObject(i) ?: return@mapNotNull null
            val slug = item.optString("slug").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val relativeUrl = "/$MANGA_PATH/$slug/"
            val title = item.optString("title").takeIf(String::isNotBlank) ?: titleFromUrl(relativeUrl)
            val thumb = item.optString("thumb").takeIf(String::isNotBlank)?.let(::resolveUrlFromBase)
            Manga(
                id = generateUid(source, relativeUrl),
                title = title,
                altTitles = emptySet(),
                url = relativeUrl,
                publicUrl = relativeUrl.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = sourceContentRating,
                coverUrl = thumb,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
    }

    private fun parseMangaCard(element: Element): Manga? {
        val linkElement = element.selectFirst("a.img-link[href]")
            ?: element.select("a[href]").firstOrNull { mangaRelativeUrl(it.attr("href")) != null }
            ?: return null
        val relativeUrl = mangaRelativeUrl(linkElement.attr("href")) ?: return null

        val title = element.selectFirst("h5 a")?.textOrNull()
            ?: linkElement.attrOrNull("title")
            ?: element.selectFirst("img")?.attrOrNull("alt")
            ?: titleFromUrl(relativeUrl)
        val cover = element.selectFirst(".product__item__pic.set-bg")?.let(::imageFromElement)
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

    private fun chapterFromElement(element: Element): MangaChapter? {
        // Selector sudah memilih a.chapter-item itu sendiri; fallback ke a[href] di dalamnya.
        val link = element.takeIf { it.hasAttr("href") } ?: element.selectFirst("a[href]") ?: return null
        val absoluteUrl = link.attrAsAbsoluteUrl("href") ?: return null
        // Chapter pages: /manga/{slug}/ch/{n}/ — n bisa desimal (68.5) / leading zero (02).
        val relativeUrl = absoluteUrl.substringBefore("?").toRelativeUrl(domain)
        val title = link.textOrNull() ?: titleFromUrl(relativeUrl)
        // data-chapter berisi nomor chapter mentah; normalisasi leading zero + desimal ke float.
        val number = element.attrOrNull("data-chapter")?.toFloatOrNull()
            ?: parseChapterNumber(relativeUrl, title)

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
        document.select(".anime__details__widget a[href*='categorie=']").forEach { a ->
            val title = a.text().trim().takeIf(String::isNotEmpty) ?: return@forEach
            val key = a.attr("href")
                .substringAfter("categorie=")
                .substringBefore('&')
                .substringBefore('?')
                .takeIf(String::isNotBlank)
                ?: title.slugify()
            add(MangaTag(title, key, source))
        }
    }

    private fun parseInfoValue(document: Document, label: String): String? {
        return document.select(".anime__details__widget ul li")
            .firstOrNull { it.text().trim().startsWith(label, ignoreCase = true) }
            ?.text()
            ?.substringAfter(':')
            ?.trim()
            ?.takeIf(String::isNotBlank)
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
        // Elemen .set-bg menyimpan gambar di atribut data-setbg (bisa url polos / CSS url(...)).
        image.attrOrNull("data-setbg")?.let { raw ->
            return setBgUrl(raw, image.baseUri())
        }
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

    private fun setBgUrl(raw: String, baseUri: String): String? {
        val inner = raw.trim()
            .removePrefix("url(")
            .removeSuffix(")")
            .trim('\'', '"', ' ')
        return resolveUrl(inner, baseUri)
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

    private fun resolveUrlFromBase(raw: String): String? {
        val clean = raw.trim().takeIf(String::isNotBlank) ?: return null
        if (clean.startsWith("//")) return "https:$clean"
        if (clean.startsWith("http", ignoreCase = true)) return clean
        return baseUrl().toHttpUrlOrNull()?.resolve(clean)?.toString()
    }

    private fun isLikelyPageImage(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (lower.contains("banner") || lower.contains("logo") || lower.contains("avatar") || lower.contains("ads")) {
            return false
        }
        return true
    }

    private fun mangaRelativeUrl(url: String): String? {
        // Link kartu relatif (/manga/{slug}/); HttpUrl.parse tidak bisa handle
        // URL relatif, jadi pecah path manual.
        val path = url.substringBefore('?').substringBefore('#')
        val segments = path.split('/').filter(String::isNotBlank)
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
        .ifBlank { "SekteKomik" }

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

    private suspend fun postJson(url: String, body: JSONObject): JSONArray {
        val request = Request.Builder()
            .url(url)
            .headers(documentHeaders(baseUrl()))
            .addHeader(CommonHeaders.ACCEPT, "application/json, text/plain, */*")
            .addHeader(CommonHeaders.CONTENT_TYPE, "application/json")
            .addHeader("X-Requested-With", "XMLHttpRequest")
            .tag(MangaSource::class.java, source)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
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
            val url = "${baseUrl()}manga"
            val document = getHtml(url, documentHeaders(baseUrl()))
            document.select("a[href*='categorie=']").mapNotNull { a ->
                val title = a.text().trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
                val key = a.attr("href")
                    .substringAfter("categorie=")
                    .substringBefore('&')
                    .substringBefore('?')
                    .takeIf(String::isNotBlank) ?: return@mapNotNull null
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
        private const val MANGA_PATH = "manga"
        private const val HTML_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        private const val MANGA_LIST_SELECTOR = ".swiper-slide .product__item"
        private const val CHAPTER_SELECTOR = "#chapterList a.chapter-item"
        private const val PAGE_IMAGE_SELECTOR = ".read-img img"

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
        private val URL_CHAPTER_NUMBER_REGEX = Regex("/ch/([0-9]+(?:\\.[0-9]+)?)/?", RegexOption.IGNORE_CASE)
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
