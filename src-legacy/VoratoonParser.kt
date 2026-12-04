package org.koitharu.kotatsu.parsers.site.id.legacy

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Favicon
import org.koitharu.kotatsu.parsers.model.Favicons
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
import org.koitharu.kotatsu.parsers.util.await
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.parseHtml
import java.io.IOException
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

/**
 * Parser for VoraToon (https://13.voratoon.com, link tree https://voratoon.id).
 *
 * Next.js App Router site whose SSR HTML embeds decrypted `initialData` JSON inside
 * `self.__next_f.push([1,"..."])` RSC payloads (while the raw `api.voratoon.com`
 * backend encrypts responses):
 *  - Browse & search: /browse?q=&genre=&status=&format=&sort=&page= (30 items/page)
 *  - Rankings:        /ranking?period={daily|weekly|monthly}&page= (30 items/page)
 *  - Details:         /series/{slug} (full metadata + complete chapters list)
 *  - Reader:          /series/{slug}/chapter/{index} (`initialData.chapter.data.images`)
 *
 * Image CDN note:
 *  `cdn.voratoon.com` enforces a Cloudflare WAF hotlink rule that returns 403
 *  ("Sorry, you have been blocked") when accessed directly without a matching
 *  `Referer: https://<active-subdomain>.voratoon.com/` header. `intercept()` attaches
 *  browser-matching image fetch headers (`Referer`, `Accept`, `Sec-Fetch-*`) to all
 *  `*.voratoon.com` / `*.voratoon.id` CDN requests, and automatically resolves the
 *  latest subdomain from `https://voratoon.id/` if the configured host fails.
 */
