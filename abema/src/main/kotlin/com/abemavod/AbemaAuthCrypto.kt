package com.abemavod

import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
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
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object AbemaAuthCrypto {
    private const val API_BASE = "https://api.p-c3-e.abema-tv.com"
    private const val LICENSE_URL = "https://license.abema.io/abematv-hls"
    private const val TAG = "AbemaCrypto"

    private const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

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

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Hex length must be even" }
        val out = ByteArray(clean.length / 2)
        var i = 0
        while (i < clean.length) {
            out[i / 2] = ((clean[i].digitToInt(16) shl 4) + clean[i + 1].digitToInt(16)).toByte()
            i += 2
        }
        return out
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun b64UrlNoPad(input: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(input)

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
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

                val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
                conn.setFixedLengthStreamingMode(bodyBytes.size)
                conn.outputStream.use { it.write(bodyBytes) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
                Pair(code, body)
            }

            if (responseCode != 200) throw IllegalStateException("HTTP $responseCode: $rawBody")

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
            Log.e(TAG, "[FATAL ERROR] ${e.message}", e)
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
                "osName" to "pc", "osVersion" to "1.0.0", "osLand" to "ja",
                "osTimezone" to "Asia/Tokyo", "appVersion" to "v25.1009.2",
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

    fun decodeBase58(input: String): ByteArray {
        if (input.isEmpty()) return ByteArray(0)
        var res = BigInteger.ZERO
        for (c in input) {
            val digit = BASE58_ALPHABET.indexOf(c)
            if (digit < 0) throw IllegalArgumentException("Invalid Base58 character: $c")
            res = res.multiply(BigInteger.valueOf(58)).add(BigInteger.valueOf(digit.toLong()))
        }
        var bytes = res.toByteArray()
        if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes = bytes.copyOfRange(1, bytes.size)
        if (res.signum() == 0) bytes = ByteArray(0)
        var leadingZeros = 0
        for (c in input) {
            if (c == '1') leadingZeros++ else break
        }
        val finalBytes = ByteArray(leadingZeros + bytes.size)
        System.arraycopy(bytes, 0, finalBytes, leadingZeros, bytes.size)
        return finalBytes
    }

    // ========================================================================
    // ALGORITMA DEKRIPSI DARI PYTHON (STANDAR JAVA CIPHER)
    // ========================================================================

    private fun rc4Crypt(key: ByteArray, input: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        val out = ByteArray(input.size)
        var i = 0
        j = 0
        for (n in input.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
            out[n] = (input[n].toInt() xor s[(s[i] + s[j]) and 0xFF]).toByte()
        }
        return out
    }

    private fun getFData(variant: Int, key: String, message: String): ByteArray {
        val alg = when (variant) {
            1 -> "HmacSHA1"; 224 -> "HmacSHA224"; 256 -> "HmacSHA256"
            384 -> "HmacSHA384"; 512 -> "HmacSHA512"
            else -> throw IllegalArgumentException("Unsupported variant: $variant")
        }
        val mac = Mac.getInstance(alg)
        mac.init(SecretKeySpec(key.toByteArray(StandardCharsets.ISO_8859_1), alg))
        return mac.doFinal(message.toByteArray(StandardCharsets.ISO_8859_1))
    }

    private fun returnIr(data: ByteArray, keyList: ByteArray): ByteArray {
        val blockLen = (data.size / 8) * 8
        if (blockLen <= 0 || keyList.isEmpty()) return ByteArray(0)
        val cipher = Cipher.getInstance("Blowfish/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyList, "Blowfish"))
        return cipher.doFinal(data.copyOfRange(0, blockLen))
    }

    private fun returnYr(keyList: ByteArray, data: ByteArray): ByteArray {
        val blockLen = (data.size / 16) * 16
        if (blockLen <= 0 || keyList.isEmpty()) return ByteArray(0)
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyList, "AES"))
        return cipher.doFinal(data.copyOfRange(0, blockLen))
    }

    // Fungsi bantuan untuk konversi Int ke Byte dengan aman
    private fun intArrayToBytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private val SECRET_TABLES = arrayOf(
        intArrayToBytes(200, 196, 157, 49, 219, 232, 69, 76, 83, 241, 90, 229, 150, 242, 92, 15, 84, 148, 229, 112, 54, 1, 119, 2, 169, 57, 211, 105, 136, 202, 103, 168),
        intArrayToBytes(234, 169, 154, 104, 251, 227, 123, 14, 69, 153, 122, 248, 216, 214, 90, 81, 11, 135, 195, 113, 29, 23, 116, 2, 161, 38, 253, 115, 142, 200, 42, 189),
        intArrayToBytes(200, 165, 201, 110, 242, 224, 40, 65, 59, 242, 81, 195, 162, 188, 101, 3, 79, 254, 234, 10, 16, 95, 72, 35, 164, 67, 164, 71, 240, 227, 121, 199),
        intArrayToBytes(245, 130, 172, 48, 216, 131, 115, 127, 66, 236, 28, 185, 136, 252, 90, 79, 119, 243, 179, 12, 72, 39, 98, 61, 137, 71, 249, 115, 214, 177, 21, 172),
        intArrayToBytes(89, 223, 151, 248, 170, 122, 131, 80, 144, 118, 56, 163, 241, 252, 134, 140, 142, 29, 185, 213, 230, 84, 127, 54, 179, 36, 10, 155, 207, 175, 138, 50),
        intArrayToBytes(14, 100, 3, 93, 159, 22, 163, 57, 95, 210, 206, 203, 142, 255, 17, 137, 104)
    )
    
    private val RC4_SEED_KEY = intArrayToBytes(44, 128, 188, 10, 35, 20)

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

    fun aesDecryptBytes(ivHex: String, keyList: ByteArray, ciphertext: ByteArray): ByteArray {
        val iv = hexToBytes(ivHex)
        val key = keyList.copyOf(16)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val decryptedRaw = cipher.doFinal(ciphertext)
        val padLen = decryptedRaw.last().toInt()
        return if (padLen in 1..16 && padLen <= decryptedRaw.size) {
            decryptedRaw.copyOfRange(0, decryptedRaw.size - padLen)
        } else {
            decryptedRaw
        }
    }

    fun decodeKeyToBytes(k: String): ByteArray {
        if (k.length == 32 && k.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            return hexToBytes(k)
        }
        var padded = k.replace("-", "+").replace("_", "/")
        while (padded.length % 4 != 0) {
            padded += "="
        }
        return try {
            Base64.getDecoder().decode(padded)
        } catch (e: Exception) {
            hexToBytes(k)
        }
    }
    
    // Fungsi khusus untuk mendekripsi Kunci DASH
    fun decryptDashKey(kString: String, kid: String): ByteArray {
        val memberId = getMemberId() ?: throw IllegalStateException("memberId kosong")
        return if (kString.count { it == '.' } >= 2) {
            val parts = kString.split(".")
            val kSlice = parts[0]
            val ySlice = parts[1]
            val hashIv = parts[2]
            val derivedY = getYKey(kid, memberId, ySlice)
            aesDecryptBytes(hashIv, derivedY, decodeBase58(kSlice))
        } else {
            decodeKeyToBytes(kString)
        }
    }
}