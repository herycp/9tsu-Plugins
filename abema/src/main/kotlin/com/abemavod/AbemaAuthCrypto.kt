package com.abemavod

import android.util.Base64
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
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object AbemaAuthCrypto {
    private const val API_BASE = "https://api.abema.io"
    private const val LICENSE_URL = "https://license.abema.io/abematv-hls"
    private const val TAG = "AbemaCrypto"

    private const val BASE58_ALPHABET =
        "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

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
    @Volatile private var memberId: String? = null
    @Volatile private var mediaToken: String? = null
    @Volatile private var mediaTokenFetchedAtMs: Long = 0L
    private const val MEDIA_TOKEN_TTL_MS = 300_000L

    // --- DATA CLASSES ---
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class UserProfile(
        @JsonProperty("userId") val userId: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class UserAuthResponse(
        @JsonProperty("token") val token: String? = null,
        @JsonProperty("profile") val profile: UserProfile? = null,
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

    fun getMemberId(): String? = synchronized(lock) { memberId }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Hex string panjangnya harus genap" }
        val out = ByteArray(clean.length / 2)
        var i = 0
        while (i < clean.length) {
            out[i / 2] =
                ((clean[i].digitToInt(16) shl 4) + clean[i + 1].digitToInt(16)).toByte()
            i += 2
        }
        return out
    }

    fun b64UrlNoPad(input: ByteArray): String =
        Base64.encodeToString(input, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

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
                memberId = parsed.profile?.userId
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

    private fun decodeBase58BigInt(input: String): BigInteger {
        val base = BigInteger.valueOf(BASE58_ALPHABET.length.toLong())
        var acc = BigInteger.ZERO
        for (ch in input.trim()) {
            val idx = BASE58_ALPHABET.indexOf(ch)
            require(idx >= 0) { "Invalid Base58 character: $ch" }
            acc = acc.multiply(base).add(BigInteger.valueOf(idx.toLong()))
        }
        return acc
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
        for (c in input) { if (c == '1') leadingZeros++ else break }
        val finalBytes = ByteArray(leadingZeros + bytes.size)
        System.arraycopy(bytes, 0, finalBytes, leadingZeros, bytes.size)
        return finalBytes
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
        val encVideoKey = toFixed16BytesBigEndian(decodeBase58BigInt(kEncoded))
        val encKey = hmacSha256(
            H_KEY_BYTES,
            "$cid$currentDeviceId".toByteArray(StandardCharsets.UTF_8),
        )

        return aesEcbDecrypt16(encVideoKey, encKey)
    }

    // ========================================================================
    // DEKRIPSI LICENSE HLS (dipanggil oleh proxy)
    // ========================================================================

    suspend fun decryptLicenseKey(ticket: String, cid: String): ByteArray {
        val mediaToken = getMediaToken()
        val uToken = ensureUserToken()
        val body = "{\"kv\":\"wd\",\"lt\":\"$ticket\"}"

        val response = app.post(
            url = "$LICENSE_URL?t=$mediaToken&cid=$cid",
            headers = mapOf(
                "Accept" to "application/json",
                "Origin" to "https://abema.tv",
                "Referer" to "https://abema.tv/",
                "Authorization" to "bearer $uToken",
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            ),
            requestBody = body.toRequestBody(JSON_MEDIA),
            timeout = 20,
        )
        if (response.code != 200) throw IllegalStateException("HTTP ${response.code}: ${response.text}")

        val parsed = ObjectMapper().readValue(response.text, LicenseResponse::class.java)
        val k = parsed.k?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("Field k kosong")
        val kid = parsed.cid?.takeIf { it.isNotBlank() } ?: cid

        return if (k.count { it == '.' } >= 2) {
            val parts = k.split(".")
            val uid = getMemberId() ?: throw IllegalStateException("memberId kosong")
            val derivedY = getYKey(kid, uid, parts[1])
            aesDecryptBytes(parts[2], derivedY, decodeBase58(parts[0]))
        } else {
            decodeKeyString(k)
        }.also {
            if (it.size != 16) Log.w(TAG, "Ukuran key aneh: ${it.size} bytes (seharusnya 16)")
        }
    }

    fun decodeKeyString(k: String): ByteArray = when {
        k.length == 32 && k.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' } -> hexToBytes(k)
        else -> try {
            Base64.decode(k, Base64.URL_SAFE or Base64.NO_PADDING)
        } catch (e: Exception) {
            hexToBytes(k)
        }
    }

    // ========================================================================
    // ALGORITMA DEKRIPSI DARI PYTHON (pydabema)
    // ========================================================================

    private fun rc4Crypt(key: ByteArray, input: ByteArray): ByteArray {
        return try {
            val cipher = Cipher.getInstance("ARCFOUR")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ARCFOUR"))
            cipher.doFinal(input)
        } catch (e: Exception) {
            rc4Pure(key, input)
        }
    }

    private fun rc4Pure(key: ByteArray, input: ByteArray): ByteArray {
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

    private val SECRET_TABLES: Array<ByteArray> = arrayOf(
        byteArrayOf(
            200.toByte(), 196.toByte(), 157.toByte(), 49.toByte(), 219.toByte(), 232.toByte(), 69.toByte(), 76.toByte(),
            83.toByte(), 241.toByte(), 90.toByte(), 229.toByte(), 150.toByte(), 242.toByte(), 92.toByte(), 15.toByte(),
            84.toByte(), 148.toByte(), 229.toByte(), 112.toByte(), 54.toByte(), 1.toByte(), 119.toByte(), 2.toByte(),
            169.toByte(), 57.toByte(), 211.toByte(), 105.toByte(), 136.toByte(), 202.toByte(), 103.toByte(), 168.toByte()
        ),
        byteArrayOf(
            234.toByte(), 169.toByte(), 154.toByte(), 104.toByte(), 251.toByte(), 227.toByte(), 123.toByte(), 14.toByte(),
            69.toByte(), 153.toByte(), 122.toByte(), 248.toByte(), 216.toByte(), 214.toByte(), 90.toByte(), 81.toByte(),
            11.toByte(), 135.toByte(), 195.toByte(), 113.toByte(), 29.toByte(), 23.toByte(), 116.toByte(), 2.toByte(),
            161.toByte(), 38.toByte(), 253.toByte(), 115.toByte(), 142.toByte(), 200.toByte(), 42.toByte(), 189.toByte()
        ),
        byteArrayOf(
            200.toByte(), 165.toByte(), 201.toByte(), 110.toByte(), 242.toByte(), 224.toByte(), 40.toByte(), 65.toByte(),
            59.toByte(), 242.toByte(), 81.toByte(), 195.toByte(), 162.toByte(), 188.toByte(), 101.toByte(), 3.toByte(),
            79.toByte(), 254.toByte(), 234.toByte(), 10.toByte(), 16.toByte(), 95.toByte(), 72.toByte(), 35.toByte(),
            164.toByte(), 67.toByte(), 164.toByte(), 71.toByte(), 240.toByte(), 227.toByte(), 121.toByte(), 199.toByte()
        ),
        byteArrayOf(
            245.toByte(), 130.toByte(), 172.toByte(), 48.toByte(), 216.toByte(), 131.toByte(), 115.toByte(), 127.toByte(),
            66.toByte(), 236.toByte(), 28.toByte(), 185.toByte(), 136.toByte(), 252.toByte(), 90.toByte(), 79.toByte(),
            119.toByte(), 243.toByte(), 179.toByte(), 12.toByte(), 72.toByte(), 39.toByte(), 98.toByte(), 61.toByte(),
            137.toByte(), 71.toByte(), 249.toByte(), 115.toByte(), 214.toByte(), 177.toByte(), 21.toByte(), 172.toByte()
        ),
        byteArrayOf(
            89.toByte(), 223.toByte(), 151.toByte(), 248.toByte(), 170.toByte(), 122.toByte(), 131.toByte(), 80.toByte(),
            144.toByte(), 118.toByte(), 56.toByte(), 163.toByte(), 241.toByte(), 252.toByte(), 134.toByte(), 140.toByte(),
            142.toByte(), 29.toByte(), 185.toByte(), 213.toByte(), 230.toByte(), 84.toByte(), 127.toByte(), 54.toByte(),
            179.toByte(), 36.toByte(), 10.toByte(), 155.toByte(), 207.toByte(), 175.toByte(), 138.toByte(), 50.toByte()
        ),
        byteArrayOf(
            14.toByte(), 100.toByte(), 3.toByte(), 93.toByte(), 159.toByte(), 22.toByte(), 163.toByte(), 57.toByte(),
            95.toByte(), 210.toByte(), 206.toByte(), 203.toByte(), 142.toByte(), 255.toByte(), 17.toByte(), 137.toByte(),
            104.toByte()
        )
    )
    private val RC4_SEED_KEY: ByteArray = byteArrayOf(
        44.toByte(), 128.toByte(), 188.toByte(), 10.toByte(), 35.toByte(), 20.toByte()
    )

    fun getYKey(kid: String, userId: String, ySlice: String): ByteArray {
        require(ySlice.isNotEmpty()) { "ySlice kosong" }
        val versionFlag = ySlice.last().toString()
        val mod: Int = 256

        fun getConstStr(index: Int): String =
            String(rc4Crypt(RC4_SEED_KEY, SECRET_TABLES[index]), StandardCharsets.ISO_8859_1)

        fun getConstList(index: Int): ByteArray =
            rc4Crypt(RC4_SEED_KEY, SECRET_TABLES[index])

        return if (versionFlag == "5") {
            val saltBase = getConstStr(4)
            val seedC = getFData(mod, saltBase, kid + userId)
            val seedF = getFData(mod, String(seedC, StandardCharsets.ISO_8859_1), userId)
            val seedD = getFData(mod, String(seedC, StandardCharsets.ISO_8859_1), kid)

            val keyL = rc4Crypt(getConstList(5), seedF)
            val keyW = rc4Crypt(getConstList(5), seedD)

            val payloadV = decodeBase58(ySlice.dropLast(1))
            val decryptedV = rc4Crypt(keyW, payloadV)
            returnIr(decryptedV, keyL)
        } else if (versionFlag == "4") {
            val seedT = getFData(mod, getConstStr(3), getConstStr(2) + kid)
            val seedI = getFData(mod, String(seedT, StandardCharsets.ISO_8859_1), userId + kid)
            val seedO = getFData(mod, String(seedT, StandardCharsets.ISO_8859_1), getConstStr(2) + userId)

            val payloadU = decodeBase58(ySlice)
            val tempS = returnYr(seedO, payloadU)
            returnIr(tempS, seedI)
        } else {
            val seedT = getFData(mod, getConstStr(1), kid + getConstStr(0))
            val seedI = getFData(mod, String(seedT, StandardCharsets.ISO_8859_1), kid + userId)
            val seedO = getFData(mod, String(seedT, StandardCharsets.ISO_8859_1), userId + getConstStr(0))

            val payloadU = decodeBase58(ySlice)
            val tempS = returnIr(payloadU, seedI)
            returnYr(seedO, tempS)
        }
    }

    fun aesDecryptBytes(ivHex: String, keyList: ByteArray, ciphertextRaw: ByteArray): ByteArray {
        val iv = hexToBytes(ivHex)
        require(iv.size == 16) { "IV harus 16 byte, dapat ${iv.size}" }
        val key = keyList.copyOf(16)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val decryptedRaw = cipher.doFinal(ciphertextRaw)

        val padLen = decryptedRaw.last().toInt() and 0xFF
        return if (padLen in 1..16 && padLen <= decryptedRaw.size) {
            decryptedRaw.copyOfRange(0, decryptedRaw.size - padLen)
        } else {
            decryptedRaw
        }
    }

    fun aesDecrypt(ivHex: String, keyList: ByteArray, ciphertextRaw: ByteArray): String =
        String(aesDecryptBytes(ivHex, keyList, ciphertextRaw), StandardCharsets.UTF_8)
}