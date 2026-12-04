package org.koitharu.kotatsu.parsers.site.id.legacy

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

/**
 * Parser for Weeb Central (https://weebcentral.com).
 *
 * Go + HTMX site with clean HTML fragment endpoints:
 *  - Browse / search:  GET /search/data?limit=32&offset={N}&text=&author=&sort=&order=&official=Any&anime=Any&adult=&included_status=&included_type=&included_tag=&excluded_tag=&display_mode=Full+Display
 *  - Details:          GET /series/{id}/{slug}  + parallel GET /series/{id}/full-chapter-list (HTMX)
 *  - Related manga:    Recommendations carousel on /series/{id}/{slug}
 *  - Reader pages:     GET /chapters/{chapterId}/images?is_prev=False&current_page=1&reading_style=long_strip (HTMX)
 *  - Filter options:   GET /search (dynamic 38 tags)
 */
public class WeebCentralParser(
    context: MangaLoaderContext,
) : PagedMangaParser(
    context = context,
    source = MangaParserSource.WEEBCENTRAL,
    pageSize = 32,
) {
    override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain(
        "weebcentral.com",
    )

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        SortOrder.RATING,
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.ADDED,
        SortOrder.ADDED_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
        SortOrder.RELEVANCE,
    )

    override val filterCapabilities: MangaListFilterCapabilities = MangaListFilterCapabilities(
        isMultipleTagsSupported = true,
        isTagsExclusionSupported = true,
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isAuthorSearchSupported = true,
    )

    @Volatile
    private var cachedRemoteTags: Set<MangaTag>? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add(CommonHeaders.USER_AGENT, config[userAgentKey])
        .add(CommonHeaders.REFERER, baseUrl())
        .add(CommonHeaders.ACCEPT_LANGUAGE, "en-US,en;q=0.9")
        .build()

    override suspend fun getFavicons(): Favicons {
        val base = baseUrl()
        return Favicons(
            listOf(
                Favicon("${base}static/images/apple-touch-icon.png", 180, "apple-touch-icon"),
                Favicon("${base}favicon.ico", 64, "icon"),
            ),
            base,
        )
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = request.url.host.lowercase(Locale.ROOT)
        val ua = config[userAgentKey]
        val builder = request.newBuilder()
        if (request.header(CommonHeaders.USER_AGENT).isNullOrBlank() ||
            request.header(CommonHeaders.USER_AGENT)?.startsWith("okhttp", ignoreCase = true) == true
        ) {
            builder.header(CommonHeaders.USER_AGENT, ua)
        }
        return if (host.endsWith(domain, ignoreCase = true)) {
            val isHtmx = request.header("HX-Request").equals("true", ignoreCase = true)
            builder
                .header(CommonHeaders.SEC_FETCH_DEST, if (isHtmx) "empty" else "document")
                .header(CommonHeaders.SEC_FETCH_MODE, if (isHtmx) "cors" else "navigate")
                .header(CommonHeaders.SEC_FETCH_SITE, "same-origin")
            chain.proceed(builder.build())
        } else {
            builder
                .header(CommonHeaders.REFERER, baseUrl())
                .header(CommonHeaders.ACCEPT, IMAGE_ACCEPT)
            chain.proceed(builder.build())
        }
    }

    override suspend fun getListPage(
        page: Int,
        order: SortOrder,
        filter: MangaListFilter,
    ): List<Manga> {
        val offset = (page - 1) * pageSize
        val url = buildSearchUrl(offset, order, filter)
        val document = getHtml(url, htmxHeaders("${baseUrl()}search"))
        return document.select("article.bg-base-300")
            .mapNotNull(::parseSearchCard)
            .distinctBy { it.url }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val seriesId = extractSeriesId(manga.url) ?: return manga
        val relativePath = normalizeSeriesPath(manga.url, seriesId)
        val detailUrl = "https://$domain$relativePath"
        val chapterListUrl = "https://$domain/series/$seriesId/full-chapter-list"

        val (detailDoc, chaptersDoc) = coroutineScope {
            val detailAsync = async { getHtml(detailUrl, documentHeaders(baseUrl())) }
            val chaptersAsync = async {
                runCatching { getHtml(chapterListUrl, htmxHeaders(detailUrl)) }.getOrNull()
            }
            detailAsync.await() to chaptersAsync.await()
        }

        val title = detailDoc.selectFirst("h1")?.text()?.trim()?.takeIf(String::isNotEmpty)
            ?: manga.title
        val coverUrl = extractPictureCover(detailDoc.selectFirst("main picture") ?: detailDoc)
            ?: manga.coverUrl

        val infoItems = detailDoc.select("main ul > li")
        val authors = LinkedHashSet<String>()
        val tags = LinkedHashSet<MangaTag>()
        val altTitles = LinkedHashSet<String>()
        var state: MangaState? = null
        var isAdult = false
        var description: String? = null

        for (li in infoItems) {
            val label = li.selectFirst("strong")?.text()?.trim()?.lowercase(Locale.ROOT) ?: continue
            when {
                label.startsWith("author") -> {
                    li.select("a").forEach { a ->
                        a.text().trim().takeIf(String::isNotEmpty)?.let(authors::add)
                    }
                }
                label.startsWith("tag") -> {
                    li.select("a").forEach { a ->
                        val name = a.text().trim().takeIf(String::isNotEmpty) ?: return@forEach
                        tags.add(MangaTag(name, name, source))
                    }
                }
                label.startsWith("status") -> {
                    state = parseState(li.selectFirst("a")?.text() ?: li.text())
                }
                label.startsWith("adult") -> {
                    val value = (li.selectFirst("a")?.text() ?: li.text()).lowercase(Locale.ROOT)
                    if (value.contains("yes") || value.contains("true")) isAdult = true
                }
                label.startsWith("description") -> {
                    description = li.selectFirst("p")?.text()?.trim()?.takeIf(String::isNotEmpty)
                }
                label.startsWith("associated name") -> {
                    li.select("ul li").forEach { altLi ->
                        altLi.text().trim().takeIf(String::isNotEmpty)?.let(altTitles::add)
                    }
                }
            }
        }

        if (description == null) {
            description = detailDoc.selectFirst("p.whitespace-pre-wrap")?.text()?.trim()?.takeIf(String::isNotEmpty)
        }

        val contentRating = deriveContentRating(tags, isAdult)
        val chapters = chaptersDoc?.let(::parseChapterList).orEmpty()

        return manga.copy(
            title = title,
            altTitles = altTitles.ifEmpty { manga.altTitles },
            url = relativePath,
            publicUrl = detailUrl,
            rating = manga.rating,
            contentRating = contentRating,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            tags = tags.ifEmpty { manga.tags },
            state = state ?: manga.state,
            authors = authors.ifEmpty { manga.authors },
            description = description ?: manga.description,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterId = extractChapterId(chapter.url) ?: return emptyList()
        val referer = "https://$domain/chapters/$chapterId"
        val imagesUrl = "$referer/images?is_prev=False&current_page=1&reading_style=long_strip"
        val document = getHtml(imagesUrl, htmxHeaders(referer))

        val imgs = document.select("section#chapter-images img[src], img[src]")
            .mapNotNull { img ->
                val raw = img.attr("src").trim()
                if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                    raw.takeUnless { it.contains("broken_image", ignoreCase = true) }
                } else {
                    null
                }
            }
            .distinct()

        return imgs.mapIndexed { index, url ->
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
        val tags = cachedRemoteTags ?: fetchRemoteTags().also { if (it.isNotEmpty()) cachedRemoteTags = it }
        return MangaListFilterOptions(
            availableTags = tags.ifEmpty { fallbackTags() },
            availableStates = EnumSet.of(
                MangaState.ONGOING,
                MangaState.FINISHED,
                MangaState.PAUSED,
                MangaState.ABANDONED,
            ),
            availableContentTypes = EnumSet.of(
                ContentType.MANGA,
                ContentType.MANHWA,
                ContentType.MANHUA,
            ),
            availableContentRating = EnumSet.of(
                ContentRating.SAFE,
                ContentRating.SUGGESTIVE,
                ContentRating.ADULT,
            ),
            availableLocales = setOf(Locale.ENGLISH),
        )
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val seriesId = extractSeriesId(seed.url) ?: return emptyList()
        val detailUrl = "https://$domain${normalizeSeriesPath(seed.url, seriesId)}"
        return runCatching {
            val document = getHtml(detailUrl, documentHeaders(baseUrl()))
            document.select("ul.glide__slides li.glide__slide")
                .mapNotNull(::parseRecommendationCard)
                .filter { it.url != seed.url }
                .distinctBy { it.url }
        }.getOrDefault(emptyList())
    }

    override suspend fun resolveLink(link: HttpUrl): Manga? {
        if (!link.host.endsWith(domain, ignoreCase = true)) return null
        val segments = link.pathSegments.filter(String::isNotBlank)
        if (segments.size < 2) return null

        val seriesPath = when (segments[0]) {
            "series" -> {
                val id = segments[1]
                val slug = segments.getOrNull(2)
                if (slug != null) "/series/$id/$slug" else "/series/$id"
            }
            "chapters" -> {
                val chapterId = segments[1]
                val chDoc = runCatching {
                    getHtml("https://$domain/chapters/$chapterId", documentHeaders(baseUrl()))
                }.getOrNull() ?: return null
                val seriesHref = chDoc.selectFirst("[hx-get*=/chapter-select]")?.attr("hx-get")
                    ?: chDoc.selectFirst("main a[href*=/series/]")?.attr("href")
                    ?: chDoc.selectFirst("a[href*=/series/]")?.attr("href")
                    ?: return null
                val sid = extractSeriesId(seriesHref) ?: return null
                normalizeSeriesPath(seriesHref, sid)
            }
            else -> return null
        }

        val seriesId = extractSeriesId(seriesPath) ?: return null
        val seed = Manga(
            id = generateUid(source, seriesId),
            title = "",
            altTitles = emptySet(),
            url = seriesPath,
            publicUrl = "https://$domain$seriesPath",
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

    private fun buildSearchUrl(offset: Int, order: SortOrder, filter: MangaListFilter): String {
        val builder = "${baseUrl()}search/data".toHttpUrl().newBuilder()
            .addQueryParameter("limit", pageSize.toString())
            .addQueryParameter("offset", offset.toString())

        filter.query?.trim()?.takeIf(String::isNotEmpty)?.let { query ->
            builder.addQueryParameter("text", query)
        }
        filter.author?.trim()?.takeIf(String::isNotEmpty)?.let { author ->
            builder.addQueryParameter("author", author)
        }

        val (sortParam, orderParam) = sortAndOrder(order)
        builder.addQueryParameter("sort", sortParam)
        builder.addQueryParameter("order", orderParam)
        builder.addQueryParameter("official", "Any")
        builder.addQueryParameter("anime", "Any")

        val adultParam = when {
            filter.contentRating.isEmpty() -> "Any"
            filter.contentRating.size == 1 && ContentRating.ADULT in filter.contentRating -> "True"
            ContentRating.ADULT !in filter.contentRating -> "False"
            else -> "Any"
        }
        builder.addQueryParameter("adult", adultParam)

        for (state in filter.states) {
            stateToSite(state)?.let { builder.addQueryParameter("included_status", it) }
        }
        for (type in filter.types) {
            typeToSite(type)?.let { builder.addQueryParameter("included_type", it) }
        }
        for (tag in filter.tags) {
            builder.addQueryParameter("included_tag", tag.key)
        }
        for (tag in filter.tagsExclude) {
            builder.addQueryParameter("excluded_tag", tag.key)
        }

        builder.addQueryParameter("display_mode", "Full Display")
        return builder.build().toString()
    }

    private fun sortAndOrder(order: SortOrder): Pair<String, String> = when (order) {
        SortOrder.UPDATED -> "Latest Updates" to "Descending"
        SortOrder.UPDATED_ASC -> "Latest Updates" to "Ascending"
        SortOrder.POPULARITY -> "Popularity" to "Descending"
        SortOrder.POPULARITY_ASC -> "Popularity" to "Ascending"
        SortOrder.RATING -> "Subscribers" to "Descending"
        SortOrder.NEWEST,
        SortOrder.ADDED,
        -> "Recently Added" to "Descending"
        SortOrder.NEWEST_ASC,
        SortOrder.ADDED_ASC,
        -> "Recently Added" to "Ascending"
        SortOrder.ALPHABETICAL -> "Alphabet" to "Ascending"
        SortOrder.ALPHABETICAL_DESC -> "Alphabet" to "Descending"
        SortOrder.RELEVANCE -> "Best Match" to "Descending"
        else -> "Latest Updates" to "Descending"
    }

    private fun stateToSite(state: MangaState): String? = when (state) {
        MangaState.ONGOING -> "Ongoing"
        MangaState.FINISHED -> "Complete"
        MangaState.PAUSED -> "Hiatus"
        MangaState.ABANDONED -> "Canceled"
        else -> null
    }

    private fun parseSearchCard(card: Element): Manga? {
        val link = card.selectFirst("a[href*=/series/]") ?: return null
        val href = link.attr("href")
        val seriesId = extractSeriesId(href) ?: return null
        val relativePath = normalizeSeriesPath(href, seriesId)

        val title = card.selectFirst("section.hidden div.text-lg a[href*=/series/]")?.text()?.trim()?.takeIf(String::isNotEmpty)
            ?: card.selectFirst("div.text-ellipsis")?.text()?.trim()?.takeIf(String::isNotEmpty)
            ?: card.selectFirst("img[alt]")?.attr("alt")?.removeSuffix(" cover")?.trim()?.takeIf(String::isNotEmpty)
            ?: titleFromPath(relativePath)
        val cover = extractPictureCover(card)

        val desktopSection = card.select("section").getOrNull(1)
        val authors = LinkedHashSet<String>()
        val tags = LinkedHashSet<MangaTag>()
        var state: MangaState? = null

        desktopSection?.select("div")?.forEach { div ->
            val text = div.text().trim()
            when {
                text.startsWith("Author", ignoreCase = true) -> {
                    div.select("span, a").forEach { el ->
                        val v = el.text().trim().trimEnd(',')
                        if (v.isNotEmpty() && !v.startsWith("Author", ignoreCase = true)) {
                            authors.add(v)
                        }
                    }
                }
                text.startsWith("Tag", ignoreCase = true) -> {
                    div.select("span, a").forEach { el ->
                        val v = el.text().trim().trimEnd(',')
                        if (v.isNotEmpty() && !v.startsWith("Tag", ignoreCase = true)) {
                            tags.add(MangaTag(v, v, source))
                        }
                    }
                }
                text.contains("Ongoing", ignoreCase = true) ||
                    text.contains("Complete", ignoreCase = true) ||
                    text.contains("Hiatus", ignoreCase = true) ||
                    text.contains("Canceled", ignoreCase = true) -> {
                    if (state == null) state = parseState(text)
                }
            }
        }

        return Manga(
            id = generateUid(source, seriesId),
            title = title,
            altTitles = emptySet(),
            url = relativePath,
            publicUrl = "https://$domain$relativePath",
            rating = RATING_UNKNOWN,
            contentRating = deriveContentRating(tags, isAdult = false),
            coverUrl = cover,
            tags = tags,
            state = state,
            authors = authors,
            source = source,
        )
    }

    private fun parseRecommendationCard(slide: Element): Manga? {
        val link = slide.selectFirst("a[href*=/series/]") ?: return null
        val href = link.attr("href")
        val seriesId = extractSeriesId(href) ?: return null
        val relativePath = normalizeSeriesPath(href, seriesId)

        val title = slide.selectFirst("div.text-ellipsis, div.truncate")?.text()?.trim()?.takeIf(String::isNotEmpty)
            ?: slide.selectFirst("img[alt]")?.attr("alt")?.removeSuffix(" cover")?.trim()?.takeIf(String::isNotEmpty)
            ?: titleFromPath(relativePath)
        val cover = extractPictureCover(slide)

        return Manga(
            id = generateUid(source, seriesId),
            title = title,
            altTitles = emptySet(),
            url = relativePath,
            publicUrl = "https://$domain$relativePath",
            rating = RATING_UNKNOWN,
            contentRating = sourceContentRating,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    private fun parseChapterList(document: Document): List<MangaChapter> {
        val anchors = document.select("a[href*=/chapters/]")
        if (anchors.isEmpty()) return emptyList()

        // full-chapter-list is ordered newest-first; reverse to canonical ascending order.
        val reversed = anchors.asReversed()
        val chapters = ArrayList<MangaChapter>(reversed.size)
        val seenIds = HashSet<String>(reversed.size)

        reversed.forEachIndexed { idx, a ->
            val href = a.attr("href")
            val chapterId = extractChapterId(href) ?: return@forEachIndexed
            if (!seenIds.add(chapterId)) return@forEachIndexed

            val title = a.selectFirst("span.grow > span")?.text()?.trim()?.takeIf(String::isNotEmpty)
                ?: a.selectFirst("span.grow")?.ownText()?.trim()?.takeIf(String::isNotEmpty)
                ?: "Chapter ${idx + 1}"
            val number = extractChapterNumber(title) ?: (idx + 1).toFloat()
            val uploadDate = parseIsoDate(a.selectFirst("time[datetime]")?.attr("datetime"))
            val relativeUrl = "/chapters/$chapterId"

            chapters.add(
                MangaChapter(
                    id = generateUid(source, chapterId),
                    title = title,
                    number = number,
                    volume = 0,
                    url = relativeUrl,
                    scanlator = null,
                    uploadDate = uploadDate,
                    branch = null,
                    source = source,
                ),
            )
        }
        return chapters
    }

    private fun extractPictureCover(root: Element): String? {
        val sources = root.select("picture source[srcset]")
        for (srcEl in sources) {
            val url = srcEl.attr("srcset").trim().substringBefore(' ')
            if (url.startsWith("http", ignoreCase = true) && url.contains("/normal/", ignoreCase = true)) {
                return url
            }
        }
        sources.firstOrNull()?.attr("srcset")?.trim()?.substringBefore(' ')
            ?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?.let { return it }
        return root.selectFirst("picture img[src], img[src]")?.attr("src")?.trim()
            ?.takeIf { it.startsWith("http", ignoreCase = true) }
    }

    private fun extractSeriesId(url: String): String? {
        val clean = url.substringBefore('?').substringBefore('#')
        val segments = if (clean.startsWith("http", ignoreCase = true)) {
            clean.toHttpUrlOrNull()?.pathSegments?.filter(String::isNotBlank)
        } else {
            clean.split('/').filter(String::isNotBlank)
        } ?: return null
        val idx = segments.indexOf("series")
        if (idx == -1 || idx + 1 >= segments.size) return null
        return segments[idx + 1].takeIf(String::isNotBlank)
    }

    private fun normalizeSeriesPath(url: String, seriesId: String): String {
        val clean = url.substringBefore('?').substringBefore('#')
        val segments = if (clean.startsWith("http", ignoreCase = true)) {
            clean.toHttpUrlOrNull()?.pathSegments?.filter(String::isNotBlank)
        } else {
            clean.split('/').filter(String::isNotBlank)
        }.orEmpty()
        val idx = segments.indexOf("series")
        val slug = if (idx != -1) segments.getOrNull(idx + 2) else null
        return if (!slug.isNullOrBlank() && slug != "full-chapter-list" && slug != "chapter-select") {
            "/series/$seriesId/$slug"
        } else {
            "/series/$seriesId"
        }
    }

    private fun extractChapterId(url: String): String? {
        val clean = url.substringBefore('?').substringBefore('#')
        val segments = if (clean.startsWith("http", ignoreCase = true)) {
            clean.toHttpUrlOrNull()?.pathSegments?.filter(String::isNotBlank)
        } else {
            clean.split('/').filter(String::isNotBlank)
        } ?: return null
        val idx = segments.indexOf("chapters")
        if (idx == -1 || idx + 1 >= segments.size) return null
        return segments[idx + 1].takeIf(String::isNotBlank)
    }

    private fun extractChapterNumber(title: String): Float? {
        // Prefer the last number in titles like "S2 Chapter 45.5" or "account 160".
        return NUMBER_REGEX.findAll(title).lastOrNull()?.value?.toFloatOrNull()
    }

    private fun parseState(raw: String?): MangaState? {
        val normalized = raw?.lowercase(Locale.ROOT)?.trim() ?: return null
        return when {
            normalized.contains("ongoing") -> MangaState.ONGOING
            normalized.contains("complete") -> MangaState.FINISHED
            normalized.contains("hiatus") -> MangaState.PAUSED
            normalized.contains("cancel") -> MangaState.ABANDONED
            else -> null
        }
    }

    private fun typeToSite(type: ContentType): String? = when (type) {
        ContentType.MANGA -> "Manga"
        ContentType.MANHWA -> "Manhwa"
        ContentType.MANHUA -> "Manhua"
        else -> null
    }

    private fun deriveContentRating(tags: Set<MangaTag>, isAdult: Boolean): ContentRating {
        if (isAdult) return ContentRating.ADULT
        for (tag in tags) {
            when (tag.key.lowercase(Locale.ROOT)) {
                "adult", "hentai", "smut", "mature" -> return ContentRating.ADULT
            }
        }
        for (tag in tags) {
            when (tag.key.lowercase(Locale.ROOT)) {
                "ecchi" -> return ContentRating.SUGGESTIVE
            }
        }
        return ContentRating.SAFE
    }

    private fun titleFromPath(path: String): String = path
        .trimEnd('/')
        .substringAfterLast('/')
        .replace('-', ' ')
        .split(' ')
        .filter(String::isNotBlank)
        .joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(Locale.ROOT) } }
        .ifBlank { "Weeb Central" }

    private fun parseIsoDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val cleaned = ISO_FRACTION_REGEX.replace(raw.trim(), "$1").replace("Z", "+00:00")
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

    private suspend fun fetchRemoteTags(): Set<MangaTag> {
        return try {
            val document = getHtml("${baseUrl()}search", documentHeaders(baseUrl()))
            document.select("input[id^=tag-][id$=-value]")
                .mapNotNull { input ->
                    val name = input.attr("value").trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
                    MangaTag(name, name, source)
                }
                .toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun fallbackTags(): Set<MangaTag> = FALLBACK_TAGS.mapTo(LinkedHashSet()) { name ->
        MangaTag(name, name, source)
    }

    private fun baseUrl(): String = "https://$domain/"

    private fun documentHeaders(referer: String): Headers = Headers.Builder()
        .add(CommonHeaders.USER_AGENT, config[userAgentKey])
        .add(CommonHeaders.ACCEPT, HTML_ACCEPT)
        .add(CommonHeaders.REFERER, referer)
        .build()

    private fun htmxHeaders(referer: String): Headers = Headers.Builder()
        .add(CommonHeaders.USER_AGENT, config[userAgentKey])
        .add(CommonHeaders.ACCEPT, "*/*")
        .add(CommonHeaders.REFERER, referer)
        .add("HX-Request", "true")
        .build()

    private suspend fun getHtml(url: String, headers: Headers): Document {
        val request = Request.Builder()
            .url(url)
            .headers(headers)
            .tag(MangaSource::class.java, source)
            .get()
            .build()
        val response = context.httpClient.newCall(request).await()
        if (response.code in 400..599) {
            val exception = HttpStatusException(response.message, response.code, response.request.url.toString())
            response.close()
            throw exception
        }
        return response.parseHtml()
    }

    private companion object {
        private const val HTML_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        private const val IMAGE_ACCEPT = "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"

        private val NUMBER_REGEX = Regex("\\d+(?:\\.\\d+)?")
        private val ISO_FRACTION_REGEX = Regex("\\.\\d+([Z+-])")
        private val ISO_TZ_COLON_REGEX = Regex("([+-]\\d{2}):(\\d{2})$")

        private val FALLBACK_TAGS = listOf(
            "Action",
            "Adult",
            "Adventure",
            "Comedy",
            "Doujinshi",
            "Drama",
            "Ecchi",
            "Fantasy",
            "Gender Bender",
            "Harem",
            "Hentai",
            "Historical",
            "Horror",
            "Isekai",
            "Josei",
            "Lolicon",
            "Martial Arts",
            "Mature",
            "Mecha",
            "Mystery",
            "Psychological",
            "Romance",
            "School Life",
            "Sci-fi",
            "Seinen",
            "Shotacon",
            "Shoujo",
            "Shoujo Ai",
            "Shounen",
            "Shounen Ai",
            "Slice of Life",
            "Smut",
            "Sports",
            "Supernatural",
            "Tragedy",
            "Yaoi",
            "Yuri",
            "Other",
        )
    }
}
