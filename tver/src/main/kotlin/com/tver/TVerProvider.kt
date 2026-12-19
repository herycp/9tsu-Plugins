package com.tver

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.api.Log
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import java.time.ZonedDateTime

class TVerProvider : MainAPI() {
    override var mainUrl = "https://tver.jp"
    override var name = "TVer"
    override var lang = "ja"
    override var hasQuickSearch = true
    override var supportedTypes = setOf(TvType.TvSeries, TvType.Movie)
    override var vpnStatus = VPNStatus.Required          // Geo-restricted: JP only
    override var mainPage = true

    private var platformUid: String? = null
    private var platformToken: String? = null

    private val tags = listOf("variety", "drama", "anime", "documentary", "sports", "other")
    private val platformHeaders = mapOf("x-tver-platform-type" to "web")
    private val streaksApiBase = "https://playback.api.streaks.jp/v1/projects"
    private val streaksSsaiBase = "https://ssai.api.streaks.jp/v1/projects"

    // =====================================================================
    // SESSION
    // =====================================================================
    private suspend fun ensureSession() {
        if (platformUid != null && platformToken != null) return
        val resp = app.post(
            "https://platform-api.tver.jp/v2/api/platform_users/browser/create",
            data = mapOf("device_type" to "pc"),
            headers = mapOf(
                "Origin" to "https://s.tver.jp",
                "Referer" to "https://s.tver.jp/",
                "Content-Type" to "application/x-www-form-urlencoded",
                "x-tver-platform-type" to "web"
            )
        ).parsedSafe<PlatformTokenResponse>()
        platformUid = resp?.result?.platformUid
        platformToken = resp?.result?.platformToken
    }

    private fun platformQuery(): Map<String, String> = mapOf(
        "platform_uid" to (platformUid ?: ""),
        "platform_token" to (platformToken ?: "")
    )

    private fun buildPoster(episodeId: String, version: String = "5", size: String = "small"): String =
        "https://statics.tver.jp/images/content/thumbnail/episode/$size/$episodeId.jpg?v=$version"

