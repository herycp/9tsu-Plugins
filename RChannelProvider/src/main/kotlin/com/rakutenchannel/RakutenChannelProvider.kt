package com.rakutenchannel

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import java.util.UUID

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

    companion object {
        private val WIDEVINE_UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
        private const val EZDRM_PROXY = "https://widevine-dash.ezdrm.com/proxy?pX=97B7F0&token="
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

        val displayTitle = if (!this.seriesTitle.isNullOrBlank()) {
            this.seriesTitle
        } else {
            this.title ?: "Untitled"
        }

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
        // Jika request.data kosong/tidak valid, muat semua channel dari endpoint utama
        val requestedChannelId = request.data.removePrefix("ch:").toIntOrNull()

        if (requestedChannelId == null || page == 1) {
            val res = app.get("$apiBase/vods?platform=WEB", headers = getHeaders())
                .parsedSafe<ApiResponse>() ?: throw ErrorLoadingException("Gagal memuat API Rakuten Channel")

            val allChannels = res.data ?: emptyList()

            // Jika user menekan tombol More pada channel tertentu dan page > 1
            if (requestedChannelId != null && page > 1) {
                val pageSize = 10
                val pagedUrl = "$apiBase/channel-vod?channelId=$requestedChannelId&platform=WEB&pageSize=$pageSize&pageNo=$page"
                val pagedRes = app.get(pagedUrl, headers = getHeaders()).parsedSafe<ApiResponse>()
                val targetChannel = pagedRes?.data?.firstOrNull() ?: allChannels.find { it.id == requestedChannelId }
                val items = targetChannel?.vods?.mapNotNull { it.toSearchResponse(targetChannel) } ?: emptyList()
                val totalCount = pagedRes?.page?.totalCount ?: 0
                val hasNext = items.isNotEmpty() && ((page * pageSize) < totalCount || items.size == pageSize)

                return newHomePageResponse(
                    list = HomePageList(
                        name = targetChannel?.title ?: request.name,
                        list = items,
                        isHorizontalImages = true
                    ),
                    hasNext = hasNext
                )
            }

            // Halaman utama: tampilkan seluruh channel beserta 10 VOD awal per channel
            val homeLists = allChannels.mapNotNull { channel ->
                val items = channel.vods?.mapNotNull { vod ->
                    vod.toSearchResponse(channel)
                } ?: emptyList()

                if (items.isEmpty()) return@mapNotNull null

                HomePageList(
                    name = channel.title ?: "Channel ${channel.id}",
                    list = items,
                    isHorizontalImages = true
                )
            }

            return newHomePageResponse(homeLists, hasNext = true)
        }

        // Pagination next page untuk channel yang dipilih (page >= 2)
        val pageSize = 10
        val url = "$apiBase/channel-vod?channelId=$requestedChannelId&platform=WEB&pageSize=$pageSize&pageNo=$page"
        val res = app.get(url, headers = getHeaders()).parsedSafe<ApiResponse>()

        val channel = res?.data?.firstOrNull()
        val items = channel?.vods?.mapNotNull { it.toSearchResponse(channel) } ?: emptyList()

        val totalCount = res?.page?.totalCount ?: 0
        val hasNext = items.isNotEmpty() && ((page * pageSize) < totalCount || items.size == pageSize)

        return newHomePageResponse(
            list = HomePageList(
                name = channel?.title ?: request.name,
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
                val matchTitle = vod.title?.contains(query, ignoreCase = true) == true
                val matchSeries = vod.seriesTitle?.contains(query, ignoreCase = true) == true
                val matchDesc = vod.description?.contains(query, ignoreCase = true) == true

                if (matchTitle || matchSeries || matchDesc) {
                    vod.toSearchResponse(channel)?.let { results.add(it) }
                }
            }
        }
        return results
    }

    // --- DETAIL PAGE (SERIES VS SINGLE/MOVIE) ---

    override suspend fun load(url: String): LoadResponse {
        val payload = parseJson<LoadPayload>(url)
        val vod = payload.vod
        val isSeries = vod.seriesId != null

        val displayTitle = if (!vod.seriesTitle.isNullOrBlank()) {
            vod.seriesTitle
        } else {
            vod.title ?: "Untitled"
        }

        val year = vod.vodStart?.take(4)?.toIntOrNull()
        val tags = listOfNotNull(vod.genreName, payload.channelTitle)

        if (isSeries) {
            val channelId = vod.channelId ?: 0
            val seasonId = vod.seasonId ?: 0

            val seriesUrl = "$apiBase/vods?channelId=$channelId&seasonId=$seasonId&platform=WEB"
            val seriesRes = app.get(seriesUrl, headers = getHeaders()).parsedSafe<ApiResponse>()
            val channelObj = seriesRes?.data?.firstOrNull()
            val token = channelObj?.drm?.widevineToken ?: payload.widevineToken

            val episodeList = channelObj?.vods?.mapIndexedNotNull { index, ep ->
                if (ep.vodUrl.isNullOrBlank()) return@mapIndexedNotNull null

                val epLinkData = LinkPayload(
                    url = ep.vodUrl,
                    widevineToken = token
                ).toJson()

                newEpisode(epLinkData) {
                    this.name = ep.title ?: "Episode ${index + 1}"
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

    // --- PLAYBACK & WIDEVINE DRM ---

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

        if (!widevineToken.isNullOrBlank()) {
            val licenseUrl = "$EZDRM_PROXY$widevineToken"

            // Menggunakan newExtractorLink dengan ExtractorLinkType.M3U8 agar ExoPlayer
            // tetap menggunakan HlsMediaSource (bukan DashManifestParser) untuk playlist #EXTM3U
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} (Widevine)",
                    url = streamUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = getHeaders()
                }
            )

            // Sertakan juga DrmExtractorLink khusus Widevine jika player mendukung DRM HLS
            callback.invoke(
                newDrmExtractorLink(
                    source = this.name,
                    name = "${this.name} (DRM)",
                    url = streamUrl,
                    type = ExtractorLinkType.M3U8,
                    uuid = WIDEVINE_UUID
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = getHeaders()
                    this.licenseUrl = licenseUrl
                }
            )
        } else {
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
        }

        return true
    }
}