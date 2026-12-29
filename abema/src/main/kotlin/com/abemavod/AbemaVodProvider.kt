package com.abemavod

import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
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
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedOutputStream
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class AbemaVodProvider : MainAPI() {
    override var mainUrl = "https://abema.tv"
    override var name = "Abema"
    override var lang = "ja"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Anime)

    private val apiBase = "https://api.abema.io"
    private val vodCdnBase = "https://vod-abematv.akamaized.net"
    private val dsVodCdnBase = "https://ds-vod-abematv.akamaized.net"
    private val clearKeyUuid = UUID.fromString("e2719d58-a985-b3c9-781a-b030af78d30e")
    private val TAG = "AbemaVodProvider"

    // [SUPER_DB] Proxy server untuk fallback key lintas channel
    private val superDbProxyUrl = "https://obnoxious-elysia-herycp-161a17d4.koyeb.app/api/abema/clearkey/super"

    private val objectMapper = ObjectMapper()

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "application/json",
        "Origin" to "https://abema.tv",
        "Referer" to "https://abema.tv/",
    )

    private val superDbHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "application/json",
    )

    // --- TOKEN CACHE ---
    private data class CachedToken(val token: String, val cachedAtMs: Long)
    private val tokenCacheLock = Any()
    @Volatile
    private var cachedUserToken: CachedToken? = null
    private val tokenCacheTtlMs = 5 * 60 * 1000L

    // --- REFLECTION CACHE ---
    private data class DrmReflectionSpec(val getters: List<Method>, val fields: List<Field>)
    private val drmReflectionCache = ConcurrentHashMap<Class<*>, DrmReflectionSpec>()

    // --- PROXY HLS ---
    private var proxyServer: ServerSocket? = null
    private var proxyPort: Int = -1
    private val executor = Executors.newFixedThreadPool(10)
    private val decryptedKeyCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
                size > 128
        }
    )
    private val perTicketDecryptLocks = ConcurrentHashMap<String, Any>()
    private data class SessionEntry(val ticket: String, val createdAtMs: Long)
    private val sessionEntries = ConcurrentHashMap<String, SessionEntry>()
    private val sessionTtlMs = 30 * 60 * 1000L

    // --- PAGINASI STATE ---
    private val genreIdMap = ConcurrentHashMap<String, String>()
    private val genreNextCursor = ConcurrentHashMap<String, String>()

    // ============================================================
    //  LOGGING HELPERS
    // ============================================================
    private fun pv(s: String?, n: Int = 40): String {
        if (s == null) return "null"
        return if (s.length <= n) "$s (len=${s.length})" else "${s.take(n)}... (len=${s.length})"
    }

    private fun hx(b: ByteArray?, maxBytes: Int = 32): String {
        if (b == null) return "null"
        val take = minOf(b.size, maxBytes)
        val hex = (0 until take).joinToString("") { "%02x".format(b[it].toInt() and 0xFF) }
        return if (b.size <= maxBytes) "$hex (${b.size}b)" else "$hex... (${b.size}b)"
    }

    private fun maskSecret(s: String?, keep: Int = 6): String {
        if (s.isNullOrBlank()) return "null/empty"
        if (s.length <= keep * 2) return "***"
        return "${s.take(keep)}…${s.takeLast(keep)} (len=${s.length})"
    }

    private fun logHeader(tag: String, msg: String) =
        Log.d(TAG, "=== [$tag] $msg ===")

    private fun logStep(tag: String, msg: String) =
        Log.d(TAG, "  [$tag] $msg")

    private fun getOrBuildDrmReflectionSpec(cls: Class<*>): DrmReflectionSpec =
        drmReflectionCache.computeIfAbsent(cls) { targetCls ->
            val getterNames = listOf(
                "getLicenseUrl",
                "getUuid",
                "getKid",
                "getKey",
                "getKty",
                "getKeyRequestParameters",
            )
            val getters = getterNames.mapNotNull { gName ->
                runCatching { targetCls.getMethod(gName) }.getOrNull()
            }
            val fields = buildList {
                var cur: Class<*>? = targetCls
                while (cur != null && cur != Any::class.java) {
                    addAll(cur.declaredFields)
                    cur = cur.superclass
                }
            }.filter { field ->
                val lower = field.name.lowercase()
                lower.contains("lic") || lower.contains("uuid") || lower.contains("drm") ||
                    lower.contains("kid") || lower.contains("key") || lower.contains("kty")
            }.onEach { field ->
                runCatching { field.isAccessible = true }
            }
            DrmReflectionSpec(getters = getters, fields = fields)
        }

    private fun inspectDrmLinkProperties(link: ExtractorLink) {
        try {
            val cls: Class<*> = link.javaClass
            val ifaces = cls.interfaces.joinToString(",") { it.simpleName }
            logStep("DRM_CHECK", "class=${cls.name} super=${cls.superclass?.simpleName} interfaces=[$ifaces]")

            val spec = getOrBuildDrmReflectionSpec(cls)
            for (method in spec.getters) {
                val valObj = runCatching { method.invoke(link) }.getOrElse { "ERR:${it.message}" }
                logStep("DRM_CHECK", "method ${method.name}() -> ${pv(valObj?.toString(), 120)}")
            }
            for (field in spec.fields) {
                val fVal = runCatching { field.get(link) }.getOrElse { "ERR:${it.message}" }
                logStep("DRM_CHECK", "field ${field.declaringClass.simpleName}.${field.name} -> ${pv(fVal?.toString(), 120)}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "  [DRM_CHECK] gagal inspeksi properti link: ${e.message}", e)
        }
    }

    // ============================================================

    override val mainPage: List<MainPageData> = runBlocking {
        try {
            Log.d(TAG, "[MAIN] Memuat mainPage...")
            val token = getCachedOrFreshToken(forceRefresh = false)
            Log.d(TAG, "[MAIN] token=${maskSecret(token)}")

            val resp = app.get(
                "$apiBase/v1/video/genres",
                params = mapOf(
                    "subscriptionType" to "basic",
                    "device" to "web",
                    "genreStructured" to "true",
                ),
                headers = defaultHeaders + ("Authorization" to "bearer $token"),
                timeout = 20,
            ).parsedSafe<GenresResponse>()

            val pages = resp?.genres?.mapNotNull { genre ->
                val id = genre.id?.trim().orEmpty()
                val gName = genre.name?.trim().orEmpty()
                if (id.isEmpty() || gName.isEmpty()) return@mapNotNull null
                genreIdMap[gName] = id
                MainPageData(gName, id)
            } ?: emptyList()

            Log.d(TAG, "[MAIN] ${pages.size} genre dimuat")
            pages
        } catch (e: Exception) {
            Log.e(TAG, "[MAIN] Gagal memuat mainPage: ${e.message}", e)
            emptyList()
        }
    }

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
    private data class GenreItem(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GenresResponse(
        @JsonProperty("genres") val genres: List<GenreItem> = emptyList(),
    )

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
    private data class EpisodeGroupItem(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
    )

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
    private data class EpisodeMetaItem(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("content") val content: String? = null,
    )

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
    private data class SeriesProgramsResponse(
        @JsonProperty("programs") val programs: List<ProgramEntry> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class EpisodeGroupContentsResponse(
        @JsonProperty("episodeGroupContents") val episodeGroupContents: List<ProgramEntry> = emptyList(),
    )

    // [SUPER_DB] Response dari proxy super_db
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SuperDbKeyItem(
        @JsonProperty("kty") val kty: String? = null,
        @JsonProperty("kid") val kid: String? = null,
        @JsonProperty("k") val k: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SuperDbResponse(
        @JsonProperty("keys") val keys: List<SuperDbKeyItem> = emptyList(),
        @JsonProperty("type") val type: String? = null,
    )

    private suspend fun getCachedOrFreshToken(forceRefresh: Boolean = false): String? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val current = cachedUserToken
            if (current != null && current.token.isNotBlank() && (now - current.cachedAtMs) < tokenCacheTtlMs) {
                return current.token
            }
        }
        val fresh = runCatching { AbemaAuthCrypto.ensureUserToken(forceNew = forceRefresh) }.getOrNull()
        if (!fresh.isNullOrBlank()) {
            synchronized(tokenCacheLock) {
                cachedUserToken = CachedToken(token = fresh, cachedAtMs = System.currentTimeMillis())
            }
            return fresh
        }
        return cachedUserToken?.token?.takeIf { it.isNotBlank() }
    }

    private fun peekCachedAuthHeader(): String {
        val token = cachedUserToken?.token.orEmpty()
        return if (token.isNotBlank()) "bearer $token" else ""
    }

    private suspend fun authorizedApiHeaders(forceRefresh: Boolean = false): Map<String, String> {
        val token = getCachedOrFreshToken(forceRefresh = forceRefresh)
        return if (!token.isNullOrBlank()) {
            defaultHeaders + ("Authorization" to "bearer $token")
        } else {
            Log.w(TAG, "[AUTH] Token kosong, lanjut tanpa Authorization header")
            defaultHeaders
        }
    }

    // ============================================================
    //  [SUPER_DB] Fetch ClearKey dari proxy server
    //  Return Pair(kidB64Url, keyB64Url) atau null kalau gagal
    // ============================================================
    private suspend fun fetchClearKeyFromSuperDb(kidB64Url: String): Pair<String, String>? {
        val encodedKid = URLEncoder.encode(kidB64Url, "UTF-8")
        val url = "$superDbProxyUrl?kid=$encodedKid"
        logStep("SUPER_DB", "GET $superDbProxyUrl?kid=$kidB64Url")

        val resp = runCatching {
            app.get(url, headers = superDbHeaders, timeout = 20).parsedSafe<SuperDbResponse>()
        }.onFailure {
            Log.w(TAG, "[SUPER_DB] request gagal: ${it.message}")
        }.getOrNull()

        if (resp == null) {
            Log.w(TAG, "[SUPER_DB] response null")
            return null
        }

        logStep("SUPER_DB", "keys.size=${resp.keys.size} type=${resp.type}")
        val firstKey = resp.keys.firstOrNull()
        if (firstKey == null || firstKey.k.isNullOrBlank()) {
            Log.w(TAG, "[SUPER_DB] tidak ada key untuk kid=$kidB64Url")
            return null
        }

        val returnedKid = firstKey.kid?.takeIf { it.isNotBlank() } ?: kidB64Url
        val normalizedKid = AbemaAuthCrypto.kidToBase64Url(returnedKid)
        val normalizedKey = AbemaAuthCrypto.normalizeToB64UrlString(firstKey.k)

        if (normalizedKey.isNullOrBlank()) {
            Log.w(TAG, "[SUPER_DB] normalize key null/blank")
            return null
        }

        // Validasi 16-byte
        val raw = runCatching {
            Base64.getUrlDecoder().decode(
                normalizedKey.padEnd(((normalizedKey.length + 3) / 4) * 4, '=')
            )
        }.getOrNull()
        if (raw == null || raw.size != 16) {
            Log.w(TAG, "[SUPER_DB] key size=${raw?.size ?: 0} (harusnya 16)")
            return null
        }

        logStep("SUPER_DB", "RESULT kid=$normalizedKid k=${pv(normalizedKey, 30)}")
        return Pair(normalizedKid, normalizedKey)
    }

    // ============================================================
    //  [ABEMA] Fetch ClearKey dari license server Abema
    //  Return Pair(kidB64Url, keyB64Url) atau null kalau gagal
    //  (null akan memicu fallback ke super-db)
    // ============================================================
    private suspend fun fetchClearKeyFromAbemaLicense(
        episodeId: String,
        kidB64: String,
        kidStr: String,
        headers: Map<String, String>,
    ): Pair<String, String>? {
        return try {
            logStep("DASH", "STEP 4 request media token...")
            val mediaToken = AbemaAuthCrypto.getMediaToken()
            logStep("DASH", "STEP 4 mediaToken=${maskSecret(mediaToken)}")

            val licenseUrl =
                "https://license.p-c3-e.abema-tv.com/abematv-dash?t=$mediaToken&cid=$episodeId&ct=program"
            logStep(
                "DASH",
                "STEP 5 license URL: ${licenseUrl.replace(mediaToken, "<TOKEN>")}",
            )
            val jsonPayload = objectMapper.writeValueAsString(
                mapOf("kids" to listOf(kidB64), "type" to "temporary")
            )
            logStep("DASH", "STEP 5 payload: $jsonPayload")

            val licenseHeaders = headers + mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
            )

            val licResp = app.post(
                licenseUrl,
                headers = licenseHeaders,
                requestBody = jsonPayload.toRequestBody("application/json; charset=utf-8".toMediaType()),
            )
            logStep("DASH", "STEP 5 HTTP=${licResp.code} bodyLen=${licResp.text.length}")
            Log.v(TAG, "  [DASH] license raw body=${pv(licResp.text, 300)}")

            if (licResp.code != 200) {
                Log.w(TAG, "[DASH-ABEMA] HTTP ${licResp.code} → return null")
                return null
            }

            val rootNode = objectMapper.readTree(licResp.text)
            val keysNode = rootNode.get("keys")
            val keysCount = keysNode?.size() ?: 0
            logStep("DASH", "STEP 6 keys array size=$keysCount")

            if (keysNode == null || !keysNode.isArray || keysCount == 0) {
                Log.w(TAG, "[DASH-ABEMA] Tidak ada keys di response → return null")
                return null
            }

            val keyObj = keysNode.get(0)
            val kVal = keyObj.get("k")?.asText().orEmpty()
            val serverKidRaw = keyObj.get("kid")?.asText().orEmpty()

            logStep("DASH", "STEP 6 kVal(len=${kVal.length}) dots=${kVal.count { it == '.' }}")
            Log.v(TAG, "  [DASH] kVal preview=${pv(kVal, 60)}")
            logStep("DASH", "STEP 6 serverKid='$serverKidRaw'")

            val rawRespKid = serverKidRaw.ifBlank { kidB64 }
            val kidB64Url = AbemaAuthCrypto.kidToBase64Url(rawRespKid)
            logStep("DASH", "STEP 7 rawRespKid='$rawRespKid' -> kidB64Url='$kidB64Url'")
            if (serverKidRaw.isBlank()) {
                logStep("DASH", "STEP 7 (fallback dipakai karena server kid kosong)")
            }

            val keyB64Url: String? = if (kVal.count { it == '.' } >= 2) {
                val parts = kVal.split(".")
                logStep("DASH", "STEP 8 (encrypted k) parts=${parts.size}")
                for ((i, p) in parts.withIndex()) {
                    logStep(
                        "DASH",
                        "STEP 8   part[$i] len=${p.length} preview=${pv(p, 30)}",
                    )
                }

                val kSlice = parts[0]
                val ySlice = parts[1]
                val hashIv = parts.last()
                val versionFlag = ySlice.lastOrNull()?.toString().orEmpty()
                logStep("DASH", "STEP 8 ySlice full='${pv(ySlice, 40)}' versionFlag='$versionFlag'")
                logStep("DASH", "STEP 8 hashIv(len=${hashIv.length})='$hashIv'")

                val memberId = AbemaAuthCrypto.getMemberId().takeUnless { it.isNullOrBlank() } ?: run {
                    getCachedOrFreshToken(forceRefresh = true)
                    AbemaAuthCrypto.getMemberId()
                }
                logStep("DASH", "STEP 8 memberId=${maskSecret(memberId)}")

                if (memberId.isNullOrBlank()) {
                    Log.w(TAG, "[DASH-ABEMA] memberId kosong — tidak bisa derive key")
                    null
                } else {
                    val kSliceRaw = AbemaAuthCrypto.decodeBase58(kSlice)
                    logStep(
                        "DASH",
                        "STEP 10 decodeBase58(kSlice) -> ${hx(kSliceRaw, 32)} (${kSliceRaw.size} bytes)",
                    )

                    val idCandidates = linkedSetOf(
                        "kidB64:$kidB64" to kidB64,
                        "kidB64Url:$kidB64Url" to kidB64Url,
                        "serverKidRaw:$serverKidRaw" to serverKidRaw,
                        "kidClean:$kidStr" to kidStr,
                        "episodeId:$episodeId" to episodeId,
                    )

                    var resolved: String? = null
                    for ((candLabel, candId) in idCandidates) {
                        if (candId.isBlank()) continue
                        logStep(
                            "DASH",
                            "STEP 9-12 mencoba cand=$candLabel (len=${candId.length})",
                        )
                        val derivedY = runCatching {
                            AbemaAuthCrypto.getYKey(candId, memberId, ySlice)
                        }.onFailure {
                            Log.w(TAG, "  [DASH] getYKey($candLabel) error: ${it.message}")
                        }.getOrNull() ?: continue

                        logStep("DASH", "STEP 9 [$candLabel] derivedY=${hx(derivedY, 16)}")

                        val rawDec = runCatching {
                            AbemaAuthCrypto.aesDecryptBytes(hashIv, derivedY, kSliceRaw)
                        }.onFailure {
                            Log.w(TAG, "  [DASH] aesDecryptBytes($candLabel) error: ${it.message}")
                        }.getOrNull() ?: continue

                        logStep(
                            "DASH",
                            "STEP 11 [$candLabel] decrypted=${hx(rawDec, 32)} (${rawDec.size} bytes)",
                        )

                        val normalized = AbemaAuthCrypto.normalizeKeyToB64Url(rawDec, candLabel)
                        logStep("DASH", "STEP 12 [$candLabel] normalized=${pv(normalized, 30)}")
                        if (!normalized.isNullOrBlank()) {
                            resolved = normalized
                            break
                        }
                    }
                    resolved
                }
            } else if (kVal.isNotBlank()) {
                logStep("DASH", "STEP 8 (plain k, tidak ada titik)")
                val normalized = AbemaAuthCrypto.normalizeToB64UrlString(kVal)
                logStep("DASH", "STEP 8 normalizedKeyB64Url=${pv(normalized, 30)}")
                normalized
            } else {
                Log.w(TAG, "[DASH-ABEMA] kVal kosong")
                null
            }

            if (keyB64Url.isNullOrBlank()) {
                Log.w(TAG, "[DASH-ABEMA] keyB64Url null/blank → return null")
                return null
            }

            // Validasi 16-byte
            val raw = runCatching {
                Base64.getUrlDecoder().decode(
                    keyB64Url.padEnd(((keyB64Url.length + 3) / 4) * 4, '=')
                )
            }.getOrNull()
            if (raw == null || raw.size != 16) {
                Log.w(TAG, "[DASH-ABEMA] key size=${raw?.size ?: 0} (harusnya 16) → return null")
                return null
            }

            Pair(kidB64Url, keyB64Url)
        } catch (e: Exception) {
            Log.e(TAG, "[DASH-ABEMA] Exception ${e.javaClass.simpleName}: ${e.message}", e)
            null
        }
    }

    private suspend fun fetchGenreCards(
        genreId: String,
        headers: Map<String, String>,
        limit: Int = 10,
        startCursor: String? = null,
    ): Pair<List<CardItem>, String?> {
        val allCards = mutableListOf<CardItem>()
        var next: String? = startCursor
        var finished = false
        val pageLimit = limit.coerceAtLeast(1).toString()

        Log.d(TAG, "[GENRE] fetch genre=$genreId limit=$limit cursor=${pv(next)}")

        while (!finished && allCards.size < limit) {
            val params = mutableMapOf(
                "limit" to pageLimit,
                "onlyFree" to "false",
                "device" to "web",
            )
            next?.let { params["next"] = it }

            val resp = runCatching {
                app.get(
                    "$apiBase/v1/video/featureGenres/$genreId/cards",
                    params = params,
                    headers = headers,
                    timeout = 20,
                ).parsedSafe<FeatureCardsResponse>()
            }.onFailure {
                Log.w(TAG, "[GENRE] fetch gagal: ${it.message}")
            }.getOrNull()

            val cards = resp?.cards.orEmpty()
            Log.d(TAG, "[GENRE] iter cards=${cards.size} next=${pv(resp?.paging?.next)}")

            if (cards.isEmpty()) {
                finished = true
                next = null
            } else {
                allCards.addAll(cards)
                val n = resp?.paging?.next
                if (n.isNullOrBlank() || n == next) {
                    finished = true
                    next = null
                } else {
                    next = n
                }
            }
        }
        return Pair(allCards.take(limit), next)
    }

    private fun cardsToSearchItems(cards: List<CardItem>): List<SearchResponse> =
        cards.mapNotNull { card ->
            val sid = card.seriesId?.trim().orEmpty()
            val title = card.title?.trim().orEmpty()
            if (sid.isEmpty() || title.isEmpty()) return@mapNotNull null
            newMovieSearchResponse(
                name = title,
                url = "$mainUrl/video/title/$sid",
                type = TvType.TvSeries,
            ) {
                this.posterUrl = card.thumbPortraitComponent?.toUrl() ?: card.thumbComponent?.toUrl()
            }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val headers = authorizedApiHeaders()
        val sections = mutableListOf<HomePageList>()

        if (request.name.isNullOrBlank()) {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
            Log.d(TAG, "[MAIN] page home name=null, page=$page")

            val genresResp = runCatching {
                app.get(
                    "$apiBase/v1/video/genres",
                    params = mapOf(
                        "subscriptionType" to "basic",
                        "device" to "web",
                        "genreStructured" to "true",
                    ),
                    headers = headers,
                    timeout = 20,
                ).parsedSafe<GenresResponse>()
            }.onFailure { Log.w(TAG, "[MAIN] gagal fetch genres: ${it.message}") }.getOrNull()

            val genres = genresResp?.genres ?: emptyList()
            for (genre in genres) {
                val gid = genre.id?.trim().orEmpty()
                val gname = genre.name?.trim().orEmpty()
                if (gid.isEmpty() || gname.isEmpty()) continue

                genreIdMap[gname] = gid
                val cacheKey = "$gid|$gname"
                val (cards, nextCursor) = fetchGenreCards(gid, headers, limit = 10, startCursor = null)
                genreNextCursor[cacheKey] = nextCursor ?: ""

                val searchItems = cardsToSearchItems(cards)
                if (searchItems.isNotEmpty()) {
                    sections.add(HomePageList(name = gname, list = searchItems, isHorizontalImages = false))
                }
            }
            return newHomePageResponse(list = sections, hasNext = false)
        }

        val genreName = request.name
        val genreId = request.data?.takeIf { it.isNotBlank() }
            ?: genreIdMap[genreName]
            ?: run {
                Log.w(TAG, "[MAIN] genre '$genreName' tidak dikenal")
                return newHomePageResponse(emptyList(), hasNext = false)
            }
        genreIdMap[genreName] = genreId

        val cacheKey = "$genreId|$genreName"
        val cursor = if (page == 1) null else genreNextCursor[cacheKey]?.takeIf { it.isNotEmpty() }
        if (page > 1 && cursor == null) {
            Log.d(TAG, "[MAIN] genre=$genreName page=$page cursor habis")
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        val (cards, nextCursor) = fetchGenreCards(genreId, headers, limit = 10, startCursor = cursor)
        genreNextCursor[cacheKey] = nextCursor ?: ""

        val searchItems = cardsToSearchItems(cards)
        val hasNext = !nextCursor.isNullOrBlank() && searchItems.isNotEmpty()
        if (searchItems.isNotEmpty()) {
            sections.add(HomePageList(name = genreName, list = searchItems, isHorizontalImages = false))
        }
        return newHomePageResponse(list = sections, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        Log.d(TAG, "[SEARCH] query='$q'")
        val headers = authorizedApiHeaders()

        val rawJson = runCatching {
            app.get(
                "$apiBase/v1/search/modules",
                params = mapOf("query" to q, "device" to "WEB", "itemLimit" to "20"),
                headers = headers,
                timeout = 20,
            ).text
        }.onFailure { Log.w(TAG, "[SEARCH] request gagal: ${it.message}") }.getOrNull()

        if (rawJson.isNullOrBlank()) {
            Log.w(TAG, "[SEARCH] response kosong")
            return emptyList()
        }
        Log.d(TAG, "[SEARCH] response len=${rawJson.length}")

        val results = mutableListOf<SearchResponse>()
        try {
            val rootNode = objectMapper.readTree(rawJson)
            val modules = rootNode.get("modules")
            if (modules != null && modules.isArray) {
                for (module in modules) {
                    if (module.get("id")?.asText() == "package") {
                        val resultsNode = module.get("items")?.get("content")?.get("results")
                        if (resultsNode != null && resultsNode.isArray) {
                            for (result in resultsNode) {
                                val contentData = result.get("contentData") ?: continue
                                if (contentData.has("videoSeries")) {
                                    val vs = contentData.get("videoSeries")
                                    val title = vs.get("title")?.asText() ?: "Unknown"
                                    val seriesId = result.get("contentId")?.asText() ?: ""
                                    val poster = parseThumbNode(vs.get("thumbnailPortrait"))
                                    if (seriesId.isNotEmpty()) {
                                        results.add(
                                            newMovieSearchResponse(
                                                name = title,
                                                url = "$mainUrl/video/title/$seriesId",
                                                type = TvType.TvSeries,
                                            ) { this.posterUrl = poster }
                                        )
                                    }
                                } else if (contentData.has("videoSeason")) {
                                    val vs = contentData.get("videoSeason")
                                    val title = vs.get("title")?.asText() ?: "Unknown"
                                    val seriesId = vs.get("seriesId")?.asText() ?: ""
                                    val contentId = result.get("contentId")?.asText() ?: ""
                                    val poster = parseThumbNode(vs.get("thumbnailPortrait"))
                                    if (seriesId.isNotEmpty() && contentId.isNotEmpty()) {
                                        results.add(
                                            newMovieSearchResponse(
                                                name = title,
                                                url = "$mainUrl/video/title/$seriesId/$contentId",
                                                type = TvType.TvSeries,
                                            ) { this.posterUrl = poster }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "[SEARCH] Error JSON: ${e.message}", e)
        }
        val distinct = results.distinctBy { it.url }
        Log.d(TAG, "[SEARCH] total=${results.size}, distinct=${distinct.size}")
        return distinct
    }

    private fun parseThumbNode(node: com.fasterxml.jackson.databind.JsonNode?): String? {
        if (node == null) return null
        val prefix = node.get("urlPrefix")?.asText() ?: return null
        val filename = node.get("filename")?.asText() ?: return null
        val query = node.get("query")?.asText() ?: ""
        return if (query.isNotEmpty()) "$prefix/$filename?$query" else "$prefix/$filename"
    }

    private fun ProgramEntry.isFreeVod(): Boolean {
        val termsList = if (video != null && video.terms.isNotEmpty()) video.terms else terms
        return termsList.any { it.onDemandType == 3 }
    }

    private fun buildEpisodeTitle(
        rawTitle: String?,
        epCounter: Int,
        groupName: String? = null,
        isFree: Boolean,
    ): String {
        val baseTitle = rawTitle?.takeIf { it.isNotBlank() } ?: "Episode $epCounter"
        val withGroup = if (!groupName.isNullOrBlank()) "$groupName - $baseTitle" else baseTitle
        return if (isFree) withGroup else "[NONFREE] $withGroup"
    }

    private suspend fun fetchAllGroupEntries(
        groupId: String,
        seasonId: String,
        headers: Map<String, String>,
    ): List<ProgramEntry> {
        val pageSize = 150
        val maxPages = 30
        val collected = mutableListOf<ProgramEntry>()
        var offset = 0
        var pageCount = 0

        while (pageCount < maxPages) {
            pageCount++
            val resp = runCatching {
                app.get(
                    "$apiBase/v1/contentlist/episodeGroups/$groupId/contents",
                    params = mapOf(
                        "seasonId" to seasonId,
                        "limit" to pageSize.toString(),
                        "includes" to "liveEvent.slot",
                        "offset" to offset.toString(),
                    ),
                    headers = headers,
                    timeout = 20,
                ).parsedSafe<EpisodeGroupContentsResponse>()
            }.onFailure {
                Log.w(TAG, "[LOAD] group $groupId offset=$offset gagal: ${it.message}")
            }.getOrNull()

            val batch = resp?.episodeGroupContents.orEmpty()
            if (batch.isEmpty()) break

            collected.addAll(batch)
            if (batch.size < pageSize) break
            offset += batch.size
        }
        return collected
    }

    private suspend fun fetchAllSeriesPrograms(
        seriesId: String,
        seasonId: String?,
        headers: Map<String, String>,
    ): List<ProgramEntry> {
        val pageSize = 150
        val maxPages = 30
        val collected = mutableListOf<ProgramEntry>()
        var offset = 0
        var pageCount = 0

        while (pageCount < maxPages) {
            pageCount++
            val params = mutableMapOf(
                "limit" to pageSize.toString(),
                "order" to "seq",
                "offset" to offset.toString(),
            )
            if (!seasonId.isNullOrBlank()) {
                params["seasonId"] = seasonId
            }

            val resp = runCatching {
                app.get(
                    "$apiBase/v1/video/series/$seriesId/programs",
                    params = params,
                    headers = headers,
                    timeout = 20,
                ).parsedSafe<SeriesProgramsResponse>()
            }.onFailure {
                Log.w(TAG, "[LOAD] programs series=$seriesId season=$seasonId offset=$offset gagal: ${it.message}")
            }.getOrNull()

            val batch = resp?.programs.orEmpty()
            if (batch.isEmpty()) break

            collected.addAll(batch)
            if (batch.size < pageSize) break
            offset += batch.size
        }
        return collected
    }

    private data class FetchedBatch(
        val seasonSeq: Int,
        val groupName: String?,
        val logTag: String,
        val entries: List<ProgramEntry>,
    )

    override suspend fun load(url: String): LoadResponse {
        val seriesId = url.substringAfter("/video/title/").substringBefore("?").substringBefore("/").trim()
        Log.d(TAG, "[LOAD] url='$url' seriesId='$seriesId'")
        val headers = authorizedApiHeaders()

        val seriesInfo = runCatching {
            app.get(
                "$apiBase/v1/contentlist/series/$seriesId",
                params = mapOf("includes" to "liveEvent.slot"),
                headers = headers,
                timeout = 20,
            ).parsedSafe<ContentListSeriesResponse>()
        }.onFailure { Log.w(TAG, "[LOAD] fetch series gagal: ${it.message}") }.getOrNull()

        val title = seriesInfo?.title?.takeIf { it.isNotBlank() } ?: seriesId
        val posterLandscape = seriesInfo?.thumbComponent?.toUrl() ?: seriesInfo?.thumbPortraitComponent?.toUrl()

        Log.d(TAG, "[LOAD] title='$title', seasons=${seriesInfo?.seasons?.size ?: 0}")

        val fetchSemaphore = Semaphore(4)
        val batches: List<FetchedBatch> = coroutineScope {
            val seasons = seriesInfo?.seasons.orEmpty()
            if (seasons.isNotEmpty()) {
                val tasks = mutableListOf<kotlinx.coroutines.Deferred<FetchedBatch>>()
                for (season in seasons) {
                    val sid = season.id?.trim().orEmpty()
                    if (sid.isEmpty()) continue
                    val seasonSeq = season.sequence ?: 1
                    val groups = season.episodeGroups.orEmpty()
                    Log.d(TAG, "[LOAD] season id=$sid seq=$seasonSeq groups=${groups.size}")

                    if (groups.isNotEmpty()) {
                        for (grp in groups) {
                            val gid = grp.id?.trim().orEmpty()
                            if (gid.isEmpty()) continue
                            tasks += async {
                                fetchSemaphore.withPermit {
                                    val entries = fetchAllGroupEntries(
                                        groupId = gid,
                                        seasonId = sid,
                                        headers = headers,
                                    )
                                    FetchedBatch(
                                        seasonSeq = seasonSeq,
                                        groupName = grp.name,
                                        logTag = "group $gid name='${grp.name}'",
                                        entries = entries,
                                    )
                                }
                            }
                        }
                    } else {
                        tasks += async {
                            fetchSemaphore.withPermit {
                                val entries = fetchAllSeriesPrograms(
                                    seriesId = seriesId,
                                    seasonId = sid,
                                    headers = headers,
                                )
                                FetchedBatch(
                                    seasonSeq = seasonSeq,
                                    groupName = null,
                                    logTag = "programs season=$sid",
                                    entries = entries,
                                )
                            }
                        }
                    }
                }
                tasks.awaitAll()
            } else {
                Log.d(TAG, "[LOAD] tidak ada seasons — pakai fallback programs")
                val entries = fetchSemaphore.withPermit {
                    fetchAllSeriesPrograms(seriesId = seriesId, seasonId = null, headers = headers)
                }
                listOf(
                    FetchedBatch(
                        seasonSeq = 1,
                        groupName = null,
                        logTag = "fallback programs",
                        entries = entries,
                    )
                )
            }
        }

        val episodes = mutableListOf<Episode>()
        val seenEpisodeIds = HashSet<String>()
        var epCounter = 1

        for (batch in batches) {
            var freeCount = 0
            var nonFreeCount = 0
            for (entry in batch.entries) {
                val epId = entry.id?.trim().orEmpty()
                if (epId.isEmpty()) continue
                if (!seenEpisodeIds.add(epId)) continue

                val isFree = entry.isFreeVod()
                val finalTitle = buildEpisodeTitle(
                    rawTitle = entry.episode?.title,
                    epCounter = epCounter,
                    groupName = batch.groupName,
                    isFree = isFree,
                )

                // [SUPER_DB] Tandai URL episode NON-FREE dengan ?nonfree=1
                val episodeUrl = if (isFree) {
                    "$mainUrl/video/episode/$epId"
                } else {
                    "$mainUrl/video/episode/$epId?nonfree=1"
                }

                episodes.add(
                    newEpisode(episodeUrl) {
                        this.name = finalTitle
                        this.season = batch.seasonSeq
                        this.episode = epCounter
                        this.description = entry.episode?.content
                        this.posterUrl = entry.thumbComponent?.toUrl()
                    }
                )
                epCounter++
                if (isFree) freeCount++ else nonFreeCount++
            }
            Log.d(
                TAG,
                "[LOAD]   ${batch.logTag} added=${freeCount + nonFreeCount} (free=$freeCount, nonfree=$nonFreeCount)",
            )
        }

        Log.d(TAG, "[LOAD] selesai — total episodes=${episodes.size}")

        return newTvSeriesLoadResponse(
            name = title,
            url = "$mainUrl/video/title/$seriesId",
            type = TvType.TvSeries,
            episodes = episodes,
        ) {
            this.plot = seriesInfo?.content
            this.posterUrl = posterLandscape
            this.showStatus = ShowStatus.Completed
        }
    }

    private suspend fun fetchMpdWithKid(
        episodeId: String,
        headers: Map<String, String>,
    ): Pair<String, String?>? {
        val candidates = listOf(
            "$vodCdnBase/program/$episodeId/manifest.mpd",
            "$dsVodCdnBase/program/$episodeId/manifest.mpd",
        )
        for (mpdUrl in candidates) {
            logStep("DASH", "STEP 1 fetch MPD: $mpdUrl")
            val mpdResp = runCatching { app.get(mpdUrl, headers = headers).text }.getOrNull()
            if (mpdResp.isNullOrBlank()) {
                Log.w(TAG, "  [DASH] MPD kosong dari $mpdUrl")
                continue
            }
            logStep("DASH", "MPD HTTP response len=${mpdResp.length}")
            Log.v(TAG, "  [DASH] MPD preview=${pv(mpdResp, 200)}")

            val kidMatch = """default_KID="([^"]+)"""".toRegex().find(mpdResp)
            if (kidMatch != null) {
                return mpdUrl to kidMatch.groupValues[1].trim()
            }
            Log.w(TAG, "  [DASH] default_KID tidak ditemukan pada $mpdUrl")
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val isNonFree = data.contains("nonfree=1", ignoreCase = true)
        val episodeId = data.substringAfter("/video/episode/")
            .substringBefore("?")
            .substringBefore("/")
            .trim()

        logHeader("LINKS", "episodeId='$episodeId' isNonFree=$isNonFree data='$data'")
        if (episodeId.isEmpty()) {
            Log.e(TAG, "[LINKS] episodeId kosong — abort")
            return false
        }

        val headers = authorizedApiHeaders()
        logStep("LINKS", "Authorization header: ${maskSecret(headers["Authorization"])}")
        var emittedAny = false

        // ============================================================
        //  OPSI 1: DASH CLEARKEY
        //  - MPD harus accessible (dapat default_KID)
        //  - Coba sumber key sesuai urutan; kalau gagal → lanjut sumber berikutnya
        //    * NON-FREE : super-db → abema-license
        //    * FREE     : abema-license → super-db
        // ============================================================
        logHeader("DASH", "Memproses DASH ClearKey (nonfree=$isNonFree)")
        try {
            val mpdResult = fetchMpdWithKid(episodeId, headers)
            val mpdUrl = mpdResult?.first ?: "$vodCdnBase/program/$episodeId/manifest.mpd"
            val rawDefaultKid = mpdResult?.second

            if (rawDefaultKid.isNullOrBlank()) {
                Log.w(TAG, "[DASH] default_KID tidak ditemukan di MPD — lanjut proses HLS")
            } else {
                val kidStr = rawDefaultKid.replace("-", "")
                logStep("DASH", "STEP 2 default_KID raw='$rawDefaultKid' cleaned='$kidStr' len=${kidStr.length}")

                if (kidStr.length != 32) {
                    Log.w(TAG, "[DASH] KID bukan 32 hex — lanjut proses HLS")
                } else {
                    val kidB64 = AbemaAuthCrypto.kidToBase64Url(rawDefaultKid)
                    logStep("DASH", "STEP 3 kidB64(url-safe)='$kidB64'")

                    // [SUPER_DB] Urutan sumber key sesuai kondisi episode
                    val keySourceOrder = if (isNonFree) {
                        listOf("super-db", "abema-license")
                    } else {
                        listOf("abema-license", "super-db")
                    }
                    logStep("DASH", "Urutan sumber key: ${keySourceOrder.joinToString(" → ")}")

                    var keyB64Url: String? = null
                    var kidB64Url: String = kidB64
                    var keySource: String = "none"

                    for (source in keySourceOrder) {
                        if (!keyB64Url.isNullOrBlank()) break
                        logStep("DASH", "── Mencoba sumber: $source ──")
                        val result: Pair<String, String>? = when (source) {
                            "super-db" -> fetchClearKeyFromSuperDb(kidB64)
                            "abema-license" -> fetchClearKeyFromAbemaLicense(episodeId, kidB64, kidStr, headers)
                            else -> null
                        }
                        if (result != null) {
                            kidB64Url = result.first
                            keyB64Url = result.second
                            keySource = source
                            Log.i(TAG, "[DASH] ✅ key didapat dari source=$source")
                        } else {
                            Log.w(TAG, "[DASH] ❌ source=$source gagal → lanjut ke sumber berikutnya")
                        }
                    }

                    // ---------- COMMON EMIT DASH ----------
                    if (keyB64Url.isNullOrBlank()) {
                        Log.w(TAG, "[DASH] ❌ Semua sumber key gagal (order=${keySourceOrder.joinToString(",")})")
                    } else {
                        logStep("DASH", "STEP 13 keyB64Url(len=${keyB64Url.length})='$keyB64Url'")
                        val keyBytes = runCatching {
                            Base64.getUrlDecoder().decode(
                                keyB64Url.padEnd(((keyB64Url.length + 3) / 4) * 4, '=')
                            )
                        }.getOrNull()

                        logStep("DASH", "STEP 13 keyBytes decoded=${hx(keyBytes, 16)}")

                        if (keyBytes != null && keyBytes.size == 16) {
                            logStep(
                                "DASH",
                                "STEP 14 VALID — key 16 byte, emit DASH ClearKey (source=$keySource, nonfree=$isNonFree)",
                            )
                            val drmLink = newDrmExtractorLink(
                                source = this.name,
                                name = "${this.name} DASH",
                                url = mpdUrl,
                                type = ExtractorLinkType.DASH,
                                uuid = clearKeyUuid,
                            ) {
                                this.kid = kidB64Url
                                this.key = keyB64Url
                                this.kty = "oct"
                                this.keyRequestParameters = hashMapOf()
                                this.headers = headers
                                this.referer = "$mainUrl/"
                                this.quality = Qualities.Unknown.value
                            }

                            logStep(
                                "DASH",
                                "STEP 15 PRE-EMIT uuid=$clearKeyUuid kid=$kidB64Url key=${pv(keyB64Url, 20)} source=$keySource",
                            )
                            inspectDrmLinkProperties(drmLink)

                            callback(drmLink)
                            emittedAny = true
                            Log.i(TAG, "[DASH] ✅ DASH option emitted (source=$keySource)")
                        } else {
                            Log.w(
                                TAG,
                                "[DASH] ❌ Key size=${keyBytes?.size ?: 0} (harusnya 16)",
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "[DASH] ❌ Exception ${e.javaClass.simpleName}: ${e.message}", e)
        }

        // ============================================================
        //  OPSI 2: HLS PROXY
        // ============================================================
        logHeader("HLS", "Memproses HLS Proxy sebagai option playback")
        ensureProxyStarted()
        if (proxyPort != -1) {
            val originalPlaylistUrl = "$vodCdnBase/program/$episodeId/playlist.m3u8"
            val encodedUrl = URLEncoder.encode(originalPlaylistUrl, "UTF-8")
            val proxyUrl = "http://127.0.0.1:$proxyPort/playlist?url=$encodedUrl"

            logStep("HLS", "playlist asli: $originalPlaylistUrl")
            logStep("HLS", "proxy URL    : ${proxyUrl.replace(encodedUrl, "<ENC>")}")

            callback(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} HLS (Proxy)",
                    url = proxyUrl,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = headers
                    this.quality = Qualities.Unknown.value
                }
            )
            emittedAny = true
            Log.i(TAG, "[HLS] ✅ HLS option emitted")
        } else {
            Log.e(TAG, "[HLS] proxy gagal start")
        }

        return emittedAny
    }

    // ============================================================
    //  PROXY HLS
    // ============================================================
    private fun decryptKeyCached(ticket: String): ByteArray {
        decryptedKeyCache[ticket]?.let { return it }
        val lock = perTicketDecryptLocks.computeIfAbsent(ticket) { Any() }
        return try {
            synchronized(lock) {
                decryptedKeyCache[ticket]?.let { return@synchronized it }
                val decrypted = runBlocking { AbemaAuthCrypto.decryptLicenseKey(ticket) }
                decryptedKeyCache[ticket] = decrypted
                decrypted
            }
        } finally {
            perTicketDecryptLocks.remove(ticket, lock)
        }
    }

    private fun ensureProxyStarted() {
        synchronized(this) {
            if (proxyServer != null) {
                Log.d(TAG, "[PROXY] sudah berjalan di port $proxyPort")
                return
            }
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress("127.0.0.1", 0))
                proxyPort = server.localPort
                proxyServer = server
                Log.i(TAG, "[PROXY] ✅ start listening di 127.0.0.1:$proxyPort")

                thread {
                    while (proxyServer != null) {
                        try {
                            val client = proxyServer?.accept() ?: break
                            executor.execute {
                                client.use { sock ->
                                    try {
                                        sock.soTimeout = 10000
                                        val input = sock.getInputStream().bufferedReader()
                                        val requestLine = input.readLine() ?: return@execute
                                        val parts = requestLine.split(" ")
                                        val method = parts.getOrElse(0) { "?" }
                                        val path = parts.getOrElse(1) { "/" }
                                        val output = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)

                                        var line = input.readLine()
                                        while (line != null && line.isNotEmpty()) line = input.readLine()

                                        Log.d(TAG, "[PROXY] -> $method ${pv(path, 120)}")

                                        when {
                                            path.startsWith("/playlist") -> {
                                                val urlParam = path.substringAfter("url=", "")
                                                val targetUrl = URLDecoder.decode(urlParam, "UTF-8")
                                                Log.d(TAG, "[PROXY]   playlist target=${pv(targetUrl, 100)}")

                                                val authHeader = peekCachedAuthHeader().ifBlank {
                                                    runBlocking { authorizedApiHeaders() }["Authorization"].orEmpty()
                                                }
                                                val conn = URL(targetUrl).openConnection() as HttpURLConnection
                                                val text = try {
                                                    conn.connectTimeout = 10000
                                                    conn.readTimeout = 15000
                                                    conn.setRequestProperty("User-Agent", defaultHeaders["User-Agent"])
                                                    conn.setRequestProperty("Authorization", authHeader)
                                                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                                                    Log.d(TAG, "[PROXY]   playlist HTTP=${conn.responseCode} len=${body.length}")
                                                    body
                                                } finally {
                                                    conn.disconnect()
                                                }

                                                val rewritten = StringBuilder()
                                                var isNextVariant = false
                                                var keyCount = 0
                                                var segCount = 0

                                                for (l in text.lines()) {
                                                    if (l.startsWith("#EXT-X-KEY")) {
                                                        val ticketRegex = """URI="abematv-license://([^"]+)"""".toRegex()
                                                        val ticket = ticketRegex.find(l)?.groupValues?.get(1)
                                                        if (ticket != null) {
                                                            val wasCached = decryptedKeyCache.containsKey(ticket)
                                                            Log.d(TAG, "[PROXY]   decrypt ticket=${pv(ticket, 30)}")
                                                            val keyBytes = decryptKeyCached(ticket)
                                                            Log.d(
                                                                TAG,
                                                                "[PROXY]   keyBytes=${hx(keyBytes, 16)} (cached=$wasCached)",
                                                            )
                                                            val sessionId = UUID.randomUUID().toString()
                                                            sessionEntries[sessionId] = SessionEntry(ticket, System.currentTimeMillis())
                                                            pruneExpiredSessions()
                                                            keyCount++

                                                            val newLine = l.replace(
                                                                ticketRegex,
                                                                """URI="http://127.0.0.1:$proxyPort/key/$sessionId"""",
                                                            )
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
                                                        segCount++
                                                    } else {
                                                        rewritten.append(l).append("\n")
                                                    }
                                                }

                                                Log.d(TAG, "[PROXY]   rewritten: keys=$keyCount segs=$segCount")

                                                val responseBytes = rewritten.toString().toByteArray()
                                                output.write(
                                                    "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${responseBytes.size}\r\nAccess-Control-Allow-Origin: *\r\n\r\n".toByteArray()
                                                )
                                                if (method == "GET") output.write(responseBytes)
                                                output.flush()
                                            }
                                            path.startsWith("/key/") -> {
                                                val id = path.removePrefix("/key/")
                                                val entry = sessionEntries[id]
                                                if (entry != null) {
                                                    val keyBytes = decryptKeyCached(entry.ticket)
                                                    Log.d(
                                                        TAG,
                                                        "[PROXY]   serve key[$id] len=${keyBytes.size} hex=${hx(keyBytes, 16)}",
                                                    )
                                                    output.write(
                                                        "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${keyBytes.size}\r\nAccess-Control-Allow-Origin: *\r\n\r\n".toByteArray()
                                                    )
                                                    if (method == "GET") output.write(keyBytes)
                                                } else {
                                                    Log.w(TAG, "[PROXY]   key[$id] TIDAK DITEMUKAN")
                                                    output.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
                                                }
                                                output.flush()
                                            }
                                            path.startsWith("/segment") -> {
                                                val urlParam = path.substringAfter("url=", "")
                                                val targetUrl = URLDecoder.decode(urlParam, "UTF-8")

                                                val authHeader = peekCachedAuthHeader().ifBlank {
                                                    runBlocking { authorizedApiHeaders() }["Authorization"].orEmpty()
                                                }
                                                val conn = URL(targetUrl).openConnection() as HttpURLConnection
                                                try {
                                                    conn.connectTimeout = 10000
                                                    conn.readTimeout = 15000
                                                    conn.setRequestProperty("User-Agent", defaultHeaders["User-Agent"])
                                                    conn.setRequestProperty("Authorization", authHeader)

                                                    val code = conn.responseCode
                                                    Log.d(TAG, "[PROXY]   segment HTTP=$code url=${pv(targetUrl, 80)}")
                                                    output.write("HTTP/1.1 $code ${conn.responseMessage ?: "OK"}\r\n".toByteArray())
                                                    conn.headerFields.forEach { (k, v) ->
                                                        if (k != null && k.lowercase() !in listOf("transfer-encoding", "connection", "content-length")) {
                                                            v?.forEach { output.write("$k: $it\r\n".toByteArray()) }
                                                        }
                                                    }
                                                    output.write("Access-Control-Allow-Origin: *\r\n\r\n".toByteArray())

                                                    if (method == "GET" && code == 200) {
                                                        conn.inputStream.use { inputStream ->
                                                            val buf = ByteArray(16 * 1024)
                                                            while (true) {
                                                                val read = inputStream.read(buf)
                                                                if (read == -1) break
                                                                output.write(buf, 0, read)
                                                            }
                                                        }
                                                    }
                                                    output.flush()
                                                } finally {
                                                    conn.disconnect()
                                                }
                                            }
                                            else -> {
                                                Log.w(TAG, "[PROXY] path tidak dikenali: $path")
                                                output.write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
                                                output.flush()
                                            }
                                        }
                                    } catch (_: SocketException) {
                                        Log.d(TAG, "[PROXY] koneksi klien ditutup (SocketException)")
                                    } catch (e: Exception) {
                                        Log.e(TAG, "[PROXY] error: ${e.message}", e)
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "[PROXY] accept loop break: ${e.message}")
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "[PROXY] gagal start: ${e.message}", e)
            }
        }
    }

    private fun pruneExpiredSessions() {
        val now = System.currentTimeMillis()
        val iterator = sessionEntries.entries.iterator()
        var removed = 0
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.createdAtMs > sessionTtlMs) {
                iterator.remove()
                removed++
            }
        }
        if (removed > 0) Log.d(TAG, "[PROXY] prune $removed session kedaluwarsa")
    }
}