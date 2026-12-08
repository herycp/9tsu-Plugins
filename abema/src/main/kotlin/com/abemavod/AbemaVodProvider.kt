package com.abemavod

import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class AbemaVodProvider : MainAPI() {
    override var mainUrl = "https://abema.tv"
    override var name = "Abema VOD"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Anime)

    private val apiBase = "https://api.abema.io"
    private val vodCdnBase = "https://vod-abematv.akamaized.net"
    private val dsVodCdnBase = "https://ds-vod-abematv.akamaized.net"
    private val clearKeyUuid = UUID.fromString("e2719d58-a985-b3c9-781a-b030af78d30e")
    private val TAG = "AbemaVodProvider"

    private val mapper = ObjectMapper()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val defaultKidRegex = Regex("""default_KID="([^"]+)"""")
    private val hlsTicketRegex = Regex("""URI="abematv-license://([^"]+)"""")
    private val enableDrmReflection = false

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "application/json",
        "Origin" to "https://abema.tv",
        "Referer" to "https://abema.tv/",
    )

    // --- PROXY HLS ---
    @Volatile private var proxyServer: ServerSocket? = null
    @Volatile private var proxyPort: Int = -1
    private val executor = Executors.newCachedThreadPool()
    private val decryptedKeyCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
                size > 128
        }
    )
    private val keyDecryptLock = Any()
    private data class SessionEntry(val ticket: String, val createdAtMs: Long)
    private val sessionEntries = ConcurrentHashMap<String, SessionEntry>()
    private val sessionTtlMs = 30 * 60 * 1000L

    // --- PAGINASI STATE ---
    private val genreIdMap = ConcurrentHashMap<String, String>()
    private val genreNextCursor = ConcurrentHashMap<String, String>()

    // ============================================================
    //  LOGGING HELPERS
    // ============================================================
    private fun pv(s: String?, n: Int = 40): String {
        if (s == null) return "null"
        return if (s.length <= n) "$s (len=${s.length})" else "${s.take(n)}... (len=${s.length})"
    }

    private fun hx(b: ByteArray?, maxBytes: Int = 32): String {
        if (b == null) return "null"
        val take = minOf(b.size, maxBytes)
        val hex = AbemaAuthCrypto.bytesToHex(b.copyOfRange(0, take))
        return if (b.size <= maxBytes) "$hex (${b.size}b)" else "$hex... (${b.size}b)"
    }

    private fun maskSecret(s: String?, keep: Int = 6): String {
        if (s.isNullOrBlank()) return "null/empty"
        if (s.length <= keep * 2) return "***"
        return "${s.take(keep)}…${s.takeLast(keep)} (len=${s.length})"
    }

    private fun inspectDrmLinkProperties(link: ExtractorLink) {
        if (!enableDrmReflection) return
        try {
            val cls: Class<*> = link.javaClass
            val getterNames = listOf(
                "getLicenseUrl",
                "getUuid",
                "getKid",
                "getKey",
                "getKty",
                "getKeyRequestParameters",
            )
            for (gName in getterNames) {
                val method = runCatching { cls.getMethod(gName) }.getOrNull() ?: continue
                val valObj = runCatching { method.invoke(link) }.getOrElse { "ERR:${it.message}" }
                Log.d(TAG, "  [DRM_CHECK] $gName() -> ${pv(valObj?.toString(), 120)}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "  [DRM_CHECK] gagal inspeksi properti link: ${e.message}")
        }
    }

    // ============================================================

    override val mainPage: List<MainPageData> = runBlocking(Dispatchers.IO) {
        try {
            val token = AbemaAuthCrypto.ensureUserToken()
            val resp = app.get(
                "$apiBase/v1/video/genres",
                params = mapOf(
                    "subscriptionType" to "basic",
                    "device" to "web",
                    "genreStructured" to "true",
                ),
                headers = defaultHeaders + ("Authorization" to "bearer $token"),
                timeout = 15,
            ).parsedSafe<GenresResponse>()

            resp?.genres?.mapNotNull { genre ->
                val id = genre.id?.trim().orEmpty()
                val gName = genre.name?.trim().orEmpty()
                if (id.isEmpty() || gName.isEmpty()) return@mapNotNull null
                genreIdMap[gName] = id
                MainPageData(gName, id)
            } ?: emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "[MAIN] Gagal memuat mainPage: ${e.message}", e)
            emptyList()
        }
    }

    // --- Data Classes ---
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ThumbComponent(
        @JsonProperty("urlPrefix") val urlPrefix: String? = null,
        @JsonProperty("filename") val filename: String? = null,
        @JsonProperty("query") val query: String? = null,
    ) {
        fun toUrl(): String? {
            val prefix = urlPrefix?.trim().orEmpty().trimEnd('/')
            val file = filename?.trim().orEmpty().trimStart('/')
            if (prefix.isEmpty() || file.isEmpty()) return null
            val q = query?.trim().orEmpty().trimStart('?')
            return if (q.isNotEmpty()) "$prefix/$file?$q" else "$prefix/$file"
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GenreItem(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GenresResponse(
        @JsonProperty("genres") val genres: List<GenreItem> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Paging(@JsonProperty("next") val next: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class CardItem(
        @JsonProperty("seriesId") val seriesId: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("thumbComponent") val thumbComponent: ThumbComponent? = null,
        @JsonProperty("thumbPortraitComponent") val thumbPortraitComponent: ThumbComponent? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class FeatureCardsResponse(
        @JsonProperty("cards") val cards: List<CardItem> = emptyList(),
        @JsonProperty("paging") val paging: Paging? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class EpisodeGroupItem(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SeasonItem(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("sequence") val sequence: Int? = null,
        @JsonProperty("episodeGroups") val episodeGroups: List<EpisodeGroupItem> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ContentListSeriesResponse(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("content") val content: String? = null,
        @JsonProperty("thumbComponent") val thumbComponent: ThumbComponent? = null,
        @JsonProperty("thumbPortraitComponent") val thumbPortraitComponent: ThumbComponent? = null,
        @JsonProperty("seasons") val seasons: List<SeasonItem> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class TermItem(@JsonProperty("onDemandType") val onDemandType: Int? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class EpisodeMetaItem(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("content") val content: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class VideoMetaItem(@JsonProperty("terms") val terms: List<TermItem> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ProgramEntry(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("episode") val episode: EpisodeMetaItem? = null,
        @JsonProperty("video") val video: VideoMetaItem? = null,
        @JsonProperty("terms") val terms: List<TermItem> = emptyList(),
        @JsonProperty("thumbComponent") val thumbComponent: ThumbComponent? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SeriesProgramsResponse(
        @JsonProperty("programs") val programs: List<ProgramEntry> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class EpisodeGroupContentsResponse(
        @JsonProperty("episodeGroupContents") val episodeGroupContents: List<ProgramEntry> = emptyList(),
    )

    private suspend fun authorizedApiHeaders(forceRefresh: Boolean = false): Map<String, String> {
        val token = runCatching { AbemaAuthCrypto.ensureUserToken(forceNew = forceRefresh) }.getOrNull()
        return if (!token.isNullOrBlank()) {
            defaultHeaders + ("Authorization" to "bearer $token")
        } else {
            defaultHeaders
        }
    }

    private suspend fun fetchGenreCards(
        genreId: String,
        headers: Map<String, String>,
        limit: Int = 10,
        startCursor: String? = null,
    ): Pair<List<CardItem>, String?> {
        val allCards = ArrayList<CardItem>(limit)
        var next: String? = startCursor
        var finished = false
        val pageLimit = limit.coerceAtLeast(1).toString()

        while (!finished && allCards.size < limit) {
            val params = HashMap<String, String>(4).apply {
                put("limit", pageLimit)
                put("onlyFree", "false")
                put("device", "web")
                next?.let { put("next", it) }
            }

            val resp = runCatching {
                app.get(
                    "$apiBase/v1/video/featureGenres/$genreId/cards",
                    params = params,
                    headers = headers,
                    timeout = 15,
                ).parsedSafe<FeatureCardsResponse>()
            }.onFailure {
                Log.w(TAG, "[GENRE] fetch gagal: ${it.message}")
            }.getOrNull()

            val cards = resp?.cards.orEmpty()
            if (cards.isEmpty()) {
                finished = true
                next = null
            } else {
                allCards.addAll(cards)
                val n = resp?.paging?.next
                if (n.isNullOrBlank() || n == next || allCards.size >= limit) {
                    finished = true
                    next = n
                } else {
                    next = n
                }
            }
        }
        return Pair(allCards.take(limit), next)
    }

    private fun cardsToSearchItems(cards: List<CardItem>): List<SearchResponse> =
        cards.mapNotNull { card ->
            val sid = card.seriesId?.trim().orEmpty()
            val title = card.title?.trim().orEmpty()
            if (sid.isEmpty() || title.isEmpty()) return@mapNotNull null
            newMovieSearchResponse(
                name = title,
                url = "$mainUrl/video/title/$sid",
                type = TvType.TvSeries,
            ) {
                this.posterUrl = card.thumbPortraitComponent?.toUrl() ?: card.thumbComponent?.toUrl()
            }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val headers = authorizedApiHeaders()
        val sections = ArrayList<HomePageList>()

        if (request.name.isNullOrBlank()) {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)

            val genresResp = runCatching {
                app.get(
                    "$apiBase/v1/video/genres",
                    params = mapOf(
                        "subscriptionType" to "basic",
                        "device" to "web",
                        "genreStructured" to "true",
                    ),
                    headers = headers,
                    timeout = 15,
                ).parsedSafe<GenresResponse>()
            }.onFailure { Log.w(TAG, "[MAIN] gagal fetch genres: ${it.message}") }.getOrNull()

            for (genre in genresResp?.genres.orEmpty()) {
                val gid = genre.id?.trim().orEmpty()
                val gname = genre.name?.trim().orEmpty()
                if (gid.isEmpty() || gname.isEmpty()) continue

                genreIdMap[gname] = gid
                val cacheKey = "$gid|$gname"
                val (cards, nextCursor) = fetchGenreCards(gid, headers, limit = 10, startCursor = null)
                genreNextCursor[cacheKey] = nextCursor ?: ""

                val searchItems = cardsToSearchItems(cards)
                if (searchItems.isNotEmpty()) {
                    sections.add(HomePageList(name = gname, list = searchItems, isHorizontalImages = false))
                }
            }
            return newHomePageResponse(list = sections, hasNext = false)
        }

        val genreName = request.name
        val genreId = request.data?.takeIf { it.isNotBlank() }
            ?: genreIdMap[genreName]
            ?: return newHomePageResponse(emptyList(), hasNext = false)
        genreIdMap[genreName] = genreId

        val cacheKey = "$genreId|$genreName"
        val cursor = if (page == 1) null else genreNextCursor[cacheKey]?.takeIf { it.isNotEmpty() }
        if (page > 1 && cursor == null) {
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        val (cards, nextCursor) = fetchGenreCards(genreId, headers, limit = 10, startCursor = cursor)
        genreNextCursor[cacheKey] = nextCursor ?: ""

        val searchItems = cardsToSearchItems(cards)
        val hasNext = !nextCursor.isNullOrBlank() && searchItems.isNotEmpty()
        if (searchItems.isNotEmpty()) {
            sections.add(HomePageList(name = genreName, list = searchItems, isHorizontalImages = false))
        }
        return newHomePageResponse(list = sections, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val headers = authorizedApiHeaders()

        val rawJson = runCatching {
            app.get(
                "$apiBase/v1/search/modules",
                params = mapOf("query" to q, "device" to "WEB", "itemLimit" to "20"),
                headers = headers,
                timeout = 15,
            ).text
        }.onFailure { Log.w(TAG, "[SEARCH] request gagal: ${it.message}") }.getOrNull()

        if (rawJson.isNullOrBlank()) return emptyList()

        val results = ArrayList<SearchResponse>()
        try {
            val rootNode = mapper.readTree(rawJson)
            val modules = rootNode.get("modules")
            if (modules != null && modules.isArray) {
                for (module in modules) {
                    if (module.get("id")?.asText() != "package") continue
                    val resultsNode = module.get("items")?.get("content")?.get("results") ?: continue
                    if (!resultsNode.isArray) continue
                    for (result in resultsNode) {
                        val contentData = result.get("contentData") ?: continue
                        if (contentData.has("videoSeries")) {
                            val vs = contentData.get("videoSeries")
                            val title = vs.get("title")?.asText() ?: "Unknown"
                            val seriesId = result.get("contentId")?.asText() ?: ""
                            val poster = parseThumbNode(vs.get("thumbnailPortrait"))
                            if (seriesId.isNotEmpty()) {
                                results.add(
                                    newMovieSearchResponse(
                                        name = title,
                                        url = "$mainUrl/video/title/$seriesId",
                                        type = TvType.TvSeries,
                                    ) { this.posterUrl = poster }
                                )
                            }
                        } else if (contentData.has("videoSeason")) {
                            val vs = contentData.get("videoSeason")
                            val title = vs.get("title")?.asText() ?: "Unknown"
                            val seriesId = vs.get("seriesId")?.asText() ?: ""
                            val contentId = result.get("contentId")?.asText() ?: ""
                            val poster = parseThumbNode(vs.get("thumbnailPortrait"))
                            if (seriesId.isNotEmpty() && contentId.isNotEmpty()) {
                                results.add(
                                    newMovieSearchResponse(
                                        name = title,
                                        url = "$mainUrl/video/title/$seriesId/$contentId",
                                        type = TvType.TvSeries,
                                    ) { this.posterUrl = poster }
                                )
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "[SEARCH] Error JSON: ${e.message}", e)
        }
        return results.distinctBy { it.url }
    }

    private fun parseThumbNode(node: com.fasterxml.jackson.databind.JsonNode?): String? {
        if (node == null) return null
        val prefix = node.get("urlPrefix")?.asText() ?: return null
        val filename = node.get("filename")?.asText() ?: return null
        val query = node.get("query")?.asText() ?: ""
        return if (query.isNotEmpty()) "$prefix/$filename?$query" else "$prefix/$filename"
    }

    private fun ProgramEntry.isFreeVod(): Boolean {
        val termsList = if (video != null && video.terms.isNotEmpty()) video.terms else terms
        return termsList.any { it.onDemandType == 3 }
    }

    private fun entriesToEpisodes(
        entries: List<ProgramEntry>,
        seasonSeq: Int,
        groupPrefix: String?,
        startIndex: Int,
    ): List<Episode> {
        val list = ArrayList<Episode>(entries.size)
        var epNum = startIndex
        for (entry in entries) {
            if (!entry.isFreeVod()) continue
            val epId = entry.id?.trim().orEmpty()
            if (epId.isEmpty()) continue
            val epTitle = entry.episode?.title?.takeIf { it.isNotBlank() } ?: "Episode $epNum"
            val finalTitle = if (!groupPrefix.isNullOrBlank()) "$groupPrefix - $epTitle" else epTitle
            list.add(
                newEpisode("$mainUrl/video/episode/$epId") {
                    this.name = finalTitle
                    this.season = seasonSeq
                    this.episode = epNum
                    this.description = entry.episode?.content
                    this.posterUrl = entry.thumbComponent?.toUrl()
                }
            )
            epNum++
        }
        return list
    }

    override suspend fun load(url: String): LoadResponse = coroutineScope {
        val seriesId = url.substringAfter("/video/title/").substringBefore("?").substringBefore("/").trim()
        val headers = authorizedApiHeaders()

        val seriesInfo = runCatching {
            app.get(
                "$apiBase/v1/contentlist/series/$seriesId",
                params = mapOf("includes" to "liveEvent.slot"),
                headers = headers,
                timeout = 15,
            ).parsedSafe<ContentListSeriesResponse>()
        }.onFailure { Log.w(TAG, "[LOAD] fetch series gagal: ${it.message}") }.getOrNull()

        val title = seriesInfo?.title?.takeIf { it.isNotBlank() } ?: seriesId
        val posterLandscape = seriesInfo?.thumbComponent?.toUrl() ?: seriesInfo?.thumbPortraitComponent?.toUrl()

        val episodes = ArrayList<Episode>()
        val seasons = seriesInfo?.seasons.orEmpty()
        val semaphore = Semaphore(4)

        if (seasons.isNotEmpty()) {
            data class FetchTask(
                val order: Int,
                val seasonSeq: Int,
                val groupName: String?,
                val loader: suspend () -> List<ProgramEntry>,
            )

            val tasks = ArrayList<FetchTask>()
            var taskOrder = 0

            for (season in seasons) {
                val sid = season.id?.trim().orEmpty()
                if (sid.isEmpty()) continue
                val seasonSeq = season.sequence ?: 1
                val groups = season.episodeGroups.orEmpty()

                if (groups.isNotEmpty()) {
                    for (grp in groups) {
                        val gid = grp.id?.trim().orEmpty()
                        if (gid.isEmpty()) continue
                        tasks.add(
                            FetchTask(taskOrder++, seasonSeq, grp.name) {
                                app.get(
                                    "$apiBase/v1/contentlist/episodeGroups/$gid/contents",
                                    params = mapOf(
                                        "seasonId" to sid,
                                        "limit" to "150",
                                        "includes" to "liveEvent.slot",
                                        "offset" to "0",
                                    ),
                                    headers = headers,
                                    timeout = 15,
                                ).parsedSafe<EpisodeGroupContentsResponse>()?.episodeGroupContents.orEmpty()
                            }
                        )
                    }
                } else {
                    tasks.add(
                        FetchTask(taskOrder++, seasonSeq, null) {
                            app.get(
                                "$apiBase/v1/video/series/$seriesId/programs",
                                params = mapOf(
                                    "seasonId" to sid,
                                    "limit" to "150",
                                    "order" to "seq",
                                    "offset" to "0",
                                ),
                                headers = headers,
                                timeout = 15,
                            ).parsedSafe<SeriesProgramsResponse>()?.programs.orEmpty()
                        }
                    )
                }
            }

            val fetched = tasks.map { task ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val entries = runCatching { task.loader() }.getOrElse { emptyList() }
                        Triple(task.order, task.seasonSeq, task.groupName) to entries
                    }
                }
            }.awaitAll().sortedBy { it.first.first }

            var epCounter = 1
            for ((meta, entries) in fetched) {
                val created = entriesToEpisodes(entries, meta.second, meta.third, epCounter)
                episodes.addAll(created)
                epCounter += created.size
            }
        } else {
            val progResp = runCatching {
                app.get(
                    "$apiBase/v1/video/series/$seriesId/programs",
                    params = mapOf("limit" to "150", "order" to "seq", "offset" to "0"),
                    headers = headers,
                    timeout = 15,
                ).parsedSafe<SeriesProgramsResponse>()
            }.onFailure { Log.w(TAG, "[LOAD] fallback programs gagal: ${it.message}") }.getOrNull()

            episodes.addAll(entriesToEpisodes(progResp?.programs.orEmpty(), 1, null, 1))
        }

        newTvSeriesLoadResponse(
            name = title,
            url = "$mainUrl/video/title/$seriesId",
            type = TvType.TvSeries,
            episodes = episodes,
        ) {
            this.plot = seriesInfo?.content
            this.posterUrl = posterLandscape
            this.showStatus = ShowStatus.Completed
        }
    }

    private suspend fun fetchMpdWithKid(
        episodeId: String,
        headers: Map<String, String>,
    ): Pair<String, String?>? {
        val candidates = listOf(
            "$vodCdnBase/program/$episodeId/manifest.mpd",
            "$dsVodCdnBase/program/$episodeId/manifest.mpd",
        )
        for (mpdUrl in candidates) {
            val mpdResp = runCatching { app.get(mpdUrl, headers = headers, timeout = 15).text }.getOrNull()
            if (mpdResp.isNullOrBlank()) continue
            val kidMatch = defaultKidRegex.find(mpdResp)
            if (kidMatch != null) {
                return mpdUrl to kidMatch.groupValues[1].trim()
            }
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodeId = data.substringAfter("/video/episode/").substringBefore("?").substringBefore("/").trim()
        if (episodeId.isEmpty()) {
            Log.e(TAG, "[LINKS] episodeId kosong")
            return false
        }

        val headers = authorizedApiHeaders()
        var emittedAny = false

        // ============================================================
        //  OPSI 1: DASH CLEARKEY (C.CLEARKEY_UUID + LocalMediaDrmCallback)
        // ============================================================
        try {
            val mpdResult = fetchMpdWithKid(episodeId, headers)
            val mpdUrl = mpdResult?.first ?: "$vodCdnBase/program/$episodeId/manifest.mpd"
            val rawDefaultKid = mpdResult?.second

            if (!rawDefaultKid.isNullOrBlank()) {
                val kidStr = rawDefaultKid.replace("-", "")
                if (kidStr.length == 32) {
                    val kidB64 = AbemaAuthCrypto.kidToBase64Url(rawDefaultKid)
                    val mediaToken = AbemaAuthCrypto.getMediaToken()
                    val licenseUrl =
                        "https://license.p-c3-e.abema-tv.com/abematv-dash?t=$mediaToken&cid=$episodeId&ct=program"
                    val jsonPayload = mapper.writeValueAsString(
                        mapOf("kids" to listOf(kidB64), "type" to "temporary")
                    )

                    val licenseHeaders = headers + mapOf(
                        "Content-Type" to "application/json",
                        "Accept" to "application/json",
                    )

                    val licResp = app.post(
                        licenseUrl,
                        headers = licenseHeaders,
                        requestBody = jsonPayload.toRequestBody(jsonMediaType),
                        timeout = 15,
                    )

                    val rootNode = mapper.readTree(licResp.text)
                    val keysNode = rootNode.get("keys")
                    if (keysNode != null && keysNode.isArray && keysNode.size() > 0) {
                        val keyObj = keysNode.get(0)
                        val kVal = keyObj.get("k")?.asText().orEmpty()
                        val serverKidRaw = keyObj.get("kid")?.asText().orEmpty()

                        val rawRespKid = serverKidRaw.ifBlank { kidB64 }
                        val kidB64Url = AbemaAuthCrypto.kidToBase64Url(rawRespKid)

                        val keyB64Url: String? = if (kVal.count { it == '.' } >= 2) {
                            val parts = kVal.split(".")
                            val kSlice = parts[0]
                            val ySlice = parts[1]
                            val hashIv = parts.last()

                            AbemaAuthCrypto.ensureUserToken(forceNew = false)
                            val memberId = AbemaAuthCrypto.getMemberId()

                            if (memberId.isNullOrBlank()) {
                                Log.w(TAG, "[DASH] memberId kosong — tidak bisa derive key")
                                null
                            } else {
                                val kSliceRaw = AbemaAuthCrypto.decodeBase58(kSlice)
                                val idCandidates = linkedSetOf(
                                    "kidB64" to kidB64,
                                    "kidB64Url" to kidB64Url,
                                    "serverKidRaw" to serverKidRaw,
                                    "kidClean" to kidStr,
                                    "episodeId" to episodeId,
                                )

                                var resolved: String? = null
                                for ((candLabel, candId) in idCandidates) {
                                    if (candId.isBlank()) continue
                                    val derivedY = runCatching {
                                        AbemaAuthCrypto.getYKey(candId, memberId, ySlice)
                                    }.getOrNull() ?: continue

                                    val rawDec = runCatching {
                                        AbemaAuthCrypto.aesDecryptBytes(hashIv, derivedY, kSliceRaw)
                                    }.getOrNull() ?: continue

                                    val normalized = AbemaAuthCrypto.normalizeKeyToB64Url(rawDec, candLabel)
                                    if (!normalized.isNullOrBlank()) {
                                        resolved = normalized
                                        break
                                    }
                                }
                                resolved
                            }
                        } else if (kVal.isNotBlank()) {
                            AbemaAuthCrypto.normalizeToB64UrlString(kVal)
                        } else {
                            null
                        }

                        if (!keyB64Url.isNullOrBlank()) {
                            val keyBytes = runCatching {
                                Base64.getUrlDecoder().decode(
                                    keyB64Url.padEnd(((keyB64Url.length + 3) / 4) * 4, '=')
                                )
                            }.getOrNull()

                            if (keyBytes != null && keyBytes.size == 16) {
                                val drmLink = newDrmExtractorLink(
                                    source = this.name,
                                    name = "${this.name} DASH",
                                    url = mpdUrl,
                                    type = ExtractorLinkType.DASH,
                                    uuid = clearKeyUuid,
                                ) {
                                    this.kid = kidB64Url
                                    this.key = keyB64Url
                                    this.kty = "oct"
                                    this.keyRequestParameters = hashMapOf()
                                    this.headers = headers
                                    this.referer = "$mainUrl/"
                                    this.quality = Qualities.Unknown.value
                                }
                                inspectDrmLinkProperties(drmLink)
                                callback(drmLink)
                                emittedAny = true
                                Log.i(TAG, "[DASH] ✅ DASH option emitted")
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "[DASH] ❌ Exception ${e.javaClass.simpleName}: ${e.message}", e)
        }

        // ============================================================
        //  OPSI 2: HLS PROXY (DIPROSES JUGA SEBAGAI OPTION PLAYBACK)
        // ============================================================
        ensureProxyStarted()
        val port = proxyPort
        if (port != -1) {
            val originalPlaylistUrl = "$vodCdnBase/program/$episodeId/playlist.m3u8"
            val encodedUrl = URLEncoder.encode(originalPlaylistUrl, "UTF-8")
            val proxyUrl = "http://127.0.0.1:$port/playlist?url=$encodedUrl"

            callback(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} HLS (Proxy)",
                    url = proxyUrl,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = headers
                    this.quality = Qualities.Unknown.value
                }
            )
            emittedAny = true
            Log.i(TAG, "[HLS] ✅ HLS option emitted")
        } else {
            Log.e(TAG, "[HLS] proxy gagal start")
        }

        return emittedAny
    }

    // ============================================================
    //  PROXY HLS
    // ============================================================
    fun closeProxy() {
        synchronized(this) {
            val currentServer = proxyServer
            proxyServer = null
            proxyPort = -1
            runCatching { currentServer?.close() }
        }
    }

    private fun extractQueryParam(path: String, key: String): String {
        val qIdx = path.indexOf('?')
        if (qIdx == -1) return ""
        val query = path.substring(qIdx + 1)
        for (pair in query.split('&')) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx > 0 && pair.substring(0, eqIdx) == key) {
                return URLDecoder.decode(pair.substring(eqIdx + 1), "UTF-8")
            }
        }
        return ""
    }

    private fun isSafeForwardedHeader(name: String): Boolean {
        val lower = name.lowercase()
        return lower in setOf(
            "content-type",
            "cache-control",
            "accept-ranges",
            "content-range",
            "etag",
            "last-modified",
        )
    }

    private fun ensureProxyStarted() {
        synchronized(this) {
            if (proxyServer != null && proxyPort != -1) return
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress("127.0.0.1", 0))
                val boundPort = server.localPort
                proxyPort = boundPort
                proxyServer = server
                Log.i(TAG, "[PROXY] ✅ listening di 127.0.0.1:$boundPort")

                thread(isDaemon = true, name = "AbemaHlsProxyAccept") {
                    while (proxyServer === server && !server.isClosed) {
                        try {
                            val client = server.accept()
                            executor.execute {
                                client.use { sock ->
                                    try {
                                        sock.soTimeout = 12000
                                        val input = sock.getInputStream().bufferedReader()
                                        val requestLine = input.readLine() ?: return@execute
                                        val parts = requestLine.split(" ")
                                        val method = parts.getOrElse(0) { "GET" }
                                        val path = parts.getOrElse(1) { "/" }
                                        val output = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)

                                        var line = input.readLine()
                                        while (line != null && line.isNotEmpty()) line = input.readLine()

                                        when {
                                            path.startsWith("/playlist") -> {
                                                val targetUrl = extractQueryParam(path, "url")
                                                if (targetUrl.isBlank()) {
                                                    output.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray())
                                                    output.flush()
                                                    return@execute
                                                }

                                                val authHeader = AbemaAuthCrypto.getCachedUserBearerHeader()
                                                    ?: runBlocking(Dispatchers.IO) { AbemaAuthCrypto.getUserBearerHeader() }.orEmpty()

                                                val conn = URL(targetUrl).openConnection() as HttpURLConnection
                                                val text = try {
                                                    conn.connectTimeout = 10000
                                                    conn.readTimeout = 15000
                                                    conn.setRequestProperty("User-Agent", defaultHeaders["User-Agent"])
                                                    if (authHeader.isNotBlank()) {
                                                        conn.setRequestProperty("Authorization", authHeader)
                                                    }
                                                    conn.inputStream.bufferedReader().use { it.readText() }
                                                } finally {
                                                    conn.disconnect()
                                                }

                                                val baseUrl = URL(targetUrl)
                                                val rewritten = StringBuilder(text.length + 256)
                                                var isNextVariant = false
                                                val nowMs = System.currentTimeMillis()
                                                pruneExpiredSessions(nowMs)

                                                for (l in text.lineSequence()) {
                                                    if (l.startsWith("#EXT-X-KEY")) {
                                                        val ticket = hlsTicketRegex.find(l)?.groupValues?.get(1)
                                                        if (ticket != null) {
                                                            synchronized(keyDecryptLock) {
                                                                if (!decryptedKeyCache.containsKey(ticket)) {
                                                                    val decrypted = runBlocking(Dispatchers.IO) {
                                                                        AbemaAuthCrypto.decryptLicenseKey(ticket)
                                                                    }
                                                                    decryptedKeyCache[ticket] = decrypted
                                                                }
                                                            }
                                                            val sessionId = UUID.randomUUID().toString()
                                                            sessionEntries[sessionId] = SessionEntry(ticket, nowMs)
                                                            val newLine = l.replace(
                                                                hlsTicketRegex,
                                                                """URI="http://127.0.0.1:$boundPort/key/$sessionId"""",
                                                            )
                                                            rewritten.append(newLine).append('\n')
                                                        } else {
                                                            rewritten.append(l).append('\n')
                                                        }
                                                    } else if (isNextVariant) {
                                                        val trimmed = l.trim()
                                                        if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                                                            val absoluteUrl = URL(baseUrl, trimmed).toString()
                                                            val encoded = URLEncoder.encode(absoluteUrl, "UTF-8")
                                                            rewritten.append("http://127.0.0.1:$boundPort/playlist?url=$encoded\n")
                                                            isNextVariant = false
                                                        } else {
                                                            rewritten.append(l).append('\n')
                                                        }
                                                    } else if (l.startsWith("#EXT-X-STREAM-INF")) {
                                                        rewritten.append(l).append('\n')
                                                        isNextVariant = true
                                                    } else if (!l.startsWith("#") && l.trim().isNotEmpty()) {
                                                        val absoluteUrl = URL(baseUrl, l.trim()).toString()
                                                        val encoded = URLEncoder.encode(absoluteUrl, "UTF-8")
                                                        rewritten.append("http://127.0.0.1:$boundPort/segment?url=$encoded\n")
                                                    } else {
                                                        rewritten.append(l).append('\n')
                                                    }
                                                }

                                                val responseBytes = rewritten.toString().toByteArray()
                                                output.write(
                                                    "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${responseBytes.size}\r\nAccess-Control-Allow-Origin: *\r\n\r\n".toByteArray()
                                                )
                                                if (method == "GET") output.write(responseBytes)
                                                output.flush()
                                            }
                                            path.startsWith("/key/") -> {
                                                val id = path.removePrefix("/key/").substringBefore('?').substringBefore('&')
                                                val entry = sessionEntries[id]
                                                if (entry != null) {
                                                    val keyBytes = synchronized(keyDecryptLock) {
                                                        decryptedKeyCache.getOrPut(entry.ticket) {
                                                            runBlocking(Dispatchers.IO) {
                                                                AbemaAuthCrypto.decryptLicenseKey(entry.ticket)
                                                            }
                                                        }
                                                    }
                                                    output.write(
                                                        "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${keyBytes.size}\r\nAccess-Control-Allow-Origin: *\r\n\r\n".toByteArray()
                                                    )
                                                    if (method == "GET") output.write(keyBytes)
                                                } else {
                                                    output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                                                }
                                                output.flush()
                                            }
                                            path.startsWith("/segment") -> {
                                                val targetUrl = extractQueryParam(path, "url")
                                                if (targetUrl.isBlank()) {
                                                    output.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray())
                                                    output.flush()
                                                    return@execute
                                                }

                                                val conn = URL(targetUrl).openConnection() as HttpURLConnection
                                                try {
                                                    conn.connectTimeout = 10000
                                                    conn.readTimeout = 15000
                                                    conn.setRequestProperty("User-Agent", defaultHeaders["User-Agent"])

                                                    val code = conn.responseCode
                                                    val bodyBytes = if (method == "GET" && code == 200) {
                                                        conn.inputStream.use { it.readBytes() }
                                                    } else {
                                                        ByteArray(0)
                                                    }

                                                    output.write("HTTP/1.1 $code ${conn.responseMessage ?: "OK"}\r\n".toByteArray())
                                                    conn.headerFields.forEach { (k, v) ->
                                                        if (k != null && isSafeForwardedHeader(k)) {
                                                            v?.forEach { output.write("$k: $it\r\n".toByteArray()) }
                                                        }
                                                    }
                                                    if (method == "GET" && code == 200) {
                                                        output.write("Content-Length: ${bodyBytes.size}\r\n".toByteArray())
                                                    }
                                                    output.write("Access-Control-Allow-Origin: *\r\n\r\n".toByteArray())

                                                    if (bodyBytes.isNotEmpty()) {
                                                        output.write(bodyBytes)
                                                    }
                                                    output.flush()
                                                } finally {
                                                    conn.disconnect()
                                                }
                                            }
                                            else -> {
                                                output.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray())
                                                output.flush()
                                            }
                                        }
                                    } catch (_: SocketException) {
                                    } catch (e: Exception) {
                                        Log.e(TAG, "[PROXY] error: ${e.message}", e)
                                    }
                                }
                            }
                        } catch (_: SocketException) {
                            break
                        } catch (e: Exception) {
                            if (proxyServer == null || server.isClosed) break
                            Log.e(TAG, "[PROXY] accept loop error: ${e.message}")
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "[PROXY] gagal start: ${e.message}", e)
            }
        }
    }

    private fun pruneExpiredSessions(nowMs: Long = System.currentTimeMillis()) {
        val iterator = sessionEntries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value.createdAtMs > sessionTtlMs) {
                iterator.remove()
            }
        }
    }
}