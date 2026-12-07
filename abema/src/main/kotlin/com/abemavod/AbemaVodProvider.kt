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
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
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
    private val clearKeyUuid = UUID.fromString("1077efec-c0b2-4d02-ace3-3c1e52e2fb4b")
    private val TAG = "AbemaVodProvider"

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "application/json",
        "Origin" to "https://abema.tv",
        "Referer" to "https://abema.tv/",
    )

    // --- PROXY HLS (FALLBACK) ---
    private var proxyServer: ServerSocket? = null
    private var proxyPort: Int = -1
    private val executor = Executors.newFixedThreadPool(10)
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

    override val mainPage: List<MainPageData> = runBlocking {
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
                timeout = 20,
            ).parsedSafe<GenresResponse>()

            val pages = resp?.genres?.mapNotNull { genre ->
                val id = genre.id?.trim().orEmpty()
                val gName = genre.name?.trim().orEmpty()
                if (id.isEmpty() || gName.isEmpty()) return@mapNotNull null
                genreIdMap[gName] = id
                MainPageData(gName, id)
            } ?: emptyList()

            pages
        } catch (e: Exception) {
            Log.e(TAG, "Gagal memuat mainPage: ${e.message}", e)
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

    private suspend fun authorizedApiHeaders(): Map<String, String> {
        val token = runCatching { AbemaAuthCrypto.ensureUserToken() }.getOrNull()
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
        val allCards = mutableListOf<CardItem>()
        var next: String? = startCursor
        var finished = false
        val pageLimit = limit.coerceAtLeast(1).toString()

        while (!finished && allCards.size < limit) {
            val params = mutableMapOf(
                "limit" to pageLimit,
                "onlyFree" to "false",
                "device" to "web",
            )
            next?.let { params["next"] = it }

            val resp = runCatching {
                app.get(
                    "$apiBase/v1/video/featureGenres/$genreId/cards",
                    params = params,
                    headers = headers,
                    timeout = 20,
                ).parsedSafe<FeatureCardsResponse>()
            }.getOrNull()

            val cards = resp?.cards.orEmpty()
            if (cards.isEmpty()) {
                finished = true
                next = null
            } else {
                allCards.addAll(cards)
                val n = resp?.paging?.next
                if (n.isNullOrBlank() || n == next) {
                    finished = true
                    next = null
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
        val sections = mutableListOf<HomePageList>()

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
                    timeout = 20,
                ).parsedSafe<GenresResponse>()
            }.getOrNull()

            val genres = genresResp?.genres ?: emptyList()
            for (genre in genres) {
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
                timeout = 20,
            ).text
        }.getOrNull()

        if (rawJson.isNullOrBlank()) return emptyList()

        val results = mutableListOf<SearchResponse>()
        try {
            val rootNode = ObjectMapper().readTree(rawJson)
            val modules = rootNode.get("modules")
            if (modules != null && modules.isArray) {
                for (module in modules) {
                    if (module.get("id")?.asText() == "package") {
                        val resultsNode = module.get("items")?.get("content")?.get("results")
                        if (resultsNode != null && resultsNode.isArray) {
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
                                            ) {
                                                this.posterUrl = poster
                                            }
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
                                            ) {
                                                this.posterUrl = poster
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error search JSON: ${e.message}", e)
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

    override suspend fun load(url: String): LoadResponse {
        val seriesId = url.substringAfter("/video/title/").substringBefore("?").substringBefore("/").trim()
        val headers = authorizedApiHeaders()

        val seriesInfo = runCatching {
            app.get(
                "$apiBase/v1/contentlist/series/$seriesId",
                params = mapOf("includes" to "liveEvent.slot"),
                headers = headers,
                timeout = 20,
            ).parsedSafe<ContentListSeriesResponse>()
        }.getOrNull()

        val title = seriesInfo?.title?.takeIf { it.isNotBlank() } ?: seriesId
        val posterLandscape = seriesInfo?.thumbComponent?.toUrl() ?: seriesInfo?.thumbPortraitComponent?.toUrl()

        val episodes = mutableListOf<Episode>()
        var epCounter = 1

        val seasons = seriesInfo?.seasons.orEmpty()
        if (seasons.isNotEmpty()) {
            for (season in seasons) {
                val sid = season.id?.trim().orEmpty()
                if (sid.isEmpty()) continue
                val seasonSeq = season.sequence ?: 1
                val groups = season.episodeGroups.orEmpty()

                if (groups.isNotEmpty()) {
                    for (grp in groups) {
                        val gid = grp.id?.trim().orEmpty()
                        if (gid.isEmpty()) continue
                        val grpResp = runCatching {
                            app.get(
                                "$apiBase/v1/contentlist/episodeGroups/$gid/contents",
                                params = mapOf(
                                    "seasonId" to sid,
                                    "limit" to "150",
                                    "includes" to "liveEvent.slot",
                                    "offset" to "0",
                                ),
                                headers = headers,
                                timeout = 20,
                            ).parsedSafe<EpisodeGroupContentsResponse>()
                        }.getOrNull()

                        for (entry in grpResp?.episodeGroupContents.orEmpty()) {
                            if (!entry.isFreeVod()) continue
                            val epId = entry.id?.trim().orEmpty()
                            if (epId.isEmpty()) continue
                            val epTitle = entry.episode?.title?.takeIf { it.isNotBlank() } ?: "Episode $epCounter"
                            val groupPrefix = grp.name?.takeIf { it.isNotBlank() }
                            val finalTitle = if (groupPrefix != null) "$groupPrefix - $epTitle" else epTitle
                            episodes.add(
                                newEpisode("$mainUrl/video/episode/$epId") {
                                    this.name = finalTitle
                                    this.season = seasonSeq
                                    this.episode = epCounter
                                    this.description = entry.episode?.content
                                    this.posterUrl = entry.thumbComponent?.toUrl()
                                }
                            )
                            epCounter++
                        }
                    }
                } else {
                    val progResp = runCatching {
                        app.get(
                            "$apiBase/v1/video/series/$seriesId/programs",
                            params = mapOf(
                                "seasonId" to sid,
                                "limit" to "150",
                                "order" to "seq",
                                "offset" to "0",
                            ),
                            headers = headers,
                            timeout = 20,
                        ).parsedSafe<SeriesProgramsResponse>()
                    }.getOrNull()

                    for (entry in progResp?.programs.orEmpty()) {
                        if (!entry.isFreeVod()) continue
                        val epId = entry.id?.trim().orEmpty()
                        if (epId.isEmpty()) continue
                        val epTitle = entry.episode?.title?.takeIf { it.isNotBlank() } ?: "Episode $epCounter"
                        episodes.add(
                            newEpisode("$mainUrl/video/episode/$epId") {
                                this.name = epTitle
                                this.season = seasonSeq
                                this.episode = epCounter
                                this.description = entry.episode?.content
                                this.posterUrl = entry.thumbComponent?.toUrl()
                            }
                        )
                        epCounter++
                    }
                }
            }
        } else {
            val progResp = runCatching {
                app.get(
                    "$apiBase/v1/video/series/$seriesId/programs",
                    params = mapOf("limit" to "150", "order" to "seq", "offset" to "0"),
                    headers = headers,
                    timeout = 20,
                ).parsedSafe<SeriesProgramsResponse>()
            }.getOrNull()

            for (entry in progResp?.programs.orEmpty()) {
                if (!entry.isFreeVod()) continue
                val epId = entry.id?.trim().orEmpty()
                if (epId.isEmpty()) continue
                val epTitle = entry.episode?.title?.takeIf { it.isNotBlank() } ?: "Episode $epCounter"
                episodes.add(
                    newEpisode("$mainUrl/video/episode/$epId") {
                        this.name = epTitle
                        this.season = 1
                        this.episode = epCounter
                        this.description = entry.episode?.content
                        this.posterUrl = entry.thumbComponent?.toUrl()
                    }
                )
                epCounter++
            }
        }

        return newTvSeriesLoadResponse(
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

    private fun buildClearKeyDataUri(kidB64Url: String, keyB64Url: String): String {
        val jwkJson = """{"keys":[{"kty":"oct","k":"$keyB64Url","kid":"$kidB64Url"}],"type":"temporary"}"""
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(jwkJson.toByteArray(StandardCharsets.UTF_8))
        return "data:application/json;charset=UTF-8;base64,$encoded"
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodeId = data.substringAfter("/video/episode/").substringBefore("?").substringBefore("/").trim()
        if (episodeId.isEmpty()) return false

        val headers = authorizedApiHeaders()

        // --- METODE 1: DASH CLEARKEY ---
        try {
            val mpdUrl = "$vodCdnBase/program/$episodeId/manifest.mpd"
            val mpdResp = app.get(mpdUrl, headers = headers).text
            val kidMatch = """default_KID="([^"]+)"""".toRegex().find(mpdResp)

            if (kidMatch != null) {
                val rawDefaultKid = kidMatch.groupValues[1].trim()
                val kidStr = rawDefaultKid.replace("-", "")
                if (kidStr.length == 32) {
                    val kidB64 = AbemaAuthCrypto.kidToBase64Url(rawDefaultKid)

                    val mediaToken = AbemaAuthCrypto.getMediaToken()
                    val licenseUrl =
                        "https://license.p-c3-e.abema-tv.com/abematv-dash?t=$mediaToken&cid=$episodeId&ct=program"
                    val jsonPayload = ObjectMapper().writeValueAsString(
                        mapOf("kids" to listOf(kidB64), "type" to "temporary")
                    )
                    val licenseHeaders = headers + mapOf(
                        "Content-Type" to "application/json",
                        "Accept" to "application/json",
                    )

                    val licResp = app.post(
                        licenseUrl,
                        headers = licenseHeaders,
                        requestBody = jsonPayload.toRequestBody("application/json; charset=utf-8".toMediaType()),
                    )
                    val rootNode = ObjectMapper().readTree(licResp.text)
                    val keysNode = rootNode.get("keys")

                    if (keysNode != null && keysNode.isArray && keysNode.size() > 0) {
                        val keyObj = keysNode.get(0)
                        val kVal = keyObj.get("k")?.asText().orEmpty()
                        val rawRespKid = keyObj.get("kid")?.asText().orEmpty().ifBlank { rawDefaultKid }
                        val kidB64Url = AbemaAuthCrypto.kidToBase64Url(rawRespKid)

                        val keyB64Url: String? = if (kVal.count { it == '.' } >= 2) {
                            val parts = kVal.split(".")
                            val kSlice = parts[0]
                            val ySlice = parts[1]
                            val hashIv = parts.last()
                            AbemaAuthCrypto.ensureUserToken()
                            val memberId = AbemaAuthCrypto.getMemberId()
                            if (!memberId.isNullOrBlank()) {
                                val derivedY = AbemaAuthCrypto.getYKey(rawRespKid, memberId, ySlice)
                                val rawDec = AbemaAuthCrypto.aesDecryptBytes(
                                    hashIv,
                                    derivedY,
                                    AbemaAuthCrypto.decodeBase58(kSlice),
                                )
                                Log.d(TAG, "[DASH] Decrypted hex=${AbemaAuthCrypto.bytesToHex(rawDec)} (len=${rawDec.size})")
                                AbemaAuthCrypto.normalizeKeyToB64Url(rawDec)
                            } else {
                                null
                            }
                        } else if (kVal.isNotBlank()) {
                            AbemaAuthCrypto.normalizeToB64UrlString(kVal)
                        } else {
                            null
                        }

                        if (!keyB64Url.isNullOrBlank()) {
                            val jwkUri = buildClearKeyDataUri(kidB64Url, keyB64Url)

                            callback(
                                newDrmExtractorLink(
                                    source = this.name,
                                    name = "${this.name} DASH",
                                    url = mpdUrl,
                                    type = ExtractorLinkType.DASH,
                                    uuid = clearKeyUuid,
                                ) {
                                    this.licenseUrl = jwkUri
                                }
                            )
                            return true
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "[DASH] Gagal DASH: ${e.javaClass.simpleName}: ${e.message}", e)
        }

        // --- METODE 2: HLS PROXY (FALLBACK) ---
        ensureProxyStarted()
        if (proxyPort == -1) return false

        val originalPlaylistUrl = "$vodCdnBase/program/$episodeId/playlist.m3u8"
        val encodedUrl = URLEncoder.encode(originalPlaylistUrl, "UTF-8")
        val proxyUrl = "http://127.0.0.1:$proxyPort/playlist?url=$encodedUrl"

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
        return true
    }

    // --- PROXY HLS ---
    private fun ensureProxyStarted() {
        synchronized(this) {
            if (proxyServer != null) return
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress("127.0.0.1", 0))
                proxyPort = server.localPort
                proxyServer = server

                thread {
                    while (proxyServer != null) {
                        try {
                            val client = proxyServer?.accept() ?: break
                            executor.execute {
                                try {
                                    client.soTimeout = 10000
                                    val input = client.getInputStream().bufferedReader()
                                    val requestLine = input.readLine() ?: return@execute
                                    val method = requestLine.split(" ")[0]
                                    val path = requestLine.split(" ")[1]
                                    val output = BufferedOutputStream(client.getOutputStream())

                                    var line = input.readLine()
                                    while (line != null && line.isNotEmpty()) line = input.readLine()

                                    when {
                                        path.startsWith("/playlist") -> {
                                            val urlParam = path.substringAfter("url=", "")
                                            val targetUrl = URLDecoder.decode(urlParam, "UTF-8")

                                            val conn = URL(targetUrl).openConnection() as HttpURLConnection
                                            conn.connectTimeout = 10000
                                            conn.readTimeout = 15000
                                            conn.setRequestProperty("User-Agent", defaultHeaders["User-Agent"])
                                            conn.setRequestProperty(
                                                "Authorization",
                                                runBlocking { authorizedApiHeaders() }["Authorization"] ?: "",
                                            )

                                            val text = conn.inputStream.bufferedReader().use { it.readText() }
                                            conn.disconnect()

                                            val rewritten = StringBuilder()
                                            var isNextVariant = false

                                            for (l in text.lines()) {
                                                if (l.startsWith("#EXT-X-KEY")) {
                                                    val ticketRegex = """URI="abematv-license://([^"]+)"""".toRegex()
                                                    val ticket = ticketRegex.find(l)?.groupValues?.get(1)
                                                    if (ticket != null) {
                                                        synchronized(keyDecryptLock) {
                                                            decryptedKeyCache.getOrPut(ticket) {
                                                                runBlocking { AbemaAuthCrypto.decryptLicenseKey(ticket) }
                                                            }
                                                        }
                                                        val sessionId = UUID.randomUUID().toString()
                                                        sessionEntries[sessionId] = SessionEntry(ticket, System.currentTimeMillis())
                                                        pruneExpiredSessions()

                                                        val newLine = l.replace(
                                                            ticketRegex,
                                                            """URI="http://127.0.0.1:$proxyPort/key/$sessionId"""",
                                                        )
                                                        rewritten.append(newLine).append("\n")
                                                    } else {
                                                        rewritten.append(l).append("\n")
                                                    }
                                                } else if (isNextVariant) {
                                                    val absoluteUrl = URL(URL(targetUrl), l.trim()).toString()
                                                    val encoded = URLEncoder.encode(absoluteUrl, "UTF-8")
                                                    rewritten.append("http://127.0.0.1:$proxyPort/playlist?url=$encoded\n")
                                                    isNextVariant = false
                                                } else if (l.startsWith("#EXT-X-STREAM-INF")) {
                                                    rewritten.append(l).append("\n")
                                                    isNextVariant = true
                                                } else if (!l.startsWith("#") && l.trim().isNotEmpty()) {
                                                    val absoluteUrl = URL(URL(targetUrl), l.trim()).toString()
                                                    val encoded = URLEncoder.encode(absoluteUrl, "UTF-8")
                                                    rewritten.append("http://127.0.0.1:$proxyPort/segment?url=$encoded\n")
                                                } else {
                                                    rewritten.append(l).append("\n")
                                                }
                                            }

                                            val responseBytes = rewritten.toString().toByteArray()
                                            output.write(
                                                "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${responseBytes.size}\r\nAccess-Control-Allow-Origin: *\r\n\r\n".toByteArray()
                                            )
                                            if (method == "GET") output.write(responseBytes)
                                        }
                                        path.startsWith("/key/") -> {
                                            val id = path.removePrefix("/key/")
                                            val entry = sessionEntries[id]
                                            if (entry != null) {
                                                val keyBytes = synchronized(keyDecryptLock) {
                                                    decryptedKeyCache.getOrPut(entry.ticket) {
                                                        runBlocking { AbemaAuthCrypto.decryptLicenseKey(entry.ticket) }
                                                    }
                                                }
                                                output.write(
                                                    "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${keyBytes.size}\r\nAccess-Control-Allow-Origin: *\r\n\r\n".toByteArray()
                                                )
                                                if (method == "GET") output.write(keyBytes)
                                            } else {
                                                output.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
                                            }
                                        }
                                        path.startsWith("/segment") -> {
                                            val urlParam = path.substringAfter("url=", "")
                                            val targetUrl = URLDecoder.decode(urlParam, "UTF-8")

                                            val conn = URL(targetUrl).openConnection() as HttpURLConnection
                                            conn.connectTimeout = 10000
                                            conn.readTimeout = 15000
                                            conn.setRequestProperty("User-Agent", defaultHeaders["User-Agent"])
                                            conn.setRequestProperty(
                                                "Authorization",
                                                runBlocking { authorizedApiHeaders() }["Authorization"] ?: "",
                                            )

                                            val code = conn.responseCode
                                            output.write("HTTP/1.1 $code ${conn.responseMessage}\r\n".toByteArray())
                                            conn.headerFields.forEach { (k, v) ->
                                                if (k != null && k.lowercase() !in listOf("transfer-encoding", "connection", "content-length")) {
                                                    v?.forEach { output.write("$k: $it\r\n".toByteArray()) }
                                                }
                                            }
                                            output.write("Access-Control-Allow-Origin: *\r\n\r\n".toByteArray())

                                            if (method == "GET" && code == 200) {
                                                conn.inputStream.use { it.copyTo(output) }
                                            }
                                            conn.disconnect()
                                        }
                                    }
                                    output.flush()
                                } catch (e: Exception) {
                                    Log.e(TAG, "Proxy error: ${e.message}")
                                } finally {
                                    client.close()
                                }
                            }
                        } catch (e: Exception) {
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Gagal memulai proxy: ${e.message}")
            }
        }
    }

    private fun pruneExpiredSessions() {
        val now = System.currentTimeMillis()
        val iterator = sessionEntries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.createdAtMs > sessionTtlMs) iterator.remove()
        }
    }
}
