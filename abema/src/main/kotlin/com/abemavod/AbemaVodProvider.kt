package com.abemavod

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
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
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

class AbemaVodProvider : MainAPI() {
    override var mainUrl = "https://abema.tv"
    override var name = "Abema VOD"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Anime)

    private val apiBase = "https://api.abema.io"
    private val vodCdnBase = "https://vod-abematv.akamaized.net"

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "application/json",
        "Origin" to "https://abema.tv",
        "Referer" to "https://abema.tv/",
    )

    private val extXKeyRegex = Regex("""#EXT-X-KEY:[^\n]*?URI="([^"]+)"[^\n]*""")

    private val fallbackTitlesBySeriesId = mapOf(
        "90-1887" to "Series 90-1887",
        "193-132" to "Series 193-132",
        "25-1nzan-whrxe" to "Drama 25-1nzan-whrxe",
        "26-2mzbynr-cph" to "Variety 26-2mzbynr-cph",
    )

    private val initialCategories = listOf(
        "anime" to "Anime",
        "drama" to "Drama",
        "variety" to "Variety",
        "news" to "News",
    )

    private val initialSeriesByCategory = mapOf(
        "anime" to listOf("90-1887", "193-132"),
        "drama" to listOf("25-1nzan-whrxe"),
        "variety" to listOf("26-2mzbynr-cph"),
        "news" to emptyList(),
    )

    private data class VodSeriesItem(
        val seriesId: String,
        val seriesTitle: String,
        val genre: String,
        val thumb: String?,
        val fanart: String?,
    )

    private data class VodEpisodeItem(
        val id: String,
        val name: String,
        val desc: String?,
        val seasonNum: Int?,
        val episodeNum: Int?,
        val thumb: String?,
    )

    private data class SeriesApiResponse(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("content") val content: String? = null,
        @JsonProperty("version") val version: String? = null,
    )

    private data class EpisodeGroupDto(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
    )

    private data class SeasonDto(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("sequence") val sequence: Int? = null,
        @JsonProperty("episodeGroups") val episodeGroups: List<EpisodeGroupDto> = emptyList(),
    )

    private data class ProgramDto(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("episode") val episode: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("content") val content: String? = null,
    )

    private data class SeriesProgramsResponse(
        @JsonProperty("programs") val programs: List<ProgramDto> = emptyList(),
        @JsonProperty("seasons") val seasons: List<SeasonDto> = emptyList(),
    )

    private suspend fun authorizedApiHeaders(forceNewToken: Boolean = false): Map<String, String> {
        val bearer = AbemaAuthCrypto.getUserBearerHeader(forceNew = forceNewToken)
        return if (!bearer.isNullOrBlank()) {
            defaultHeaders + ("Authorization" to bearer)
        } else {
            defaultHeaders
        }
    }

    private fun resolveSeriesTitle(seriesId: String, apiTitle: String?): String {
        val cleanApi = apiTitle?.trim().orEmpty()
        if (cleanApi.isNotEmpty()) return cleanApi
        return fallbackTitlesBySeriesId[seriesId]?.takeIf { it.isNotBlank() } ?: seriesId
    }

    private suspend fun fetchSeriesItem(seriesId: String, genreLabel: String): VodSeriesItem {
        val cleanId = seriesId.trim()
        val headers = authorizedApiHeaders()
        val meta = runCatching {
            app.get(
                "$apiBase/v1/video/series/$cleanId",
                headers = headers,
                timeout = 15,
            ).parsedSafe<SeriesApiResponse>()
        }.getOrNull()

        val resolvedId = meta?.id?.takeIf { it.isNotBlank() } ?: cleanId
        val resolvedTitle = resolveSeriesTitle(cleanId, meta?.title)

        return VodSeriesItem(
            seriesId = resolvedId,
            seriesTitle = resolvedTitle,
            genre = genreLabel,
            thumb = null,
            fanart = null,
        )
    }

    private fun VodSeriesItem.toSearchResponse(): SearchResponse {
        val encodedGenre = URLEncoder.encode(genre, "UTF-8")
        return newMovieSearchResponse(
            name = seriesTitle,
            url = "$mainUrl/video/title/$seriesId?genre=$encodedGenre",
            type = TvType.TvSeries,
        ) {
            this.posterUrl = thumb ?: fanart
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) {
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        val sections = mutableListOf<HomePageList>()
        for ((catId, catName) in initialCategories) {
            val seriesIds = initialSeriesByCategory[catId].orEmpty()
            if (seriesIds.isEmpty()) continue

            val items = seriesIds.map { sid -> fetchSeriesItem(sid, catName).toSearchResponse() }
            if (items.isNotEmpty()) {
                sections.add(
                    HomePageList(
                        name = catName,
                        list = items,
                        isHorizontalImages = false,
                    )
                )
            }
        }

        return newHomePageResponse(list = sections, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()

        val allItems = mutableListOf<VodSeriesItem>()
        for ((catId, catName) in initialCategories) {
            for (sid in initialSeriesByCategory[catId].orEmpty()) {
                allItems.add(fetchSeriesItem(sid, catName))
            }
        }

        return allItems
            .distinctBy { it.seriesId }
            .filter {
                it.seriesTitle.lowercase().contains(q) || it.seriesId.lowercase().contains(q)
            }
            .map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val uri = runCatching { URI(url) }.getOrNull()
        val seriesId = (uri?.path ?: url)
            .substringAfter("/video/title/")
            .substringBefore("?")
            .substringBefore("/")
            .trim()

        val genreFromQuery = uri?.rawQuery
            ?.split("&")
            ?.firstOrNull { it.startsWith("genre=") }
            ?.substringAfter("genre=")
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?.takeIf { it.isNotBlank() }

        val headers = authorizedApiHeaders()
        val seriesObj = runCatching {
            app.get("$apiBase/v1/video/series/$seriesId", headers = headers, timeout = 15)
                .parsedSafe<SeriesApiResponse>()
        }.getOrNull()

        val seriesTitle = resolveSeriesTitle(seriesId, seriesObj?.title)
        val seriesVersion = seriesObj?.version

        val collectedEpisodes = mutableListOf<VodEpisodeItem>()
        var offset = 0
        val limit = 50
        var detectedSeasons: List<SeasonDto> = emptyList()

        while (true) {
            val endpoint = buildString {
                append("$apiBase/v1/video/series/$seriesId/programs")
                append("?offset=$offset&order=seq&limit=$limit")
                if (!seriesVersion.isNullOrBlank()) {
                    append("&seriesVersion=$seriesVersion")
                }
            }

            val pageResp = runCatching {
                app.get(endpoint, headers = headers, timeout = 15)
                    .parsedSafe<SeriesProgramsResponse>()
            }.getOrNull()

            if (pageResp != null && pageResp.seasons.isNotEmpty() && detectedSeasons.isEmpty()) {
                detectedSeasons = pageResp.seasons
            }

            val batch = pageResp?.programs.orEmpty()
            if (batch.isEmpty()) break

            batch.forEachIndexed { idx, p ->
                val epId = p.id?.trim().orEmpty()
                if (epId.isNotEmpty()) {
                    val epNum = p.episode ?: (offset + idx + 1)
                    val groupLabel = detectedSeasons.firstOrNull()?.episodeGroups?.firstOrNull()?.name
                    val rawEpTitle = p.title?.takeIf { it.isNotBlank() } ?: "Episode $epNum"
                    val epTitle = if (!groupLabel.isNullOrBlank()) {
                        "$groupLabel - $rawEpTitle"
                    } else {
                        rawEpTitle
                    }

                    collectedEpisodes.add(
                        VodEpisodeItem(
                            id = epId,
                            name = epTitle,
                            desc = p.content,
                            seasonNum = detectedSeasons.firstOrNull()?.sequence ?: 1,
                            episodeNum = epNum,
                            thumb = null,
                        )
                    )
                }
            }

            if (batch.size < limit) break
            offset += limit
        }

        val csEpisodes = collectedEpisodes.map { ep ->
            newEpisode("$mainUrl/video/episode/${ep.id}") {
                this.name = ep.name
                this.season = ep.seasonNum
                this.episode = ep.episodeNum
                this.description = ep.desc
                this.posterUrl = ep.thumb
            }
        }

        return newTvSeriesLoadResponse(
            name = seriesTitle,
            url = "$mainUrl/video/title/$seriesId",
            type = TvType.TvSeries,
            episodes = csEpisodes,
        ) {
            this.posterUrl = null
            this.backgroundPosterUrl = null
            this.plot = seriesObj?.content
            this.tags = listOfNotNull(genreFromQuery)
            this.showStatus = ShowStatus.Completed
        }
    }

    private fun extractTicketFromKeyUri(keyUri: String): String? {
        val clean = keyUri.trim()
        if (clean.isEmpty()) return null
        val parsed = runCatching { URI(clean) }.getOrNull()
        if (parsed != null) {
            if (!parsed.host.isNullOrBlank() && parsed.scheme == "abematv-license") {
                return parsed.host
            }
            val pathSeg = parsed.path?.substringAfterLast("/")?.substringBefore("?")
            if (!pathSeg.isNullOrBlank()) return pathSeg
        }
        return clean.substringAfterLast("/").substringBefore("?").takeIf { it.isNotBlank() }
    }

    private fun resolvePlaylistUrl(baseUrl: String, line: String): String {
        val trimmed = line.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        return runCatching { URI(baseUrl).resolve(trimmed).toString() }.getOrDefault(trimmed)
    }

    private suspend fun resolveMediaPlaylist(
        manifestUrl: String,
        headers: Map<String, String>,
    ): Pair<String, String> {
        var currentUrl = manifestUrl
        var currentBody = app.get(currentUrl, headers = headers, timeout = 20).text

        if (currentBody.contains("#EXT-X-STREAM-INF")) {
            val lines = currentBody.lineSequence().map { it.trim() }.toList()
            for (i in lines.indices) {
                if (lines[i].startsWith("#EXT-X-STREAM-INF")) {
                    val nextUri = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    if (!nextUri.isNullOrBlank()) {
                        currentUrl = resolvePlaylistUrl(currentUrl, nextUri)
                        currentBody = app.get(currentUrl, headers = headers, timeout = 20).text
                        break
                    }
                }
            }
        }
        return currentUrl to currentBody
    }

    private suspend fun buildDecryptedHlsDataUri(
        manifestUrl: String,
        headers: Map<String, String>,
    ): String? {
        val (mediaUrl, mediaBody) = resolveMediaPlaylist(manifestUrl, headers)
        if (!mediaBody.contains("#EXT-X-KEY")) return null

        val keyCache = mutableMapOf<String, String>()
        val rewrittenLines = mutableListOf<String>()

        for (rawLine in mediaBody.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                rewrittenLines.add(rawLine)
                continue
            }

            if (trimmed.startsWith("#EXT-X-KEY:")) {
                val match = extXKeyRegex.find(trimmed)
                val origKeyUri = match?.groupValues?.getOrNull(1)
                val ticket = origKeyUri?.let { extractTicketFromKeyUri(it) }

                if (!origKeyUri.isNullOrBlank() && !ticket.isNullOrBlank()) {
                    val dataKeyUri = keyCache.getOrPut(ticket) {
                        val rawKey16 = AbemaAuthCrypto.decryptLicenseKey(ticket)
                        val b64Key = Base64.encodeToString(rawKey16, Base64.NO_WRAP)
                        "data:application/octet-stream;base64,$b64Key"
                    }
                    rewrittenLines.add(trimmed.replace("URI=\"$origKeyUri\"", "URI=\"$dataKeyUri\""))
                } else {
                    rewrittenLines.add(rawLine)
                }
                continue
            }

            if (!trimmed.startsWith("#")) {
                rewrittenLines.add(resolvePlaylistUrl(mediaUrl, trimmed))
                continue
            }

            rewrittenLines.add(rawLine)
        }

        val rewrittenM3u8 = rewrittenLines.joinToString("\n") + "\n"
        val b64Playlist = Base64.encodeToString(rewrittenM3u8.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "data:application/vnd.apple.mpegurl;base64,$b64Playlist"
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

        val playlistUrl = "$vodCdnBase/program/$episodeId/playlist.m3u8"
        val mediaBearer = AbemaAuthCrypto.getMediaBearerHeader()
        val requestHeaders = if (!mediaBearer.isNullOrBlank()) {
            defaultHeaders + ("Authorization" to mediaBearer)
        } else {
            defaultHeaders
        }

        val playableUrl = runCatching {
            buildDecryptedHlsDataUri(playlistUrl, requestHeaders)
        }.getOrNull() ?: playlistUrl

        callback(
            newExtractorLink(
                source = this.name,
                name = "${this.name} HLS",
                url = playableUrl,
                type = ExtractorLinkType.M3U8,
            ) {
                this.referer = "$mainUrl/"
                this.headers = requestHeaders
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }
}
