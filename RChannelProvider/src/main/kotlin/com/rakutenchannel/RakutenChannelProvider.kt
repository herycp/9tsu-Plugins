package com.rakutenchannel

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import kotlinx.coroutines.runBlocking
import java.net.URLEncoder

class RakutenChannelProvider : MainAPI() {
    override var mainUrl = "https://channel.rakuten.co.jp"
    override var name = "Rakuten Channel"
    override val hasMainPage = true
    override var lang = "ja"
    override val supportedTypes = setOf(
        TvType.TvSeries,
        TvType.Movie,
        TvType.Anime,
        TvType.Live
    )

    private val apiBase = "https://backendapi.channel.rakuten.co.jp/platform/content"
    private val TAG = "RakutenProvider"

    companion object {
        private const val KOYEB_PROXY_BASE = "https://obnoxious-elysia-herycp-161a17d4.koyeb.app/api/rakuten/playlist.m3u"
        private const val EZDRM_PROXY = "https://widevine-dash.ezdrm.com/proxy?pX=97B7F0&token="
        private const val PAGE_SIZE = 10

        // UUID standar Widevine (sama dengan WIDEVINE_DRM_UUID di Cloudstream)
        private const val WIDEVINE_UUID = "edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
    }

    // --- DYNAMIC MAIN PAGE ---
    override val mainPage = runBlocking {
        try {
            val res = app.get("$apiBase/vods?platform=WEB", headers = getHeaders())
                .parsedSafe<ApiResponse>()
            res?.data?.map { channel ->
                val chTitle = channel.title ?: "Channel ${channel.id}"
                MainPageData(chTitle, "ch:${channel.id}")
            } ?: emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "Gagal memuat mainPage dinamis", e)
            emptyList()
        }
    }

    // --- DATA MODELS ---
    data class ApiResponse(
        @JsonProperty("status") val status: Int? = null,
        @JsonProperty("page") val page: PageInfo? = null,
        @JsonProperty("data") val data: List<ChannelData>? = null
    )

    data class PageInfo(
        @JsonProperty("pageSize") val pageSize: Int? = null,
        @JsonProperty("pageNumber") val pageNumber: Int? = null,
        @JsonProperty("totalCount") val totalCount: Int? = null
    )

    data class ChannelData(
        @JsonProperty("id") val id: Int,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("manifestUrl") val manifestUrl: String? = null,
        @JsonProperty("thumbnailUrl") val thumbnailUrl: String? = null,
        @JsonProperty("genreName") val genreName: String? = null,
        @JsonProperty("drm") val drm: DrmData? = null,
        @JsonProperty("vods") val vods: List<VodItem>? = null
    )

    data class DrmData(
        @JsonProperty("expiry") val expiry: String? = null,
        @JsonProperty("fairplayToken") val fairplayToken: String? = null,
        @JsonProperty("playreadyToken") val playreadyToken: String? = null,
        @JsonProperty("widevineToken") val widevineToken: String? = null
    )

    data class VodItem(
        @JsonProperty("id") val id: Int,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("thumbnailUrl") val thumbnailUrl: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("channelId") val channelId: Int? = null,
        @JsonProperty("duration") val duration: Double? = null,
        @JsonProperty("genreName") val genreName: String? = null,
        @JsonProperty("seriesId") val seriesId: Int? = null,
        @JsonProperty("seriesTitle") val seriesTitle: String? = null,
        @JsonProperty("seasonId") val seasonId: Int? = null,
        @JsonProperty("seasonTitle") val seasonTitle: String? = null,
        @JsonProperty("vodStatus") val vodStatus: Int? = null,
        @JsonProperty("vodUrl") val vodUrl: String? = null,
        @JsonProperty("vodStart") val vodStart: String? = null
    )

    data class LoadPayload(
        val vod: VodItem,
        val widevineToken: String? = null,
        val channelTitle: String? = null
    )

    data class LinkPayload(
        val url: String,
        val widevineToken: String? = null
    )

    // --- HELPER FUNCTIONS ---
    private fun getHeaders(): Map<String, String> = mapOf(
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl,
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    )

    private fun VodItem.toSearchResponse(channel: ChannelData): SearchResponse? {
        if (this.vodUrl.isNullOrBlank() && this.seriesId == null) return null

        val hasLicense = !channel.drm?.widevineToken.isNullOrBlank()
        val rawTitle = if (!this.seriesTitle.isNullOrBlank()) this.seriesTitle else this.title ?: "Untitled"
        val displayTitle = if (hasLicense) "[DRM] $rawTitle" else rawTitle
        val isSeries = this.seriesId != null
        val payload = LoadPayload(
            vod = this,
            widevineToken = channel.drm?.widevineToken,
            channelTitle = channel.title
        ).toJson()

        return if (isSeries) {
            newTvSeriesSearchResponse(displayTitle, payload, TvType.TvSeries) {
                this.posterUrl = thumbnailUrl ?: channel.thumbnailUrl
            }
        } else {
            newMovieSearchResponse(displayTitle, payload, TvType.Movie) {
                this.posterUrl = thumbnailUrl ?: channel.thumbnailUrl
            }
        }
    }

    // --- MAIN PAGE & PAGINATION ---
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.name.isNullOrBlank()) {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
            val res = app.get("$apiBase/vods?platform=WEB", headers = getHeaders())
                .parsedSafe<ApiResponse>() ?: return newHomePageResponse(emptyList(), hasNext = false)
            val allChannels = res.data ?: emptyList()
            val homeLists = allChannels.mapNotNull { channel ->
                val items = channel.vods?.mapNotNull { vod -> vod.toSearchResponse(channel) }
                    ?.distinctBy { it.name } ?: emptyList()
                if (items.isEmpty()) return@mapNotNull null
                HomePageList(
                    name = channel.title ?: "Channel ${channel.id}",
                    list = items,
                    isHorizontalImages = true
                )
            }
            return newHomePageResponse(homeLists, hasNext = false)
        }

        val requestedChannelId = request.data?.removePrefix("ch:")?.toIntOrNull()
            ?: return newHomePageResponse(emptyList(), hasNext = false)
        val pagedUrl = "$apiBase/channel-vod?channelId=$requestedChannelId&platform=WEB&pageSize=$PAGE_SIZE&pageNo=$page"
        val pagedRes = app.get(pagedUrl, headers = getHeaders()).parsedSafe<ApiResponse>()
        val targetChannel = pagedRes?.data?.firstOrNull()
            ?: return newHomePageResponse(emptyList(), hasNext = false)

        val items = targetChannel.vods?.mapNotNull { vod -> vod.toSearchResponse(targetChannel) }
            ?.distinctBy { it.name } ?: emptyList()
        val totalCount = pagedRes.page?.totalCount ?: 0
        val hasNext = if (totalCount > 0) (page * PAGE_SIZE) < totalCount else items.size == PAGE_SIZE

        return newHomePageResponse(
            list = HomePageList(
                name = targetChannel.title ?: request.name,
                list = items,
                isHorizontalImages = true
            ),
            hasNext = hasNext
        )
    }

    // --- SEARCH ---
    override suspend fun search(query: String): List<SearchResponse> {
        val res = app.get("$apiBase/vods?platform=WEB", headers = getHeaders())
            .parsedSafe<ApiResponse>() ?: return emptyList()
        val results = mutableListOf<SearchResponse>()
        res.data?.forEach { channel ->
            channel.vods?.forEach { vod ->
                if (
                    vod.title?.contains(query, true) == true ||
                    vod.seriesTitle?.contains(query, true) == true ||
                    vod.description?.contains(query, true) == true
                ) {
                    vod.toSearchResponse(channel)?.let { results.add(it) }
                }
            }
        }
        return results
    }

    // --- DETAIL PAGE ---
    override suspend fun load(url: String): LoadResponse {
        val payload = parseJson<LoadPayload>(url)
        val vod = payload.vod
        val isSeries = vod.seriesId != null
        val displayTitle = if (!vod.seriesTitle.isNullOrBlank()) vod.seriesTitle else vod.title ?: "Untitled"
        val year = vod.vodStart?.take(4)?.toIntOrNull()
        val tags = listOfNotNull(vod.genreName, payload.channelTitle)

        if (isSeries) {
            val channelId = vod.channelId ?: 0
            val seasonId = vod.seasonId ?: 0
            val seriesUrl = "$apiBase/vods?channelId=$channelId&seasonId=$seasonId&platform=WEB"
            val seriesRes = app.get(seriesUrl, headers = getHeaders()).parsedSafe<ApiResponse>()
            val channelObj = seriesRes?.data?.firstOrNull()
            val token = channelObj?.drm?.widevineToken ?: payload.widevineToken
            val hasLicense = !token.isNullOrBlank()

            val episodeList = channelObj?.vods?.mapIndexedNotNull { index, ep ->
                if (ep.vodUrl.isNullOrBlank()) return@mapIndexedNotNull null
                val epRawTitle = ep.title ?: "Episode ${index + 1}"
                val epDisplayTitle = if (hasLicense) "[DRM] $epRawTitle" else epRawTitle
                val epLinkData = LinkPayload(url = ep.vodUrl, widevineToken = token).toJson()
                newEpisode(epLinkData) {
                    this.name = epDisplayTitle
                    this.episode = index + 1
                    this.posterUrl = ep.thumbnailUrl
                    this.description = ep.description
                    this.runTime = ep.duration?.div(60)?.toInt()
                }
            } ?: emptyList()

            return newTvSeriesLoadResponse(displayTitle, url, TvType.TvSeries, episodeList) {
                this.posterUrl = vod.thumbnailUrl
                this.backgroundPosterUrl = vod.thumbnailUrl
                this.plot = vod.description
                this.year = year
                this.tags = tags
            }
        }

        val movieLinkData = LinkPayload(
            url = vod.vodUrl ?: throw ErrorLoadingException("Stream URL tidak tersedia"),
            widevineToken = payload.widevineToken
        ).toJson()

        return newMovieLoadResponse(displayTitle, url, TvType.Movie, movieLinkData) {
            this.posterUrl = vod.thumbnailUrl
            this.backgroundPosterUrl = vod.thumbnailUrl
            this.plot = vod.description
            this.year = year
            this.tags = tags
            this.duration = vod.duration?.div(60)?.toInt()
        }
    }

    // --- PLAYBACK ---
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val linkPayload = parseJson<LinkPayload>(data)
        val streamUrl = linkPayload.url
        val widevineToken = linkPayload.widevineToken

        if (streamUrl.isBlank()) return false

        // ============================================================
        // 1. [OFFICIAL DRM API] — Coba pakai ExtractorLink resmi
        //    Cloudstream (non-DASH / HLS Widevine).
        // ============================================================
        if (!widevineToken.isNullOrBlank()) {
            try {
                val licenseUrl = "$EZDRM_PROXY$widevineToken"
                Log.d(TAG, "[Official DRM] Membuat ExtractorLink untuk: $streamUrl")
                Log.d(TAG, "[Official DRM] License URL: $licenseUrl")

                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} (Official DRM)",
                        url = streamUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = getHeaders()
                        this.drmUuid = WIDEVINE_UUID
                        this.licenseUrl = licenseUrl
                    }
                )
                Log.d(TAG, "[Official DRM] ExtractorLink berhasil dibuat.")
            } catch (e: Exception) {
                Log.e(TAG, "[Official DRM] Gagal membuat ExtractorLink official.", e)
            }
        }

        // ============================================================
        // 2. [BACKUP] — Koyeb M3U Proxy (server 3rd party).
        //    Tetap dikirim ke callback sebagai cadangan, jadi player
        //    bisa fallback kalau link official gagal.
        // ============================================================
        if (!widevineToken.isNullOrBlank()) {
            try {
                val licenseUrl = "$EZDRM_PROXY$widevineToken"
                val encodedStream = URLEncoder.encode(streamUrl, "UTF-8")
                val encodedLicense = URLEncoder.encode(licenseUrl, "UTF-8")
                val remotePlaylistUrl =
                    "$KOYEB_PROXY_BASE?stream=$encodedStream&license=$encodedLicense"

                Log.d(TAG, "[Koyeb Backup] Mengirim ke player via Koyeb M3U Proxy: $remotePlaylistUrl")

                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} (Koyeb Backup)",
                        url = remotePlaylistUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = getHeaders()
                    }
                )
                return true
            } catch (e: Exception) {
                Log.e(TAG, "[Koyeb Backup] Gagal membuat link cadangan.", e)
            }
        }

        // ============================================================
        // 3. [NON-DRM] — Playback langsung M3U8 biasa (tidak berubah).
        // ============================================================
        Log.d(TAG, "[NON-DRM] Mengirim stream langsung: $streamUrl")
        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = this.name,
                url = streamUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "$mainUrl/"
                this.headers = getHeaders()
            }
        )
        return true
    }
}