public class VoratoonParser(
    context: MangaLoaderContext,
) : PagedMangaParser(
    context = context,
    source = MangaParserSource.VORATOON,
    pageSize = 30,
) {
    override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain(
        DEFAULT_DOMAIN,
        "voratoon.com",
    )

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_TODAY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_MONTH,
        SortOrder.RATING,
        SortOrder.ALPHABETICAL,
        SortOrder.ADDED,
        SortOrder.RELEVANCE,
    )

    override val filterCapabilities: MangaListFilterCapabilities = MangaListFilterCapabilities(
        isMultipleTagsSupported = true,
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
    )

    @Volatile
    private var resolvedHost: String? = null

    @Volatile
    private var cachedRemoteTags: Set<MangaTag>? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add(CommonHeaders.USER_AGENT, config[userAgentKey])
        .add(CommonHeaders.REFERER, baseUrl())
        .add(CommonHeaders.ACCEPT_LANGUAGE, "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7")
        .build()

    override suspend fun getFavicons(): Favicons {
        val base = baseUrl()
        return Favicons(
            listOf(
                Favicon("${base}logo/voratoon-icon-512.png", 512, "icon"),
                Favicon("${base}icon.png", 64, "icon"),
            ),
            base,
        )
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = request.url.host.lowercase(Locale.ROOT)
        val activeHost = activeDomain()
        return when {
            host.equals(activeHost, ignoreCase = true) || host.equals(LINKTREE_HOST, ignoreCase = true) -> {
                chain.proceed(
                    request.newBuilder()
                        .header(CommonHeaders.SEC_FETCH_DEST, "document")
                        .header(CommonHeaders.SEC_FETCH_MODE, "navigate")
                        .header(CommonHeaders.SEC_FETCH_SITE, "same-origin")
                        .header(CommonHeaders.UPGRADE_INSECURE_REQUESTS, "1")
                        .build(),
                )
            }
            host.endsWith(".voratoon.com") || host.endsWith(".voratoon.id") -> {
                // cdn.voratoon.com blocks direct/hotlink requests with Cloudflare 403
                // unless Referer matches https://<subdomain>.voratoon.com/.
                val fetchSite = if (host.endsWith(".voratoon.com")) "same-site" else "cross-site"
                chain.proceed(
                    request.newBuilder()
                        .header(CommonHeaders.REFERER, "https://$activeHost/")
                        .header(CommonHeaders.ACCEPT, IMAGE_ACCEPT)
                        .header(CommonHeaders.SEC_FETCH_DEST, "image")
                        .header(CommonHeaders.SEC_FETCH_MODE, "no-cors")
                        .header(CommonHeaders.SEC_FETCH_SITE, fetchSite)
                        .removeHeader(CommonHeaders.UPGRADE_INSECURE_REQUESTS)
                        .build(),
                )
            }
            else -> chain.proceed(request)
        }
    }

    override suspend fun getListPage(
        page: Int,
        order: SortOrder,
        filter: MangaListFilter,
    ): List<Manga> {
        val useRanking = filter.isEmpty() && order in RANKING_PERIOD_MAP
        val pathAndQuery = if (useRanking) {
            rankingPath(page, order)
        } else {
            browsePath(page, order, filter)
        }
        val document = fetchDocumentWithFallback(pathAndQuery)
        val rsc = extractRscPayload(document)
        val initialData = extractJsonObjectAfter(rsc, INITIAL_DATA_MARKER)

        if (initialData != null) {
            if (cachedRemoteTags == null) {
                parseGenresArray(initialData.optJSONArray("genres"))
                    .takeIf { it.isNotEmpty() }
                    ?.let { cachedRemoteTags = it }
            }
            val array = if (useRanking) {
                initialData.optJSONArray("comics")
            } else {
                initialData.optJSONArray("series")
            }
            if (array != null) {
                val parsed = parseSeriesList(array)
                val filtered = applyClientContentRatingFilter(parsed, filter)
                return filtered.distinctBy { it.url }
            }
        }

        // Fallback to SSR DOM links if RSC payload format ever changes.
        return parseDomSeriesFallback(document).distinctBy { it.url }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val slug = seriesSlugFromUrl(manga.url) ?: return manga
        val document = fetchDocumentWithFallback("/$SERIES_PATH/$slug")
        val rsc = extractRscPayload(document)
        val initialData = extractJsonObjectAfter(rsc, INITIAL_DATA_MARKER)

        val seriesObj = initialData?.optJSONArray("series")?.optJSONObject(0)
        val data = seriesObj?.optJSONObject("data")

        if (data == null) {
            val domTitle = document.selectFirst("h1")?.text()?.trim()?.takeIf(String::isNotEmpty) ?: manga.title
            return manga.copy(title = domTitle)
        }

        val resolvedSlug = data.stringOrNull("slug") ?: slug
        val title = data.stringOrNull("title") ?: manga.title
        val altTitles = parseAltTitles(data.stringOrNull("nativeTitle"))
        val coverUrl = data.stringOrNull("coverImage") ?: manga.coverUrl
        val synopsis = data.stringOrNull("synopsis") ?: manga.description
        val rating = parseRating(data)
        val state = parseState(data.stringOrNull("status")) ?: manga.state
        val authors = parseAuthors(data.stringOrNull("author"))
        val tags = parseGenresArray(data.optJSONArray("genres"))
        val contentRating = deriveContentRating(tags)

        val chaptersArray = initialData.optJSONArray("chapters")
            ?: seriesObj.optJSONArray("chapters")
        val chapters = parseChapters(chaptersArray, resolvedSlug)

        val relativeUrl = "/$SERIES_PATH/$resolvedSlug"
        return manga.copy(
            title = title,
            altTitles = altTitles.ifEmpty { manga.altTitles },
            url = relativeUrl,
            publicUrl = "https://${activeDomain()}$relativeUrl",
            rating = rating.takeUnless { it == RATING_UNKNOWN } ?: manga.rating,
            contentRating = contentRating,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            tags = tags.ifEmpty { manga.tags },
            state = state,
            authors = authors.ifEmpty { manga.authors },
            description = synopsis,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val path = chapterPathFromUrl(chapter.url)
        val document = fetchDocumentWithFallback(path)
        val rsc = extractRscPayload(document)

        val urls = LinkedHashSet<String>()
        val initialData = extractJsonObjectAfter(rsc, INITIAL_DATA_MARKER)
        val imagesArr = initialData
            ?.optJSONObject("chapter")
            ?.optJSONObject("data")
            ?.optJSONArray("images")

        if (imagesArr != null) {
            for (i in 0 until imagesArr.length()) {
                val raw = imagesArr.optString(i).trim()
                if (isValidPageImageUrl(raw)) urls.add(raw)
            }
        }

        // Fallback 1: scan RSC payload for non-empty "images":[...] array.
        if (urls.isEmpty()) {
            for (url in extractImagesFallbackFromRsc(rsc)) {
                if (isValidPageImageUrl(url)) urls.add(url)
            }
        }

        // Fallback 2: DOM images inside reader if RSC structure changes.
        if (urls.isEmpty()) {
            document.select("main img, article img").forEach { img ->
                val raw = img.attr("src").ifBlank { img.attr("data-src") }.trim()
                if (isValidPageImageUrl(raw) && raw.contains("cdn.voratoon.", ignoreCase = true)) {
                    urls.add(raw)
                }
            }
        }

        return urls.mapIndexed { index, url ->
            MangaPage(
                id = generateUid(source, "${chapter.url}#$index:$url"),
                url = url,
                preview = url,
                source = source,
            )
        }
    }

    override suspend fun getPageUrl(page: MangaPage): String = page.url

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val tags = cachedRemoteTags ?: fetchRemoteGenres().also { if (it.isNotEmpty()) cachedRemoteTags = it }
        return MangaListFilterOptions(
            availableTags = tags.ifEmpty { fallbackTags() },
            availableStates = EnumSet.of(
                MangaState.ONGOING,
                MangaState.FINISHED,
                MangaState.PAUSED,
                MangaState.ABANDONED,
            ),
            availableContentTypes = EnumSet.of(
                ContentType.MANHWA,
                ContentType.MANHUA,
                ContentType.MANGA,
            ),
            availableContentRating = EnumSet.of(
                ContentRating.SAFE,
                ContentRating.SUGGESTIVE,
                ContentRating.ADULT,
            ),
            availableLocales = setOf(Locale("id")),
        )
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val primaryTag = seed.tags.firstOrNull() ?: return emptyList()
        return try {
            val path = browsePath(
                page = 1,
                order = SortOrder.POPULARITY,
                filter = MangaListFilter(tags = setOf(primaryTag)),
            )
            val document = fetchDocumentWithFallback(path)
            val initialData = extractJsonObjectAfter(extractRscPayload(document), INITIAL_DATA_MARKER)
                ?: return emptyList()
            parseSeriesList(initialData.optJSONArray("series"))
                .filter { it.url != seed.url }
                .take(12)
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun resolveLink(link: HttpUrl): Manga? {
        val host = link.host.lowercase(Locale.ROOT)
        if (!host.endsWith("voratoon.com") && !host.endsWith("voratoon.id")) return null
        val segments = link.pathSegments.filter(String::isNotBlank)
        if (segments.size < 2 || segments[0] != SERIES_PATH) return null
        val slug = segments[1]
        val relativeUrl = "/$SERIES_PATH/$slug"

        val seed = Manga(
            id = generateUid(source, relativeUrl),
            title = titleFromSlug(slug),
            altTitles = emptySet(),
            url = relativeUrl,
            publicUrl = "https://${activeDomain()}$relativeUrl",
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

    private fun browsePath(page: Int, order: SortOrder, filter: MangaListFilter): String {
        val builder = "https://${activeDomain()}/browse".toHttpUrl().newBuilder()
        filter.query?.trim()?.takeIf(String::isNotEmpty)?.let {
            builder.addQueryParameter("q", it)
        }
        if (filter.tags.isNotEmpty()) {
            builder.addQueryParameter("genre", filter.tags.joinToString(",") { it.key })
        }
        filter.states.firstNotNullOfOrNull(::stateToSite)?.let {
            builder.addQueryParameter("status", it)
        }
        filter.types.firstNotNullOfOrNull(::typeToSite)?.let {
            builder.addQueryParameter("format", it)
        }
        val sortParam = sortToSite(order)
        if (sortParam != "new") {
            builder.addQueryParameter("sort", sortParam)
        }
        if (page > 1) {
            builder.addQueryParameter("page", page.toString())
        }
        val built = builder.build()
        val query = built.encodedQuery
        return if (query.isNullOrEmpty()) built.encodedPath else "${built.encodedPath}?$query"
    }

    private fun rankingPath(page: Int, order: SortOrder): String {
        val period = RANKING_PERIOD_MAP[order] ?: "daily"
        return if (page > 1) "/ranking?period=$period&page=$page" else "/ranking?period=$period"
    }

    private fun sortToSite(order: SortOrder): String = when (order) {
        SortOrder.UPDATED -> "new"
        SortOrder.NEWEST -> "newseries"
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_TODAY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_MONTH,
        -> "popular"
        SortOrder.RATING -> "rating"
        SortOrder.ALPHABETICAL -> "az"
        SortOrder.ADDED -> "bookmark"
        SortOrder.RELEVANCE -> "new"
        else -> "new"
    }

    private fun stateToSite(state: MangaState): String? = when (state) {
        MangaState.ONGOING -> "ongoing"
        MangaState.FINISHED -> "completed"
        MangaState.PAUSED -> "hiatus"
        MangaState.ABANDONED -> "cancelled"
        else -> null
    }

    private fun typeToSite(type: ContentType): String? = when (type) {
        ContentType.MANHWA -> "manhwa"
        ContentType.MANHUA -> "manhua"
        ContentType.MANGA -> "manga"
        else -> null
    }

    private fun parseSeriesList(array: JSONArray?): List<Manga> {
        if (array == null) return emptyList()
        val result = ArrayList<Manga>(array.length())
        val host = activeDomain()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val data = item.optJSONObject("data") ?: continue
            val slug = data.stringOrNull("slug") ?: continue
            val relativeUrl = "/$SERIES_PATH/$slug"
            val title = data.stringOrNull("title") ?: titleFromSlug(slug)
            val tags = parseGenresArray(data.optJSONArray("genres"))
            result.add(
                Manga(
                    id = generateUid(source, relativeUrl),
                    title = title,
                    altTitles = parseAltTitles(data.stringOrNull("nativeTitle")),
                    url = relativeUrl,
                    publicUrl = "https://$host$relativeUrl",
                    rating = parseRating(data),
                    contentRating = deriveContentRating(tags),
                    coverUrl = data.stringOrNull("coverImage"),
                    tags = tags,
                    state = parseState(data.stringOrNull("status")),
                    authors = parseAuthors(data.stringOrNull("author")),
                    description = data.stringOrNull("synopsis"),
                    source = source,
                ),
            )
        }
        return result
    }

    private fun applyClientContentRatingFilter(list: List<Manga>, filter: MangaListFilter): List<Manga> {
        if (filter.contentRating.isEmpty()) return list
        return list.filter { manga ->
            val rating = manga.contentRating ?: ContentRating.SAFE
            rating in filter.contentRating
        }
    }

    private fun parseDomSeriesFallback(document: Document): List<Manga> {
        val host = activeDomain()
        val seen = HashSet<String>()
        val result = ArrayList<Manga>()
        document.select("a[href^=/series/]").forEach { link ->
            val href = link.attr("href").substringBefore('?').substringBefore('#')
            val slug = seriesSlugFromUrl(href) ?: return@forEach
            val relativeUrl = "/$SERIES_PATH/$slug"
            if (!seen.add(relativeUrl)) return@forEach
            val img = link.selectFirst("img")
            val title = link.selectFirst("h2, h3, .title")?.text()?.trim()?.takeIf(String::isNotEmpty)
                ?: img?.attr("alt")?.trim()?.takeIf(String::isNotEmpty)
                ?: link.text().trim().takeIf(String::isNotEmpty)
                ?: titleFromSlug(slug)
            val cover = img?.attr("src")?.takeIf { it.startsWith("http", ignoreCase = true) }
            result.add(
                Manga(
                    id = generateUid(source, relativeUrl),
                    title = title,
                    altTitles = emptySet(),
                    url = relativeUrl,
                    publicUrl = "https://$host$relativeUrl",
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

    private fun parseChapters(array: JSONArray?, slug: String): List<MangaChapter> {
        if (array == null) return emptyList()
        val chapters = ArrayList<MangaChapter>(array.length())
        val seenUrls = HashSet<String>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optBoolean("isDraft", false)) continue
            val data = item.optJSONObject("data")
            if (data?.optBoolean("isDraft", false) == true) continue

            val rawIndex = data?.optDouble("index", Double.NaN)
                ?.takeUnless { it.isNaN() }
                ?: item.optDouble("chapterIndex", Double.NaN).takeUnless { it.isNaN() }
                ?: continue

            val indexStr = formatChapterIndex(rawIndex)
            val chapterSlug = data?.stringOrNull("slug") ?: indexStr
            val relativeUrl = "/$SERIES_PATH/$slug/chapter/$chapterSlug"
            if (!seenUrls.add(relativeUrl)) continue

            val extraTitle = data?.stringOrNull("title")
            val title = if (extraTitle != null) {
                "Chapter $indexStr - $extraTitle"
            } else {
                "Chapter $indexStr"
            }
            val uploadDate = parseIsoDate(item.stringOrNull("createdAt") ?: item.stringOrNull("updatedAt"))

            chapters.add(
                MangaChapter(
                    id = generateUid(source, relativeUrl),
                    title = title,
                    number = rawIndex.toFloat(),
                    volume = 0,
                    url = relativeUrl,
                    scanlator = null,
                    uploadDate = uploadDate,
                    branch = null,
                    source = source,
                ),
            )
        }
        return chapters.sortedBy { it.number }
    }

    private fun parseGenresArray(array: JSONArray?): Set<MangaTag> {
        if (array == null) return emptySet()
        return buildSet {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val name = item.optJSONObject("data")?.stringOrNull("name")
                    ?: item.stringOrNull("name")
                    ?: continue
                add(MangaTag(name, name.lowercase(Locale.ROOT), source))
            }
        }
    }

    private fun parseRating(data: JSONObject): Float {
        if (!data.has("rating") || data.isNull("rating")) return RATING_UNKNOWN
        val raw = data.optDouble("rating", Double.NaN).takeUnless { it.isNaN() }
            ?: data.stringOrNull("rating")?.toDoubleOrNull()
            ?: return RATING_UNKNOWN
        if (raw <= 0.0) return RATING_UNKNOWN
        val normalized = if (raw > 1.0) raw / 10.0 else raw
        return normalized.toFloat().coerceIn(0f, 1f)
    }

    private fun parseState(raw: String?): MangaState? {
        val normalized = raw?.lowercase(Locale.ROOT)?.trim() ?: return null
        return when {
            normalized.contains("ongoing") || normalized.contains("publishing") -> MangaState.ONGOING
            normalized.contains("complete") || normalized.contains("finish") || normalized.contains("tamat") -> MangaState.FINISHED
            normalized.contains("hiatus") || normalized.contains("pause") -> MangaState.PAUSED
            normalized.contains("cancel") || normalized.contains("drop") || normalized.contains("axe") -> MangaState.ABANDONED
            else -> null
        }
    }

    private fun deriveContentRating(tags: Set<MangaTag>): ContentRating {
        for (tag in tags) {
            when (tag.key) {
                "adult", "mature", "smut", "hentai" -> return ContentRating.ADULT
            }
        }
        for (tag in tags) {
            when (tag.key) {
                "ecchi", "gore" -> return ContentRating.SUGGESTIVE
            }
        }
        return ContentRating.SAFE
    }

    private fun parseAltTitles(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split('\u2022', ';', '|', '\n')
            .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            .toSet()
    }

    private fun parseAuthors(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(',', ';', '/')
            .mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() && !s.equals("unknown", ignoreCase = true) && s != "-" } }
            .toSet()
    }

    private fun formatChapterIndex(value: Double): String {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
    }

    private fun parseIsoDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        // Normalize e.g. "2026-12-02T19:07:54.195+00:00" or "2026-12-02T19:07:54.195Z"
        val cleaned = ISO_FRACTION_REGEX.replace(raw.trim(), "$1")
            .replace("Z", "+00:00")
        val normalizedTz = ISO_TZ_COLON_REGEX.replace(cleaned, "$1$2")
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            fmt.parse(normalizedTz)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun extractRscPayload(document: Document): String {
        val sb = StringBuilder(65536)
        document.select("script").forEach { script ->
            val data = script.data()
            if (!data.contains("self.__next_f.push(")) return@forEach
            var pos = 0
            while (true) {
                val start = data.indexOf(NEXT_F_PREFIX, pos)
                if (start == -1) break
                val quoteStart = start + NEXT_F_PREFIX.length - 1
                val quoteEnd = findClosingQuote(data, quoteStart) ?: break
                val literal = data.substring(quoteStart, quoteEnd + 1)
                try {
                    sb.append(JSONObject("{\"s\":$literal}").getString("s"))
                } catch (_: Exception) {
                    // Ignore malformed chunk
                }
                pos = quoteEnd + 1
            }
        }
        return sb.toString()
    }

    private fun findClosingQuote(text: String, openQuoteIdx: Int): Int? {
        var escaped = false
        for (i in (openQuoteIdx + 1) until text.length) {
            val ch = text[i]
            if (escaped) {
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '"') {
                return i
            }
        }
        return null
    }

    private fun extractJsonObjectAfter(text: String, marker: String): JSONObject? {
        val idx = text.indexOf(marker)
        if (idx == -1) return null
        val braceStart = idx + marker.length - 1
        val raw = extractBalanced(text, braceStart, '{', '}') ?: return null
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun extractImagesFallbackFromRsc(rsc: String): List<String> {
        var pos = 0
        while (true) {
            val idx = rsc.indexOf("\"images\":[", pos)
            if (idx == -1) return emptyList()
            val bracketStart = idx + "\"images\":".length
            val raw = extractBalanced(rsc, bracketStart, '[', ']') ?: return emptyList()
            if (raw.length > 4) {
                try {
                    val arr = JSONArray(raw)
                    val list = ArrayList<String>(arr.length())
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i).trim()
                        if (s.startsWith("http", ignoreCase = true)) list.add(s)
                    }
                    if (list.isNotEmpty()) return list
                } catch (_: Exception) {
                    // continue scanning
                }
            }
            pos = bracketStart + raw.length
        }
    }

    private fun extractBalanced(text: String, startPos: Int, openCh: Char, closeCh: Char): String? {
        if (startPos < 0 || startPos >= text.length || text[startPos] != openCh) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in startPos until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    openCh -> depth++
                    closeCh -> {
                        depth--
                        if (depth == 0) return text.substring(startPos, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun isValidPageImageUrl(url: String): Boolean {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return false
        }
        val parsed = url.toHttpUrlOrNull() ?: return false
        val path = parsed.encodedPath.lowercase(Locale.ROOT)
        if (path.contains("/prod/ads/")) return false
        return true
    }

    private fun seriesSlugFromUrl(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#')
        val segments = if (path.startsWith("http", ignoreCase = true)) {
            path.toHttpUrlOrNull()?.pathSegments?.filter(String::isNotBlank)
        } else {
            path.split('/').filter(String::isNotBlank)
        } ?: return null
        if (segments.size < 2 || segments[0] != SERIES_PATH) return null
        return segments[1]
    }

    private fun chapterPathFromUrl(url: String): String {
        val clean = url.substringBefore('#')
        return if (clean.startsWith("http", ignoreCase = true)) {
            clean.toHttpUrlOrNull()?.encodedPath ?: clean
        } else if (clean.startsWith("/")) {
            clean
        } else {
            "/$clean"
        }
    }

    private fun titleFromSlug(slug: String): String = slug
        .replace('-', ' ')
        .split(' ')
        .filter(String::isNotBlank)
        .joinToString(" ") { word -> word.replaceFirstChar { it.titlecase(Locale.ROOT) } }
        .ifBlank { "VoraToon" }

    private fun JSONObject.stringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun activeDomain(): String {
        val configured = domain
        if (!configured.equals(DEFAULT_DOMAIN, ignoreCase = true)) {
            return configured
        }
        return resolvedHost ?: configured
    }

    private fun baseUrl(): String = "https://${activeDomain()}/"

    private suspend fun fetchDocumentWithFallback(pathAndQuery: String): Document {
        val normalizedPath = if (pathAndQuery.startsWith("/")) pathAndQuery else "/$pathAndQuery"
        val primaryUrl = "https://${activeDomain()}$normalizedPath"
        return try {
            getHtml(primaryUrl)
        } catch (e: Exception) {
            val shouldTryLinktree = e is IOException || (e is HttpStatusException && (e.statusCode == 403 || e.statusCode >= 500))
            if (!shouldTryLinktree) throw e
            val discovered = resolveHostFromLinktree() ?: throw e
            if (discovered.equals(activeDomain(), ignoreCase = true)) throw e
            resolvedHost = discovered
            getHtml("https://$discovered$normalizedPath")
        }
    }

    private suspend fun resolveHostFromLinktree(): String? {
        return try {
            val doc = getHtml(LINKTREE_URL)
            val html = doc.outerHtml()
            LINKTREE_HOST_REGEX.findAll(html)
                .map { it.groupValues[1].lowercase(Locale.ROOT) }
                .firstOrNull { candidate ->
                    !candidate.startsWith("cdn.") &&
                        !candidate.startsWith("api.") &&
                        !candidate.startsWith("cvr.")
                }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchRemoteGenres(): Set<MangaTag> {
        return try {
            val document = fetchDocumentWithFallback("/browse")
            val initialData = extractJsonObjectAfter(extractRscPayload(document), INITIAL_DATA_MARKER)
                ?: return emptySet()
            parseGenresArray(initialData.optJSONArray("genres"))
        } catch (_: Exception) {
            emptySet()
        }
    }

    private suspend fun getHtml(url: String): Document {
        val request = Request.Builder()
            .url(url)
            .headers(documentHeaders(url))
            .tag(MangaSource::class.java, source)
            .get()
            .build()
        return execute(request).parseHtml()
    }

    private fun documentHeaders(referer: String): Headers = Headers.Builder()
        .add(CommonHeaders.ACCEPT, HTML_ACCEPT)
        .add(CommonHeaders.REFERER, referer)
        .add(CommonHeaders.SEC_FETCH_DEST, "document")
        .add(CommonHeaders.SEC_FETCH_MODE, "navigate")
        .add(CommonHeaders.SEC_FETCH_SITE, "same-origin")
        .add(CommonHeaders.UPGRADE_INSECURE_REQUESTS, "1")
        .build()

    private suspend fun execute(request: Request): Response {
        val response = context.httpClient.newCall(request).await()
        if (response.code in 400..599) {
            val exception = HttpStatusException(response.message, response.code, response.request.url.toString())
            response.close()
            throw exception
        }
        return response
    }

    private fun fallbackTags(): Set<MangaTag> = FALLBACK_GENRES.mapTo(LinkedHashSet()) { name ->
        MangaTag(name, name.lowercase(Locale.ROOT), source)
    }

    private companion object {
        private const val DEFAULT_DOMAIN = "13.voratoon.com"
        private const val LINKTREE_HOST = "voratoon.id"
        private const val LINKTREE_URL = "https://voratoon.id/"
        private const val SERIES_PATH = "series"
        private const val HTML_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        private const val IMAGE_ACCEPT = "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
        private const val NEXT_F_PREFIX = "self.__next_f.push([1,\""
        private const val INITIAL_DATA_MARKER = "\"initialData\":{"

        private val RANKING_PERIOD_MAP = mapOf(
            SortOrder.POPULARITY_TODAY to "daily",
            SortOrder.POPULARITY_WEEK to "weekly",
            SortOrder.POPULARITY_MONTH to "monthly",
        )

        private val LINKTREE_HOST_REGEX = Regex("https?://([a-z0-9-]+\\.voratoon\\.com)", RegexOption.IGNORE_CASE)
        private val ISO_FRACTION_REGEX = Regex("\\.\\d+([Z+-])")
        private val ISO_TZ_COLON_REGEX = Regex("([+-]\\d{2}):(\\d{2})$")

        private val FALLBACK_GENRES = listOf(
            "4-Koma",
            "Action",
            "Adult",
            "Adventure",
            "Comedy",
            "Cooking",
            "Demons",
            "Drama",
            "Ecchi",
            "Fantasy",
            "Game",
            "Gender Bender",
            "Gore",
            "Harem",
            "Historical",
            "Horror",
            "Isekai",
            "Josei",
            "Magic",
            "Martial Arts",
            "Mature",
            "Mecha",
            "Medical",
            "Military",
            "Music",
            "Mystery",
            "One-Shot",
            "Police",
            "Psychological",
            "Reincarnation",
            "Romance",
            "School",
            "School Life",
            "Sci-Fi",
            "Seinen",
            "Shoujo",
            "Shoujo Ai",
            "Shounen",
            "Shounen Ai",
            "Slice of Life",
            "Sports",
            "Super Power",
            "Supernatural",
            "Thriller",
            "Tragedy",
            "Vampire",
            "Webtoons",
            "Yuri",
        )
    }
}
