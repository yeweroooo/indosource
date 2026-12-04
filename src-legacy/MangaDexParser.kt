package org.koitharu.kotatsu.parsers.site.id.legacy

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Demographic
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
import org.koitharu.kotatsu.parsers.util.parseJson
import java.net.InetAddress
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * MangaDex (https://mangadex.org, API at https://api.mangadex.org).
 *
 * Full MangaDex v5 REST API integration with built-in DNS-over-HTTPS (DoH) bypass
 * for Indonesian ISP DNS poisoning (Internet Positif / Internet Sehat):
 *  - Built-in DoH resolver (Cloudflare 1.1.1.1 / 1.0.0.1 + Google 8.8.8.8 / 8.8.4.4
 *    over HTTPS via literal IPs, with hardcoded 45.129.229.1/.2 fallback) used for ALL
 *    API requests AND routed through `intercept()` for covers (`uploads.mangadex.org`),
 *    favicons (`mangadex.org`), and MangaDex@Home reader pages (`*.mangadex.network`).
 *  - Browse / search: offset-based pagination (page size 32, max offset 10,000)
 *  - Global search + relevance, updated, popularity, rating, newest, added, A-Z, Z-A
 *  - Multi-tag include & exclude across all MangaDex genres/formats/themes/content
 *  - Status, demographics, content types (Manga/Manhwa/Manhua), content ratings, year,
 *    author/artist search, original language, and translation language filters
 *  - Full chapters feed with language branches, scanlation groups, upload dates, and
 *    strict ascending chapter order (skipping unreadable external/empty chapters)
 *  - Related manga from MangaDex `relationships`, favicons, and `/title/` + `/chapter/` link resolver
 */
public class MangaDexParser(
    context: MangaLoaderContext,
) : PagedMangaParser(
    context = context,
    source = MangaParserSource.MANGADEX,
    pageSize = 32,
) {
    override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain(
        "api.mangadex.org",
    )

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.RATING,
        SortOrder.NEWEST,
        SortOrder.ADDED,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
        SortOrder.RELEVANCE,
    )

    override val filterCapabilities: MangaListFilterCapabilities = MangaListFilterCapabilities(
        isMultipleTagsSupported = true,
        isTagsExclusionSupported = true,
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isYearSupported = true,
        isOriginalLocaleSupported = true,
        isAuthorSearchSupported = true,
    )

    @Volatile
    private var cachedRemoteTags: Set<MangaTag>? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
        keys.add(ConfigKey.SplitByTranslations(true))
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add(CommonHeaders.USER_AGENT, MANGADEX_UA)
        .add(CommonHeaders.REFERER, "https://mangadex.org/")
        .build()

    override suspend fun getFavicons(): Favicons = Favicons(
        listOf(Favicon("https://mangadex.org/favicon.ico", 64, "icon")),
        "https://mangadex.org/",
    )

    /**
     * Route all MangaDex host requests (including Coil cover & reader page loads on
     * `uploads.mangadex.org`, `mangadex.org`, and `*.mangadex.network`) through our
     * standalone DoH-backed `dohClient` so ISP DNS poisoning never causes SSL errors.
     */
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = request.url.host.lowercase(Locale.ROOT)
        if (isMangaDexHost(host)) {
            val rebuilt = request.newBuilder().apply {
                if (host == "api.mangadex.org" || host.equals(domain, ignoreCase = true)) {
                    header(CommonHeaders.USER_AGENT, MANGADEX_UA)
                    header(CommonHeaders.ACCEPT, "application/json")
                } else {
                    header(CommonHeaders.REFERER, "https://mangadex.org/")
                }
            }.build()
            return dohClient.newCall(rebuilt).execute()
        }
        return chain.proceed(request)
    }

    override suspend fun getListPage(
        page: Int,
        order: SortOrder,
        filter: MangaListFilter,
    ): List<Manga> {
        val offset = (page - 1) * pageSize
        if (offset >= 10000) return emptyList()

        val urlBuilder = "https://$domain/manga".toHttpUrl().newBuilder()
        urlBuilder.addQueryParameter("limit", pageSize.toString())
        urlBuilder.addQueryParameter("offset", offset.toString())
        urlBuilder.addQueryParameter("includes[]", "cover_art")
        urlBuilder.addQueryParameter("includes[]", "author")
        urlBuilder.addQueryParameter("includes[]", "artist")

        if (filter.contentRating.isNotEmpty()) {
            for (rating in filter.contentRating) {
                when (rating) {
                    ContentRating.SAFE -> urlBuilder.addQueryParameter("contentRating[]", "safe")
                    ContentRating.SUGGESTIVE -> urlBuilder.addQueryParameter("contentRating[]", "suggestive")
                    ContentRating.ADULT -> {
                        urlBuilder.addQueryParameter("contentRating[]", "erotica")
                        urlBuilder.addQueryParameter("contentRating[]", "pornographic")
                    }
                }
            }
        } else {
            urlBuilder.addQueryParameter("contentRating[]", "safe")
            urlBuilder.addQueryParameter("contentRating[]", "suggestive")
            urlBuilder.addQueryParameter("contentRating[]", "erotica")
            urlBuilder.addQueryParameter("contentRating[]", "pornographic")
        }

        when (order) {
            SortOrder.RELEVANCE -> urlBuilder.addQueryParameter("order[relevance]", "desc")
            SortOrder.UPDATED -> urlBuilder.addQueryParameter("order[latestUploadedChapter]", "desc")
            SortOrder.POPULARITY,
            SortOrder.POPULARITY_TODAY,
            SortOrder.POPULARITY_WEEK,
            SortOrder.POPULARITY_MONTH,
            SortOrder.POPULARITY_HOUR,
            -> urlBuilder.addQueryParameter("order[followedCount]", "desc")
            SortOrder.RATING -> urlBuilder.addQueryParameter("order[rating]", "desc")
            SortOrder.NEWEST -> urlBuilder.addQueryParameter("order[year]", "desc")
            SortOrder.ADDED -> urlBuilder.addQueryParameter("order[createdAt]", "desc")
            SortOrder.ALPHABETICAL -> urlBuilder.addQueryParameter("order[title]", "asc")
            SortOrder.ALPHABETICAL_DESC -> urlBuilder.addQueryParameter("order[title]", "desc")
            else -> urlBuilder.addQueryParameter("order[latestUploadedChapter]", "desc")
        }

        filter.query?.trim()?.takeIf(String::isNotEmpty)?.let { q ->
            urlBuilder.addQueryParameter("title", q)
        }

        for (tag in filter.tags) {
            urlBuilder.addQueryParameter("includedTags[]", tag.key)
        }
        for (tag in filter.tagsExclude) {
            urlBuilder.addQueryParameter("excludedTags[]", tag.key)
        }

        for (state in filter.states) {
            when (state) {
                MangaState.ONGOING -> "ongoing"
                MangaState.FINISHED -> "completed"
                MangaState.PAUSED -> "hiatus"
                MangaState.ABANDONED -> "cancelled"
                else -> null
            }?.let { urlBuilder.addQueryParameter("status[]", it) }
        }

        for (type in filter.types) {
            when (type) {
                ContentType.MANGA -> "ja"
                ContentType.MANHWA -> "ko"
                ContentType.MANHUA -> "zh"
                else -> null
            }?.let { urlBuilder.addQueryParameter("originalLanguage[]", it) }
        }

        for (demographic in filter.demographics) {
            when (demographic) {
                Demographic.SHOUNEN -> "shounen"
                Demographic.SHOUJO -> "shoujo"
                Demographic.SEINEN -> "seinen"
                Demographic.JOSEI -> "josei"
                else -> null
            }?.let { urlBuilder.addQueryParameter("publicationDemographic[]", it) }
        }

        if (filter.year > 0) {
            urlBuilder.addQueryParameter("year", filter.year.toString())
        }

        val authorQuery = filter.author?.trim()?.takeIf(String::isNotEmpty)
        if (authorQuery != null) {
            val authorIds = searchAuthorIds(authorQuery)
            if (authorIds.isNotEmpty()) {
                for (authorId in authorIds) {
                    urlBuilder.addQueryParameter("authors[]", authorId)
                    urlBuilder.addQueryParameter("artists[]", authorId)
                }
            } else {
                return emptyList()
            }
        }

        filter.locale?.let { locale ->
            urlBuilder.addQueryParameter("availableTranslatedLanguage[]", locale.language)
        }
        filter.originalLocale?.let { origLocale ->
            urlBuilder.addQueryParameter("originalLanguage[]", origLocale.language)
        }

        val json = getJson(urlBuilder.build().toString())
        val data = json.optJSONArray("data") ?: return emptyList()
        val result = ArrayList<Manga>(data.length())
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            result.add(parseManga(item))
        }
        return result
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val mangaId = manga.url.removeSuffix("/").substringAfterLast('/')
        val detailUrl = "https://$domain/manga/$mangaId".toHttpUrl().newBuilder()
            .addQueryParameter("includes[]", "cover_art")
            .addQueryParameter("includes[]", "author")
            .addQueryParameter("includes[]", "artist")
            .build()
            .toString()

        val (json, rating, chapters) = coroutineScope {
            val detailAsync = async { getJson(detailUrl) }
            val ratingAsync = async {
                runCatching {
                    val statJson = getJson("https://$domain/statistics/manga/$mangaId")
                    val statObj = statJson.optJSONObject("statistics")?.optJSONObject(mangaId)
                    val ratingObj = statObj?.optJSONObject("rating")
                    val bayesian = ratingObj?.optDouble("bayesian", Double.NaN)?.takeUnless { it.isNaN() }
                    val average = ratingObj?.optDouble("average", Double.NaN)?.takeUnless { it.isNaN() }
                    val score = (bayesian ?: average ?: 0.0).toFloat()
                    if (score > 0f) (score / 10f).coerceIn(0f, 1f) else RATING_UNKNOWN
                }.getOrDefault(RATING_UNKNOWN)
            }
            val chaptersAsync = async { fetchChapters(mangaId) }
            Triple(detailAsync.await(), ratingAsync.await(), chaptersAsync.await())
        }
        val mangaData = json.optJSONObject("data") ?: return manga
        val parsed = parseManga(mangaData)

        return parsed.copy(
            rating = rating.takeUnless { it == RATING_UNKNOWN } ?: manga.rating,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterId = chapter.url.removeSuffix("/").substringAfterLast('/')
        val json = getJson("https://$domain/at-home/server/$chapterId")
        val baseUrl = json.stringOrNull("baseUrl") ?: return emptyList()
        val chapterObj = json.optJSONObject("chapter") ?: return emptyList()
        val hash = chapterObj.stringOrNull("hash") ?: return emptyList()
        val data = chapterObj.optJSONArray("data") ?: return emptyList()
        val dataSaver = chapterObj.optJSONArray("dataSaver")

        val pages = ArrayList<MangaPage>(data.length())
        for (i in 0 until data.length()) {
            val filename = data.optString(i).trim()
            if (filename.isEmpty()) continue
            val saverFilename = dataSaver?.optString(i)?.trim()?.takeIf(String::isNotEmpty) ?: filename
            val pageUrl = "$baseUrl/data/$hash/$filename"
            val previewUrl = "$baseUrl/data-saver/$hash/$saverFilename"
            pages.add(
                MangaPage(
                    id = generateUid(source, "${chapter.url}#$i:$filename"),
                    url = pageUrl,
                    preview = previewUrl,
                    source = source,
                ),
            )
        }
        return pages
    }

    override suspend fun getPageUrl(page: MangaPage): String = page.url

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val mangaId = seed.url.removeSuffix("/").substringAfterLast('/')
        return runCatching {
            val json = getJson("https://$domain/manga/$mangaId")
            val rels = json.optJSONObject("data")?.optJSONArray("relationships") ?: return emptyList()
            val relatedIds = LinkedHashSet<String>()
            for (i in 0 until rels.length()) {
                val rel = rels.optJSONObject(i) ?: continue
                if (rel.stringOrNull("type") == "manga") {
                    rel.stringOrNull("id")?.takeIf { it != mangaId }?.let(relatedIds::add)
                }
            }
            if (relatedIds.isEmpty()) return emptyList()

            val builder = "https://$domain/manga".toHttpUrl().newBuilder()
                .addQueryParameter("limit", relatedIds.size.coerceAtMost(20).toString())
                .addQueryParameter("includes[]", "cover_art")
                .addQueryParameter("includes[]", "author")
                .addQueryParameter("includes[]", "artist")
                .addQueryParameter("contentRating[]", "safe")
                .addQueryParameter("contentRating[]", "suggestive")
                .addQueryParameter("contentRating[]", "erotica")
                .addQueryParameter("contentRating[]", "pornographic")
            relatedIds.take(20).forEach { builder.addQueryParameter("ids[]", it) }

            val listJson = getJson(builder.build().toString())
            val data = listJson.optJSONArray("data") ?: return emptyList()
            val result = ArrayList<Manga>(data.length())
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                result.add(parseManga(item))
            }
            result
        }.getOrDefault(emptyList())
    }

    override suspend fun resolveLink(link: HttpUrl): Manga? {
        val host = link.host.lowercase(Locale.ROOT)
        if (!isMangaDexHost(host)) return null
        val segments = link.pathSegments.filter(String::isNotBlank)
        if (segments.size < 2) return null
        val mangaId = when (segments[0]) {
            "title", "manga" -> segments[1]
            "chapter" -> {
                val chId = segments[1]
                val chJson = runCatching { getJson("https://$domain/chapter/$chId") }.getOrNull() ?: return null
                val rels = chJson.optJSONObject("data")?.optJSONArray("relationships") ?: return null
                var found: String? = null
                for (i in 0 until rels.length()) {
                    val rel = rels.optJSONObject(i) ?: continue
                    if (rel.stringOrNull("type") == "manga") {
                        found = rel.stringOrNull("id")
                        if (found != null) break
                    }
                }
                found ?: return null
            }
            else -> return null
        }

        val seed = Manga(
            id = generateUid(source, mangaId),
            title = "",
            altTitles = emptySet(),
            url = "/manga/$mangaId",
            publicUrl = "https://mangadex.org/title/$mangaId",
            rating = RATING_UNKNOWN,
            contentRating = sourceContentRating,
            coverUrl = null,
            tags = emptySet(),
            state = MangaState.ONGOING,
            authors = emptySet(),
            largeCoverUrl = null,
            description = null,
            chapters = emptyList(),
            source = source,
        )
        return getDetails(seed)
    }

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val dynamicTags = LinkedHashSet<MangaTag>()
        val cached = cachedRemoteTags
        if (cached != null) {
            dynamicTags.addAll(cached)
        } else {
            runCatching {
                val json = getJson("https://$domain/manga/tag")
                val data = json.optJSONArray("data")
                if (data != null) {
                    for (i in 0 until data.length()) {
                        val item = data.optJSONObject(i) ?: continue
                        val id = item.stringOrNull("id") ?: continue
                        val name = item.optJSONObject("attributes")
                            ?.optJSONObject("name")
                            ?.stringOrNull("en")
                            ?: continue
                        dynamicTags.add(MangaTag(name, id, source))
                    }
                }
            }
        }

        if (dynamicTags.isNotEmpty()) cachedRemoteTags = dynamicTags.toSet()
        val tags = if (dynamicTags.isNotEmpty()) {
            dynamicTags
        } else {
            buildSet {
                ALL_TAGS.forEach { (name, id) -> add(MangaTag(name, id, source)) }
            }
        }

        return MangaListFilterOptions(
            availableTags = tags,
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
            availableDemographics = EnumSet.of(
                Demographic.SHOUNEN,
                Demographic.SHOUJO,
                Demographic.SEINEN,
                Demographic.JOSEI,
            ),
            availableLocales = setOf(
                Locale("id"),
                Locale("en"),
                Locale("ja"),
                Locale("ko"),
                Locale("zh"),
                Locale("es"),
                Locale("fr"),
                Locale("ru"),
                Locale("pt"),
                Locale("de"),
                Locale("it"),
                Locale("ar"),
                Locale("vi"),
                Locale("th"),
                Locale("tr"),
                Locale("pl"),
            ),
        )
    }

    private suspend fun fetchChapters(mangaId: String): List<MangaChapter> = coroutineScope {
        val firstJson = runCatching { getJson(feedUrl(mangaId, 0)) }.getOrNull()
            ?: return@coroutineScope emptyList()
        val firstData = firstJson.optJSONArray("data") ?: return@coroutineScope emptyList()
        if (firstData.length() == 0) return@coroutineScope emptyList()

        val chapters = ArrayList(parseFeedPage(firstData))
        val total = firstJson.optInt("total", 0)
        val offsets = ArrayList<Int>()
        var offset = firstData.length()
        while (offset < MAX_CHAPTERS && offset < total) {
            offsets.add(offset)
            offset += FEED_PAGE_LIMIT
        }
        if (offsets.isNotEmpty()) {
            val pages = offsets
                .map { off -> async { runCatching { getJson(feedUrl(mangaId, off)) }.getOrNull()?.optJSONArray("data") } }
                .awaitAll()
            for (data in pages) {
                if (data != null) chapters.addAll(parseFeedPage(data))
            }
        }
        chapters.sortWith(compareBy<MangaChapter>({ it.number }, { it.uploadDate }))
        chapters
    }

    private fun feedUrl(mangaId: String, offset: Int): String =
        "https://$domain/manga/$mangaId/feed".toHttpUrl().newBuilder()
            .addQueryParameter("limit", FEED_PAGE_LIMIT.toString())
            .addQueryParameter("offset", offset.toString())
            .addQueryParameter("includes[]", "scanlation_group")
            .addQueryParameter("order[chapter]", "asc")
            .addQueryParameter("includeExternalUrl", "0")
            .addQueryParameter("includeEmptyPages", "0")
            .addQueryParameter("includeFuturePublishAt", "0")
            .addQueryParameter("contentRating[]", "safe")
            .addQueryParameter("contentRating[]", "suggestive")
            .addQueryParameter("contentRating[]", "erotica")
            .addQueryParameter("contentRating[]", "pornographic")
            .build()
            .toString()

    private fun parseFeedPage(feedData: JSONArray): List<MangaChapter> {
        val chapters = ArrayList<MangaChapter>(feedData.length())
        for (i in 0 until feedData.length()) {
            val chObj = feedData.optJSONObject(i) ?: continue
            val chAttr = chObj.optJSONObject("attributes") ?: continue
            if (chAttr.stringOrNull("externalUrl") != null) continue
            if (chAttr.optInt("pages", 1) <= 0) continue

            val chId = chObj.stringOrNull("id") ?: continue
            val chNumStr = chAttr.stringOrNull("chapter")
            val chNum = chNumStr?.toFloatOrNull() ?: 0f
            val chVol = chAttr.stringOrNull("volume")?.toIntOrNull() ?: 0
            val rawTitle = chAttr.stringOrNull("title")
            val lang = chAttr.stringOrNull("translatedLanguage") ?: "en"
            val branch = lang.uppercase(Locale.ROOT)
            val uploadDate = parseIsoDate(
                chAttr.stringOrNull("publishAt") ?: chAttr.stringOrNull("createdAt"),
            )

            var scanlator: String? = null
            val rels = chObj.optJSONArray("relationships")
            if (rels != null) {
                for (r in 0 until rels.length()) {
                    val rel = rels.optJSONObject(r) ?: continue
                    if (rel.stringOrNull("type") == "scanlation_group") {
                        scanlator = rel.optJSONObject("attributes")?.stringOrNull("name")
                        if (scanlator != null) break
                    }
                }
            }

            val title = when {
                rawTitle != null && chNumStr != null -> "Ch. $chNumStr - $rawTitle"
                rawTitle != null -> rawTitle
                chNumStr != null -> "Chapter $chNumStr"
                else -> "Chapter ${formatChapterNumber(chNum)}"
            }

            chapters.add(
                MangaChapter(
                    id = generateUid(source, chId),
                    title = title,
                    number = chNum,
                    volume = chVol,
                    url = "/chapter/$chId",
                    scanlator = scanlator,
                    uploadDate = uploadDate,
                    branch = branch,
                    source = source,
                ),
            )
        }
        return chapters
    }

    private suspend fun searchAuthorIds(name: String): List<String> {
        val url = "https://$domain/author".toHttpUrl().newBuilder()
            .addQueryParameter("name", name)
            .addQueryParameter("limit", "5")
            .build()
            .toString()
        val json = runCatching { getJson(url) }.getOrNull() ?: return emptyList()
        val data = json.optJSONArray("data") ?: return emptyList()
        val ids = ArrayList<String>(data.length())
        for (i in 0 until data.length()) {
            data.optJSONObject(i)?.stringOrNull("id")?.let(ids::add)
        }
        return ids
    }

    private fun parseManga(obj: JSONObject): Manga {
        val id = obj.getString("id")
        val attr = obj.optJSONObject("attributes") ?: JSONObject()
        val titlesObj = attr.optJSONObject("title")

        val title = titlesObj?.stringOrNull("id")
            ?: titlesObj?.stringOrNull("en")
            ?: titlesObj?.stringOrNull("ja-ro")
            ?: titlesObj?.keys()?.asSequence()?.mapNotNull { titlesObj.stringOrNull(it) }?.firstOrNull()
            ?: "MangaDex $id"

        val altTitles = buildSet {
            attr.optJSONArray("altTitles")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    for (key in item.keys()) {
                        item.stringOrNull(key)?.let(::add)
                    }
                }
            }
        }

        val descObj = attr.optJSONObject("description")
        val description = descObj?.stringOrNull("id")
            ?: descObj?.stringOrNull("en")
            ?: descObj?.keys()?.asSequence()?.mapNotNull { descObj.stringOrNull(it) }?.firstOrNull()

        val state = when (attr.stringOrNull("status")) {
            "ongoing" -> MangaState.ONGOING
            "completed" -> MangaState.FINISHED
            "hiatus" -> MangaState.PAUSED
            "cancelled" -> MangaState.ABANDONED
            else -> MangaState.ONGOING
        }

        val contentRating = when (attr.stringOrNull("contentRating")) {
            "safe" -> ContentRating.SAFE
            "suggestive" -> ContentRating.SUGGESTIVE
            "erotica", "pornographic" -> ContentRating.ADULT
            else -> ContentRating.SAFE
        }

        val rels = obj.optJSONArray("relationships")
        var coverFileName: String? = null
        val authors = LinkedHashSet<String>()
        if (rels != null) {
            for (i in 0 until rels.length()) {
                val rel = rels.optJSONObject(i) ?: continue
                val type = rel.stringOrNull("type")
                val relAttr = rel.optJSONObject("attributes")
                if (type == "cover_art" && relAttr != null) {
                    coverFileName = relAttr.stringOrNull("fileName")
                } else if ((type == "author" || type == "artist") && relAttr != null) {
                    relAttr.stringOrNull("name")?.let(authors::add)
                }
            }
        }

        val coverUrl = coverFileName?.let { "https://uploads.mangadex.org/covers/$id/$it.512.jpg" }
        val largeCoverUrl = coverFileName?.let { "https://uploads.mangadex.org/covers/$id/$it" }

        val tags = buildSet {
            attr.optJSONArray("tags")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val tagObj = arr.optJSONObject(i) ?: continue
                    val tagId = tagObj.stringOrNull("id") ?: continue
                    val name = tagObj.optJSONObject("attributes")
                        ?.optJSONObject("name")
                        ?.stringOrNull("en")
                        ?: tagId
                    add(MangaTag(name, tagId, source))
                }
            }
        }

        val relativeUrl = "/manga/$id"
        val publicUrl = "https://mangadex.org/title/$id"

        return Manga(
            id = generateUid(source, id),
            title = title,
            altTitles = altTitles,
            url = relativeUrl,
            publicUrl = publicUrl,
            rating = RATING_UNKNOWN,
            contentRating = contentRating,
            coverUrl = coverUrl,
            tags = tags,
            state = state,
            authors = authors,
            largeCoverUrl = largeCoverUrl,
            description = description,
            chapters = emptyList(),
            source = source,
        )
    }

    private fun formatChapterNumber(number: Float): String {
        return if (number % 1f == 0f) number.toInt().toString() else number.toString()
    }

    private fun parseIsoDate(raw: String?): Long {
        val date = raw?.trim()?.takeIf(String::isNotEmpty) ?: return 0L
        val cleaned = ISO_FRACTION_REGEX.replace(date, "$1").replace("Z", "+00:00")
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

    private fun JSONObject.stringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun isMangaDexHost(host: String): Boolean {
        return host == "mangadex.org" ||
            host.endsWith(".mangadex.org") ||
            host.endsWith(".mangadex.network") ||
            host.equals(domain, ignoreCase = true)
    }

    private suspend fun getJson(url: String): JSONObject {
        val request = Request.Builder()
            .url(url)
            .addHeader(CommonHeaders.ACCEPT, "application/json")
            .addHeader(CommonHeaders.USER_AGENT, MANGADEX_UA)
            .tag(MangaSource::class.java, source)
            .get()
            .build()
        val response = dohClient.newCall(request).await()
        if (response.code in 400..599) {
            val exception = HttpStatusException(
                response.message,
                response.code,
                response.request.url.toString(),
            )
            response.close()
            throw exception
        }
        return response.parseJson()
    }

    /**
     * Standalone OkHttpClient with built-in encrypted DoH (Cloudflare 1.1.1.1 / Google 8.8.8.8)
     * so neither app interceptors nor ISP UDP:53 DNS poisoning interfere.
     */
    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(MangaDexDohDns)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private object MangaDexDohDns : Dns {
        private const val CACHE_TTL_MS = 10L * 60L * 1000L

        private data class CachedEntry(
            val addresses: List<InetAddress>,
            val expiresAt: Long,
        )

        private val cache = ConcurrentHashMap<String, CachedEntry>()

        // Literal-IP client so DoH queries themselves never invoke system DNS.
        private val lookupClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
        }

        private val DOH_ENDPOINTS = arrayOf(
            "https://1.1.1.1/dns-query",
            "https://1.0.0.1/dns-query",
            "https://8.8.8.8/resolve",
            "https://8.8.4.4/resolve",
        )

        private val FALLBACK_MANGADEX_IPS: List<InetAddress> by lazy {
            listOf(
                InetAddress.getByAddress(byteArrayOf(45, 129.toByte(), 229.toByte(), 1)),
                InetAddress.getByAddress(byteArrayOf(45, 129.toByte(), 229.toByte(), 2)),
            )
        }

        override fun lookup(hostname: String): List<InetAddress> {
            val host = hostname.lowercase(Locale.ROOT)
            val isMdHost = host == "mangadex.org" ||
                host.endsWith(".mangadex.org") ||
                host.endsWith(".mangadex.network")
            if (!isMdHost) {
                return Dns.SYSTEM.lookup(hostname)
            }

            val now = System.currentTimeMillis()
            cache[host]?.takeIf { it.expiresAt > now }?.let { return it.addresses }

            val dohResolved = resolveViaDoh(host)
            if (dohResolved.isNotEmpty()) {
                cache[host] = CachedEntry(dohResolved, now + CACHE_TTL_MS)
                return dohResolved
            }

            // If all DoH endpoints are unreachable, use known-good IPs for *.mangadex.org.
            if (host == "mangadex.org" || host.endsWith(".mangadex.org")) {
                return FALLBACK_MANGADEX_IPS
            }
            return Dns.SYSTEM.lookup(hostname)
        }

        private fun resolveViaDoh(host: String): List<InetAddress> {
            for (endpoint in DOH_ENDPOINTS) {
                try {
                    val url = "$endpoint?name=$host&type=A"
                    val req = Request.Builder()
                        .url(url)
                        .header("Accept", "application/dns-json")
                        .get()
                        .build()
                    lookupClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val body = resp.body.string()
                        val json = JSONObject(body)
                        val answers = json.optJSONArray("Answer") ?: return@use
                        val ips = ArrayList<InetAddress>()
                        for (i in 0 until answers.length()) {
                            val ans = answers.optJSONObject(i) ?: continue
                            if (ans.optInt("type") != 1) continue // Type A (IPv4)
                            val ipStr = ans.optString("data").trim()
                            val addr = parseIpv4(ipStr) ?: continue
                            ips.add(addr)
                        }
                        if (ips.isNotEmpty()) return ips
                    }
                } catch (_: Exception) {
                    // Try next DoH endpoint
                }
            }
            return emptyList()
        }

        private fun parseIpv4(ip: String): InetAddress? {
            val parts = ip.split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for (i in 0..3) {
                val n = parts[i].toIntOrNull() ?: return null
                if (n !in 0..255) return null
                bytes[i] = n.toByte()
            }
            return try {
                InetAddress.getByAddress(bytes)
            } catch (_: UnknownHostException) {
                null
            }
        }
    }

    private companion object {
        // MangaDex API requires a descriptive non-browser User-Agent.
        private const val MANGADEX_UA = "indosource/1.13 (manga reader plugin)"
        private const val MAX_CHAPTERS = 3000
        private const val FEED_PAGE_LIMIT = 500

        private val ISO_FRACTION_REGEX = Regex("\\.\\d+([Z+-])")
        private val ISO_TZ_COLON_REGEX = Regex("([+-]\\d{2}):(\\d{2})$")

        private val ALL_TAGS = listOf(
            // content
            "Gore" to "b29d6a3d-1569-4e7a-8caf-7557bc92cd5d",
            "Sexual Violence" to "97893a4c-12af-4dac-b6be-0dffb353568e",
            // format
            "4-Koma" to "b11fda93-8f1d-4bef-b2ed-8803d3733170",
            "Adaptation" to "f4122d1c-3b44-44d0-9936-ff7502c39ad3",
            "Anthology" to "51d83883-4103-437c-b4b1-731cb73d786c",
            "Award Winning" to "0a39b5a1-b235-4886-a747-1d05d216532d",
            "Doujinshi" to "b13b2a48-c720-44a9-9c77-39c9979373fb",
            "Fan Colored" to "7b2ce280-79ef-4c09-9b58-12b7c23a9b78",
            "Full Color" to "f5ba408b-0e7a-484d-8d49-4e9125ac96de",
            "Long Strip" to "3e2b8dae-350e-4ab8-a8ce-016e844b9f0d",
            "Official Colored" to "320831a8-4026-470b-94f6-8353740e6f04",
            "Oneshot" to "0234a31e-a729-4e28-9d6a-3f87c4966b9e",
            "Self-Published" to "891cf039-b895-47f0-9229-bef4c96eccd4",
            "Web Comic" to "e197df38-d0e7-43b5-9b09-2842d0c326dd",
            // genre
            "Action" to "391b0423-d847-456f-aff0-8b0cfc03066b",
            "Adventure" to "87cc87cd-a395-47af-b27a-93258283bbc6",
            "Boys' Love" to "5920b825-4181-4a17-beeb-9918b0ff7a30",
            "Comedy" to "4d32cc48-9f00-4cca-9b5a-a839f0764984",
            "Crime" to "5ca48985-9a9d-4bd8-be29-80dc0303db72",
            "Drama" to "b9af3a63-f058-46de-a9a0-e0c13906197a",
            "Fantasy" to "cdc58593-87dd-415e-bbc0-2ec27bf404cc",
            "Girls' Love" to "a3c67850-4684-404e-9b7f-c69850ee5da6",
            "Historical" to "33771934-028e-4cb3-8744-691e866a923e",
            "Horror" to "cdad7e68-1419-41dd-bdce-27753074a640",
            "Isekai" to "ace04997-f6bd-436e-b261-779182193d3d",
            "Magical Girls" to "81c836c9-914a-4eca-981a-560dad663e73",
            "Mecha" to "50880a9d-5440-4732-9afb-8f457127e836",
            "Medical" to "c8cbe35b-1b2b-4a3f-9c37-db84c4514856",
            "Mystery" to "ee968100-4191-4968-93d3-f82d72be7e46",
            "Philosophical" to "b1e97889-25b4-4258-b28b-cd7f4d28ea9b",
            "Psychological" to "3b60b75c-a2d7-4860-ab56-05f391bb889c",
            "Romance" to "423e2eae-a7a2-4a8b-ac03-a8351462d71d",
            "Sci-Fi" to "256c8bd9-4904-4360-bf4f-508a76d67183",
            "Slice of Life" to "e5301a23-ebd9-49dd-a0cb-2add944c7fe9",
            "Sports" to "69964a64-2f90-4d33-beeb-f3ed2875eb4c",
            "Superhero" to "7064a261-a137-4d3a-8848-2d385de3a99c",
            "Thriller" to "07251805-a27e-4d59-b488-f0bfbec15168",
            "Tragedy" to "f8f62932-27da-4fe4-8ee1-6779a8c5edba",
            "Wuxia" to "acc803a4-c95a-4c22-86fc-eb6b582d82a2",
            // theme
            "Aliens" to "e64f6742-c834-471d-8d72-dd51fc02b835",
            "Animals" to "3de8c75d-8ee3-48ff-98ee-e20a65c86451",
            "Cooking" to "ea2bc92d-1c26-4930-9b7c-d5c0dc1b6869",
            "Crossdressing" to "9ab53f92-3eed-4e9b-903a-917c86035ee3",
            "Delinquents" to "da2d50ca-3018-4cc0-ac7a-6b7d472a29ea",
            "Demons" to "39730448-9a5f-48a2-85b0-a70db87b1233",
            "Genderswap" to "2bd2e8d0-f146-434a-9b51-fc9ff2c5fe6a",
            "Ghosts" to "3bb26d85-09d5-4d2e-880c-c34b974339e9",
            "Gyaru" to "fad12b5e-68ba-460e-b933-9ae8318f5b65",
            "Harem" to "aafb99c1-7f60-43fa-b75f-fc9502ce29c7",
            "Incest" to "5bd0e105-4481-44ca-b6e7-7544da56b1a3",
            "Loli" to "2d1f5d56-a1e5-4d0d-a961-2193588b08ec",
            "Mafia" to "85daba54-a71c-4554-8a28-9901a8b0afad",
            "Magic" to "a1f53773-c69a-4ce5-8cab-fffcd90b1565",
            "Mahjong" to "cb562697-929f-4d28-9d66-6d3995bf2592",
            "Martial Arts" to "799c202e-7daa-44eb-9cf7-8a3c0441531e",
            "Military" to "ac72833b-c4e9-4878-b9db-6c8a4a99444a",
            "Monster Girls" to "dd1f77c5-dea9-4e2b-97ae-224af09caf99",
            "Monsters" to "36fd93ea-e8b8-445e-b836-358f02b3d33d",
            "Music" to "f42fbf9e-188a-447b-9fdc-f19dc1e4d685",
            "Ninja" to "489dd859-9b61-4c37-af75-5b18e88daafc",
            "Office Workers" to "92d6d951-ca5e-429c-ac78-451071cbf064",
            "Police" to "df33b754-73a3-4c54-80e6-1a74a8058539",
            "Post-Apocalyptic" to "9467335a-1b83-4497-9231-765337a00b96",
            "Reincarnation" to "0bc90acb-ccc1-44ca-a34a-b9f3a73259d0",
            "Reverse Harem" to "65761a2a-415e-47f3-bef2-a9dababba7a6",
            "Samurai" to "81183756-1453-4c81-aa9e-f6e1b63be016",
            "School Life" to "caaa44eb-cd40-4177-b930-79d3ef2afe87",
            "Shota" to "ddefd648-5140-4e5f-ba18-4eca4071d19b",
            "Supernatural" to "eabc5b4c-6aff-42f3-b657-3e90cbd00b75",
            "Survival" to "5fff9cde-849c-4d78-aab0-0d52b2ee1d25",
            "Time Travel" to "292e862b-2d17-4062-90a2-0356caa4ae27",
            "Traditional Games" to "31932a7e-5b8e-49a6-9f12-2afa39dc544c",
            "Vampires" to "d7d1730f-6eb0-4ba6-9437-602cac38664c",
            "Video Games" to "9438db5a-7e2a-4ac0-b39e-e0d95a34b8a8",
            "Villainess" to "d14322ac-4d6f-4e9b-afd9-629d5f4d8a41",
            "Virtual Reality" to "8c86611e-fab7-4986-9dec-d1a2f44acdd5",
            "Zombies" to "631ef465-9aba-4afb-b0fc-ea10efe274a8",
        )
    }
}
