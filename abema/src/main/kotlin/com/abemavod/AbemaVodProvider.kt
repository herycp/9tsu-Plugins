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
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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

    // --- Penyimpanan Global untuk Server Proxy ---
    private var proxyServer: ServerSocket? = null
    private var proxyPort: Int = -1
    private val keyStore = ConcurrentHashMap<String, ByteArray>()
    private val playlistStore = ConcurrentHashMap<String, String>()
    // Menyimpan URL asli untuk setiap sesi agar proxy bisa meneruskan permintaan segmen
    private val originalUrlStore = ConcurrentHashMap<String, String>()

    // --- Data Classes (tidak ada perubahan) ---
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
    // ... (Data classes lainnya tetap sama seperti sebelumnya)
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

    // --- Helper Functions (tidak ada perubahan) ---
    private suspend fun authorizedApiHeaders(): Map<String, String> {
        val token = runCatching { AbemaAuthCrypto.ensureUserToken() }.getOrNull()
        return if (!token.isNullOrBlank()) {
            defaultHeaders + ("Authorization" to "bearer $token")
        } else {
            defaultHeaders
        }
    }

    private suspend fun fetchGenreCards(genreId: String, headers: Map<String, String>, limit: Int = 20): List<CardItem> {
        val allCards = mutableListOf<CardItem>()
        var next: String? = null
        var finished = false

        while (!finished && allCards.size < limit) {
            val params = mutableMapOf(
                "limit" to (limit - allCards.size).coerceAtLeast(1).toString(),
                "onlyFree" to "true",
                "device" to "web",
            )
            next?.let { params["next"] = it }

            val resp = runCatching {
                app.get("$apiBase/v1/video/featureGenres/$genreId/cards", params = params, headers = headers, timeout = 20).parsedSafe<FeatureCardsResponse>()
            }.getOrNull()

            val cards = resp?.cards.orEmpty()
            if (cards.isEmpty()) {
                finished = true
            } else {
                allCards.addAll(cards)
                val n = resp?.paging?.next
                if (n.isNullOrBlank() || n == next) finished = true else next = n
            }
        }
        return allCards.take(limit)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
        val headers = authorizedApiHeaders()
        val sections = mutableListOf<HomePageList>()

        val genresResp = runCatching {
            app.get("$apiBase/v1/video/genres", params = mapOf("subscriptionType" to "basic", "device" to "web", "genreStructured" to "true"), headers = headers, timeout = 20).parsedSafe<GenresResponse>()
        }.getOrNull()

        if (genresResp == null || genresResp.genres.isEmpty()) return newHomePageResponse(emptyList(), hasNext = false)

        for (genre in genresResp.genres.take(5)) {
            val gid = genre.id?.trim().orEmpty()
            val gname = genre.name?.trim().orEmpty()
            if (gid.isEmpty() || gname.isEmpty()) continue

            val cards = fetchGenreCards(gid, headers, limit = 20)
            val searchItems = cards.mapNotNull { card ->
                val sid = card.seriesId?.trim().orEmpty()
                val title = card.title?.trim().orEmpty()
                if (sid.isEmpty() || title.isEmpty()) return@mapNotNull null
                newMovieSearchResponse(name = title, url = "$mainUrl/video/title/$sid", type = TvType.TvSeries) {
                    this.posterUrl = card.thumbComponent?.toUrl()
                }
            }

            if (searchItems.isNotEmpty()) sections.add(HomePageList(name = gname, list = searchItems, isHorizontalImages = false))
        }
        return newHomePageResponse(list = sections, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val headers = authorizedApiHeaders()
        val resp = runCatching {
            app.get("$apiBase/v1/search", params = mapOf("q" to q, "device" to "web", "appVersion" to "5.55.0"), headers = headers, timeout = 20).parsedSafe<FeatureCardsResponse>()
        }.getOrNull()

        return resp?.cards.orEmpty().mapNotNull { card ->
            val sid = card.seriesId?.trim().orEmpty()
            val title = card.title?.trim().orEmpty()
            if (sid.isEmpty() || title.isEmpty()) return@mapNotNull null
            newMovieSearchResponse(name = title, url = "$mainUrl/video/title/$sid", type = TvType.TvSeries) {
                this.posterUrl = card.thumbComponent?.toUrl()
            }
        }.distinctBy { it.url }
    }

    private fun ProgramEntry.isFreeVod(): Boolean {
        val termsList = if (video != null && video.terms.isNotEmpty()) video.terms else terms
        return termsList.any { it.onDemandType == 3 }
    }

    override suspend fun load(url: String): LoadResponse {
        val seriesId = url.substringAfter("/video/title/").substringBefore("?").substringBefore("/").trim()
        val headers = authorizedApiHeaders()

        val seriesInfo = runCatching {
            app.get("$apiBase/v1/contentlist/series/$seriesId", params = mapOf("includes" to "liveEvent.slot"), headers = headers, timeout = 20).parsedSafe<ContentListSeriesResponse>()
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
            this.showStatus = ShowStatus.Completed
        }
    }

    // --- LOAD LINKS DENGAN PROXY LOKAL YANG LEBIH LENGKAP ---
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodeId = data.substringAfter("/video/episode/").substringBefore("?").substringBefore("/").trim()
        if (episodeId.isEmpty()) return false

        val originalPlaylistUrl = "$vodCdnBase/program/$episodeId/playlist.m3u8"
        val headers = authorizedApiHeaders()

        try {
            // 1. Inisialisasi server proxy jika belum berjalan
            if (proxyServer == null) {
                proxyServer = ServerSocket()
                proxyServer?.bind(InetSocketAddress("127.0.0.1", 0))
                proxyPort = proxyServer?.localPort ?: -1
                println("AbemaDebug: Server proxy lokal berjalan di port $proxyPort")

                thread {
                    while (true) {
                        try {
                            val client = proxyServer?.accept() ?: break
                            thread {
                                try {
                                    val input = client.getInputStream().bufferedReader()
                                    val requestLine = input.readLine() ?: return@thread
                                    val method = requestLine.split(" ")[0]
                                    val path = requestLine.split(" ")[1]
                                    val output: OutputStream = client.getOutputStream()

                                    println("AbemaDebug: Proxy menerima $method $path")

                                    when {
                                        path.startsWith("/playlist/") -> {
                                            val id = path.removePrefix("/playlist/")
                                            val modifiedPlaylist = playlistStore[id]
                                            if (modifiedPlaylist != null) {
                                                // Tangani GET dan HEAD
                                                val response = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${modifiedPlaylist.toByteArray().size}\r\nAccess-Control-Allow-Origin: *\r\n\r\n" + if (method == "GET") modifiedPlaylist else ""
                                                output.write(response.toByteArray())
                                            } else {
                                                output.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
                                            }
                                        }
                                        path.startsWith("/key/") -> {
                                            val id = path.removePrefix("/key/")
                                            val key = keyStore[id]
                                            if (key != null) {
                                                val response = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${key.size}\r\nAccess-Control-Allow-Origin: *\r\n\r\n"
                                                output.write(response.toByteArray())
                                                if (method == "GET") output.write(key)
                                            } else {
                                                output.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
                                            }
                                        }
                                        else -> {
                                            // Meneruskan permintaan segmen (TS) ke server asli
                                            val id = path.substringBefore("/").removePrefix("/")
                                            val originalUrlBase = originalUrlStore[id]
                                            if (originalUrlBase != null) {
                                                // Path asli adalah base URL + path setelah id
                                                val originalUrl = originalUrlBase + path.substringAfter(id)
                                                println("AbemaDebug: Meneruskan $originalUrl")
                                                val conn = URL(originalUrl).openConnection() as HttpURLConnection
                                                conn.requestMethod = method
                                                // Salin header penting
                                                conn.setRequestProperty("User-Agent", defaultHeaders["User-Agent"])
                                                // Koneksi ke server asli
                                                val responseCode = conn.responseCode
                                                output.write("HTTP/1.1 $responseCode ${conn.responseMessage}\r\n".toByteArray())
                                                conn.headerFields.forEach { (key, values) ->
                                                    if (key != null && key.lowercase() !in listOf("transfer-encoding", "connection")) {
                                                        values?.forEach { value -> output.write("$key: $value\r\n".toByteArray()) }
                                                    }
                                                }
                                                output.write("\r\n".toByteArray())
                                                if (method == "GET") {
                                                    conn.inputStream.use { it.copyTo(output) }
                                                }
                                                output.flush()
                                            } else {
                                                output.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
                                            }
                                        }
                                    }
                                    output.flush()
                                } catch (e: Exception) {
                                    println("AbemaDebug: Error di proxy: ${e.message}")
                                } finally {
                                    client.close()
                                }
                            }
                        } catch (e: Exception) {
                            break
                        }
                    }
                }
            }

            // 2. Ambil playlist asli dan bongkar kunci
            println("AbemaDebug: Mengambil playlist m3u8...")
            val playlistText = app.get(originalPlaylistUrl, headers = headers).text

            val ticketRegex = """URI="abematv-license://([^"]+)"""".toRegex()
            val ticket = ticketRegex.find(playlistText)?.groupValues?.get(1)

            if (ticket.isNullOrBlank()) {
                println("AbemaDebug: Tiket tidak ditemukan, menganggap video tidak terenkripsi.")
                callback(newExtractorLink(
                    source = this.name, name = "${this.name} HLS", url = originalPlaylistUrl, type = ExtractorLinkType.M3U8,
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = headers
                    this.quality = Qualities.Unknown.value
                })
                return true
            }

            println("AbemaDebug: Tiket ditemukan. Membongkar kunci video...")
            val decryptedKeyBytes = AbemaAuthCrypto.decryptLicenseKey(ticket)
            val decryptedKeyBase64 = Base64.getUrlEncoder().withoutPadding().encodeToString(decryptedKeyBytes)
            println("AbemaDebug: Kunci berhasil dibongkar: $decryptedKeyBase64")

            // 3. Siapkan sesi proxy
            val sessionId = UUID.randomUUID().toString()
            // Simpan base URL untuk meneruskan segmen
            originalUrlStore[sessionId] = "$vodCdnBase/program/$episodeId/"
            
            // Ganti SEMUA URI kunci dengan URI proxy kita
            val modifiedPlaylist = playlistText.replace(
                ticketRegex,
                "URI=\"http://127.0.0.1:$proxyPort/key/$sessionId\""
            )
            playlistStore[sessionId] = modifiedPlaylist
            keyStore[sessionId] = decryptedKeyBytes

            // 4. Kirim URL proxy ke player
            val proxyPlaylistUrl = "http://127.0.0.1:$proxyPort/playlist/$sessionId"
            callback(newExtractorLink(
                source = this.name, name = "${this.name} HLS (Proxy)", url = proxyPlaylistUrl, type = ExtractorLinkType.M3U8,
            ) {
                this.referer = "$mainUrl/"
                this.headers = headers
                this.quality = Qualities.Unknown.value
            })
            println("AbemaDebug: Link proxy berhasil dikirim ke player: $proxyPlaylistUrl")
            return true

        } catch (e: Exception) {
            println("AbemaDebug: [ERROR] Gagal memproses video: ${e.message}")
            e.printStackTrace()
            callback(newExtractorLink(
                source = this.name, name = "${this.name} HLS (Fallback)", url = originalPlaylistUrl, type = ExtractorLinkType.M3U8,
            ) {
                this.referer = "$mainUrl/"
                this.headers = headers
                this.quality = Qualities.Unknown.value
            })
            return true
        }
    }
}