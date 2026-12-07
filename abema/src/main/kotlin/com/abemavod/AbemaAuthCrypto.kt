package com.abemavod

import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.app
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object AbemaAuthCrypto {
    private const val API_BASE = "https://api.abema.io"
    private const val LICENSE_URL = "https://license.abema.io/abematv-hls"
    private const val TAG = "AbemaCrypto"

    private val H_KEY_BYTES: ByteArray = hexToBytes("3AF0298C219469522A313570E8583005A642E73EDD58E3EA2FB7339D3DF1597E")

    private val SECRET_KEY_BYTES: ByteArray = (
        "v+Gjs=25Aw5erR!J8ZuvRrCx*rGswhB&qdHd_SYerEWdU&a?3DzN9BRbp5KwY4hEmcj5#fykMjJ=" +
            "AuWz5GSMY-d@H7DMEh3M@9n2G552Us" + "\u0024\u0024" + "k9cD=3TxwWe86!x#Zyhe"
        ).toByteArray(StandardCharsets.UTF_8)

    private val lock = Any()
    @Volatile private var deviceId: String? = null
    @Volatile private var userToken: String? = null
    @Volatile private var memberId: String? = null
    @Volatile private var mediaToken: String? = null
    @Volatile private var mediaTokenFetchedAtMs: Long = 0L
    private const val MEDIA_TOKEN_TTL_MS = 300_000L

    // --- DATA CLASSES ---
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class UserProfile(@JsonProperty("userId") val userId: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class UserAuthResponse(
        @JsonProperty("token") val token: String? = null,
        @JsonProperty("profile") val profile: UserProfile? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class MediaTokenResponse(@JsonProperty("token") val token: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class LicenseResponse(
        @JsonProperty("k") val k: String? = null,
        @JsonProperty("cid") val cid: String? = null,
    )

    fun getMemberId(): String? = synchronized(lock) { memberId }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        val out = ByteArray(clean.length / 2)
        var i = 0
        while (i < clean.length) {
            out[i / 2] = ((clean[i].digitToInt(16) shl 4) + clean[i + 1].digitToInt(16)).toByte()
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

        fun mixOnce(nonce: ByteArray) { tmp = hmacSha256(SECRET_KEY_BYTES, nonce) }
        fun mixTmp(count: Int) { repeat(count.coerceAtLeast(0)) { mixOnce(tmp) } }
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

        try {
            val response = app.post(
                url = "$API_BASE/v1/users",
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                    "Origin" to "https://abema.tv",
                    "Referer" to "https://abema.tv/",
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
                ),
                requestBody = jsonBody.toByteArray().let { okhttp3.RequestBody.create("application/json".let { t -> okhttp3.MediaType.parse(t) }, it) },
                timeout = 20,
            )
            
            val rawBody = response.text
            if (response.code != 200) throw IllegalStateException("HTTP ${response.code}: $rawBody")

            val parsed = ObjectMapper().readValue(rawBody, UserAuthResponse::class.java)
            val token = parsed.token?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("Token kosong")

            synchronized(lock) {
                deviceId = newDeviceId
                userToken = token
                memberId = parsed.profile?.userId
                mediaToken = null
                mediaTokenFetchedAtMs = 0L
            }
            return token
        } catch (e: Exception) {
            Log.e(TAG, "Gagal mendapatkan token: ${e.message}")
            throw IllegalStateException("Gagal total mendapatkan user token", e)
        }
    }

    suspend fun getMediaToken(invalidate: Boolean = false): String {
        val nowMs = System.currentTimeMillis()
        synchronized(lock) {
            val cached = mediaToken
            if (!invalidate && !cached.isNullOrBlank() && (nowMs - mediaTokenFetchedAtMs) < MEDIA_TOKEN_TTL_MS) {
                return cached
            }
        }

        val uToken = ensureUserToken(forceNew = invalidate)
        val resp = app.get(
            url = "$API_BASE/v1/media/token",
            params = mapOf(
                "osName" to "android", "osVersion" to "6.0.1", "osLang" to "ja_JP",
                "osTimezone" to "Asia/Tokyo", "appId" to "tv.abema", "appVersion" to "3.27.1",
            ),
            headers = mapOf(
                "Authorization" to "bearer $uToken",
                "Accept" to "application/json",
                "Origin" to "https://abema.tv", "Referer" to "https://abema.tv/",
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            ),
            timeout = 20,
        ).parsedSafe<MediaTokenResponse>()

        val token = resp?.token?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("Failed media token")
        synchronized(lock) {
            mediaToken = token
            mediaTokenFetchedAtMs = System.currentTimeMillis()
        }
        return token
    }

    // ========================================================================
    // ALGORITMA DEKRIPSI DARI PYTHON (pydabema)
    // ========================================================================
    
    private val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    
    fun decodeBase58(input: String): ByteArray {
        var res = BigInteger.ZERO
        for (c in input) {
            val digit = ALPHABET.indexOf(c)
            if (digit < 0) throw IllegalArgumentException("Invalid Base58 character")
            res = res.multiply(BigInteger.valueOf(58)).add(BigInteger.valueOf(digit.toLong()))
        }
        var bytes = res.toByteArray()
        if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes = bytes.copyOfRange(1, bytes.size)
        var leadingZeros = 0
        for (c in input) { if (c == '1') leadingZeros++ else break }
        val finalBytes = ByteArray(leadingZeros + bytes.size)
        System.arraycopy(bytes, 0, finalBytes, leadingZeros, bytes.size)
        return finalBytes
    }

    private fun rc4Crypt(key: ByteArray, input: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RC4")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "RC4"))
        return cipher.doFinal(input)
    }

    private fun getFData(variant: Int, key: String, message: String): ByteArray {
        val alg = when (variant) {
            1 -> "HmacSHA1"
            224 -> "HmacSHA224"
            256 -> "HmacSHA256"
            384 -> "HmacSHA384"
            512 -> "HmacSHA512"
            else -> "HmacSHA256"
        }
        val mac = Mac.getInstance(alg)
        mac.init(SecretKeySpec(key.toByteArray(StandardCharsets.ISO_8859_1), alg))
        return mac.doFinal(message.toByteArray(StandardCharsets.ISO_8859_1))
    }

    private fun returnIr(data: ByteArray, keyList: ByteArray): ByteArray {
        val key = keyList.copyOf(16)
        val cipher = Cipher.getInstance("Blowfish/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "Blowfish"))
        val blockLen = (data.size / 8) * 8
        return cipher.doFinal(data.copyOfRange(0, blockLen))
    }

    private fun returnYr(keyList: ByteArray, data: ByteArray): ByteArray {
        val key = keyList.copyOf(16)
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        val blockLen = (data.size / 16) * 16
        return cipher.doFinal(data.copyOfRange(0, blockLen))
    }

    // Tabel rahasia dari Python
    private val SECRET_TABLES = arrayOf(
        intArrayOf(200, 196, 157, 49, 219, 232, 69, 76, 83, 241, 90, 229, 150, 242, 92, 15, 84, 148, 229, 112, 54, 1, 119, 2, 169, 57, 211, 105, 136, 202, 103, 168).map { it.toByte() }.toByteArray(),
        intArrayOf(234, 169, 154, 104, 251, 227, 123, 14, 69, 153, 122, 248, 216, 214, 90, 81, 11, 135, 195, 113, 29, 23, 116, 2, 161, 38, 253, 115, 142, 200, 42, 189).map { it.toByte() }.toByteArray(),
        intArrayOf(200, 165, 201, 110, 242, 224, 40, 65, 59, 242, 81, 195, 162, 188, 101, 3, 79, 254, 234, 10, 16, 95, 72, 35, 164, 67, 164, 71, 240, 227, 121, 199).map { it.toByte() }.toByteArray(),
        intArrayOf(245, 130, 172, 48, 216, 131, 115, 127, 66, 236, 28, 185, 136, 252, 90, 79, 119, 243, 179, 12, 72, 39, 98, 61, 137, 71, 249, 115, 214, 177, 21, 172).map { it.toByte() }.toByteArray(),
        intArrayOf(89, 223, 151, 248, 170, 122, 131, 80, 144, 118, 56, 163, 241, 252, 134, 140, 142, 29, 185, 213, 230, 84, 127, 54, 179, 36, 10, 155, 207, 175, 138, 50).map { it.toByte() }.toByteArray(),
        intArrayOf(14, 100, 3, 93, 159, 22, 163, 57, 95, 210, 206, 203, 142, 255, 17, 137, 104).map { it.toByte() }.toByteArray()
    )
    private val RC4_SEED_KEY = byteArrayOf(44, 128, 188.toByte(), 10, 35, 20)

    fun getYKey(kid: String, userId: String, ySlice: String): ByteArray {
        val versionFlag = ySlice.last().toString()
        val MOD = 256

        fun getConstStr(index: Int): String = String(rc4Crypt(RC4_SEED_KEY, SECRET_TABLES[index]), StandardCharsets.ISO_8859_1)
        fun getConstList(index: Int): ByteArray = rc4Crypt(RC4_SEED_KEY, SECRET_TABLES[index])

        return if (versionFlag == "5") {
            val saltBase = getConstStr(4)
            val seedC = getFData(MOD, saltBase, kid + userId)
            val seedF = getFData(MOD, String(seedC, StandardCharsets.ISO_8859_1), userId)
            val seedD = getFData(MOD, String(seedC, StandardCharsets.ISO_8859_1), kid)

            val keyL = rc4Crypt(getConstList(5), seedF)
            val keyW = rc4Crypt(getConstList(5), seedD)

            val payloadV = decodeBase58(ySlice.dropLast(1))
            val decryptedV = rc4Crypt(keyW, payloadV)
            returnIr(decryptedV, keyL)
        } else if (versionFlag == "4") {
            val seedT = getFData(MOD, getConstStr(3), getConstStr(2) + kid)
            val seedI = getFData(MOD, String(seedT, StandardCharsets.ISO_8859_1), userId + kid)
            val seedO = getFData(MOD, String(seedT, StandardCharsets.ISO_8859_1), getConstStr(2) + userId)

            val payloadU = decodeBase58(ySlice)
            val tempS = returnYr(seedO, payloadU)
            returnIr(tempS, seedI)
        } else {
            val seedT = getFData(MOD, getConstStr(1), kid + getConstStr(0))
            val seedI = getFData(MOD, String(seedT, StandardCharsets.ISO_8859_1), kid + userId)
            val seedO = getFData(MOD, String(seedT, StandardCharsets.ISO_8859_1), userId + getConstStr(0))

            val payloadU = decodeBase58(ySlice)
            val tempS = returnIr(payloadU, seedI)
            returnYr(seedO, tempS)
        }
    }

    fun aesDecrypt(ivHex: String, keyList: ByteArray, ciphertextRaw: ByteArray): String {
        val iv = hexToBytes(ivHex)
        val key = keyList.copyOf(16)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val decryptedRaw = cipher.doFinal(ciphertextRaw)
        
        val padLen = decryptedRaw.last().toInt()
        if (padLen in 1..16 && padLen <= decryptedRaw.size) {
            return String(decryptedRaw.copyOfRange(0, decryptedRaw.size - padLen), StandardCharsets.UTF_8)
        }
        return String(decryptedRaw, StandardCharsets.UTF_8)
    }
}