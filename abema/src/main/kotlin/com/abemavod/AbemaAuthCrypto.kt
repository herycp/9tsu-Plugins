package com.abemavod

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object AbemaAuthCrypto {
    private const val API_BASE = "https://api.abema.io"
    private const val LICENSE_URL = "https://license.abema.io/abematv-hls"

    private const val BASE58_ALPHABET =
        "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    private val H_KEY_BYTES: ByteArray = hexToBytes(
        "3AF0298C219469522A313570E8583005A642E73EDD58E3EA2FB7339D3DF1597E"
    )

    private val SECRET_KEY_BYTES: ByteArray = (
        "v+Gjs=25Aw5erR!J8ZuvRrCx*rGswhB&qdHd_SYerEWdU&a?3DzN9BRbp5KwY4hEmcj5#fykMjJ=" +
            "AuWz5GSMY-d@H7DMEh3M@9n2G552Us" + "\u0024\u0024" + "k9cD=3TxwWe86!x#Zyhe"
        ).toByteArray(StandardCharsets.UTF_8)

    private val lock = Any()
    @Volatile private var deviceId: String? = null
    @Volatile private var userToken: String? = null
    @Volatile private var mediaToken: String? = null
    @Volatile private var mediaTokenFetchedAtMs: Long = 0L
    private const val MEDIA_TOKEN_TTL_MS = 300_000L

    // ANOTASI INI YANG MEMBUAT JACKSON MENGABAIKAN FIELD SEPERTI "profile"
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class UserAuthResponse(
        @JsonProperty("token") val token: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class MediaTokenResponse(
        @JsonProperty("token") val token: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class LicenseResponse(
        @JsonProperty("k") val k: String? = null,
        @JsonProperty("cid") val cid: String? = null,
    )

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        val out = ByteArray(clean.length / 2)
        var i = 0
        while (i < clean.length) {
            out[i / 2] =
                ((clean[i].digitToInt(16) shl 4) + clean[i + 1].digitToInt(16)).toByte()
            i += 2
        }
        return out
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun b64UrlNoPad(input: ByteArray): String {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(input)
    }

    fun generateAks(devId: String, nowEpochSeconds: Long = Instant.now().epochSecond): String {
        val ts1Hour = ((nowEpochSeconds / 3600L) + 1L) * 3600L
        val utcDt = Instant.ofEpochSecond(ts1Hour).atZone(ZoneOffset.UTC)

        val month = utcDt.monthValue
        val dayMod5 = utcDt.dayOfMonth % 5
        val hourMod5 = utcDt.hour % 5

        val devBytes = devId.toByteArray(StandardCharsets.UTF_8)
        val tsBytes = ts1Hour.toString().toByteArray(StandardCharsets.UTF_8)

        var tmp = ByteArray(0)

        fun mixOnce(nonce: ByteArray) {
            tmp = hmacSha256(SECRET_KEY_BYTES, nonce)
        }

        fun mixTmp(count: Int) {
            repeat(count.coerceAtLeast(0)) {
                mixOnce(tmp)
            }
        }

        fun mixTwist(nonce: ByteArray) {
            val encoded = b64UrlNoPad(tmp).toByteArray(StandardCharsets.US_ASCII)
            mixOnce(encoded + nonce)
        }

        mixOnce(SECRET_KEY_BYTES)
        mixTmp(month)
        mixTwist(devBytes)
        mixTmp(dayMod5)
        mixTwist(tsBytes)
        mixTmp(hourMod5)

        return b64UrlNoPad(tmp)
    }

    suspend fun ensureUserToken(forceNew: Boolean = false): String {
        synchronized(lock) {
            val existingToken = userToken
            val existingDev = deviceId
            if (!forceNew && !existingToken.isNullOrBlank() && !existingDev.isNullOrBlank()) {
                return existingToken
            }
        }

        val newDeviceId = UUID.randomUUID().toString()
        val aks = generateAks(newDeviceId)
        
        val jsonBody = "{\"deviceId\": \"$newDeviceId\", \"applicationKeySecret\": \"$aks\"}"

        println("AbemaCryptoDebug: ========== REQUEST START (HttpURLConnection) ==========")
        println("AbemaCryptoDebug: URL: $API_BASE/v1/users")
        println("AbemaCryptoDebug: Body: $jsonBody")

        try {
            val (responseCode, rawBody) = withContext(Dispatchers.IO) {
                val url = URL("$API_BASE/v1/users")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 20000
                conn.readTimeout = 20000

                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Origin", "https://abema.tv")
                conn.setRequestProperty("Referer", "https://abema.tv/")
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                conn.setRequestProperty("Accept-Language", "ja,en-US;q=0.9,en;q=0.8")

                val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
                conn.setFixedLengthStreamingMode(bodyBytes.size)
                conn.outputStream.use { it.write(bodyBytes) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
                
                Pair(code, body)
            }

            println("AbemaCryptoDebug: HTTP Status Code: $responseCode")
            println("AbemaCryptoDebug: Response Body: $rawBody")
            println("AbemaCryptoDebug: ========== REQUEST END ==========")

            if (responseCode != 200) {
                throw IllegalStateException("HTTP Error $responseCode: $rawBody")
            }

            val parsed = ObjectMapper().readValue(rawBody, UserAuthResponse::class.java)
            val token = parsed.token?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Token kosong di response")

            synchronized(lock) {
                deviceId = newDeviceId
                userToken = token
                mediaToken = null
                mediaTokenFetchedAtMs = 0L
            }
            println("AbemaCryptoDebug: Token berhasil disimpan!")
            return token

        } catch (e: Exception) {
            println("AbemaCryptoDebug: [FATAL ERROR] ${e.message}")
            e.printStackTrace()
            throw IllegalStateException("Gagal total mendapatkan user token", e)
        }
    }

    suspend fun getUserBearerHeader(forceNew: Boolean = false): String? {
        val token = runCatching { ensureUserToken(forceNew = forceNew) }.getOrNull() ?: return null
        return "bearer $token"
    }

    suspend fun getMediaToken(invalidate: Boolean = false): String {
        val nowMs = System.currentTimeMillis()
        synchronized(lock) {
            val cached = mediaToken
            if (
                !invalidate &&
                !cached.isNullOrBlank() &&
                (nowMs - mediaTokenFetchedAtMs) < MEDIA_TOKEN_TTL_MS
            ) {
                return cached
            }
        }

        val uToken = ensureUserToken(forceNew = invalidate)
        val resp = app.get(
            url = "$API_BASE/v1/media/token",
            params = mapOf(
                "osName" to "android",
                "osVersion" to "6.0.1",
                "osLang" to "ja_JP",
                "osTimezone" to "Asia/Tokyo",
                "appId" to "tv.abema",
                "appVersion" to "3.27.1",
            ),
            headers = mapOf(
                "Authorization" to "bearer $uToken",
                "Accept" to "application/json",
                "Origin" to "https://abema.tv",
                "Referer" to "https://abema.tv/",
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            ),
            timeout = 20,
        ).parsedSafe<MediaTokenResponse>()

        val token = resp?.token?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Failed to obtain Abema media token")

        synchronized(lock) {
            mediaToken = token
            mediaTokenFetchedAtMs = System.currentTimeMillis()
        }
        return token
    }

    suspend fun getMediaBearerHeader(invalidate: Boolean = false): String? {
        val token = runCatching { getMediaToken(invalidate = invalidate) }.getOrNull() ?: return null
        return "bearer $token"
    }

    private fun decodeBase58(input: String): BigInteger {
        val base = BigInteger.valueOf(BASE58_ALPHABET.length.toLong())
        var acc = BigInteger.ZERO
        for (ch in input.trim()) {
            val idx = BASE58_ALPHABET.indexOf(ch)
            require(idx >= 0) { "Invalid Base58 character: $ch" }
            acc = acc.multiply(base).add(BigInteger.valueOf(idx.toLong()))
        }
        return acc
    }

    private fun toFixed16BytesBigEndian(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(16)
        val srcStart = (raw.size - 16).coerceAtLeast(0)
        val copyLen = raw.size - srcStart
        val dstStart = 16 - copyLen
        System.arraycopy(raw, srcStart, out, dstStart, copyLen)
        return out
    }

    private fun aesEcbDecrypt16(ciphertext16: ByteArray, key: ByteArray): ByteArray {
        require(ciphertext16.size == 16) {
            "Ciphertext must be 16 bytes, got ${ciphertext16.size}"
        }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(ciphertext16)
    }

    suspend fun decryptLicenseKey(ticket: String): ByteArray {
        require(ticket.isNotBlank()) { "License ticket cannot be blank" }

        val mToken = getMediaToken(invalidate = false)
        val licResp = app.post(
            url = LICENSE_URL,
            params = mapOf("t" to mToken),
            headers = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "Origin" to "https://abema.tv",
                "Referer" to "https://abema.tv/",
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            ),
            json = mapOf(
                "kv" to "a",
                "lt" to ticket,
            ),
            timeout = 20,
        ).parsedSafe<LicenseResponse>()

        val kEncoded = licResp?.k?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing license key field 'k'")
        val cid = licResp.cid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing license channel/content id 'cid'")

        val currentDeviceId = synchronized(lock) { deviceId.orEmpty() }
        val encVideoKey = toFixed16BytesBigEndian(decodeBase58(kEncoded))
        val encKey = hmacSha256(
            H_KEY_BYTES,
            "$cid$currentDeviceId".toByteArray(StandardCharsets.UTF_8),
        )

        return aesEcbDecrypt16(encVideoKey, encKey)
    }
}