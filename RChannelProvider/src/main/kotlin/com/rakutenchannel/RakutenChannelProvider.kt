package com.rakutenchannel

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import kotlinx.coroutines.runBlocking
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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

    // --- VARIABEL UNTUK SERVER LOKAL ---
    private var proxyServer: ServerSocket? = null
    private var proxyPort: Int = -1
    private var clientExecutor: ExecutorService? = null

    companion object {
        private val WIDEVINE_UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
        private const val EZDRM_PROXY = "https://widevine-dash.ezdrm.com/proxy?pX=97B7F0&token="
        private const val PAGE_SIZE = 10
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

        val displayTitle = if (!this.seriesTitle.isNullOrBlank()) this.seriesTitle else this.title ?: "Untitled"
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

        if (!payload.widevineToken.isNullOrBlank()) {
            ensureProxyStarted()
        }

        if (isSeries) {
            val channelId = vod.channelId ?: 0
            val seasonId = vod.seasonId ?: 0
            val seriesUrl = "$apiBase/vods?channelId=$channelId&seasonId=$seasonId&platform=WEB"
            val seriesRes = app.get(seriesUrl, headers = getHeaders()).parsedSafe<ApiResponse>()
            val channelObj = seriesRes?.data?.firstOrNull()
            val token = channelObj?.drm?.widevineToken ?: payload.widevineToken

            val episodeList = channelObj?.vods?.mapIndexedNotNull { index, ep ->
                if (ep.vodUrl.isNullOrBlank()) return@mapIndexedNotNull null
                val epLinkData = LinkPayload(url = ep.vodUrl, widevineToken = token).toJson()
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

        if (!widevineToken.isNullOrBlank()) {
            val licenseUrl = "$EZDRM_PROXY$widevineToken"
            ensureProxyStarted()

            if (proxyPort <= 0) {
                Log.e(TAG, "Port proxy lokal tidak aktif")
                return false
            }

            val encodedStream = URLEncoder.encode(streamUrl, "UTF-8")
            val encodedLicense = URLEncoder.encode(licenseUrl, "UTF-8")
            val localPlaylistUrl =
                "http://127.0.0.1:$proxyPort/playlist.m3u?stream=$encodedStream&license=$encodedLicense"

            Log.d(TAG, "Mengirim ke player via Local M3U Server: $localPlaylistUrl")

            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} (External M3U)",
                    url = localPlaylistUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = getHeaders()
                }
            )
            return true
        }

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

    // ============================================================
    // SERVER M3U LOKAL
    // ============================================================
    private fun ensureProxyStarted() {
        synchronized(this) {
            if (proxyServer?.isClosed == false && proxyPort > 0) return

            try {
                val executor = Executors.newCachedThreadPool()
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("127.0.0.1", 0))
                }
                proxyPort = server.localPort
                proxyServer = server
                clientExecutor = executor
                Log.i(TAG, "[PROXY] Server M3U berjalan di port $proxyPort")

                executor.execute {
                    while (!server.isClosed) {
                        try {
                            val client = server.accept()
                            executor.execute {
                                handleClient(client)
                            }
                        } catch (e: Exception) {
                            if (!server.isClosed) {
                                Log.e(TAG, "[PROXY] Accept error: ${e.message}")
                            }
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                proxyPort = -1
                Log.e(TAG, "Gagal start server: ${e.message}")
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            try {
                val input = sock.getInputStream().bufferedReader()
                val requestLine = input.readLine() ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrElse(0) { "GET" }.uppercase()
                val path = parts.getOrElse(1) { "/" }
                val output = BufferedOutputStream(sock.getOutputStream())

                var headerLine = input.readLine()
                while (headerLine != null && headerLine.isNotEmpty()) {
                    headerLine = input.readLine()
                }

                if (path.startsWith("/playlist.m3u")) {
                    val streamUrl = extractQueryParam(path, "stream")
                    val licenseUrl = extractQueryParam(path, "license")

                    val m3uContent = buildString {
                        append("#EXTM3U\r\n")
                        append("#KODIPROP:inputstream.adaptive.license_type=com.widevine.alpha\r\n")
                        append("#KODIPROP:inputstream.adaptive.license_key=$licenseUrl\r\n")
                        append("#EXTINF:0,Rakuten DRM\r\n")
                        append("$streamUrl\r\n")
                    }

                    val bytes = m3uContent.toByteArray(Charsets.UTF_8)
                    val responseHeaders =
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n" +
                            "Access-Control-Allow-Origin: *\r\n\r\n"

                    output.write(responseHeaders.toByteArray(Charsets.UTF_8))
                    if (method != "HEAD") {
                        output.write(bytes)
                    }
                    output.flush()
                    Log.d(TAG, "[PROXY] Berhasil melayani $method /playlist.m3u")
                } else {
                    val notFound = "HTTP/1.1 404 Not Found\r\nContent-Length: 9\r\nConnection: close\r\n\r\nNot Found"
                    output.write(notFound.toByteArray(Charsets.UTF_8))
                    output.flush()
                }
            } catch (e: Exception) {
                Log.e(TAG, "[PROXY] Client error: ${e.message}")
            }
        }
    }

    private fun extractQueryParam(path: String, paramName: String): String {
        val regex = "[?&]$paramName=([^&]+)".toRegex()
        val match = regex.find(path) ?: return ""
        return try {
            URLDecoder.decode(match.groupValues[1], "UTF-8")
        } catch (_: Exception) {
            match.groupValues[1]
        }
    }
}