package com.abemavod

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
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

    // ------------------------------------------------------------------
    // Data classes
    // ------------------------------------------------------------------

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

    // Data classes untuk Home (/v1/video/home)
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class HomeItem(
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("seriesId") val seriesId: String? = null,
        @JsonProperty("programId") val programId: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("thumbComponent") val thumbComponent: ThumbComponent? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class HomeModule(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("items") val items: List<HomeItem> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class HomeResponse(
        @JsonProperty("modules") val modules: List<HomeModule> = emptyList(),
    )

    // Data classes untuk Search
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class CardItem(
        @JsonProperty("seriesId") val seriesId: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("thumbComponent") val thumbComponent: ThumbComponent? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SearchResponseData(
        @JsonProperty("cards") val cards: List<CardItem> = emptyList(),
    )

    // Data classes untuk Load Detail
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class EpisodeGroupItem(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SeasonItem(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("sequence") val sequence: Int? = null,
        @JsonProperty("episodeGroups") val episodeGroups: List<EpisodeGroupItem> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ContentListSeriesResponse(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("content") val content: String? = null,
        @JsonProperty("seasons") val seasons: List<SeasonItem> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class TermItem(
        @JsonProperty("onDemandType") val onDemandType: Int? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class EpisodeMetaItem(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("content") val content: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class VideoMetaItem(
        @JsonProperty("terms") val terms: List<TermItem> = emptyList(),
    )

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

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private suspend fun authorizedApiHeaders(): Map<String, String> {
        val token = runCatching { AbemaAuthCrypto.ensureUserToken() }.getOrNull()
        return if (!token.isNullOrBlank()) {
            defaultHeaders + ("Authorization" to "bearer $token")
        } else {
            defaultHeaders
        }
    }

    // ------------------------------------------------------------------
    // Home page (Menggunakan /v1/video/home)
    // ------------------------------------------------------------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)

        val headers = authorizedApiHeaders()
        val resp = runCatching {
            app.get(
                "$apiBase/v1/video/home",
                params = mapOf(
                    "device" to "web",
                    "appVersion" to "5.55.0",
                    "subscriptionType" to "basic"
                ),
                headers = headers,
                timeout = 20,
            ).parsedSafe<HomeResponse>()
        }.getOrNull()

        val sections = mutableListOf<HomePageList>()

        for (module in resp?.modules.orEmpty()) {
            val modTitle = module.title?.trim().orEmpty()
            if (modTitle.isEmpty()) continue

            val items = module.items.mapNotNull { item ->
                // Abema Home berisi campuran Series dan Episode.
                // Kita prioritaskan SeriesId agar bisa dibuka detailnya di load().
                val sid = item.seriesId?.trim().orEmpty()
                val t = item.title?.trim().orEmpty()
                if (sid.isEmpty() || t.isEmpty()) return@mapNotNull null

                newMovieSearchResponse(
                    name = t,
                    url = "$mainUrl/video/title/$sid",
                    type = TvType.TvSeries,
                ) {
                    this.posterUrl = item.thumbComponent?.toUrl()
                }
            }

            if (items.isNotEmpty()) {
                sections.add(HomePageList(modTitle, items, isHorizontalImages = false))
            }
        }

        return newHomePageResponse(list = sections, hasNext = false)
    }

    // ------------------------------------------------------------------
    // Search
    // ------------------------------------------------------------------

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()

        val headers = authorizedApiHeaders()
        
        // Menggunakan endpoint search resmi Abema
        val resp = runCatching {
            app.get(
                "$apiBase/v1/search",
                params = mapOf(
                    "q" to q,
                    "device" to "web",
                    "appVersion" to "5.55.0"
                ),
                headers = headers,
                timeout = 20,
            ).parsedSafe<SearchResponseData>()
        }.getOrNull()

        return resp?.cards.orEmpty().mapNotNull { card ->
            val sid = card.seriesId?.trim().orEmpty()
            val cardTitle = card.title?.trim().orEmpty()
            if (sid.isEmpty() || cardTitle.isEmpty()) return@mapNotNull null
            
            newMovieSearchResponse(
                name = cardTitle,
                url = "$mainUrl/video/title/$sid",
                type = TvType.TvSeries,
            ) {
                this.posterUrl = card.thumbComponent?.toUrl()
            }
        }.distinctBy { it.url }
    }

    // ------------------------------------------------------------------
    // Load (series detail)
    // ------------------------------------------------------------------

    private fun ProgramEntry.isFreeVod(): Boolean {
        val termsList = if (video != null && video.terms.isNotEmpty()) video.terms else terms
        return termsList.any { it.onDemandType == 3 }
    }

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
                timeout = 20,
            ).parsedSafe<ContentListSeriesResponse>()
        }.getOrNull()

        val title = seriesInfo?.title?.takeIf { it.isNotBlank() } ?: seriesId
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
                            val epTitle = entry.episode?.title?.takeIf { it.isNotBlank() }
                                ?: "Episode $epCounter"
                            val groupPrefix = grp.name?.takeIf { it.isNotBlank() }
                            val finalTitle =
                                if (groupPrefix != null) "$groupPrefix - $epTitle" else epTitle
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
                        val epTitle = entry.episode?.title?.takeIf { it.isNotBlank() }
                            ?: "Episode $epCounter"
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
                val epTitle = entry.episode?.title?.takeIf { it.isNotBlank() }
                    ?: "Episode $epCounter"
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
            this.showStatus = ShowStatus.Completed
        }
    }

    // ------------------------------------------------------------------
    // Load links
    // ------------------------------------------------------------------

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
        val headers = authorizedApiHeaders()

        callback(
            newExtractorLink(
                source = this.name,
                name = "${this.name} HLS",
                url = playlistUrl,
                type = ExtractorLinkType.M3U8,
            ) {
                this.referer = "$mainUrl/"
                this.headers = headers
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }
}