    // =====================================================================
    // HOME PAGE — tag categories
    // =====================================================================
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureSession()
        val lists = mutableListOf<HomePageList>()
        for (tag in tags) {
            val list = fetchTagEpisodes(tag)
            if (list.isNotEmpty()) {
                lists.add(HomePageList(tag.replaceFirstChar { it.uppercase() }, list, true))
            }
        }
        return newHomePageResponse(lists, true)
    }

    private suspend fun fetchTagEpisodes(tag: String): List<SearchResponse> {
        val url = "https://platform-api.tver.jp/service/api/v1/callTagSearch/$tag"
        val response = app.get(url, query = platformQuery(), headers = platformHeaders)
            .parsedSafe<TagSearchResponse>()
        val out = mutableListOf<SearchResponse>()
        response?.result?.contents?.forEach { item ->
            if (item.type != "episode") return@forEach
            val c = item.content ?: return@forEach
            val id = c.id ?: return@forEach
            out.add(newMovieSearchResponse(
                name = listOfNotNull(c.seriesTitle, c.title).joinToString(" ").ifBlank { id },
                url = "$mainUrl/episodes/$id",
                apiName = name,
                type = TvType.TvSeries,
                posterUrl = buildPoster(id, c.version ?: "5")
            ))
        }
        return out
    }

    // =====================================================================
    // SEARCH (TVer tidak punya search endpoint publik → fallback ke tag)
    // =====================================================================
    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.lowercase().trim()
        return if (q in tags) fetchTagEpisodes(q) else emptyList()
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // =====================================================================
    // LOAD — dispatcher berdasarkan tipe URL
    // =====================================================================
    override suspend fun load(url: String): LoadResponse? {
        val match = Regex("tver\\.jp/(series|episodes?|corner|feature|lp)/([a-zA-Z0-9]+)")
            .find(url) ?: return null
        val type = match.groupValues[1]
        val id   = match.groupValues[2]

        ensureSession()

        return when (type) {
            "series"    -> loadSeries(id, url)
            "episodes"  -> loadEpisode(id, url)
            else        -> {
                // corner / lp / feature → resolve ke canonical URL via HTML
                val webpage = app.get(url).text
                val canonical = Regex("canonical\"\\s*href=\"(https?://tver\\.jp/[^\"]+)\"")
                    .find(webpage)?.groupValues?.get(1)
                    ?: Regex("&link=(https?://tver\\.jp/[^?&]+)[?&]")
                        .find(webpage)?.groupValues?.get(1)
                if (canonical != null) load(canonical) else null
            }
        }
    }

    // ---------------------------------------------------------------------
    // Single episode → MovieLoadResponse (satu video)
    // ---------------------------------------------------------------------
    private suspend fun loadEpisode(episodeId: String, url: String): LoadResponse? {
        val infoResp = app.get(
            "https://platform-api.tver.jp/service/api/v1/callEpisode/$episodeId",
            query = platformQuery(),
            headers = platformHeaders
        ).parsedSafe<EpisodeInfoResponse>()
        val ep = infoResp?.result?.episode?.content ?: return null

        val version = ep.version ?: "5"
        val videoInfoText = app.get(
            "https://statics.tver.jp/content/episode/$episodeId.json",
            query = mapOf("v" to version),
            headers = mapOf("Referer" to "https://tver.jp/")
        ).text
        val videoInfo = parseJson<VideoInfoResponse>(videoInfoText)

        val title = listOfNotNull(ep.seriesTitle, ep.title)
            .joinToString(" ").ifBlank { videoInfo.title ?: episodeId }

        val playback = PlaybackData(
            episodeId            = episodeId,
            brightcoveAccountId  = videoInfo.video?.accountID,
            brightcoveVideoId    = videoInfo.video?.videoRefID ?: videoInfo.video?.videoID,
            streaksProjectId     = videoInfo.streaks?.projectID,
            streaksRefId         = videoInfo.streaks?.videoRefID
        )

        return newMovieLoadResponse(
            title, url, TvType.TvSeries, toJson(playback)
        ) {
            this.posterUrl = buildPoster(episodeId, version)
            this.plot      = videoInfo.description ?: ep.description
            this.year      = videoInfo.releaseYear
        }
    }

    // ---------------------------------------------------------------------
    // Series → TvSeriesLoadResponse (dengan season + episodes)
    // ---------------------------------------------------------------------
    private suspend fun loadSeries(seriesId: String, url: String): LoadResponse? {
        // 1) Series info
        val seriesResp = app.get(
            "https://platform-api.tver.jp/service/api/v2/callSeries/$seriesId",
            query = platformQuery(),
            headers = platformHeaders
        ).parsedSafe<SeriesInfoResponse>()

        val seriesTitle = seriesResp?.result?.content?.content?.title ?: seriesId
        val seriesPoster = seriesResp?.result?.content?.content?.thumbnailUrl

        // 2) Daftar season
        val seasonsResp = app.get(
            "https://service-api.tver.jp/api/v1/callSeriesSeasons/$seriesId",
            headers = platformHeaders
        ).parsedSafe<SeasonsResponse>()

        val seasonIds = seasonsResp?.result?.contents
            ?.filter { it.type == "season" }
            ?.mapNotNull { it.content?.id } ?: emptyList()

        // 3) Iterasi tiap season → episodes
        val episodes = mutableListOf<Episode>()
        var seasonIndex = 0
        for (seasonId in seasonIds) {
            seasonIndex++
            val epsResp = app.get(
                "https://platform-api.tver.jp/service/api/v1/callSeasonEpisodes/$seasonId",
                query = platformQuery(),
                headers = platformHeaders
            ).parsedSafe<SeasonEpisodesResponse>()

            epsResp?.result?.contents?.forEach { item ->
                if (item.type != "episode") return@forEach
                val c = item.content ?: return@forEach
                val epId = c.id ?: return@forEach
                val epTitle = listOfNotNull(c.seriesTitle, c.title)
                    .joinToString(" ").ifBlank { epId }

                episodes.add(newEpisode("$mainUrl/episodes/$epId") {
                    this.name        = epTitle
                    this.episode     = c.no
                    this.posterUrl   = buildPoster(epId, c.version ?: "5")
                    this.description = c.description
                    this.pickSeasonName = "Season $seasonIndex"
                })
            }
        }

        return newTvSeriesLoadResponse(seriesTitle, url, TvType.TvSeries, episodes) {
            this.posterUrl = seriesPoster
            this.plot      = seriesResp?.result?.content?.content?.description
        }
    }

    // =====================================================================
    // LOAD LINKS — STREAKS primary, Brightcove fallback
    // =====================================================================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pb = parseJson<PlaybackData>(data)
        var ok = false

        // 1) STREAKS (backend utama TVer)
        if (pb.streaksProjectId != null && pb.streaksRefId != null) {
            try {
                ok = extractStreaks(pb, callback, subtitleCallback)
            } catch (e: Exception) {
                Log.e("TVer", "STREAKS gagal: ${e.message}")
            }
        }

        // 2) Fallback Brightcove (deprecated)
        if (!ok && pb.brightcoveAccountId != null && pb.brightcoveVideoId != null) {
            try {
                ok = extractBrightcove(pb, callback)
            } catch (e: Exception) {
                Log.e("TVer", "Brightcove gagal: ${e.message}")
            }
        }

        return ok
    }

    // ---------------------------------------------------------------------
    // STREAKS — implementasi lengkap sesuai streaks.py
    // ---------------------------------------------------------------------
    private suspend fun extractStreaks(
        pb: PlaybackData,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Boolean {
        val projectId = pb.streaksProjectId ?: return false
        val rawRef    = pb.streaksRefId ?: return false
        val mediaId   = if (rawRef.startsWith("ref:")) rawRef else "ref:$rawRef"

        // 1) API key dari streaks_info_v2.json — rotasi bulanan (JST)
        val apiKey = resolveStreaksApiKey(projectId)

        // 2) Request playback API
        val url = "$streaksApiBase/$projectId/medias/$mediaId"
        val resp = app.get(url, headers = buildMap {
            put("Accept", "application/json")
            put("Origin", "https://players.streaks.jp")
            put("Referer", "https://tver.jp/")
            if (apiKey != null) put("X-Streaks-Api-Key", apiKey)
        })

        // 3) Handle error codes (sesuai streaks.py)
        if (resp.code in 400..599) {
            val body = resp.text
            val json = runCatching { JSONObject(body) }.getOrNull()
            val code = json?.optString("code").orEmpty()
            val msg  = json?.optString("message").orEmpty()
            val errId = json?.optInt("id", -1) ?: -1

            if (code == "REQUEST_FAILED") {
                when (errId) {
                    124 -> throw ErrorLoadingException("Geo-restricted: hanya bisa diakses dari Jepang")
                    126 -> throw ErrorLoadingException("Access denied — API key invalid/expired")
                }
            }
            if (code == "MEDIA_NOT_FOUND") {
                throw ErrorLoadingException("Media tidak ditemukan: $code $msg")
            }
            if (code.isNotBlank() || msg.isNotBlank()) {
                throw ErrorLoadingException("$code ($errId): $msg")
            }
        }

        val json = JSONObject(resp.text)

        // 4) Sources — dukung HLS, skip DRM
        val sources = json.optJSONArray("sources") ?: return false
        var found = false
        var drm = false

        for (i in 0 until sources.length()) {
            val s = sources.getJSONObject(i)
            if (s.has("key_systems")) { drm = true; continue }

            val srcUrl = s.optString("src")
            if (srcUrl.isBlank()) continue

            val mime = s.optString("type").lowercase()
            val linkType = when {
                mime.contains("mpegurl") || srcUrl.contains(".m3u8") -> ExtractorLinkType.M3U8
                mime.contains("dash")    || srcUrl.contains(".mpd")  -> ExtractorLinkType.DASH
                else -> continue   // yt-dlp hanya support m3u8
            }

            callback.invoke(newExtractorLink(name, name, srcUrl, linkType) {
                quality = Qualities.Unknown.value
                referer = "https://tver.jp/"
            })
            found = true
        }

        if (!found && drm) {
            throw ErrorLoadingException("DRM protected — tidak didukung")
        }

        // 5) Subtitles / captions
        val tracks = json.optJSONArray("tracks")
        if (tracks != null) {
            for (i in 0 until tracks.length()) {
                val t = tracks.getJSONObject(i)
                val kind = t.optString("kind")
                if (kind != "captions" && kind != "subtitles") continue
                val src = t.optString("src")
                if (src.isBlank()) continue
                val lang = t.optString("srclang").lowercase().ifBlank { "ja" }
                subtitleCallback.invoke(newSubtitleFile(lang, src))
            }
        }

        return found
    }

    private suspend fun resolveStreaksApiKey(projectId: String): String? {
        return try {
            val infoText = app.get("https://player.tver.jp/player/streaks_info_v2.json").text
            val project = JSONObject(infoText).optJSONObject(projectId) ?: return null

            // key01..key06 berdasarkan bulan JST (% 6, 0 → 6)
            val jstMonth = ZonedDateTime.now(ZoneId.of("Asia/Tokyo")).monthValue
            val idx = if (jstMonth % 6 == 0) 6 else jstMonth % 6
            project.optJSONObject("api_key")?.optString("key0$idx")
        } catch (e: Exception) {
            Log.w("TVer", "Gagal resolve STREAKS API key: ${e.message}")
            null
        }
    }

    // ---------------------------------------------------------------------
    // Brightcove fallback (deprecated)
    // ---------------------------------------------------------------------
    private suspend fun extractBrightcove(
        pb: PlaybackData,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val accountId = pb.brightcoveAccountId ?: return false
        val rawVid    = pb.brightcoveVideoId  ?: return false
        val vidId     = if (rawVid.startsWith("ref:")) rawVid else "ref:$rawVid"

        val playerUrl = "https://players.brightcove.net/$accountId/default_default/index.html?videoId=$vidId"
        val html = app.get(playerUrl).text
        val policyKey = Regex("""policyKey["']?\s*[:=]\s*["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1) ?: return false

        val playbackUrl = "https://edge.api.brightcove.com/playback/v1/accounts/$accountId/videos/$vidId"
        val json = JSONObject(
            app.get(playbackUrl, headers = mapOf(
                "Accept" to "application/json;pk=$policyKey",
                "Origin" to "https://tver.jp",
                "Referer" to "https://tver.jp/"
            )).text
        )
        val sources = json.optJSONArray("sources") ?: return false

        var found = false
        for (i in 0 until sources.length()) {
            val s = sources.getJSONObject(i)
            val src = s.optString("src")
            if (src.isBlank()) continue
            val container = s.optString("container").lowercase()
            val type = when {
                container == "m3u8" || src.contains(".m3u8") -> ExtractorLinkType.M3U8
                container == "mpd"  || src.contains(".mpd")  -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            callback.invoke(newExtractorLink(name, name, src, type) {
                quality = getQualityFromName(s.optString("height").let { if (it.isBlank()) null else "${it}p" })
                referer = "https://tver.jp/"
            })
            found = true
        }
        return found
    }
}

// =====================================================================
// DATA CLASSES
// =====================================================================

data class PlatformTokenResponse(@JsonProperty("result") val result: PlatformTokenResult?)
data class PlatformTokenResult(
    @JsonProperty("platform_uid")   val platformUid: String?,
    @JsonProperty("platform_token") val platformToken: String?
)

data class TagSearchResponse(@JsonProperty("result") val result: TagSearchResult?)
data class TagSearchResult(@JsonProperty("contents") val contents: List<ContentItem>?)

data class ContentItem(
    @JsonProperty("type")    val type: String?,
    @JsonProperty("content") val content: EpisodeContent?
)

data class EpisodeContent(
    @JsonProperty("id")               val id: String?,
    @JsonProperty("title")            val title: String?,
    @JsonProperty("seriesTitle")      val seriesTitle: String?,
    @JsonProperty("description")      val description: String?,
    @JsonProperty("version")          val version: String?,
    @JsonProperty("no")               val no: Int?,
    @JsonProperty("thumbnailUrl")     val thumbnailUrl: String?,
    @JsonProperty("seriesID")         val seriesID: String?,
    @JsonProperty("seasonID")         val seasonID: String?,
    @JsonProperty("productionProviderName") val productionProviderName: String?,
    @JsonProperty("broadcastDateLabel")     val broadcastDateLabel: String?
)

data class EpisodeInfoResponse(@JsonProperty("result") val result: EpisodeInfoResult?)
data class EpisodeInfoResult(@JsonProperty("episode") val episode: EpisodeData?)
data class EpisodeData(@JsonProperty("content") val content: EpisodeContent?)

data class SeriesInfoResponse(@JsonProperty("result") val result: SeriesInfoResult?)
data class SeriesInfoResult(@JsonProperty("content") val content: SeriesInfoContentWrapper?)
data class SeriesInfoContentWrapper(@JsonProperty("content") val content: SeriesContent?)
data class SeriesContent(
    @JsonProperty("title")        val title: String?,
    @JsonProperty("description")  val description: String?,
    @JsonProperty("thumbnailUrl") val thumbnailUrl: String?
)

data class SeasonsResponse(@JsonProperty("result") val result: SeasonsResult?)
data class SeasonsResult(@JsonProperty("contents") val contents: List<ContentItem>?)

data class SeasonEpisodesResponse(@JsonProperty("result") val result: SeasonEpisodesResult?)
data class SeasonEpisodesResult(@JsonProperty("contents") val contents: List<ContentItem>?)

data class VideoInfoResponse(
    @JsonProperty("title")       val title: String?,
    @JsonProperty("description") val description: String?,
    @JsonProperty("releaseYear") val releaseYear: Int?,
    @JsonProperty("video")       val video: VideoRef?,
    @JsonProperty("streaks")     val streaks: StreaksRef?
)
data class VideoRef(
    @JsonProperty("videoRefID") val videoRefID: String?,
    @JsonProperty("videoID")    val videoID: String?,
    @JsonProperty("accountID")  val accountID: String?
)
data class StreaksRef(
    @JsonProperty("videoRefID") val videoRefID: String?,
    @JsonProperty("projectID")  val projectID: String?
)

data class PlaybackData(
    val episodeId: String?,
    val brightcoveAccountId: String?,
    val brightcoveVideoId: String?,
    val streaksProjectId: String?,
    val streaksRefId: String?
)