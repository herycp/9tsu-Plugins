package com.abemavod

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.DubStatus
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
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI

class AbemaVodProvider : MainAPI() {
    override var mainUrl = "https://abema.tv"
    override var name = "Abema VOD"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Anime, TvType.TvSeries)

    private val apiBase = "https://api.abema.io"
    private val vodCdnBase = "https://vod-abematv.akamaized.net"

    private val featuredSeriesIds = listOf(
        "90-1887",
        "193-132",
        "25-1nzan-whrxe",
        "26-2mzbynr-cph",
    )

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Origin" to "https://abema.tv",
        "Referer" to "https://abema.tv/",
    )

    private val extXKeyRegex = Regex("""#EXT-X-KEY:[^\n]*?URI="([^"]+)"[^\n]*""")
    private val titleTagRegex = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val ogImageRegex = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    private data class SeriesMeta(
        val id: String,
        val title: String,
        val content: String?,
        val version: String?,
        val posterUrl: String?,
    )

    private data class SeriesApiResponse(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("content") val content: String? = null,
        @JsonProperty("version") val version: String? = null,
    )

    private data class EpisodeItem(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("episode") val episode: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("content") val content: String? = null,
    )

    private data class SeriesProgramsResponse(
        @JsonProperty("programs") val programs: List<EpisodeItem> = emptyList(),
    )

    private fun buildPosterUrl(seriesId: String): String {
        return "https://image.p-c2-x.abema-tv.com/image/series/$seriesId/thumb001.png"
    }

    private suspend fun authorizedApiHeaders(): Map<String, String> {
        val userToken = runCatching { AbemaAuthCrypto.ensureUserToken() }.getOrNull()
        return if (!userToken.isNullOrBlank()) {
            defaultHeaders + ("Authorization" to "bearer $userToken")
        } else {
            defaultHeaders
        }
    }

    private suspend fun fetchWebFallbackMeta(seriesId: String): Pair<String?, String?> {
        val html = runCatching {
            app.get("$mainUrl/video/title/$seriesId", headers = defaultHeaders, timeout = 15).text
        }.getOrNull() ?: return null to null

        val rawTitle = titleTagRegex.find(html)?.groupValues?.getOrNull(1)
            ?.replace("&amp;", "&")
            ?.replace("&#39;", "'")
            ?.replace("&quot;", "\"")
            ?.replace("｜ ABEMA", "")
            ?.replace("| ABEMA", "")
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        val ogImg = ogImageRegex.find(html)?.groupValues?.getOrNull(1)
            ?.trim()
            ?.takeIf { it.startsWith("http") }

        return rawTitle to ogImg
    }

    private suspend fun fetchSeriesMeta(seriesId: String): SeriesMeta? {
        val cleanId = seriesId.trim()
        if (cleanId.isEmpty()) return null

        val headers = authorizedApiHeaders()
        val apiObj = runCatching {
            app.get("$apiBase/v1/video/series/$cleanId", headers = headers, timeout = 20)
                .parsedSafe<SeriesApiResponse>()
        }.getOrNull()

        val (webTitle, webPoster) = if (apiObj?.title.isNullOrBlank()) {
            fetchWebFallbackMeta(cleanId)
        } else {
            null to null
        }

        val resolvedTitle = apiObj?.title?.takeIf { it.isNotBlank() }
            ?: webTitle
            ?: cleanId

        val resolvedPoster = webPoster ?: buildPosterUrl(cleanId)

        return SeriesMeta(
            id = apiObj?.id?.takeIf { it.isNotBlank() } ?: cleanId,
            title = resolvedTitle,
            content = apiObj?.content,
            version = apiObj?.version,
            posterUrl = resolvedPoster,
        )
    }

    private fun SeriesMeta.toSearchResponse(): SearchResponse {
        return newMovieSearchResponse(
            name = title,
            url = "$mainUrl/video/title/$id",
            type = TvType.Anime,
        ) {
            this.posterUrl = this@toSearchResponse.posterUrl
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) {
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        val items = featuredSeriesIds.mapNotNull { id ->
            fetchSeriesMeta(id)?.toSearchResponse()
        }

        val sections = if (items.isNotEmpty()) {
            listOf(
                HomePageList(
                    name = "VOD Series",
                    list = items,
                    isHorizontalImages = false,
                )
            )
        } else {
            emptyList()
        }

        return newHomePageResponse(list = sections, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()

        return featuredSeriesIds.mapNotNull { id ->
            val meta = fetchSeriesMeta(id) ?: return@mapNotNull null
            if (meta.title.lowercase().contains(q) || meta.id.lowercase().contains(q)) {
                meta.toSearchResponse()
            } else {
                null
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val seriesId = url.substringAfter("/video/title/")
            .substringBefore("?")
            .substringBefore("/")
            .trim()

        val meta = fetchSeriesMeta(seriesId) ?: SeriesMeta(
            id = seriesId,
            title = seriesId,
            content = null,
            version = null,
            posterUrl = buildPosterUrl(seriesId),
        )

        val headers = authorizedApiHeaders()
        val episodes = mutableListOf<Episode>()
        var offset = 0
        val limit = 25

        while (true) {
            val queryUrl = buildString {
                append("$apiBase/v1/video/series/${meta.id}/programs")
                append("?offset=$offset&order=seq&limit=$limit")
                if (!meta.version.isNullOrBlank()) {
                    append("&seriesVersion=${meta.version}")
                }
            }

            val pageResp = runCatching {
                app.get(queryUrl, headers = headers, timeout = 20)
                    .parsedSafe<SeriesProgramsResponse>()
            }.getOrNull()

            val batch = pageResp?.programs.orEmpty()
            if (batch.isEmpty()) break

            batch.forEachIndexed { idx, ep ->
                val epId = ep.id?.trim().orEmpty()
                if (epId.isNotEmpty()) {
                    val epNum = ep.episode ?: (offset + idx + 1)
                    val epTitle = ep.title?.takeIf { it.isNotBlank() } ?: "Episode $epNum"
                    episodes.add(
                        newEpisode("$mainUrl/video/episode/$epId") {
                            this.name = epTitle
                            this.episode = epNum
                            this.description = ep.content
                        }
                    )
                }
            }

            if (batch.size < limit) break
            offset += limit
        }

        return newAnimeLoadResponse(
            name = meta.title,
            url = "$mainUrl/video/title/${meta.id}",
            type = TvType.Anime,
        ) {
            this.posterUrl = meta.posterUrl
            this.plot = meta.content
            this.episodes = mutableMapOf(DubStatus.None to episodes)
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
        val playableUrl = runCatching {
            buildDecryptedHlsDataUri(playlistUrl, defaultHeaders)
        }.getOrNull() ?: playlistUrl

        callback(
            newExtractorLink(
                source = this.name,
                name = "${this.name} HLS",
                url = playableUrl,
                type = ExtractorLinkType.M3U8,
            ) {
                this.referer = "$mainUrl/"
                this.headers = defaultHeaders
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }
}
