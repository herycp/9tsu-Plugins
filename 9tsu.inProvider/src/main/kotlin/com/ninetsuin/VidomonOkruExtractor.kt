package com.ninetsuin

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject

class VidomonOkruExtractor : ExtractorApi() {
    override var name = "Vidomon"
    override var mainUrl = "https://vidomon.com"
    override val requiresReferer = false

    private val extractEndpoint = "$mainUrl/api/extract/"
    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private fun normalizeOkRuUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") -> trimmed.replaceFirst("http://", "https://")
            trimmed.startsWith("ok.ru/") -> "https://$trimmed"
            else -> trimmed
        }
    }

    private fun resolveVidomonUrl(downloadUrl: String): String {
        val cleanPath = downloadUrl.trim()
        return when {
            cleanPath.startsWith("http://") || cleanPath.startsWith("https://") -> cleanPath
            cleanPath.startsWith("//") -> "https:$cleanPath"
            cleanPath.startsWith("/") -> "$mainUrl$cleanPath"
            else -> "$mainUrl/$cleanPath"
        }
    }

    private fun parseQuality(qualityLabel: String): Int {
        val normalized = qualityLabel.lowercase().trim()
        return when {
            normalized.contains("2160") || normalized.contains("4k") -> Qualities.P2160.value
            normalized.contains("1440") || normalized.contains("2k") -> Qualities.P1440.value
            normalized.contains("1080") -> Qualities.P1080.value
            normalized.contains("720") -> Qualities.P720.value
            normalized.contains("480") -> Qualities.P480.value
            normalized.contains("360") -> Qualities.P360.value
            normalized.contains("240") -> Qualities.P240.value
            normalized.contains("144") -> Qualities.P144.value
            else -> Qualities.Unknown.value
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): List<ExtractorLink>? {
        val normalizedUrl = normalizeOkRuUrl(url)
        val extractedLinks = mutableListOf<ExtractorLink>()

        try {
            val payload = JSONObject().put("url", normalizedUrl).toString()
            val response = app.post(
                extractEndpoint,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "application/json, text/plain, */*",
                    "Content-Type" to "application/json",
                    "Origin" to mainUrl,
                    "Referer" to "$mainUrl/"
                ),
                requestBody = okhttp3.RequestBody.create(
                    okhttp3.MediaType.parse("application/json; charset=utf-8"),
                    payload
                )
            )

            val body = response.text.trim()
            if (body.isBlank() || !body.startsWith("{")) return null

            val json = JSONObject(body)
            val formats = json.optJSONArray("formats") ?: return null

            for (i in 0 until formats.length()) {
                val item = formats.optJSONObject(i) ?: continue
                val rawDownloadUrl = item.optString("downloadUrl", "").trim()
                if (rawDownloadUrl.isBlank()) continue

                val fullUrl = resolveVidomonUrl(rawDownloadUrl)
                val qualityText = item.optString("quality", "").trim()
                val extText = item.optString("ext", "mp4").trim().lowercase()
                val qualityValue = parseQuality(qualityText)

                val linkType = if (extText == "m3u8" || fullUrl.contains(".m3u8")) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }

                val label = if (qualityText.isNotBlank()) "$name - $qualityText" else name

                val link = newExtractorLink(
                    name = label,
                    source = source,
                    url = fullUrl,
                    type = linkType
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = qualityValue
                }

                extractedLinks.add(link)
                callback.invoke(link)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return extractedLinks.ifEmpty { null }
    }
}
