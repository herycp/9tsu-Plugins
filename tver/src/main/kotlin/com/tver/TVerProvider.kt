package com.tver

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

class TVerProvider : MainAPI() {
    override var mainUrl = "https://tver.jp"
    override var name = "TVer"
    override var lang = "ja"
    override var hasQuickSearch = true
    override var hasMainPage = true
    override var supportedTypes = setOf(TvType.TvSeries, TvType.Movie)
    override var vpnStatus = VPNStatus.MightBeNeeded

    @Volatile
    private var platformUid: String? = null

    @Volatile
    private var platformToken: String? = null
    private val sessionMutex = Mutex()

    private val streaksMutex = Mutex()
    private var cachedStreaksInfo: JSONObject? = null
    private var cachedStreaksMonth: Int = -1
    private var cachedStreaksAtMs: Long = 0L

    companion object {
        private const val STREAKS_API_BASE = "https://playback.api.streaks.jp/v1/projects"
        private const val STREAKS_CACHE_TTL_MS = 6L * 60 * 60 * 1000
        private const val MAX_CANONICAL_DEPTH = 2

        private val TAGS = listOf("variety", "drama", "anime", "documentary", "sports", "other")
        private val PLATFORM_HEADERS = mapOf(
            "x-tver-platform-type" to "web",
            "Origin" to "https://tver.jp",
            "Referer" to "https://tver.jp/"
        )

        private val URL_REGEX = Regex("""tver\.jp/(series|episodes?|corner|feature|lp)/([a-zA-Z0-9]+)""")
        private val EPISODE_ID_REGEX = Regex("""tver\.jp/episodes?/([a-zA-Z0-9]+)""")
        private val PLAIN_ID_REGEX = Regex("""^[a-zA-Z0-9]+$""")
        private val CANONICAL_REGEX = Regex("""canonical"\s*href="(https?://tver\.jp/[^"]+)"""")
        private val LINK_PARAM_REGEX = Regex("""&link=(https?://tver\.jp/[^?&]+)[?&]""")
        private val POLICY_KEY_REGEX = Regex("""policyKey["']?\s*[:=]\s*["']([^"']+)["']""")
        private val EP_NUM_REGEX = Regex("""(?:第\s*(\d+)\s*話|#\s*(\d+))""")
    }

    // =====================================================================
    // SESSION & HTTP HELPERS
    // =====================================================================
    private suspend fun ensureSession(forceRefresh: Boolean = false) {
        if (!forceRefresh && !platformUid.isNullOrBlank() && !platformToken.isNullOrBlank()) return
        sessionMutex.withLock {
            if (!forceRefresh && !platformUid.isNullOrBlank() && !platformToken.isNullOrBlank()) return
            val resp = app.post(
                "https://platform-api.tver.jp/v2/api/platform_users/browser/create",
                data = mapOf("device_type" to "pc"),
                headers = mapOf(
                    "Origin" to "https://s.tver.jp",
                    "Referer" to "https://s.tver.jp/",
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "x-tver-platform-type" to "web"
                )
            )
            if (resp.code !in 200..299) {
                Log.w(name, "Gagal membuat sesi TVer: HTTP ${resp.code}")
                return
            }
            val tokenResp = resp.parsedSafe<PlatformTokenResponse>()
            platformUid = tokenResp?.result?.platformUid?.takeIf { it.isNotBlank() }
            platformToken = tokenResp?.result?.platformToken?.takeIf { it.isNotBlank() }
            if (platformUid == null || platformToken == null) {
                Log.w(name, "Token sesi TVer kosong atau skema respons berubah")
            }
        }
    }

    private fun platformQuery(): Map<String, String> = mapOf(
        "platform_uid" to platformUid.orEmpty(),
        "platform_token" to platformToken.orEmpty()
    )

    private suspend fun getWithSession(
        url: String,
        extraParams: Map<String, String> = emptyMap()
    ): NiceResponse {
        ensureSession()
        val firstResp = app.get(
            url,
            params = platformQuery() + extraParams,
            headers = PLATFORM_HEADERS
        )
        if (firstResp.code == 401 || firstResp.code == 403) {
            ensureSession(forceRefresh = true)
            return app.get(
                url,
                params = platformQuery() + extraParams,
                headers = PLATFORM_HEADERS
            )
        }
        return firstResp
    }

    private suspend fun <T> retryOnFailure(
        times: Int = 2,
        block: suspend () -> T
    ): T {
        var lastError: Exception? = null
        repeat(times) { attempt ->
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < times - 1) {
                    delay(500L * (attempt + 1))
                }
            }
        }
        throw lastError ?: IllegalStateException("Request gagal setelah $times percobaan")
    }

    private fun extractEpisodeNumber(c: EpisodeContent): Int? {
        c.no?.takeIf { it > 0 }?.let { return it }
        val text = "${c.title.orEmpty()} ${c.seriesTitle.orEmpty()}"
        val match = EP_NUM_REGEX.find(text) ?: return null
        return (match.groupValues[1].ifBlank { match.groupValues[2] }).toIntOrNull()
    }

    private fun buildPoster(episodeId: String, version: String = "5", size: String = "small"): String =
        "https://statics.tver.jp/images/content/thumbnail/episode/$size/$episodeId.jpg?v=$version"

    private fun currentJstMonth(): Int =
        Calendar.getInstance(TimeZone.getTimeZone("Asia/Tokyo")).get(Calendar.MONTH) + 1

    private fun detectLinkType(mimeOrContainer: String, url: String): ExtractorLinkType? {
        val m = mimeOrContainer.lowercase()
        return when {
            m.contains("mpegurl") || m == "m3u8" || url.contains(".m3u8") -> ExtractorLinkType.M3U8
            m.contains("dash") || m == "mpd" || url.contains(".mpd") -> ExtractorLinkType.DASH
            else -> null
        }
    }

    // =====================================================================
    // HOME — tag categories (batch 2 tag + retry, dikelompokkan per seriesID)
    // =====================================================================
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureSession()
        val lists = mutableListOf<HomePageList>()

        for (batch in TAGS.chunked(2)) {
            val batchResults = coroutineScope {
                batch.map { tag ->
                    async {
                        try {
                            val items = retryOnFailure(times = 2) { fetchTagEpisodes(tag) }
                            if (items.isNotEmpty()) {
                                HomePageList(tag.replaceFirstChar { it.uppercase() }, items)
                            } else {
                                Log.w(name, "Tag '$tag' kosong dari API")
                                null
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(name, "Gagal memuat tag '$tag' setelah retry: ${e.message}")
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            lists.addAll(batchResults)
        }

        return newHomePageResponse(lists, false)
    }

    private suspend fun fetchTagEpisodes(tag: String): List<SearchResponse> {
        val response = getWithSession(
            "https://platform-api.tver.jp/service/api/v1/callTagSearch/$tag"
        ).parsedSafe<TagSearchResponse>()

        val seenSeries = mutableSetOf<String>()

        return response?.result?.contents.orEmpty().mapNotNull { item ->
            if (item.type != "episode") return@mapNotNull null
            val c = item.content ?: return@mapNotNull null
            val epId = c.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val poster = buildPoster(epId, c.version?.takeIf { it.isNotBlank() } ?: "5")
            val seriesId = c.seriesID?.takeIf { it.isNotBlank() }

            if (seriesId != null) {
                if (!seenSeries.add(seriesId)) return@mapNotNull null
                val seriesTitle = c.seriesTitle?.takeIf { it.isNotBlank() }
                    ?: c.title?.takeIf { it.isNotBlank() }
                    ?: seriesId

                newTvSeriesSearchResponse(
                    name = seriesTitle,
                    url = "$mainUrl/series/$seriesId",
                    type = TvType.TvSeries
                ) {
                    this.posterUrl = poster
                }
            } else {
                val title = listOfNotNull(c.seriesTitle, c.title)
                    .joinToString(" ")
                    .ifBlank { epId }

                newMovieSearchResponse(
                    name = title,
                    url = "$mainUrl/episodes/$epId",
                    type = TvType.Movie
                ) {
                    this.posterUrl = poster
                }
            }
        }
    }

    // =====================================================================
    // SEARCH (callKeywordSearch + fallback ke tag jika query cocok dengan TAGS)
    // =====================================================================
    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()

        val resp = try {
            retryOnFailure(times = 2) {
                getWithSession(
                    url = "https://platform-api.tver.jp/service/api/v2/callKeywordSearch",
                    extraParams = mapOf("keyword" to q)
                ).parsedSafe<TagSearchResponse>()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(name, "Gagal mencari '$q': ${e.message}")
            null
        }

        val seenSeries = mutableSetOf<String>()
        val results = resp?.result?.contents.orEmpty().mapNotNull { item ->
            val c = item.content ?: return@mapNotNull null

            when (item.type) {
                "series" -> {
                    val seriesId = c.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    if (!seenSeries.add(seriesId)) return@mapNotNull null
                    val title = c.title?.takeIf { it.isNotBlank() } ?: seriesId
                    newTvSeriesSearchResponse(
                        name = title,
                        url = "$mainUrl/series/$seriesId",
                        type = TvType.TvSeries
                    ) {
                        this.posterUrl = c.thumbnailUrl?.takeIf { it.isNotBlank() }
                    }
                }

                "episode" -> {
                    val epId = c.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val poster = buildPoster(epId, c.version?.takeIf { it.isNotBlank() } ?: "5")
                    val seriesId = c.seriesID?.takeIf { it.isNotBlank() }

                    if (seriesId != null) {
                        if (!seenSeries.add(seriesId)) return@mapNotNull null
                        val seriesTitle = c.seriesTitle?.takeIf { it.isNotBlank() }
                            ?: c.title?.takeIf { it.isNotBlank() }
                            ?: seriesId
                        newTvSeriesSearchResponse(
                            name = seriesTitle,
                            url = "$mainUrl/series/$seriesId",
                            type = TvType.TvSeries
                        ) {
                            this.posterUrl = poster
                        }
                    } else {
                        val title = listOfNotNull(c.seriesTitle, c.title)
                            .joinToString(" ")
                            .ifBlank { epId }
                        newMovieSearchResponse(
                            name = title,
                            url = "$mainUrl/episodes/$epId",
                            type = TvType.Movie
                        ) {
                            this.posterUrl = poster
                        }
                    }
                }

                else -> null
            }
        }

        return if (results.isNotEmpty() || q.lowercase() !in TAGS) {
            results
        } else {
            fetchTagEpisodes(q.lowercase())
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // =====================================================================
    // LOAD dispatcher
    // =====================================================================
    override suspend fun load(url: String): LoadResponse? = loadInternal(url, depth = 0)

    private suspend fun loadInternal(url: String, depth: Int): LoadResponse? {
        if (depth > MAX_CANONICAL_DEPTH) return null
        val match = URL_REGEX.find(url) ?: return null
        val type = match.groupValues[1]
        val id = match.groupValues[2]

        ensureSession()

        return when (type) {
            "series" -> loadSeries(id, url)
            "episodes", "episode" -> loadEpisode(id, url)
            else -> {
                val resp = app.get(url)
                if (resp.code !in 200..299) return null
                val webpage = resp.text
                val canonical = CANONICAL_REGEX.find(webpage)?.groupValues?.get(1)
                    ?: LINK_PARAM_REGEX.find(webpage)?.groupValues?.get(1)
                if (canonical != null && canonical != url) {
                    loadInternal(canonical, depth + 1)
                } else {
                    null
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Single episode
    // ---------------------------------------------------------------------
    private suspend fun fetchEpisodeBundle(episodeId: String): Pair<EpisodeContent, VideoInfoResponse?>? {
        val infoResp = getWithSession(
            "https://platform-api.tver.jp/service/api/v1/callEpisode/$episodeId"
        ).parsedSafe<EpisodeInfoResponse>()
        val ep = infoResp?.result?.episode?.content ?: return null

        val version = ep.version?.takeIf { it.isNotBlank() } ?: "5"
        val videoInfoResp = app.get(
            "https://statics.tver.jp/content/episode/$episodeId.json",
            params = mapOf("v" to version),
            headers = mapOf("Referer" to "$mainUrl/")
        )
        val videoInfo = if (videoInfoResp.code in 200..299) {
            runCatching { parseJson<VideoInfoResponse>(videoInfoResp.text) }.getOrNull()
        } else {
            null
        }
        return ep to videoInfo
    }

    private fun VideoInfoResponse.toPlaybackData(episodeId: String): PlaybackData = PlaybackData(
        episodeId = episodeId,
        brightcoveAccountId = video?.accountID?.takeIf { it.isNotBlank() },
        brightcoveVideoId = video?.videoRefID?.takeIf { it.isNotBlank() }
            ?: video?.videoID?.takeIf { it.isNotBlank() },
        streaksProjectId = streaks?.projectID?.takeIf { it.isNotBlank() },
        streaksRefId = streaks?.videoRefID?.takeIf { it.isNotBlank() }
    )

    private suspend fun loadEpisode(episodeId: String, url: String): LoadResponse? {
        val (ep, videoInfo) = fetchEpisodeBundle(episodeId) ?: return null
        val version = ep.version?.takeIf { it.isNotBlank() } ?: "5"
        val title = listOfNotNull(ep.seriesTitle, ep.title)
            .joinToString(" ")
            .ifBlank { videoInfo?.title ?: episodeId }

        val playback = videoInfo?.toPlaybackData(episodeId) ?: PlaybackData(episodeId = episodeId)

        return newMovieLoadResponse(title, url, TvType.Movie, playback.toJson()) {
            this.posterUrl = buildPoster(episodeId, version)
            this.plot = videoInfo?.description ?: ep.description
            this.year = videoInfo?.releaseYear
        }
    }

    // ---------------------------------------------------------------------
    // Series -> Season -> Episodes (season & episode ascending + retry + log skip)
    // ---------------------------------------------------------------------
    private suspend fun loadSeries(seriesId: String, url: String): LoadResponse {
        val (seriesResp, seasonsResp) = coroutineScope {
            val seriesDeferred = async {
                retryOnFailure(2) {
                    getWithSession(
                        "https://platform-api.tver.jp/service/api/v2/callSeries/$seriesId"
                    ).parsedSafe<SeriesInfoResponse>()
                }
            }
            val seasonsDeferred = async {
                retryOnFailure(2) {
                    app.get(
                        "https://service-api.tver.jp/api/v1/callSeriesSeasons/$seriesId",
                        headers = PLATFORM_HEADERS
                    ).parsedSafe<SeasonsResponse>()
                }
            }
            seriesDeferred.await() to seasonsDeferred.await()
        }

        val seriesContent = seriesResp?.result?.content?.content
        val seriesTitle = seriesContent?.title?.takeIf { it.isNotBlank() } ?: seriesId
        val seasonIds = seasonsResp?.result?.contents.orEmpty()
            .filter { it.type == "season" }
            .mapNotNull { it.content?.id?.takeIf { id -> id.isNotBlank() } }
            .asReversed()

        val seenEpIds = mutableSetOf<String>()
        val episodes = mutableListOf<Episode>()

        seasonIds.forEachIndexed { index, seasonId ->
            val seasonNum = index + 1
            try {
                val epsResp = retryOnFailure(2) {
                    getWithSession(
                        "https://platform-api.tver.jp/service/api/v1/callSeasonEpisodes/$seasonId"
                    ).parsedSafe<SeasonEpisodesResponse>()
                }

                val rawContents = epsResp?.result?.contents.orEmpty().asReversed()
                val seasonEpisodes = rawContents.mapNotNull { item ->
                    val c = item.content
                    if (c == null) {
                        Log.d(name, "Skip item kosong di season=$seasonId type=${item.type}")
                        return@mapNotNull null
                    }
                    val epId = c.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    if (item.type != "episode") {
                        Log.d(name, "Skip non-episode: id=$epId type=${item.type} title=${c.title}")
                        return@mapNotNull null
                    }
                    if (!seenEpIds.add(epId)) return@mapNotNull null

                    val epTitle = listOfNotNull(c.seriesTitle, c.title)
                        .joinToString(" ")
                        .ifBlank { epId }

                    newEpisode("$mainUrl/episodes/$epId") {
                        this.name = epTitle
                        this.episode = extractEpisodeNumber(c)
                        this.season = seasonNum
                        this.posterUrl = buildPoster(epId, c.version?.takeIf { it.isNotBlank() } ?: "5")
                        this.description = c.description
                    }
                }.sortedWith(
                    compareBy<Episode>(
                        { it.season ?: 1 },
                        { it.episode ?: Int.MAX_VALUE }
                    )
                )

                episodes.addAll(seasonEpisodes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(name, "Gagal memuat season '$seasonId' setelah retry: ${e.message}")
            }
        }

        return newTvSeriesLoadResponse(seriesTitle, url, TvType.TvSeries, episodes) {
            this.posterUrl = seriesContent?.thumbnailUrl?.takeIf { it.isNotBlank() }
                ?: episodes.firstOrNull()?.posterUrl
            this.plot = seriesContent?.description
        }
    }

    // =====================================================================
    // LOAD LINKS — STREAKS primary, Brightcove fallback
    // =====================================================================
    private suspend fun resolvePlaybackData(data: String): PlaybackData? {
        val trimmed = data.trim()
        if (trimmed.startsWith("{")) {
            val parsed = runCatching { parseJson<PlaybackData>(trimmed) }.getOrNull()
            if (parsed != null) {
                val hasStreaks = !parsed.streaksProjectId.isNullOrBlank() && !parsed.streaksRefId.isNullOrBlank()
                val hasBrightcove = !parsed.brightcoveAccountId.isNullOrBlank() && !parsed.brightcoveVideoId.isNullOrBlank()
                if (hasStreaks || hasBrightcove) return parsed

                val epId = parsed.episodeId?.takeIf { it.isNotBlank() } ?: return null
                return fetchEpisodeBundle(epId)?.second?.toPlaybackData(epId)
            }
        }

        val epId = EPISODE_ID_REGEX.find(trimmed)?.groupValues?.get(1)
            ?: trimmed.takeIf { it.matches(PLAIN_ID_REGEX) }
            ?: return null

        return fetchEpisodeBundle(epId)?.second?.toPlaybackData(epId)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pb = resolvePlaybackData(data)
            ?: throw ErrorLoadingException("Gagal membaca data episode TVer")

        var ok = false
        var lastError: Throwable? = null

        if (!pb.streaksProjectId.isNullOrBlank() && !pb.streaksRefId.isNullOrBlank()) {
            try {
                ok = extractStreaks(pb, callback, subtitleCallback)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Log.e(name, "STREAKS gagal: ${e.message}")
            }
        }

        if (!ok && !pb.brightcoveAccountId.isNullOrBlank() && !pb.brightcoveVideoId.isNullOrBlank()) {
            try {
                ok = extractBrightcove(pb, callback)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Log.e(name, "Brightcove gagal: ${e.message}")
            }
        }

        if (!ok && lastError is ErrorLoadingException) {
            throw lastError
        }

        return ok
    }

    // ---------------------------------------------------------------------
    // STREAKS
    // ---------------------------------------------------------------------
    private suspend fun extractStreaks(
        pb: PlaybackData,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Boolean {
        val projectId = pb.streaksProjectId ?: return false
        val rawRef = pb.streaksRefId ?: return false
        val mediaId = if (rawRef.startsWith("ref:")) rawRef else "ref:$rawRef"
        val url = "$STREAKS_API_BASE/$projectId/medias/$mediaId"

        var json: JSONObject? = null
        for (attempt in 0..1) {
            val apiKey = resolveStreaksApiKey(projectId)
            val resp = app.get(
                url,
                headers = buildMap {
                    put("Accept", "application/json")
                    put("Origin", mainUrl)
                    put("Referer", "$mainUrl/")
                    if (!apiKey.isNullOrBlank()) put("X-Streaks-Api-Key", apiKey)
                }
            )
            val body = resp.text

            if (resp.code in 400..599) {
                val errJson = runCatching { JSONObject(body) }.getOrNull()
                val code = errJson?.optString("code").orEmpty()
                val msg = errJson?.optString("message").orEmpty()
                val errId = errJson?.optInt("id", -1) ?: -1

                if (code == "REQUEST_FAILED" && errId == 126 && attempt == 0) {
                    invalidateStreaksCache()
                    continue
                }
                if (code == "REQUEST_FAILED") {
                    when (errId) {
                        124 -> throw ErrorLoadingException("Geo-restricted: hanya bisa diakses dari Jepang")
                        126 -> throw ErrorLoadingException("Access denied — API key invalid/expired")
                    }
                }
                if (code == "MEDIA_NOT_FOUND") {
                    throw ErrorLoadingException("Media tidak ditemukan: $msg")
                }
                if (code.isNotBlank() || msg.isNotBlank()) {
                    throw ErrorLoadingException("$code ($errId): $msg")
                }
                throw ErrorLoadingException("STREAKS HTTP ${resp.code}")
            }

            json = runCatching { JSONObject(body) }.getOrNull()
                ?: throw ErrorLoadingException("Respons JSON STREAKS tidak valid")
            break
        }

        val payload = json ?: return false
        val sources = payload.optJSONArray("sources") ?: return false
        val seenUrls = mutableSetOf<String>()
        var found = false
        var drm = false

        for (i in 0 until sources.length()) {
            val s = sources.getJSONObject(i)
            if (s.has("key_systems")) {
                drm = true
                continue
            }

            val srcUrl = s.optString("src").trim()
            if (srcUrl.isBlank() || !seenUrls.add(srcUrl)) continue

            val linkType = detectLinkType(s.optString("type"), srcUrl) ?: continue
            callback.invoke(
                newExtractorLink(name, "$name (STREAKS)", srcUrl, linkType) {
                    this.quality = Qualities.Unknown.value
                    this.referer = "$mainUrl/"
                }
            )
            found = true
        }

        if (!found && drm) {
            throw ErrorLoadingException("DRM protected — tidak didukung")
        }

        if (found) {
            val tracks = payload.optJSONArray("tracks")
            if (tracks != null) {
                val seenSubs = mutableSetOf<String>()
                for (i in 0 until tracks.length()) {
                    val t = tracks.getJSONObject(i)
                    val kind = t.optString("kind")
                    if (kind != "captions" && kind != "subtitles") continue
                    val src = t.optString("src").trim()
                    if (src.isBlank() || !seenSubs.add(src)) continue
                    val lang = t.optString("srclang").lowercase().ifBlank { "ja" }
                    subtitleCallback.invoke(newSubtitleFile(lang, src))
                }
            }
        }

        return found
    }

    private suspend fun invalidateStreaksCache() {
        streaksMutex.withLock {
            cachedStreaksInfo = null
            cachedStreaksMonth = -1
            cachedStreaksAtMs = 0L
        }
    }

    private suspend fun resolveStreaksApiKey(projectId: String): String? {
        val jstMonth = currentJstMonth()
        val now = System.currentTimeMillis()
        val info = streaksMutex.withLock {
            val expired = cachedStreaksInfo == null ||
                cachedStreaksMonth != jstMonth ||
                (now - cachedStreaksAtMs) > STREAKS_CACHE_TTL_MS

            if (expired) {
                try {
                    val resp = app.get("https://player.tver.jp/player/streaks_info_v2.json")
                    if (resp.code in 200..299) {
                        cachedStreaksInfo = JSONObject(resp.text)
                        cachedStreaksMonth = jstMonth
                        cachedStreaksAtMs = now
                    } else {
                        Log.w(name, "Gagal ambil streaks_info_v2.json: HTTP ${resp.code}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(name, "Gagal resolve STREAKS API key: ${e.message}")
                }
            }
            cachedStreaksInfo
        } ?: return null

        val project = info.optJSONObject(projectId) ?: return null
        val idx = if (jstMonth % 6 == 0) 6 else jstMonth % 6
        return project.optJSONObject("api_key")?.optString("key0$idx")?.takeIf { it.isNotBlank() }
    }

    // ---------------------------------------------------------------------
    // Brightcove fallback
    // ---------------------------------------------------------------------
    private suspend fun extractBrightcove(
        pb: PlaybackData,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val accountId = pb.brightcoveAccountId ?: return false
        val rawVid = pb.brightcoveVideoId ?: return false
        val vidId = if (rawVid.startsWith("ref:")) rawVid else "ref:$rawVid"

        val playerResp = app.get("https://players.brightcove.net/$accountId/default_default/index.html?videoId=$vidId")
        if (playerResp.code !in 200..299) {
            throw ErrorLoadingException("Brightcove player HTTP ${playerResp.code}")
        }
        val policyKey = POLICY_KEY_REGEX.find(playerResp.text)?.groupValues?.get(1) ?: return false

        val playbackResp = app.get(
            "https://edge.api.brightcove.com/playback/v1/accounts/$accountId/videos/$vidId",
            headers = mapOf(
                "Accept" to "application/json;pk=$policyKey",
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/"
            )
        )
        if (playbackResp.code !in 200..299) {
            throw ErrorLoadingException("Brightcove playback HTTP ${playbackResp.code}")
        }

        val json = runCatching { JSONObject(playbackResp.text) }.getOrNull() ?: return false
        val sources = json.optJSONArray("sources") ?: return false
        val seenUrls = mutableSetOf<String>()
        var found = false
        var drm = false

        for (i in 0 until sources.length()) {
            val s = sources.getJSONObject(i)
            if (s.has("key_systems")) {
                drm = true
                continue
            }

            val src = s.optString("src").trim()
            if (src.isBlank() || !seenUrls.add(src)) continue

            val linkType = detectLinkType(s.optString("container"), src) ?: ExtractorLinkType.VIDEO
            val height = s.optInt("height", 0)
            callback.invoke(
                newExtractorLink(name, "$name (Brightcove)", src, linkType) {
                    this.quality = if (height > 0) height else Qualities.Unknown.value
                    this.referer = "$mainUrl/"
                }
            )
            found = true
        }

        if (!found && drm) {
            throw ErrorLoadingException("DRM protected — tidak didukung")
        }

        return found
    }
}

// =====================================================================
// DATA CLASSES
// =====================================================================

data class PlatformTokenResponse(@JsonProperty("result") val result: PlatformTokenResult? = null)
data class PlatformTokenResult(
    @JsonProperty("platform_uid") val platformUid: String? = null,
    @JsonProperty("platform_token") val platformToken: String? = null
)

data class TagSearchResponse(@JsonProperty("result") val result: TagSearchResult? = null)
data class TagSearchResult(@JsonProperty("contents") val contents: List<ContentItem>? = null)

data class ContentItem(
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("content") val content: EpisodeContent? = null
)

data class EpisodeContent(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("seriesTitle") val seriesTitle: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("version") val version: String? = null,
    @JsonProperty("no") val no: Int? = null,
    @JsonProperty("thumbnailUrl") val thumbnailUrl: String? = null,
    @JsonProperty("seriesID") val seriesID: String? = null,
    @JsonProperty("seasonID") val seasonID: String? = null,
    @JsonProperty("productionProviderName") val productionProviderName: String? = null,
    @JsonProperty("broadcastDateLabel") val broadcastDateLabel: String? = null
)

data class EpisodeInfoResponse(@JsonProperty("result") val result: EpisodeInfoResult? = null)
data class EpisodeInfoResult(@JsonProperty("episode") val episode: EpisodeData? = null)
data class EpisodeData(@JsonProperty("content") val content: EpisodeContent? = null)

data class SeriesInfoResponse(@JsonProperty("result") val result: SeriesInfoResult? = null)
data class SeriesInfoResult(@JsonProperty("content") val content: SeriesInfoContentWrapper? = null)
data class SeriesInfoContentWrapper(@JsonProperty("content") val content: SeriesContent? = null)
data class SeriesContent(
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("thumbnailUrl") val thumbnailUrl: String? = null
)

data class SeasonsResponse(@JsonProperty("result") val result: SeasonsResult? = null)
data class SeasonsResult(@JsonProperty("contents") val contents: List<ContentItem>? = null)

data class SeasonEpisodesResponse(@JsonProperty("result") val result: SeasonEpisodesResult? = null)
data class SeasonEpisodesResult(@JsonProperty("contents") val contents: List<ContentItem>? = null)

data class VideoInfoResponse(
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("releaseYear") val releaseYear: Int? = null,
    @JsonProperty("video") val video: VideoRef? = null,
    @JsonProperty("streaks") val streaks: StreaksRef? = null
)

data class VideoRef(
    @JsonProperty("videoRefID") val videoRefID: String? = null,
    @JsonProperty("videoID") val videoID: String? = null,
    @JsonProperty("accountID") val accountID: String? = null
)

data class StreaksRef(
    @JsonProperty("videoRefID") val videoRefID: String? = null,
    @JsonProperty("projectID") val projectID: String? = null
)

data class PlaybackData(
    val episodeId: String? = null,
    val brightcoveAccountId: String? = null,
    val brightcoveVideoId: String? = null,
    val streaksProjectId: String? = null,
    val streaksRefId: String? = null
)