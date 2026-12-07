package com.abemavod

import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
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
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class AbemaVodProvider : MainAPI() {
    override var mainUrl = "https://abema.tv"
    override var name = "Abema VOD"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Anime)

    override val mainPage: List<MainPageData>
        get() = dynamicMainPageList.toList()

    private val apiBase = "https://api.abema.io"
    private val vodCdnBase = "https://vod-abematv.akamaized.net"
    private val TAG = "AbemaPaginasi"

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "application/json",
        "Origin" to "https://abema.tv",
        "Referer" to "https://abema.tv/",
    )

    // --- Proxy & Cache Variables ---
    private var proxyServer: ServerSocket? = null
    private var proxyPort: Int = -1
    private val proxyLock = Any()
    private val keyDecryptLock = Any()

    private val decryptedKeyCache = ConcurrentHashMap<String, ByteArray>()
    private val keyAccessOrder: MutableSet<String> = Collections.newSetFromMap(
        LinkedHashMap<String, Boolean>(16, 0.75f, true)
    )
    private val sessionEntries = ConcurrentHashMap<String, SessionEntry>()

    private val maxDecryptedKeys = 128
    private val maxSessionEntries = 512
    private val sessionTtlMs = 30 * 60 * 1000L // 30 menit

    private val proxyExecutor = Executors.newCachedThreadPool()

    // --- Paginasi Variables ---
    companion object {
        private val genreNextCursor = ConcurrentHashMap<String, String>()
        private val dynamicMainPageList = CopyOnWriteArrayList<MainPageData>()
    }

    private data class SessionEntry(
        val ticket: String,
        val createdAtMs: Long,
    )

    private data class HlsVariant(
        val url: String,
        val bandwidth: Long?,
        val width: Int?,
        val height: Int?,
    ) {
        fun resolutionLabel(): String? =
            if (width != null && height != null) "${width}x${height}" else null

        fun qualityLabel(): String {
            val resPart = height?.let { "${it}p" } ?: resolutionLabel()
            val bwPart = bandwidth?.let { bps ->
                when {
                    bps >= 1_000_000 -> String.format(Locale.US, "%.1f Mbps", bps / 1_000_000.0)
                    bps >= 1_000 -> "${bps / 1_000} kbps"
                    else -> "$bps bps"
                }
            }
            return listOfNotNull(resPart, bwPart).joinToString(" • ").ifEmpty { "Auto" }
        }

        fun toCloudStreamQuality(): Int = when {
            height == null -> Qualities.Unknown.value
            height >= 2160 -> Qualities.P2160.value
            height >= 1440 -> Qualities.P1440.value
            height >= 1080 -> Qualities.P1080.value
            height >= 720 -> Qualities.P720.value
            height >= 480 -> Qualities.P480.value
            height >= 360 -> Qualities.P360.value
            height >= 240 -> Qualities.P240.value
            else -> Qualities.Unknown.value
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
    private data class Paging(
        @JsonProperty("next") val next: String? = null,
    )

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
        @JsonIgnoreProperties(ignoreUnknown = true) val video: VideoMetaItem? = null,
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
        return if (!token.isNullOrBlank()) defaultHeaders + ("Authorization" to "bearer $token") else defaultHeaders
    }

    private suspend fun ensureGenresLoaded(headers: Map<String, String>): List<GenreItem> {
        val resp = runCatching {
            app.get(
                "$apiBase/v1/video/genres",
                params = mapOf(
                    "subscriptionType" to "basic",
                    "device" to "web",
                    "genreStructured" to "true"
                ),
                headers = headers,
                timeout = 20
            ).parsedSafe<GenresResponse>()
        }.getOrNull()

        val genres = resp?.genres.orEmpty().filter {
            !it.id.isNullOrBlank() && !it.name.isNullOrBlank()
        }

        if (genres.isNotEmpty()) {
            val pageItems = genres.map { item ->
                MainPageData(
                    name = item.name!!.trim(),
                    data = item.id!!.trim(),
                    horizontalLayout = false
                )
            }
            dynamicMainPageList.clear()
            dynamicMainPageList.addAll(pageItems)
        }

        return genres
    }

    private suspend fun fetchSinglePageGenre(
        genreId: String,
        headers: Map<String, String>,
        cursor: String? = null
    ): Pair<List<CardItem>, String?> {
        val params = mutableMapOf(
            "limit" to "20",
            "onlyFree" to "false",
            "device" to "web"
        )
        if (!cursor.isNullOrBlank()) {
            params["next"] = cursor
        }

        val resp = runCatching {
            app.get(
                "$apiBase/v1/video/featureGenres/$genreId/cards",
                params = params,
                headers = headers,
                timeout = 20
            ).parsedSafe<FeatureCardsResponse>()
        }.getOrNull()

        return Pair(resp?.cards.orEmpty(), resp?.paging?.next?.trim())
    }

    private fun List<CardItem>.toSearchResponses(): List<SearchResponse> {
        return this.mapNotNull { card ->
            val sid = card.seriesId?.trim().orEmpty()
            val title = card.title?.trim().orEmpty()
            if (sid.isEmpty() || title.isEmpty()) return@mapNotNull null

            newMovieSearchResponse(
                name = title,
                url = "$mainUrl/video/title/$sid",
                type = TvType.TvSeries
            ) {
                this.posterUrl = card.thumbPortraitComponent?.toUrl() ?: card.thumbComponent?.toUrl()
            }
        }
    }

    // --- PAGINASI BERANDA & KATEGORI (VIEW ALL) ---
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        Log.d(TAG, "getMainPage -> page=$page, name='${request.name}', data='${request.data}'")

        val headers = authorizedApiHeaders()
        val sections = mutableListOf<HomePageList>()

        if (request.name.isBlank()) {
            if (page > 1) {
                return newHomePageResponse(emptyList(), hasNext = false)
            }

            val genres = ensureGenresLoaded(headers)
            if (genres.isEmpty()) {
                return newHomePageResponse(emptyList(), hasNext = false)
            }

            for (genre in genres) {
                val gid = genre.id!!.trim()
                val gname = genre.name!!.trim()
                val key = "$gid|$gname"

                val (cards, nextCursor) = fetchSinglePageGenre(gid, headers, cursor = null)
                genreNextCursor[key] = nextCursor.orEmpty()

                val items = cards.toSearchResponses()
                if (items.isNotEmpty()) {
                    sections.add(
                        HomePageList(
                            name = gname,
                            list = items,
                            isHorizontalImages = false
                        )
                    )
                }

                Log.d(TAG, "Home row '$gname' ($gid): ${items.size} item, next=${nextCursor ?: "HABIS"}")
            }

            return newHomePageResponse(list = sections, hasNext = false)
        }

        val genreName = request.name.trim()
        val genreId = request.data.trim().ifEmpty {
            dynamicMainPageList.find { it.name == genreName }?.data
                ?: ensureGenresLoaded(headers).find { it.name?.trim() == genreName }?.id?.trim()
                ?: return newHomePageResponse(emptyList(), hasNext = false)
        }

        val key = "$genreId|$genreName"
        val cursorToUse = if (page == 1) {
            null
        } else {
            genreNextCursor[key]?.takeIf { it.isNotBlank() }
        }

        if (page > 1 && cursorToUse == null) {
            Log.d(TAG, "View All '$genreName' page=$page: cursor kosong, berhenti.")
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        val (cards, nextCursor) = fetchSinglePageGenre(genreId, headers, cursor = cursorToUse)
        genreNextCursor[key] = nextCursor.orEmpty()

        val items = cards.toSearchResponses()
        val hasNext = !nextCursor.isNullOrBlank() && items.isNotEmpty()

        if (items.isNotEmpty()) {
            sections.add(
                HomePageList(
                    name = genreName,
                    list = items,
                    isHorizontalImages = false
                )
            )
        }

        Log.d(TAG, "View All '$genreName' page=$page: ${items.size} item, hasNext=$hasNext, next=${nextCursor ?: "HABIS"}")
        return newHomePageResponse(list = sections, hasNext = hasNext)
    }

    // --- PENCARIAN ---
    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val headers = authorizedApiHeaders()

        val rawJson = runCatching {
            app.get(
                "$apiBase/v1/search/modules",
                params = mapOf("query" to q, "device" to "WEB", "itemLimit" to "20"),
                headers = headers,
                timeout = 20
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
                                when {
                                    contentData.has("videoSeries") -> {
                                        val vs = contentData.get("videoSeries")
                                        val title = vs.get("title")?.asText() ?: "Unknown"
                                        val seriesId = result.get("contentId")?.asText() ?: ""
                                        val poster = parseThumbNode(vs.get("thumbnailPortrait"))
                                        if (seriesId.isNotEmpty()) {
                                            results.add(
                                                newMovieSearchResponse(
                                                    name = title,
                                                    url = "$mainUrl/video/title/$seriesId",
                                                    type = TvType.TvSeries
                                                ) {
                                                    this.posterUrl = poster
                                                }
                                            )
                                        }
                                    }

                                    contentData.has("videoSeason") -> {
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
                                                    type = TvType.TvSeries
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
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing search JSON - ${e.message}")
        }

        return results.distinctBy { it.url }
    }

    private fun parseThumbNode(node: JsonNode?): String? {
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

    // --- LOAD DETAIL ---
    override suspend fun load(url: String): LoadResponse {
        val seriesId = url.substringAfter("/video/title/")
            .substringBefore("?")
            .substringBefore("/")
            .trim()
        val headers = authorizedApiHeaders()

        val seriesInfo = runCatching {
            app.get(
                "$apiBase/v1/contentlist/series/$seriesId",
                params = mapOf("includes" to "liveEvent.slot"),
                headers = headers,
                timeout = 20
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
                                    "limit" to "50",
                                    "includes" to "liveEvent.slot",
                                    "offset" to "0"
                                ),
                                headers = headers,
                                timeout = 20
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
                                "limit" to "50",
                                "order" to "seq",
                                "offset" to "0"
                            ),
                            headers = headers,
                            timeout = 20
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
                    params = mapOf(
                        "limit" to "50",
                        "order" to "seq",
                        "offset" to "0"
                    ),
                    headers = headers,
                    timeout = 20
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
            episodes = episodes
        ) {
            this.plot = seriesInfo?.content
            this.posterUrl = posterLandscape
            this.showStatus = ShowStatus.Completed
        }
    }

    // --- KEY CACHE & SESSION MANAGEMENT ---
    private fun touchAndPutKey(ticket: String, keyBytes: ByteArray) {
        synchronized(keyDecryptLock) {
            decryptedKeyCache[ticket] = keyBytes
            keyAccessOrder.remove(ticket)
            keyAccessOrder.add(ticket)

            while (keyAccessOrder.size > maxDecryptedKeys) {
                val eldest = keyAccessOrder.iterator().next()
                keyAccessOrder.remove(eldest)
                decryptedKeyCache.remove(eldest)
            }
        }
    }

    private fun resolveDecryptedKey(ticket: String): ByteArray? {
        decryptedKeyCache[ticket]?.let { cached ->
            synchronized(keyDecryptLock) {
                if (decryptedKeyCache.containsKey(ticket)) {
                    keyAccessOrder.remove(ticket)
                    keyAccessOrder.add(ticket)
                    return cached
                }
            }
        }

        synchronized(keyDecryptLock) {
            decryptedKeyCache[ticket]?.let { cached ->
                keyAccessOrder.remove(ticket)
                keyAccessOrder.add(ticket)
                return cached
            }

            val keyBytes = runCatching {
                runBlocking { AbemaAuthCrypto.decryptLicenseKey(ticket) }
            }.getOrNull()

            if (keyBytes != null && keyBytes.isNotEmpty()) {
                touchAndPutKey(ticket, keyBytes)
                return keyBytes
            }
        }
        return null
    }

    private fun registerSession(ticket: String, nowMs: Long = System.currentTimeMillis()): String {
        pruneExpiredOrExcessSessions(nowMs)
        val sessionId = UUID.randomUUID().toString()
        sessionEntries[sessionId] = SessionEntry(ticket = ticket, createdAtMs = nowMs)
        return sessionId
    }

    private fun pruneExpiredOrExcessSessions(nowMs: Long = System.currentTimeMillis()) {
        if (sessionEntries.isNotEmpty()) {
            val iterator = sessionEntries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (nowMs - entry.value.createdAtMs > sessionTtlMs) {
                    iterator.remove()
                }
            }
        }

        if (sessionEntries.size > maxSessionEntries) {
            val overflow = sessionEntries.size - maxSessionEntries
            sessionEntries.entries
                .sortedBy { it.value.createdAtMs }
                .take(overflow)
                .forEach { sessionEntries.remove(it.key) }
        }
    }

    // --- LOCAL HLS PROXY & STREAM PARSING ---
    private fun ensureProxyStarted(): Int? {
        if (proxyServer?.isClosed == false && proxyPort > 0) {
            return proxyPort
        }

        synchronized(proxyLock) {
            if (proxyServer?.isClosed == false && proxyPort > 0) {
                return proxyPort
            }

            return try {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("127.0.0.1", 0))
                }
                val port = server.localPort
                proxyServer = server
                proxyPort = port
                Log.d(TAG, "Local HLS proxy aktif di 127.0.0.1:$port")

                proxyExecutor.execute {
                    while (!server.isClosed) {
                        val client = try {
                            server.accept()
                        } catch (_: Exception) {
                            break
                        }
                        proxyExecutor.execute {
                            handleProxyClient(client, port)
                        }
                    }
                }
                port
            } catch (e: Exception) {
                Log.e(TAG, "Gagal menjalankan local proxy: ${e.message}")
                null
            }
        }
    }

    private fun handleProxyClient(client: Socket, port: Int) {
        client.use { socket ->
            socket.soTimeout = 15_000
            try {
                val rawInput = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                val requestLine = rawInput.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return

                val method = parts[0].uppercase()
                val path = parts[1]
                val output = BufferedOutputStream(socket.getOutputStream())

                while (true) {
                    val headerLine = rawInput.readLine()
                    if (headerLine.isNullOrEmpty()) break
                }

                when {
                    path.startsWith("/playlist") -> {
                        val encodedUrl = path.substringAfter("url=", "")
                        val targetUrl = URLDecoder.decode(encodedUrl, "UTF-8")
                        if (targetUrl.isBlank()) {
                            writeSimpleResponse(output, 400, "Bad Request", "text/plain", "Missing url".toByteArray())
                            return
                        }

                        val playlistText = fetchTextWithRetry(targetUrl)
                        if (playlistText == null) {
                            writeSimpleResponse(output, 502, "Bad Gateway", "text/plain", "Failed to fetch playlist".toByteArray())
                            return
                        }

                        val rewritten = rewritePlaylist(targetUrl, playlistText, port)
                        val bytes = rewritten.toByteArray(Charsets.UTF_8)
                        writeSimpleResponse(
                            out = output,
                            statusCode = 200,
                            statusText = "OK",
                            contentType = "application/vnd.apple.mpegurl; charset=utf-8",
                            body = if (method == "HEAD") ByteArray(0) else bytes,
                            contentLengthOverride = bytes.size
                        )
                    }

                    path.startsWith("/key/") -> {
                        pruneExpiredOrExcessSessions()
                        val sessionId = path.removePrefix("/key/").substringBefore("?").trim()
                        val entry = sessionEntries[sessionId]
                        val keyBytes = if (entry != null) resolveDecryptedKey(entry.ticket) else null

                        if (keyBytes != null && keyBytes.isNotEmpty()) {
                            writeSimpleResponse(
                                out = output,
                                statusCode = 200,
                                statusText = "OK",
                                contentType = "application/octet-stream",
                                body = if (method == "HEAD") ByteArray(0) else keyBytes,
                                contentLengthOverride = keyBytes.size
                            )
                        } else {
                            writeSimpleResponse(output, 404, "Not Found", "text/plain", "Key not found".toByteArray())
                        }
                    }

                    path.startsWith("/segment") -> {
                        val encodedUrl = path.substringAfter("url=", "")
                        val targetUrl = URLDecoder.decode(encodedUrl, "UTF-8")
                        if (targetUrl.isBlank()) {
                            writeSimpleResponse(output, 400, "Bad Request", "text/plain", "Missing url".toByteArray())
                            return
                        }

                        streamRemoteResource(targetUrl, method, output)
                    }

                    else -> {
                        writeSimpleResponse(output, 404, "Not Found", "text/plain", "Not found".toByteArray())
                    }
                }

                output.flush()
            } catch (e: Exception) {
                Log.d(TAG, "Proxy client closed/error: ${e.message}")
            }
        }
    }

    private fun rewritePlaylist(baseUrl: String, text: String, port: Int): String {
        val base = URL(baseUrl)
        val ticketRegex = """URI="abematv-license://([^"]+)"""".toRegex()
        val rewritten = StringBuilder(text.length + 256)
        var isNextVariant = false

        for (rawLine in text.lines()) {
            val line = rawLine.trimEnd('\r')
            when {
                line.startsWith("#EXT-X-KEY") -> {
                    val ticket = ticketRegex.find(line)?.groupValues?.get(1)?.trim()
                    if (!ticket.isNullOrBlank()) {
                        resolveDecryptedKey(ticket)
                        val sessionId = registerSession(ticket)
                        val replaced = line.replace(
                            ticketRegex,
                            """URI="http://127.0.0.1:$port/key/$sessionId""""
                        )
                        rewritten.append(replaced).append('\n')
                    } else {
                        rewritten.append(line).append('\n')
                    }
                }

                line.startsWith("#EXT-X-STREAM-INF") -> {
                    rewritten.append(line).append('\n')
                    isNextVariant = true
                }

                isNextVariant && line.isNotBlank() && !line.startsWith("#") -> {
                    val absUrl = URL(base, line.trim()).toString()
                    val encoded = URLEncoder.encode(absUrl, "UTF-8")
                    rewritten.append("http://127.0.0.1:$port/playlist?url=$encoded\n")
                    isNextVariant = false
                }

                !line.startsWith("#") && line.isNotBlank() -> {
                    val absUrl = URL(base, line.trim()).toString()
                    val encoded = URLEncoder.encode(absUrl, "UTF-8")
                    rewritten.append("http://127.0.0.1:$port/segment?url=$encoded\n")
                }

                else -> {
                    rewritten.append(line).append('\n')
                }
            }
        }

        return rewritten.toString()
    }

    private fun parseStreamInfVariants(masterPlaylistUrl: String, playlistText: String): List<HlsVariant> {
        val base = URL(masterPlaylistUrl)
        val bandwidthRegex = """BANDWIDTH=(\d+)""".toRegex(RegexOption.IGNORE_CASE)
        val resolutionRegex = """RESOLUTION=(\d+)x(\d+)""".toRegex(RegexOption.IGNORE_CASE)

        val variants = mutableListOf<HlsVariant>()
        var pendingBandwidth: Long? = null
        var pendingWidth: Int? = null
        var pendingHeight: Int? = null
        var expectUri = false

        for (rawLine in playlistText.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingBandwidth = bandwidthRegex.find(line)?.groupValues?.get(1)?.toLongOrNull()
                val resMatch = resolutionRegex.find(line)
                pendingWidth = resMatch?.groupValues?.get(1)?.toIntOrNull()
                pendingHeight = resMatch?.groupValues?.get(2)?.toIntOrNull()
                expectUri = true
                continue
            }

            if (expectUri && !line.startsWith("#")) {
                val absUrl = runCatching { URL(base, line).toString() }.getOrNull()
                if (!absUrl.isNullOrBlank()) {
                    variants.add(
                        HlsVariant(
                            url = absUrl,
                            bandwidth = pendingBandwidth,
                            width = pendingWidth,
                            height = pendingHeight,
                        )
                    )
                }
                pendingBandwidth = null
                pendingWidth = null
                pendingHeight = null
                expectUri = false
            }
        }

        return variants.sortedByDescending { it.height ?: 0 }
    }

    private fun openCdnConnection(targetUrl: String, method: String = "GET"): HttpURLConnection {
        return (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", defaultHeaders["User-Agent"] ?: "Mozilla/5.0")
            setRequestProperty("Origin", mainUrl)
            setRequestProperty("Referer", "$mainUrl/")
        }
    }

    private fun fetchTextWithRetry(targetUrl: String, retries: Int = 2): String? {
        var attempt = 0
        while (attempt <= retries) {
            val result = runCatching {
                val conn = openCdnConnection(targetUrl, "GET")
                try {
                    if (conn.responseCode in 200..299) {
                        conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    } else {
                        null
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()

            if (!result.isNullOrBlank()) return result
            attempt++
            if (attempt <= retries) Thread.sleep(150L * attempt)
        }
        return null
    }

    private fun streamRemoteResource(targetUrl: String, method: String, out: OutputStream) {
        val conn = openCdnConnection(targetUrl, method)
        try {
            val code = conn.responseCode
            val msg = conn.responseMessage ?: "OK"
            val headersOut = StringBuilder()
            headersOut.append("HTTP/1.1 $code $msg\r\n")

            conn.headerFields.forEach { (k, values) ->
                if (k != null && k.lowercase() !in setOf(
                        "transfer-encoding",
                        "connection",
                        "content-length",
                        "access-control-allow-origin"
                    )
                ) {
                    values?.forEach { v ->
                        headersOut.append("$k: $v\r\n")
                    }
                }
            }
            headersOut.append("Access-Control-Allow-Origin: *\r\n")
            headersOut.append("Connection: close\r\n\r\n")
            out.write(headersOut.toString().toByteArray(Charsets.ISO_8859_1))

            if (method == "GET" && code in 200..299) {
                val buffer = ByteArray(8192)
                conn.inputStream.use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun writeSimpleResponse(
        out: OutputStream,
        statusCode: Int,
        statusText: String,
        contentType: String,
        body: ByteArray,
        contentLengthOverride: Int? = null
    ) {
        val len = contentLengthOverride ?: body.size
        val header = "HTTP/1.1 $statusCode $statusText\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: $len\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) {
            out.write(body)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodeId = data.substringAfter("/video/episode/")
            .substringBefore("?")
            .substringBefore("/")
            .trim()
        if (episodeId.isEmpty()) return false

        val port = ensureProxyStarted() ?: return false
        val originalPlaylistUrl = "$vodCdnBase/program/$episodeId/playlist.m3u8"
        val masterText = fetchTextWithRetry(originalPlaylistUrl)
        val variants = if (!masterText.isNullOrBlank()) {
            parseStreamInfVariants(originalPlaylistUrl, masterText)
        } else {
            emptyList()
        }

        if (variants.isNotEmpty()) {
            for (variant in variants) {
                val encodedVariantUrl = URLEncoder.encode(variant.url, "UTF-8")
                val variantProxyUrl = "http://127.0.0.1:$port/playlist?url=$encodedVariantUrl"
                val label = variant.qualityLabel()

                callback(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} ($label)",
                        url = variantProxyUrl,
                        type = ExtractorLinkType.M3U8,
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = variant.toCloudStreamQuality()
                    }
                )
            }
            Log.d(TAG, "Mengirim ${variants.size} varian HLS ke player.")
        } else {
            val encodedUrl = URLEncoder.encode(originalPlaylistUrl, "UTF-8")
            val proxyUrl = "http://127.0.0.1:$port/playlist?url=$encodedUrl"

            callback(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} HLS",
                    url = proxyUrl,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                }
            )
            Log.d(TAG, "Fallback mengirim master proxy ke player: $proxyUrl")
        }

        return true
    }
}
