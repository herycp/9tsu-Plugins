package com.abemavod

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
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
import kotlinx.coroutines.runBlocking
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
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

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "application/json",
        "Origin" to "https://abema.tv",
        "Referer" to "https://abema.tv/",
    )

    // --- Proxy Variables ---
    private var proxyServer: ServerSocket? = null
    private var proxyPort: Int = -1
    private val keyStore = ConcurrentHashMap<String, ByteArray>()
    private val executor = Executors.newFixedThreadPool(10)

    // --- Paginasi Variables ---
    private val genreIdMap = ConcurrentHashMap<String, String>() 
    private val genreNextCursor = ConcurrentHashMap<String, String>()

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
    private data class GenreItem(@JsonProperty("id") val id: String? = null, @JsonProperty("name") val name: String? = null)
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GenresResponse(@JsonProperty("genres") val genres: List<GenreItem> = emptyList())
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
    private data class EpisodeGroupItem(@JsonProperty("id") val id: String? = null, @JsonProperty("name") val name: String? = null)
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
    private data class EpisodeMetaItem(@JsonProperty("title") val title: String? = null, @JsonProperty("content") val content: String? = null)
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
    private data class SeriesProgramsResponse(@JsonProperty("programs") val programs: List<ProgramEntry> = emptyList())
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class EpisodeGroupContentsResponse(@JsonProperty("episodeGroupContents") val episodeGroupContents: List<ProgramEntry> = emptyList())


    private suspend fun authorizedApiHeaders(): Map<String, String> {
        val token = runCatching { AbemaAuthCrypto.ensureUserToken() }.getOrNull()
        return if (!token.isNullOrBlank()) defaultHeaders + ("Authorization" to "bearer $token") else defaultHeaders
    }

    private suspend fun fetchGenreCards(
        genreId: String, 
        headers: Map<String, String>, 
        limit: Int = 30, // Limit default diubah ke 30
        startCursor: String? = null
    ): Pair<List<CardItem>, String?> {
        val allCards = mutableListOf<CardItem>()
        var next: String? = startCursor
        var finished = false
        
        println("AbemaDebug [Paginasi]: Memulai fetchGenreCards untuk ID '$genreId' dengan Cursor Awal: ${startCursor ?: "NULL"}")

        while (!finished && allCards.size < limit) {
            // onlyFree diubah menjadi "false"
            val params = mutableMapOf("limit" to (limit - allCards.size).coerceAtLeast(1).toString(), "onlyFree" to "false", "device" to "web")
            
            // LOGGING: Cek apakah parameter next masuk ke URL request
            if (next != null) {
                println("AbemaDebug [Paginasi]: Request API -> Menggunakan parameter next='$next'")
                params["next"] = next
            } else {
                println("AbemaDebug [Paginasi]: Request API -> Tanpa parameter next (Halaman Pertama)")
            }
            
            val resp = runCatching { 
                app.get("$apiBase/v1/video/featureGenres/$genreId/cards", params = params, headers = headers, timeout = 20).parsedSafe<FeatureCardsResponse>() 
            }.getOrNull()

            val cards = resp?.cards.orEmpty()
            if (cards.isEmpty()) {
                println("AbemaDebug [Paginasi]: Respons kosong. Menghentikan loop.")
                finished = true
                next = null
            } else {
                allCards.addAll(cards)
                val n = resp?.paging?.next
                
                // LOGGING: Cek cursor next yang dikembalikan server
                println("AbemaDebug [Paginasi]: Dapat ${cards.size} kartu. Cursor 'next' baru dari server: ${n ?: "NULL (Habis)"}")
                
                if (n.isNullOrBlank() || n == next) {
                    finished = true
                    next = null
                } else {
                    next = n
                }
            }
        }
        println("AbemaDebug [Paginasi]: Selesai fetch. Total kartu: ${allCards.size}. Cursor untuk halaman selanjutnya: ${next ?: "Tidak ada"}")
        return Pair(allCards.take(limit), next)
    }

    // --- PAGINASI BERANDA & KATEGORI ---
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val headers = authorizedApiHeaders()
        val sections = mutableListOf<HomePageList>()

        // 1. HALAMAN UTAMA
        if (request.name.isNullOrBlank()) {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)

            println("AbemaDebug [Paginasi]: Memuat Halaman Utama (Semua Kategori)")
            
            val genresResp = runCatching {
                app.get("$apiBase/v1/video/genres", params = mapOf("subscriptionType" to "basic", "device" to "web", "genreStructured" to "true"), headers = headers, timeout = 20).parsedSafe<GenresResponse>()
            }.getOrNull()

            if (genresResp == null || genresResp.genres.isEmpty()) return newHomePageResponse(emptyList(), hasNext = false)

            for (genre in genresResp.genres) {
                val gid = genre.id?.trim().orEmpty()
                val gname = genre.name?.trim().orEmpty()
                if (gid.isEmpty() || gname.isEmpty()) continue

                genreIdMap[gname] = gid
                // Limit diubah ke 30
                val (cards, nextCursor) = fetchGenreCards(gid, headers, limit = 30, startCursor = null)
                
                // LOGGING: Menyimpan cursor ke memori
                println("AbemaDebug [Paginasi]: Menyimpan cursor untuk kategori '$gname' = '${nextCursor ?: ""}'")
                genreNextCursor[gname] = nextCursor ?: "" 

                val searchItems = cards.mapNotNull { card ->
                    val sid = card.seriesId?.trim().orEmpty()
                    val title = card.title?.trim().orEmpty()
                    if (sid.isEmpty() || title.isEmpty()) return@mapNotNull null
                    newMovieSearchResponse(name = title, url = "$mainUrl/video/title/$sid", type = TvType.TvSeries) { 
                        this.posterUrl = card.thumbPortraitComponent?.toUrl() ?: card.thumbComponent?.toUrl()
                    }
                }
                
                if (searchItems.isNotEmpty()) {
                    sections.add(HomePageList(name = gname, list = searchItems, isHorizontalImages = false))
                }
            }
            return newHomePageResponse(list = sections, hasNext = false)
        }

        // 2. HALAMAN VIEW ALL (Paginasi / Scroll)
        val genreName = request.name
        val genreId = genreIdMap[genreName] ?: return newHomePageResponse(emptyList(), hasNext = false)

        // LOGGING: Memeriksa halaman yang diminta
        println("AbemaDebug [Paginasi]: Request View All untuk '$genreName' di Halaman $page")

        val cursor = if (page == 1) null else genreNextCursor[genreName]?.takeIf { it.isNotEmpty() }
        
        // LOGGING: Cek apakah cursor ditemukan
        println("AbemaDebug [Paginasi]: Cursor yang akan digunakan: ${cursor ?: "NULL (Halaman Habis/Error)"}")
        
        if (page > 1 && cursor == null) {
            println("AbemaDebug [Paginasi]: Tidak ada cursor untuk halaman $page. Menghentikan load.")
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        // Limit diubah ke 30
        val (cards, nextCursor) = fetchGenreCards(genreId, headers, limit = 30, startCursor = cursor)
        
        // LOGGING: Menyimpan cursor baru hasil request
        println("AbemaDebug [Paginasi]: Memperbarui cursor untuk '$genreName' = '${nextCursor ?: ""}'")
        genreNextCursor[genreName] = nextCursor ?: ""

        val searchItems = cards.mapNotNull { card ->
            val sid = card.seriesId?.trim().orEmpty()
            val title = card.title?.trim().orEmpty()
            if (sid.isEmpty() || title.isEmpty()) return@mapNotNull null
            newMovieSearchResponse(name = title, url = "$mainUrl/video/title/$sid", type = TvType.TvSeries) { 
                this.posterUrl = card.thumbPortraitComponent?.toUrl() ?: card.thumbComponent?.toUrl()
            }
        }

        val hasNext = !nextCursor.isNullOrBlank()
        sections.add(HomePageList(name = genreName, list = searchItems, isHorizontalImages = false))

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
                headers = headers, timeout = 20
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
                                val contentData = result.get("contentData")
                                if (contentData != null) {
                                    // Kasus 1: videoSeries
                                    if (contentData.has("videoSeries")) {
                                        val vs = contentData.get("videoSeries")
                                        val title = vs.get("title")?.asText() ?: "Unknown"
                                        val seriesId = result.get("contentId")?.asText() ?: ""
                                        val poster = parseThumbNode(vs.get("thumbnailPortrait"))
                                        
                                        if (seriesId.isNotEmpty()) {
                                            results.add(newMovieSearchResponse(name = title, url = "$mainUrl/video/title/$seriesId", type = TvType.TvSeries) {
                                                this.posterUrl = poster
                                            })
                                        }
                                    }
                                    // Kasus 2: videoSeason
                                    else if (contentData.has("videoSeason")) {
                                        val vs = contentData.get("videoSeason")
                                        val title = vs.get("title")?.asText() ?: "Unknown"
                                        val seriesId = vs.get("seriesId")?.asText() ?: ""
                                        val contentId = result.get("contentId")?.asText() ?: ""
                                        val poster = parseThumbNode(vs.get("thumbnailPortrait"))
                                        
                                        if (seriesId.isNotEmpty() && contentId.isNotEmpty()) {
                                            results.add(newMovieSearchResponse(name = title, url = "$mainUrl/video/title/$seriesId/$contentId", type = TvType.TvSeries) {
                                                this.posterUrl = poster
                                            })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            println("AbemaDebug: Error parsing search JSON - ${e.message}")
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
        // Tetap memfilter VOD gratis (onDemandType == 3) untuk halaman episode
        val termsList = if (video != null && video.terms.isNotEmpty()) video.terms else terms
        return termsList.any { it.onDemandType == 3 }
    }

    // --- LOAD DETAIL ---
    override suspend fun load(url: String): LoadResponse {
        val seriesId = url.substringAfter("/video/title/").substringBefore("?").substringBefore("/").trim()
        val headers = authorizedApiHeaders()

        val seriesInfo = runCatching {
            app.get("$apiBase/v1/contentlist/series/$seriesId", params = mapOf("includes" to "liveEvent.slot"), headers = headers, timeout = 20).parsedSafe<ContentListSeriesResponse>()
        }.getOrNull()

        val title = seriesInfo?.title?.takeIf { it.isNotBlank() } ?: seriesId
        
        // POSTER DETAIL = LANDSCAPE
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
                            app.get("$apiBase/v1/contentlist/episodeGroups/$gid/contents", params = mapOf("seasonId" to sid, "limit" to "50", "includes" to "liveEvent.slot", "offset" to "0"), headers = headers, timeout = 20).parsedSafe<EpisodeGroupContentsResponse>()
                        }.getOrNull()

                        for (entry in grpResp?.episodeGroupContents.orEmpty()) {
                            if (!entry.isFreeVod()) continue
                            val epId = entry.id?.trim().orEmpty()
                            if (epId.isEmpty()) continue
                            val epTitle = entry.episode?.title?.takeIf { it.isNotBlank() } ?: "Episode $epCounter"
                            val groupPrefix = grp.name?.takeIf { it.isNotBlank() }
                            val finalTitle = if (groupPrefix != null) "$groupPrefix - $epTitle" else epTitle
                            episodes.add(newEpisode("$mainUrl/video/episode/$epId") {
                                this.name = finalTitle
                                this.season = seasonSeq
                                this.episode = epCounter
                                this.description = entry.episode?.content
                                this.posterUrl = entry.thumbComponent?.toUrl()
                            })
                            epCounter++
                        }
                    }
                } else {
                    val progResp = runCatching {
                        app.get("$apiBase/v1/video/series/$seriesId/programs", params = mapOf("seasonId" to sid, "limit" to "50", "order" to "seq", "offset" to "0"), headers = headers, timeout = 20).parsedSafe<SeriesProgramsResponse>()
                    }.getOrNull()

                    for (entry in progResp?.programs.orEmpty()) {
                        if (!entry.isFreeVod()) continue
                        val epId = entry.id?.trim().orEmpty()
                        if (epId.isEmpty()) continue
                        val epTitle = entry.episode?.title?.takeIf { it.isNotBlank() } ?: "Episode $epCounter"
                        episodes.add(newEpisode("$mainUrl/video/episode/$epId") {
                            this.name = epTitle
                            this.season = seasonSeq
                            this.episode = epCounter
                            this.description = entry.episode?.content
                            this.posterUrl = entry.thumbComponent?.toUrl()
                        })
                        epCounter++
                    }
                }
            }
        } else {
            val progResp = runCatching {
                app.get("$apiBase/v1/video/series/$seriesId/programs", params = mapOf("limit" to "50", "order" to "seq", "offset" to "0"), headers = headers, timeout = 20).parsedSafe<SeriesProgramsResponse>()
            }.getOrNull()

            for (entry in progResp?.programs.orEmpty()) {
                if (!entry.isFreeVod()) continue
                val epId = entry.id?.trim().orEmpty()
                if (epId.isEmpty()) continue
                val epTitle = entry.episode?.title?.takeIf { it.isNotBlank() } ?: "Episode $epCounter"
                episodes.add(newEpisode("$mainUrl/video/episode/$epId") {
                    this.name = epTitle
                    this.season = 1
                    this.episode = epCounter
                    this.description = entry.episode?.content
                    this.posterUrl = entry.thumbComponent?.toUrl()
                })
                epCounter++
            }
        }

        return newTvSeriesLoadResponse(name = title, url = "$mainUrl/video/title/$seriesId", type = TvType.TvSeries, episodes = episodes) {
            this.plot = seriesInfo?.content
            this.posterUrl = posterLandscape
            this.showStatus = ShowStatus.Completed
        }
    }

    // --- LOAD LINKS DENGAN PROXY LOCAL ---
    override suspend fun loadLinks(
        data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodeId = data.substringAfter("/video/episode/").substringBefore("?").substringBefore("/").trim()
        if (episodeId.isEmpty()) return false

        val originalPlaylistUrl = "$vodCdnBase/program/$episodeId/playlist.m3u8"
        val headers = authorizedApiHeaders()

        if (proxyServer == null) {
            try {
                proxyServer = ServerSocket()
                proxyServer?.bind(InetSocketAddress("127.0.0.1", 0))
                proxyPort = proxyServer?.localPort ?: -1
                println("AbemaDebug: Proxy berjalan di port $proxyPort")

                thread {
                    while (true) {
                        try {
                            val client = proxyServer?.accept() ?: break
                            executor.execute {
                                try {
                                    val input = client.getInputStream().bufferedReader()
                                    val requestLine = input.readLine() ?: return@execute
                                    val method = requestLine.split(" ")[0]
                                    val path = requestLine.split(" ")[1]
                                    val output = client.getOutputStream()

                                    var line = input.readLine()
                                    while (line != null && line.isNotEmpty()) line = input.readLine()

                                    if (path.startsWith("/playlist")) {
                                        val urlParam = path.substringAfter("url=", "")
                                        val targetUrl = URLDecoder.decode(urlParam, "UTF-8")
                                        
                                        val conn = URL(targetUrl).openConnection() as HttpURLConnection
                                        conn.setRequestProperty("User-Agent", defaultHeaders["User-Agent"])
                                        conn.setRequestProperty("Authorization", headers["Authorization"] ?: "")
                                        
                                        val text = conn.inputStream.bufferedReader().use { it.readText() }
                                        val rewritten = StringBuilder()
                                        var isNextVariant = false
                                        
                                        for (l in text.lines()) {
                                            if (l.startsWith("#EXT-X-KEY")) {
                                                val ticketRegex = """URI="abematv-license://([^"]+)"""".toRegex()
                                                val ticket = ticketRegex.find(l)?.groupValues?.get(1)
                                                if (ticket != null) {
                                                    val keyBytes = runBlocking { AbemaAuthCrypto.decryptLicenseKey(ticket) }
                                                    val sessionId = UUID.randomUUID().toString()
                                                    keyStore[sessionId] = keyBytes
                                                    val newLine = l.replace(ticketRegex, """URI="http://127.0.0.1:$proxyPort/key/$sessionId"""")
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
                                        output.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${responseBytes.size}\r\nAccess-Control-Allow-Origin: *\r\n\r\n".toByteArray())
                                        if (method == "GET") output.write(responseBytes)
                                        
                                    } else if (path.startsWith("/key/")) {
                                        val id = path.removePrefix("/key/")
                                        val key = keyStore[id]
                                        if (key != null) {
                                            output.write("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${key.size}\r\nAccess-Control-Allow-Origin: *\r\n\r\n".toByteArray())
                                            if (method == "GET") output.write(key)
                                        } else {
                                            output.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
                                        }
                                    } else if (path.startsWith("/segment")) {
                                        val urlParam = path.substringAfter("url=", "")
                                        val targetUrl = URLDecoder.decode(urlParam, "UTF-8")
                                        
                                        val conn = URL(targetUrl).openConnection() as HttpURLConnection
                                        conn.setRequestProperty("User-Agent", defaultHeaders["User-Agent"])
                                        conn.setRequestProperty("Authorization", headers["Authorization"] ?: "")
                                        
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
                                    }
                                    output.flush()
                                } catch (e: Exception) {
                                    println("AbemaDebug: Proxy error: ${e.message}")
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
                println("AbemaDebug: Gagal memulai proxy: ${e.message}")
                return false
            }
        }

        val encodedUrl = URLEncoder.encode(originalPlaylistUrl, "UTF-8")
        val proxyUrl = "http://127.0.0.1:$proxyPort/playlist?url=$encodedUrl"
        
        callback(newExtractorLink(
            source = this.name, name = "${this.name} HLS", url = proxyUrl, type = ExtractorLinkType.M3U8,
        ) {
            this.referer = "$mainUrl/"
            this.headers = headers
            this.quality = Qualities.Unknown.value
        })
        println("AbemaDebug: Link proxy berhasil dikirim ke player: $proxyUrl")
        return true
    }
}