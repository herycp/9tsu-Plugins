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
    private const val API_BASE = "https://api.p-c3-e.abema-tv.com"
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

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun b64UrlNoPad(input: ByteArray): String =
        Base64.encodeToString(input, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun kidToBase64Url(kid: String): String {
        val cleaned = kid.trim().replace("-", "")
        if (cleaned.length == 32 && cleaned.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            return b64UrlNoPad(hexToBytes(cleaned))
        }
        return normalizeToB64UrlString(kid.trim())
    }

    fun normalizeToB64UrlString(rawVal: String): String {
        val s = rawVal.trim()
        if (s.length == 32 && s.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            return b64UrlNoPad(hexToBytes(s))
        }
        val stdBase64 = s.replace('-', '+').replace('_', '/')
        val paddedLen = ((stdBase64.length + 3) / 4) * 4
        val padded = stdBase64.padEnd(paddedLen, '=')
        return runCatching {
            val decoded = Base64.decode(padded, Base64.DEFAULT)
            if (decoded.isNotEmpty()) b64UrlNoPad(decoded) else s.trimEnd('=')
        }.getOrElse {
            s.trimEnd('=')
        }
    }

    private fun unpadPkcs7Strict(data: ByteArray, blockSize: Int = 16): ByteArray? {
        if (data.isEmpty() || data.size % blockSize != 0) {
            Log.d(TAG, "[PAD] Skip unpad: size=${data.size} bukan kelipatan $blockSize")
            return null
        }
        val padLen = data.last().toInt() and 0xFF
        if (padLen !in 1..blockSize || padLen > data.size) {
            Log.d(TAG, "[PAD] Non-PKCS#7 padLen=$padLen (0x${"%02x".format(padLen)}) untuk size=${data.size} — tetap uji raw")
            return null
        }
        for (i in (data.size - padLen) until data.size) {
            val b = data[i].toInt() and 0xFF
            if (b != padLen) {
                Log.d(TAG, "[PAD] Mismatch byte di index=$i: got=0x${"%02x".format(b)}, expected=0x${"%02x".format(padLen)}")
                return null
            }
        }
        Log.d(TAG, "[PAD] PKCS#7 valid: padLen=$padLen -> unpaddedSize=${data.size - padLen}")
        return data.copyOfRange(0, data.size - padLen)
    }

    fun normalizeKeyToB64Url(rawDec: ByteArray, label: String = "default"): String? {
        if (rawDec.isEmpty()) {
            Log.w(TAG, "[NORM][$label] rawDec kosong")
            return null
        }

        val lastByteHex = "%02x".format(rawDec.last().toInt() and 0xFF)
        val asPrintable = String(rawDec, StandardCharsets.UTF_8).replace(Regex("[^\\x20-\\x7E]"), ".")
        Log.d(
            TAG,
            "[NORM][$label] start size=${rawDec.size}b lastByte=0x$lastByteHex hex=${bytesToHex(rawDec.take(32).toByteArray())} asciiPreview='$asPrintable'"
        )

        val unpadded = unpadPkcs7Strict(rawDec, 16)
        val candidates = buildList {
            if (unpadded != null && unpadded.isNotEmpty()) add("unpadded" to unpadded)
            add("raw" to rawDec)
        }

        for ((kind, candidate) in candidates) {
            Log.d(TAG, "[NORM][$label] cek kandidat=$kind size=${candidate.size}b")

            // Cek jika candidate adalah teks ASCII/UTF-8 (misalnya base64url atau 32-hex seperti di skrip Python)
            val asText = String(candidate, StandardCharsets.UTF_8).trim()
            if (asText.isNotEmpty() && asText.all { it.code in 33..126 }) {
                Log.d(TAG, "[NORM][$label] kandidat=$kind asText='$asText' len=${asText.length}")

                if (asText.length == 32 && asText.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
                    val hexBytes = runCatching { hexToBytes(asText) }.getOrNull()
                    if (hexBytes != null && hexBytes.size == 16) {
                        val out = b64UrlNoPad(hexBytes)
                        Log.d(TAG, "[NORM][$label] MATCH 32-hex ($kind) -> b64Url='$out'")
                        return out
                    }
                }

                val stdB64 = asText.replace('-', '+').replace('_', '/')
                val paddedLen = ((stdB64.length + 3) / 4) * 4
                val decodedTextBytes = runCatching {
                    Base64.decode(stdB64.padEnd(paddedLen, '='), Base64.DEFAULT)
                }.getOrNull()
                if (decodedTextBytes != null) {
                    Log.d(
                        TAG,
                        "[NORM][$label] kandidat=$kind b64Decoded=${decodedTextBytes.size}b hex=${bytesToHex(decodedTextBytes)}"
                    )
                    if (decodedTextBytes.size == 16) {
                        val out = b64UrlNoPad(decodedTextBytes)
                        Log.d(TAG, "[NORM][$label] MATCH base64-16b ($kind) -> b64Url='$out'")
                        return out
                    }
                }
            }

            // Cek byte mentah 16 byte langsung
            if (candidate.size == 16) {
                val out = b64UrlNoPad(candidate)
                Log.d(TAG, "[NORM][$label] MATCH 16b raw ($kind) -> b64Url='$out'")
                return out
            }
        }

        Log.w(TAG, "[NORM][$label] GAGAL menormalkan key dari ${rawDec.size}b")
        return null
    }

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
            val existingMember = memberId
            if (
                !forceNew &&
                !existingToken.isNullOrBlank() &&
                !existingDev.isNullOrBlank() &&
                !existingMember.isNullOrBlank()
            ) {
                Log.d(TAG, "[AUTH] reuse cached userToken (memberId=${existingMember.take(4)}…${existingMember.takeLast(4)})")
                return existingToken
            }
        }

        val newDeviceId = UUID.randomUUID().toString()
        val aks = generateAks(newDeviceId)
        Log.d(TAG, "[AUTH] requesting new userToken forceNew=$forceNew devId=${newDeviceId.take(8)}…")

        val jsonBody = "{\"deviceId\": \"$newDeviceId\", \"applicationKeySecret\": \"$aks\"}"

        try {
            val (responseCode, rawBody) = withContext(Dispatchers.IO) {
                val url = URL("$API_BASE/v1/users")
                val conn = url.openConnection() as HttpURLConnection
                try {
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
                } finally {
                    conn.disconnect()
                }
            }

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
            Log.d(TAG, "[AUTH] userToken OK, memberId=${memberId?.let { "${it.take(4)}…${it.takeLast(4)} (len=${it.length})" } ?: "null"}")
            return token
        } catch (e: Exception) {
            Log.e(TAG, "[FATAL ERROR] ${e.message}", e)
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
                Log.d(TAG, "[MEDIA_TOKEN] reuse cached (ageMs=${nowMs - mediaTokenFetchedAtMs})")
                return cached
            }
        }

        val uToken = ensureUserToken(forceNew = invalidate)
        Log.d(TAG, "[MEDIA_TOKEN] fetching new mediaToken...")
        val resp = app.get(
            url = "$API_BASE/v1/media/token",
            params = mapOf(
                "osName" to "pc",
                "osVersion" to "1.0.0",
                "osLand" to "ja",
                "osTimezone" to "Asia/Tokyo",
                "appVersion" to "v25.1009.2",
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
        Log.d(TAG, "[MEDIA_TOKEN] obtained len=${token.length}")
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
        for (c in input) {
            if (c == '1') leadingZeros++ else break
        }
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
            ensureUserToken(forceNew = getMemberId().isNullOrBlank())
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

    private fun rc4Crypt(key: ByteArray, input: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val t = s[i]
            s[i] = s[j]
            s[j] = t
        }
        val out = ByteArray(input.size)
        var i = 0
        j = 0
        for (n in input.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val t = s[i]
            s[i] = s[j]
            s[j] = t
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

    private val YR_ROUNDS = mapOf(16 to 10, 24 to 12, 32 to 14)

    private val YR_CR = intArrayOf(
        1, 2, 4, 8, 16, 32, 64, 128, 27, 54, 108, 216, 171, 77, 154, 47, 94, 188,
        99, 198, 151, 53, 106, 212, 179, 125, 250, 239, 197, 145
    )

    private val YR_FR = intArrayOf(
        99, 124, 119, 123, 242, 107, 111, 197, 48, 1, 103, 43, 254, 215, 171, 118,
        202, 130, 201, 125, 250, 89, 71, 240, 173, 212, 162, 175, 156, 164, 114, 192,
        183, 253, 147, 38, 54, 63, 247, 204, 52, 165, 229, 241, 113, 216, 49, 21,
        4, 199, 35, 195, 24, 150, 5, 154, 7, 18, 128, 226, 235, 39, 178, 117,
        9, 131, 44, 26, 27, 110, 90, 160, 82, 59, 214, 179, 41, 227, 47, 132,
        83, 209, 0, 237, 32, 252, 177, 91, 106, 203, 190, 57, 74, 76, 88, 207,
        208, 239, 170, 251, 67, 77, 51, 133, 69, 249, 2, 127, 80, 60, 159, 168,
        81, 163, 64, 143, 146, 157, 56, 245, 188, 182, 218, 33, 16, 255, 243, 210,
        205, 12, 19, 236, 95, 151, 68, 23, 196, 167, 126, 61, 100, 93, 25, 115,
        96, 129, 79, 220, 34, 42, 144, 136, 70, 238, 184, 20, 222, 94, 11, 219,
        224, 50, 58, 10, 73, 6, 36, 92, 194, 211, 172, 98, 145, 149, 228, 121,
        231, 200, 55, 109, 141, 213, 78, 169, 108, 86, 244, 234, 101, 122, 174, 8,
        186, 120, 37, 46, 28, 166, 180, 198, 232, 221, 116, 31, 75, 189, 139, 138,
        112, 62, 181, 102, 72, 3, 246, 14, 97, 53, 87, 185, 134, 193, 29, 158,
        225, 248, 152, 17, 105, 217, 142, 148, 155, 30, 135, 233, 206, 85, 40, 223,
        140, 161, 137, 13, 191, 230, 66, 104, 65, 153, 45, 15, 176, 84, 187, 22
    )

    private val YR_HR = intArrayOf(
        82, 9, 106, 213, 48, 54, 165, 56, 191, 64, 163, 158, 129, 243, 215, 251,
        124, 227, 57, 130, 155, 47, 255, 135, 52, 142, 67, 68, 196, 222, 233, 203,
        84, 123, 148, 50, 166, 194, 35, 61, 238, 76, 149, 11, 66, 250, 195, 78,
        8, 46, 161, 102, 40, 217, 36, 178, 118, 91, 162, 73, 109, 139, 209, 37,
        114, 248, 246, 100, 134, 104, 152, 22, 212, 164, 92, 204, 93, 101, 182, 146,
        108, 112, 72, 80, 253, 237, 185, 218, 94, 21, 70, 87, 167, 141, 157, 132,
        144, 216, 171, 0, 140, 188, 211, 10, 247, 228, 88, 5, 184, 179, 69, 6,
        208, 44, 30, 143, 202, 63, 15, 2, 193, 175, 189, 3, 1, 19, 138, 107,
        58, 145, 17, 65, 79, 103, 220, 234, 151, 242, 207, 206, 240, 180, 230, 115,
        150, 172, 116, 34, 231, 173, 53, 133, 226, 249, 55, 232, 28, 117, 223, 110,
        71, 241, 26, 113, 29, 41, 197, 137, 111, 183, 98, 14, 170, 24, 190, 27,
        252, 86, 62, 75, 198, 210, 121, 32, 154, 219, 192, 254, 120, 205, 90, 244,
        31, 221, 168, 51, 136, 7, 199, 49, 177, 18, 16, 89, 39, 128, 236, 95,
        96, 81, 127, 169, 25, 181, 74, 13, 45, 229, 122, 159, 147, 201, 156, 239,
        160, 224, 59, 77, 174, 42, 245, 176, 200, 235, 187, 60, 131, 83, 153, 97,
        23, 43, 4, 126, 186, 119, 214, 38, 225, 105, 20, 99, 85, 33, 12, 125
    )

    private val YR_DR = longArrayOf(
        1374988112L, 2118214995L, 437757123L, 975658646L, 1001089995L, 530400753L, 2902087851L, 1273168787L,
        540080725L, 2910219766L, 2295101073L, 4110568485L, 1340463100L, 3307916247L, 641025152L, 3043140495L,
        3736164937L, 632953703L, 1172967064L, 1576976609L, 3274667266L, 2169303058L, 2370213795L, 1809054150L,
        59727847L, 361929877L, 3211623147L, 2505202138L, 3569255213L, 1484005843L, 1239443753L, 2395588676L,
        1975683434L, 4102977912L, 2572697195L, 666464733L, 3202437046L, 4035489047L, 3374361702L, 2110667444L,
        1675577880L, 3843699074L, 2538681184L, 1649639237L, 2976151520L, 3144396420L, 4269907996L, 4178062228L,
        1883793496L, 2403728665L, 2497604743L, 1383856311L, 2876494627L, 1917518562L, 3810496343L, 1716890410L,
        3001755655L, 800440835L, 2261089178L, 3543599269L, 807962610L, 599762354L, 33778362L, 3977675356L,
        2328828971L, 2809771154L, 4077384432L, 1315562145L, 1708848333L, 101039829L, 3509871135L, 3299278474L,
        875451293L, 2733856160L, 92987698L, 2767645557L, 193195065L, 1080094634L, 1584504582L, 3178106961L,
        1042385657L, 2531067453L, 3711829422L, 1306967366L, 2438237621L, 1908694277L, 67556463L, 1615861247L,
        429456164L, 3602770327L, 2302690252L, 1742315127L, 2968011453L, 126454664L, 3877198648L, 2043211483L,
        2709260871L, 2084704233L, 4169408201L, 0L, 159417987L, 841739592L, 504459436L, 1817866830L,
        4245618683L, 260388950L, 1034867998L, 908933415L, 168810852L, 1750902305L, 2606453969L, 607530554L,
        202008497L, 2472011535L, 3035535058L, 463180190L, 2160117071L, 1641816226L, 1517767529L, 470948374L,
        3801332234L, 3231722213L, 1008918595L, 303765277L, 235474187L, 4069246893L, 766945465L, 337553864L,
        1475418501L, 2943682380L, 4003061179L, 2743034109L, 4144047775L, 1551037884L, 1147550661L, 1543208500L,
        2336434550L, 3408119516L, 3069049960L, 3102011747L, 3610369226L, 1113818384L, 328671808L, 2227573024L,
        2236228733L, 3535486456L, 2935566865L, 3341394285L, 496906059L, 3702665459L, 226906860L, 2009195472L,
        733156972L, 2842737049L, 294930682L, 1206477858L, 2835123396L, 2700099354L, 1451044056L, 573804783L,
        2269728455L, 3644379585L, 2362090238L, 2564033334L, 2801107407L, 2776292904L, 3669462566L, 1068351396L,
        742039012L, 1350078989L, 1784663195L, 1417561698L, 4136440770L, 2430122216L, 775550814L, 2193862645L,
        2673705150L, 1775276924L, 1876241833L, 3475313331L, 3366754619L, 270040487L, 3902563182L, 3678124923L,
        3441850377L, 1851332852L, 3969562369L, 2203032232L, 3868552805L, 2868897406L, 566021896L, 4011190502L,
        3135740889L, 1248802510L, 3936291284L, 699432150L, 832877231L, 708780849L, 3332740144L, 899835584L,
        1951317047L, 4236429990L, 3767586992L, 866637845L, 4043610186L, 1106041591L, 2144161806L, 395441711L,
        1984812685L, 1139781709L, 3433712980L, 3835036895L, 2664543715L, 1282050075L, 3240894392L, 1181045119L,
        2640243204L, 25965917L, 4203181171L, 4211818798L, 3009879386L, 2463879762L, 3910161971L, 1842759443L,
        2597806476L, 933301370L, 1509430414L, 3943906441L, 3467192302L, 3076639029L, 3776767469L, 2051518780L,
        2631065433L, 1441952575L, 404016761L, 1942435775L, 1408749034L, 1610459739L, 3745345300L, 2017778566L,
        3400528769L, 3110650942L, 941896748L, 3265478751L, 371049330L, 3168937228L, 675039627L, 4279080257L,
        967311729L, 135050206L, 3635733660L, 1683407248L, 2076935265L, 3576870512L, 1215061108L, 3501741890L
    )

    private val YR_LR = longArrayOf(
        1347548327L, 1400783205L, 3273267108L, 2520393566L, 3409685355L, 4045380933L, 2880240216L, 2471224067L,
        1428173050L, 4138563181L, 2441661558L, 636813900L, 4233094615L, 3620022987L, 2149987652L, 2411029155L,
        1239331162L, 1730525723L, 2554718734L, 3781033664L, 46346101L, 310463728L, 2743944855L, 3328955385L,
        3875770207L, 2501218972L, 3955191162L, 3667219033L, 768917123L, 3545789473L, 692707433L, 1150208456L,
        1786102409L, 2029293177L, 1805211710L, 3710368113L, 3065962831L, 401639597L, 1724457132L, 3028143674L,
        409198410L, 2196052529L, 1620529459L, 1164071807L, 3769721975L, 2226875310L, 486441376L, 2499348523L,
        1483753576L, 428819965L, 2274680428L, 3075636216L, 598438867L, 3799141122L, 1474502543L, 711349675L,
        129166120L, 53458370L, 2592523643L, 2782082824L, 4063242375L, 2988687269L, 3120694122L, 1559041666L,
        730517276L, 2460449204L, 4042459122L, 2706270690L, 3446004468L, 3573941694L, 533804130L, 2328143614L,
        2637442643L, 2695033685L, 839224033L, 1973745387L, 957055980L, 2856345839L, 106852767L, 1371368976L,
        4181598602L, 1033297158L, 2933734917L, 1179510461L, 3046200461L, 91341917L, 1862534868L, 4284502037L,
        605657339L, 2547432937L, 3431546947L, 2003294622L, 3182487618L, 2282195339L, 954669403L, 3682191598L,
        1201765386L, 3917234703L, 3388507166L, 0L, 2198438022L, 1211247597L, 2887651696L, 1315723890L,
        4227665663L, 1443857720L, 507358933L, 657861945L, 1678381017L, 560487590L, 3516619604L, 975451694L,
        2970356327L, 261314535L, 3535072918L, 2652609425L, 1333838021L, 2724322336L, 1767536459L, 370938394L,
        182621114L, 3854606378L, 1128014560L, 487725847L, 185469197L, 2918353863L, 3106780840L, 3356761769L,
        2237133081L, 1286567175L, 3152976349L, 4255350624L, 2683765030L, 3160175349L, 3309594171L, 878443390L,
        1988838185L, 3704300486L, 1756818940L, 1673061617L, 3403100636L, 272786309L, 1075025698L, 545572369L,
        2105887268L, 4174560061L, 296679730L, 1841768865L, 1260232239L, 4091327024L, 3960309330L, 3497509347L,
        1814803222L, 2578018489L, 4195456072L, 575138148L, 3299409036L, 446754879L, 3629546796L, 4011996048L,
        3347532110L, 3252238545L, 4270639778L, 915985419L, 3483825537L, 681933534L, 651868046L, 2755636671L,
        3828103837L, 223377554L, 2607439820L, 1649704518L, 3270937875L, 3901806776L, 1580087799L, 4118987695L,
        3198115200L, 2087309459L, 2842678573L, 3016697106L, 1003007129L, 2802849917L, 1860738147L, 2077965243L,
        164439672L, 4100872472L, 32283319L, 2827177882L, 1709610350L, 2125135846L, 136428751L, 3874428392L,
        3652904859L, 3460984630L, 3572145929L, 3593056380L, 2939266226L, 824852259L, 818324884L, 3224740454L,
        930369212L, 2801566410L, 2967507152L, 355706840L, 1257309336L, 4148292826L, 243256656L, 790073846L,
        2373340630L, 1296297904L, 1422699085L, 3756299780L, 3818836405L, 457992840L, 3099667487L, 2135319889L,
        77422314L, 1560382517L, 1945798516L, 788204353L, 1521706781L, 1385356242L, 870912086L, 325965383L,
        2358957921L, 2050466060L, 2388260884L, 2313884476L, 4006521127L, 901210569L, 3990953189L, 1014646705L,
        1503449823L, 1062597235L, 2031621326L, 3212035895L, 3931371469L, 1533017514L, 350174575L, 2256028891L,
        2177544179L, 1052338372L, 741876788L, 1606591296L, 1914052035L, 213705253L, 2334669897L, 1107234197L,
        1899603969L, 3725069491L, 2631447780L, 2422494913L, 1635502980L, 1893020342L, 1950903388L, 1120974935L
    )

    private val YR_WR = longArrayOf(
        2807058932L, 1699970625L, 2764249623L, 1586903591L, 1808481195L, 1173430173L, 1487645946L, 59984867L,
        4199882800L, 1844882806L, 1989249228L, 1277555970L, 3623636965L, 3419915562L, 1149249077L, 2744104290L,
        1514790577L, 459744698L, 244860394L, 3235995134L, 1963115311L, 4027744588L, 2544078150L, 4190530515L,
        1608975247L, 2627016082L, 2062270317L, 1507497298L, 2200818878L, 567498868L, 1764313568L, 3359936201L,
        2305455554L, 2037970062L, 1047239000L, 1910319033L, 1337376481L, 2904027272L, 2892417312L, 984907214L,
        1243112415L, 830661914L, 861968209L, 2135253587L, 2011214180L, 2927934315L, 2686254721L, 731183368L,
        1750626376L, 4246310725L, 1820824798L, 4172763771L, 3542330227L, 48394827L, 2404901663L, 2871682645L,
        671593195L, 3254988725L, 2073724613L, 145085239L, 2280796200L, 2779915199L, 1790575107L, 2187128086L,
        472615631L, 3029510009L, 4075877127L, 3802222185L, 4107101658L, 3201631749L, 1646252340L, 4270507174L,
        1402811438L, 1436590835L, 3778151818L, 3950355702L, 3963161475L, 4020912224L, 2667994737L, 273792366L,
        2331590177L, 104699613L, 95345982L, 3175501286L, 2377486676L, 1560637892L, 3564045318L, 369057872L,
        4213447064L, 3919042237L, 1137477952L, 2658625497L, 1119727848L, 2340947849L, 1530455833L, 4007360968L,
        172466556L, 266959938L, 516552836L, 0L, 2256734592L, 3980931627L, 1890328081L, 1917742170L,
        4294704398L, 945164165L, 3575528878L, 958871085L, 3647212047L, 2787207260L, 1423022939L, 775562294L,
        1739656202L, 3876557655L, 2530391278L, 2443058075L, 3310321856L, 547512796L, 1265195639L, 437656594L,
        3121275539L, 719700128L, 3762502690L, 387781147L, 218828297L, 3350065803L, 2830708150L, 2848461854L,
        428169201L, 122466165L, 3720081049L, 1627235199L, 648017665L, 4122762354L, 1002783846L, 2117360635L,
        695634755L, 3336358691L, 4234721005L, 4049844452L, 3704280881L, 2232435299L, 574624663L, 287343814L,
        612205898L, 1039717051L, 840019705L, 2708326185L, 793451934L, 821288114L, 1391201670L, 3822090177L,
        376187827L, 3113855344L, 1224348052L, 1679968233L, 2361698556L, 1058709744L, 752375421L, 2431590963L,
        1321699145L, 3519142200L, 2734591178L, 188127444L, 2177869557L, 3727205754L, 2384911031L, 3215212461L,
        2648976442L, 2450346104L, 3432737375L, 1180849278L, 331544205L, 3102249176L, 4150144569L, 2952102595L,
        2159976285L, 2474404304L, 766078933L, 313773861L, 2570832044L, 2108100632L, 1668212892L, 3145456443L,
        2013908262L, 418672217L, 3070356634L, 2594734927L, 1852171925L, 3867060991L, 3473416636L, 3907448597L,
        2614737639L, 919489135L, 164948639L, 2094410160L, 2997825956L, 590424639L, 2486224549L, 1723872674L,
        3157750862L, 3399941250L, 3501252752L, 3625268135L, 2555048196L, 3673637356L, 1343127501L, 4130281361L,
        3599595085L, 2957853679L, 1297403050L, 81781910L, 3051593425L, 2283490410L, 532201772L, 1367295589L,
        3926170974L, 895287692L, 1953757831L, 1093597963L, 492483431L, 3528626907L, 1446242576L, 1192455638L,
        1636604631L, 209336225L, 344873464L, 1015671571L, 669961897L, 3375740769L, 3857572124L, 2973530695L,
        3747192018L, 1933530610L, 3464042516L, 935293895L, 3454686199L, 2858115069L, 1863638845L, 3683022916L,
        4085369519L, 3292445032L, 875313188L, 1080017571L, 3279033885L, 621591778L, 1233856572L, 2504130317L,
        24197544L, 3017672716L, 3835484340L, 3247465558L, 2220981195L, 3060847922L, 1551124588L, 1463996600L
    )

    private val YR_VR = longArrayOf(
        4104605777L, 1097159550L, 396673818L, 660510266L, 2875968315L, 2638606623L, 4200115116L, 3808662347L,
        821712160L, 1986918061L, 3430322568L, 38544885L, 3856137295L, 718002117L, 893681702L, 1654886325L,
        2975484382L, 3122358053L, 3926825029L, 4274053469L, 796197571L, 1290801793L, 1184342925L, 3556361835L,
        2405426947L, 2459735317L, 1836772287L, 1381620373L, 3196267988L, 1948373848L, 3764988233L, 3385345166L,
        3263785589L, 2390325492L, 1480485785L, 3111247143L, 3780097726L, 2293045232L, 548169417L, 3459953789L,
        3746175075L, 439452389L, 1362321559L, 1400849762L, 1685577905L, 1806599355L, 2174754046L, 137073913L,
        1214797936L, 1174215055L, 3731654548L, 2079897426L, 1943217067L, 1258480242L, 529487843L, 1437280870L,
        3945269170L, 3049390895L, 3313212038L, 923313619L, 679998000L, 3215307299L, 57326082L, 377642221L,
        3474729866L, 2041877159L, 133361907L, 1776460110L, 3673476453L, 96392454L, 878845905L, 2801699524L,
        777231668L, 4082475170L, 2330014213L, 4142626212L, 2213296395L, 1626319424L, 1906247262L, 1846563261L,
        562755902L, 3708173718L, 1040559837L, 3871163981L, 1418573201L, 3294430577L, 114585348L, 1343618912L,
        2566595609L, 3186202582L, 1078185097L, 3651041127L, 3896688048L, 2307622919L, 425408743L, 3371096953L,
        2081048481L, 1108339068L, 2216610296L, 0L, 2156299017L, 736970802L, 292596766L, 1517440620L,
        251657213L, 2235061775L, 2933202493L, 758720310L, 265905162L, 1554391400L, 1532285339L, 908999204L,
        174567692L, 1474760595L, 4002861748L, 2610011675L, 3234156416L, 3693126241L, 2001430874L, 303699484L,
        2478443234L, 2687165888L, 585122620L, 454499602L, 151849742L, 2345119218L, 3064510765L, 514443284L,
        4044981591L, 1963412655L, 2581445614L, 2137062819L, 19308535L, 1928707164L, 1715193156L, 4219352155L,
        1126790795L, 600235211L, 3992742070L, 3841024952L, 836553431L, 1669664834L, 2535604243L, 3323011204L,
        1243905413L, 3141400786L, 4180808110L, 698445255L, 2653899549L, 2989552604L, 2253581325L, 3252932727L,
        3004591147L, 1891211689L, 2487810577L, 3915653703L, 4237083816L, 4030667424L, 2100090966L, 865136418L,
        1229899655L, 953270745L, 3399679628L, 3557504664L, 4118925222L, 2061379749L, 3079546586L, 2915017791L,
        983426092L, 2022837584L, 1607244650L, 2118541908L, 2366882550L, 3635996816L, 972512814L, 3283088770L,
        1568718495L, 3499326569L, 3576539503L, 621982671L, 2895723464L, 410887952L, 2623762152L, 1002142683L,
        645401037L, 1494807662L, 2595684844L, 1335535747L, 2507040230L, 4293295786L, 3167684641L, 367585007L,
        3885750714L, 1865862730L, 2668221674L, 2960971305L, 2763173681L, 1059270954L, 2777952454L, 2724642869L,
        1320957812L, 2194319100L, 2429595872L, 2815956275L, 77089521L, 3973773121L, 3444575871L, 2448830231L,
        1305906550L, 4021308739L, 2857194700L, 2516901860L, 3518358430L, 1787304780L, 740276417L, 1699839814L,
        1592394909L, 2352307457L, 2272556026L, 188821243L, 1729977011L, 3687994002L, 274084841L, 3594982253L,
        3613494426L, 2701949495L, 4162096729L, 322734571L, 2837966542L, 1640576439L, 484830689L, 1202797690L,
        3537852828L, 4067639125L, 349075736L, 3342319475L, 4157467219L, 4255800159L, 1030690015L, 1155237496L,
        2951971274L, 1757691577L, 607398968L, 2738905026L, 499347990L, 3794078908L, 1011452712L, 227885567L,
        2818666809L, 213114376L, 3034881240L, 1455525988L, 3414450555L, 850817237L, 1817998408L, 3092726480L
    )

    private val YR_PR = longArrayOf(
        0L, 235474187L, 470948374L, 303765277L, 941896748L, 908933415L, 607530554L, 708780849L,
        1883793496L, 2118214995L, 1817866830L, 1649639237L, 1215061108L, 1181045119L, 1417561698L, 1517767529L,
        3767586992L, 4003061179L, 4236429990L, 4069246893L, 3635733660L, 3602770327L, 3299278474L, 3400528769L,
        2430122216L, 2664543715L, 2362090238L, 2193862645L, 2835123396L, 2801107407L, 3035535058L, 3135740889L,
        3678124923L, 3576870512L, 3341394285L, 3374361702L, 3810496343L, 3977675356L, 4279080257L, 4043610186L,
        2876494627L, 2776292904L, 3076639029L, 3110650942L, 2472011535L, 2640243204L, 2403728665L, 2169303058L,
        1001089995L, 899835584L, 666464733L, 699432150L, 59727847L, 226906860L, 530400753L, 294930682L,
        1273168787L, 1172967064L, 1475418501L, 1509430414L, 1942435775L, 2110667444L, 1876241833L, 1641816226L,
        2910219766L, 2743034109L, 2976151520L, 3211623147L, 2505202138L, 2606453969L, 2302690252L, 2269728455L,
        3711829422L, 3543599269L, 3240894392L, 3475313331L, 3843699074L, 3943906441L, 4178062228L, 4144047775L,
        1306967366L, 1139781709L, 1374988112L, 1610459739L, 1975683434L, 2076935265L, 1775276924L, 1742315127L,
        1034867998L, 866637845L, 566021896L, 800440835L, 92987698L, 193195065L, 429456164L, 395441711L,
        1984812685L, 2017778566L, 1784663195L, 1683407248L, 1315562145L, 1080094634L, 1383856311L, 1551037884L,
        101039829L, 135050206L, 437757123L, 337553864L, 1042385657L, 807962610L, 573804783L, 742039012L,
        2531067453L, 2564033334L, 2328828971L, 2227573024L, 2935566865L, 2700099354L, 3001755655L, 3168937228L,
        3868552805L, 3902563182L, 4203181171L, 4102977912L, 3736164937L, 3501741890L, 3265478751L, 3433712980L,
        1106041591L, 1340463100L, 1576976609L, 1408749034L, 2043211483L, 2009195472L, 1708848333L, 1809054150L,
        832877231L, 1068351396L, 766945465L, 599762354L, 159417987L, 126454664L, 361929877L, 463180190L,
        2709260871L, 2943682380L, 3178106961L, 3009879386L, 2572697195L, 2538681184L, 2236228733L, 2336434550L,
        3509871135L, 3745345300L, 3441850377L, 3274667266L, 3910161971L, 3877198648L, 4110568485L, 4211818798L,
        2597806476L, 2497604743L, 2261089178L, 2295101073L, 2733856160L, 2902087851L, 3202437046L, 2968011453L,
        3936291284L, 3835036895L, 4136440770L, 4169408201L, 3535486456L, 3702665459L, 3467192302L, 3231722213L,
        2051518780L, 1951317047L, 1716890410L, 1750902305L, 1113818384L, 1282050075L, 1584504582L, 1350078989L,
        168810852L, 67556463L, 371049330L, 404016761L, 841739592L, 1008918595L, 775550814L, 540080725L,
        3969562369L, 3801332234L, 4035489047L, 4269907996L, 3569255213L, 3669462566L, 3366754619L, 3332740144L,
        2631065433L, 2463879762L, 2160117071L, 2395588676L, 2767645557L, 2868897406L, 3102011747L, 3069049960L,
        202008497L, 33778362L, 270040487L, 504459436L, 875451293L, 975658646L, 675039627L, 641025152L,
        2084704233L, 1917518562L, 1615861247L, 1851332852L, 1147550661L, 1248802510L, 1484005843L, 1451044056L,
        933301370L, 967311729L, 733156972L, 632953703L, 260388950L, 25965917L, 328671808L, 496906059L,
        1206477858L, 1239443753L, 1543208500L, 1441952575L, 2144161806L, 1908694277L, 1675577880L, 1842759443L,
        3610369226L, 3644379585L, 3408119516L, 3307916247L, 4011190502L, 3776767469L, 4077384432L, 4245618683L,
        2809771154L, 2842737049L, 3144396420L, 3043140495L, 2673705150L, 2438237621L, 2203032232L, 2370213795L
    )

    private val YR_GR = longArrayOf(
        0L, 185469197L, 370938394L, 487725847L, 741876788L, 657861945L, 975451694L, 824852259L,
        1483753576L, 1400783205L, 1315723890L, 1164071807L, 1950903388L, 2135319889L, 1649704518L, 1767536459L,
        2967507152L, 3152976349L, 2801566410L, 2918353863L, 2631447780L, 2547432937L, 2328143614L, 2177544179L,
        3901806776L, 3818836405L, 4270639778L, 4118987695L, 3299409036L, 3483825537L, 3535072918L, 3652904859L,
        2077965243L, 1893020342L, 1841768865L, 1724457132L, 1474502543L, 1559041666L, 1107234197L, 1257309336L,
        598438867L, 681933534L, 901210569L, 1052338372L, 261314535L, 77422314L, 428819965L, 310463728L,
        3409685355L, 3224740454L, 3710368113L, 3593056380L, 3875770207L, 3960309330L, 4045380933L, 4195456072L,
        2471224067L, 2554718734L, 2237133081L, 2388260884L, 3212035895L, 3028143674L, 2842678573L, 2724322336L,
        4138563181L, 4255350624L, 3769721975L, 3955191162L, 3667219033L, 3516619604L, 3431546947L, 3347532110L,
        2933734917L, 2782082824L, 3099667487L, 3016697106L, 2196052529L, 2313884476L, 2499348523L, 2683765030L,
        1179510461L, 1296297904L, 1347548327L, 1533017514L, 1786102409L, 1635502980L, 2087309459L, 2003294622L,
        507358933L, 355706840L, 136428751L, 53458370L, 839224033L, 957055980L, 605657339L, 790073846L,
        2373340630L, 2256028891L, 2607439820L, 2422494913L, 2706270690L, 2856345839L, 3075636216L, 3160175349L,
        3573941694L, 3725069491L, 3273267108L, 3356761769L, 4181598602L, 4063242375L, 4011996048L, 3828103837L,
        1033297158L, 915985419L, 730517276L, 545572369L, 296679730L, 446754879L, 129166120L, 213705253L,
        1709610350L, 1860738147L, 1945798516L, 2029293177L, 1239331162L, 1120974935L, 1606591296L, 1422699085L,
        4148292826L, 4233094615L, 3781033664L, 3931371469L, 3682191598L, 3497509347L, 3446004468L, 3328955385L,
        2939266226L, 2755636671L, 3106780840L, 2988687269L, 2198438022L, 2282195339L, 2501218972L, 2652609425L,
        1201765386L, 1286567175L, 1371368976L, 1521706781L, 1805211710L, 1620529459L, 2105887268L, 1988838185L,
        533804130L, 350174575L, 164439672L, 46346101L, 870912086L, 954669403L, 636813900L, 788204353L,
        2358957921L, 2274680428L, 2592523643L, 2441661558L, 2695033685L, 2880240216L, 3065962831L, 3182487618L,
        3572145929L, 3756299780L, 3270937875L, 3388507166L, 4174560061L, 4091327024L, 4006521127L, 3854606378L,
        1014646705L, 930369212L, 711349675L, 560487590L, 272786309L, 457992840L, 106852767L, 223377554L,
        1678381017L, 1862534868L, 1914052035L, 2031621326L, 1211247597L, 1128014560L, 1580087799L, 1428173050L,
        32283319L, 182621114L, 401639597L, 486441376L, 768917123L, 651868046L, 1003007129L, 818324884L,
        1503449823L, 1385356242L, 1333838021L, 1150208456L, 1973745387L, 2125135846L, 1673061617L, 1756818940L,
        2970356327L, 3120694122L, 2802849917L, 2887651696L, 2637442643L, 2520393566L, 2334669897L, 2149987652L,
        3917234703L, 3799141122L, 4284502037L, 4100872472L, 3309594171L, 3460984630L, 3545789473L, 3629546796L,
        2050466060L, 1899603969L, 1814803222L, 1730525723L, 1443857720L, 1560382517L, 1075025698L, 1260232239L,
        575138148L, 692707433L, 878443390L, 1062597235L, 243256656L, 91341917L, 409198410L, 325965383L,
        3403100636L, 3252238545L, 3704300486L, 3620022987L, 3874428392L, 3990953189L, 4042459122L, 4227665663L,
        2460449204L, 2578018489L, 2226875310L, 2411029155L, 3198115200L, 3046200461L, 2827177882L, 2743944855L
    )

    private val YR_OR = longArrayOf(
        0L, 218828297L, 437656594L, 387781147L, 875313188L, 958871085L, 775562294L, 590424639L,
        1750626376L, 1699970625L, 1917742170L, 2135253587L, 1551124588L, 1367295589L, 1180849278L, 1265195639L,
        3501252752L, 3720081049L, 3399941250L, 3350065803L, 3835484340L, 3919042237L, 4270507174L, 4085369519L,
        3102249176L, 3051593425L, 2734591178L, 2952102595L, 2361698556L, 2177869557L, 2530391278L, 2614737639L,
        3145456443L, 3060847922L, 2708326185L, 2892417312L, 2404901663L, 2187128086L, 2504130317L, 2555048196L,
        3542330227L, 3727205754L, 3375740769L, 3292445032L, 3876557655L, 3926170974L, 4246310725L, 4027744588L,
        1808481195L, 1723872674L, 1910319033L, 2094410160L, 1608975247L, 1391201670L, 1173430173L, 1224348052L,
        59984867L, 244860394L, 428169201L, 344873464L, 935293895L, 984907214L, 766078933L, 547512796L,
        1844882806L, 1627235199L, 2011214180L, 2062270317L, 1507497298L, 1423022939L, 1137477952L, 1321699145L,
        95345982L, 145085239L, 532201772L, 313773861L, 830661914L, 1015671571L, 731183368L, 648017665L,
        3175501286L, 2957853679L, 2807058932L, 2858115069L, 2305455554L, 2220981195L, 2474404304L, 2658625497L,
        3575528878L, 3625268135L, 3473416636L, 3254988725L, 3778151818L, 3963161475L, 4213447064L, 4130281361L,
        3599595085L, 3683022916L, 3432737375L, 3247465558L, 3802222185L, 4020912224L, 4172763771L, 4122762354L,
        3201631749L, 3017672716L, 2764249623L, 2848461854L, 2331590177L, 2280796200L, 2431590963L, 2648976442L,
        104699613L, 188127444L, 472615631L, 287343814L, 840019705L, 1058709744L, 671593195L, 621591778L,
        1852171925L, 1668212892L, 1953757831L, 2037970062L, 1514790577L, 1463996600L, 1080017571L, 1297403050L,
        3673637356L, 3623636965L, 3235995134L, 3454686199L, 4007360968L, 3822090177L, 4107101658L, 4190530515L,
        2997825956L, 3215212461L, 2830708150L, 2779915199L, 2256734592L, 2340947849L, 2627016082L, 2443058075L,
        172466556L, 122466165L, 273792366L, 492483431L, 1047239000L, 861968209L, 612205898L, 695634755L,
        1646252340L, 1863638845L, 2013908262L, 1963115311L, 1446242576L, 1530455833L, 1277555970L, 1093597963L,
        1636604631L, 1820824798L, 2073724613L, 1989249228L, 1436590835L, 1487645946L, 1337376481L, 1119727848L,
        164948639L, 81781910L, 331544205L, 516552836L, 1039717051L, 821288114L, 669961897L, 719700128L,
        2973530695L, 3157750862L, 2871682645L, 2787207260L, 2232435299L, 2283490410L, 2667994737L, 2450346104L,
        3647212047L, 3564045318L, 3279033885L, 3464042516L, 3980931627L, 3762502690L, 4150144569L, 4199882800L,
        3070356634L, 3121275539L, 2904027272L, 2686254721L, 2200818878L, 2384911031L, 2570832044L, 2486224549L,
        3747192018L, 3528626907L, 3310321856L, 3359936201L, 3950355702L, 3867060991L, 4049844452L, 4234721005L,
        1739656202L, 1790575107L, 2108100632L, 1890328081L, 1402811438L, 1586903591L, 1233856572L, 1149249077L,
        266959938L, 48394827L, 369057872L, 418672217L, 1002783846L, 919489135L, 567498868L, 752375421L,
        209336225L, 24197544L, 376187827L, 459744698L, 945164165L, 895287692L, 574624663L, 793451934L,
        1679968233L, 1764313568L, 2117360635L, 1933530610L, 1343127501L, 1560637892L, 1243112415L, 1192455638L,
        3704280881L, 3519142200L, 3336358691L, 3419915562L, 3907448597L, 3857572124L, 4075877127L, 4294704398L,
        3029510009L, 3113855344L, 2927934315L, 2744104290L, 2159976285L, 2377486676L, 2594734927L, 2544078150L
    )

    private val YR_XR = longArrayOf(
        0L, 151849742L, 303699484L, 454499602L, 607398968L, 758720310L, 908999204L, 1059270954L,
        1214797936L, 1097159550L, 1517440620L, 1400849762L, 1817998408L, 1699839814L, 2118541908L, 2001430874L,
        2429595872L, 2581445614L, 2194319100L, 2345119218L, 3034881240L, 3186202582L, 2801699524L, 2951971274L,
        3635996816L, 3518358430L, 3399679628L, 3283088770L, 4237083816L, 4118925222L, 4002861748L, 3885750714L,
        1002142683L, 850817237L, 698445255L, 548169417L, 529487843L, 377642221L, 227885567L, 77089521L,
        1943217067L, 2061379749L, 1640576439L, 1757691577L, 1474760595L, 1592394909L, 1174215055L, 1290801793L,
        2875968315L, 2724642869L, 3111247143L, 2960971305L, 2405426947L, 2253581325L, 2638606623L, 2487810577L,
        3808662347L, 3926825029L, 4044981591L, 4162096729L, 3342319475L, 3459953789L, 3576539503L, 3693126241L,
        1986918061L, 2137062819L, 1685577905L, 1836772287L, 1381620373L, 1532285339L, 1078185097L, 1229899655L,
        1040559837L, 923313619L, 740276417L, 621982671L, 439452389L, 322734571L, 137073913L, 19308535L,
        3871163981L, 4021308739L, 4104605777L, 4255800159L, 3263785589L, 3414450555L, 3499326569L, 3651041127L,
        2933202493L, 2815956275L, 3167684641L, 3049390895L, 2330014213L, 2213296395L, 2566595609L, 2448830231L,
        1305906550L, 1155237496L, 1607244650L, 1455525988L, 1776460110L, 1626319424L, 2079897426L, 1928707164L,
        96392454L, 213114376L, 396673818L, 514443284L, 562755902L, 679998000L, 865136418L, 983426092L,
        3708173718L, 3557504664L, 3474729866L, 3323011204L, 4180808110L, 4030667424L, 3945269170L, 3794078908L,
        2507040230L, 2623762152L, 2272556026L, 2390325492L, 2975484382L, 3092726480L, 2738905026L, 2857194700L,
        3973773121L, 3856137295L, 4274053469L, 4157467219L, 3371096953L, 3252932727L, 3673476453L, 3556361835L,
        2763173681L, 2915017791L, 3064510765L, 3215307299L, 2156299017L, 2307622919L, 2459735317L, 2610011675L,
        2081048481L, 1963412655L, 1846563261L, 1729977011L, 1480485785L, 1362321559L, 1243905413L, 1126790795L,
        878845905L, 1030690015L, 645401037L, 796197571L, 274084841L, 425408743L, 38544885L, 188821243L,
        3613494426L, 3731654548L, 3313212038L, 3430322568L, 4082475170L, 4200115116L, 3780097726L, 3896688048L,
        2668221674L, 2516901860L, 2366882550L, 2216610296L, 3141400786L, 2989552604L, 2837966542L, 2687165888L,
        1202797690L, 1320957812L, 1437280870L, 1554391400L, 1669664834L, 1787304780L, 1906247262L, 2022837584L,
        265905162L, 114585348L, 499347990L, 349075736L, 736970802L, 585122620L, 972512814L, 821712160L,
        2595684844L, 2478443234L, 2293045232L, 2174754046L, 3196267988L, 3079546586L, 2895723464L, 2777952454L,
        3537852828L, 3687994002L, 3234156416L, 3385345166L, 4142626212L, 4293295786L, 3841024952L, 3992742070L,
        174567692L, 57326082L, 410887952L, 292596766L, 777231668L, 660510266L, 1011452712L, 893681702L,
        1108339068L, 1258480242L, 1343618912L, 1494807662L, 1715193156L, 1865862730L, 1948373848L, 2100090966L,
        2701949495L, 2818666809L, 3004591147L, 3122358053L, 2235061775L, 2352307457L, 2535604243L, 2653899549L,
        3915653703L, 3764988233L, 4219352155L, 4067639125L, 3444575871L, 3294430577L, 3746175075L, 3594982253L,
        836553431L, 953270745L, 600235211L, 718002117L, 367585007L, 484830689L, 133361907L, 251657213L,
        2041877159L, 1891211689L, 1806599355L, 1654886325L, 1568718495L, 1418573201L, 1335535747L, 1184342925L
    )

    private fun bytesTo32BitWords(byteList: ByteArray): LongArray {
        val wordList = LongArray(byteList.size / 4)
        var i = 0
        var idx = 0
        while (i < byteList.size) {
            val word = (
                ((byteList[i].toInt() and 0xFF).toLong() shl 24) or
                    ((byteList[i + 1].toInt() and 0xFF).toLong() shl 16) or
                    ((byteList[i + 2].toInt() and 0xFF).toLong() shl 8) or
                    (byteList[i + 3].toInt() and 0xFF).toLong()
                ) and 0xFFFFFFFFL
            wordList[idx++] = word
            i += 4
        }
        return wordList
    }

    private fun returnYr(keyList: ByteArray, data: ByteArray): ByteArray {
        require(data.size == 16) { "Block size must be 16 bytes, got ${data.size}" }
        val numRounds = YR_ROUNDS[keyList.size]
            ?: throw IllegalArgumentException("Invalid key length: ${keyList.size}")

        val encRoundKeys = Array(numRounds + 1) { LongArray(4) }
        val decRoundKeys = Array(numRounds + 1) { LongArray(4) }

        val totalWords = 4 * (numRounds + 1)
        val keyWordCount = keyList.size / 4
        val words = bytesTo32BitWords(keyList)

        for (i in 0 until keyWordCount) {
            val wordIdx = i / 2
            val colIdx = i % 4
            encRoundKeys[wordIdx][colIdx] = words[i]
            decRoundKeys[numRounds - wordIdx][colIdx] = words[i]
        }

        var rconIdx = 0
        var currentWordIdx = keyWordCount

        while (currentWordIdx < totalWords) {
            val tempWord = words[keyWordCount - 1]
            val subWord = (
                (YR_FR[((tempWord ushr 16) and 255L).toInt()] shl 24) xor
                    (YR_FR[((tempWord ushr 8) and 255L).toInt()] shl 16) xor
                    (YR_FR[(tempWord and 255L).toInt()] shl 8) xor
                    YR_FR[((tempWord ushr 24) and 255L).toInt()] xor
                    (YR_CR[rconIdx] shl 24)
                ).toLong() and 0xFFFFFFFFL
            words[0] = (words[0] xor subWord) and 0xFFFFFFFFL
            rconIdx++

            if (keyWordCount != 8) {
                for (i in 1 until keyWordCount) {
                    words[i] = (words[i] xor words[i - 1]) and 0xFFFFFFFFL
                }
            } else {
                for (i in 1 until (keyWordCount / 2)) {
                    words[i] = (words[i] xor words[i - 1]) and 0xFFFFFFFFL
                }
                val midWord = words[keyWordCount / 2 - 1]
                words[keyWordCount / 2] = (
                    words[keyWordCount / 2] xor (
                        YR_FR[(midWord and 255L).toInt()].toLong() or
                            (YR_FR[((midWord ushr 8) and 255L).toInt()].toLong() shl 8) or
                            (YR_FR[((midWord ushr 16) and 255L).toInt()].toLong() shl 16) or
                            (YR_FR[((midWord ushr 24) and 255L).toInt()].toLong() shl 24)
                        )
                    ) and 0xFFFFFFFFL
                for (i in (keyWordCount / 2 + 1) until keyWordCount) {
                    words[i] = (words[i] xor words[i - 1]) and 0xFFFFFFFFL
                }
            }

            var i = 0
            while (i < keyWordCount && currentWordIdx < totalWords) {
                val col = currentWordIdx % 4
                val row = currentWordIdx / 4
                encRoundKeys[row][col] = words[i]
                decRoundKeys[numRounds - row][col] = words[i]
                i++
                currentWordIdx++
            }
        }

        for (row in 1 until numRounds) {
            for (col in 0 until 4) {
                val v = decRoundKeys[row][col]
                decRoundKeys[row][col] = (
                    YR_PR[((v ushr 24) and 255L).toInt()] xor
                        YR_GR[((v ushr 16) and 255L).toInt()] xor
                        YR_OR[((v ushr 8) and 255L).toInt()] xor
                        YR_XR[(v and 255L).toInt()]
                    ) and 0xFFFFFFFFL
            }
        }

        val maxRound = decRoundKeys.size - 1
        var state = bytesTo32BitWords(data)
        val nextState = LongArray(4)

        for (i in 0 until 4) {
            state[i] = (state[i] xor decRoundKeys[0][i]) and 0xFFFFFFFFL
        }

        for (r in 1 until maxRound) {
            for (i in 0 until 4) {
                nextState[i] = (
                    YR_DR[((state[i] ushr 24) and 255L).toInt()] xor
                        YR_LR[((state[(i + 3) % 4] ushr 16) and 255L).toInt()] xor
                        YR_WR[((state[(i + 2) % 4] ushr 8) and 255L).toInt()] xor
                        YR_VR[(state[(i + 1) % 4] and 255L).toInt()] xor
                        decRoundKeys[r][i]
                    ) and 0xFFFFFFFFL
            }
            state = nextState.copyOf()
        }

        val output = ByteArray(16)
        for (i in 0 until 4) {
            val rk = decRoundKeys[maxRound][i]
            output[4 * i] = (YR_HR[((state[i] ushr 24) and 255L).toInt()] xor ((rk ushr 24) and 255L).toInt()).toByte()
            output[4 * i + 1] = (YR_HR[((state[(i + 3) % 4] ushr 16) and 255L).toInt()] xor ((rk ushr 16) and 255L).toInt()).toByte()
            output[4 * i + 2] = (YR_HR[((state[(i + 2) % 4] ushr 8) and 255L).toInt()] xor ((rk ushr 8) and 255L).toInt()).toByte()
            output[4 * i + 3] = (YR_HR[(state[(i + 1) % 4] and 255L).toInt()] xor (rk and 255L).toInt()).toByte()
        }

        return output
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
        val mod = 256

        Log.d(
            TAG,
            "[YKEY] start versionFlag='$versionFlag' kidLen=${kid.length} uidLen=${userId.length} ySliceLen=${ySlice.length} ySlicePrefix='${ySlice.take(10)}'"
        )

        fun getConstStr(index: Int): String =
            String(rc4Crypt(RC4_SEED_KEY, SECRET_TABLES[index]), StandardCharsets.ISO_8859_1)

        fun getConstList(index: Int): ByteArray =
            rc4Crypt(RC4_SEED_KEY, SECRET_TABLES[index])

        val derived = when (versionFlag) {
            "5" -> {
                val saltBase = getConstStr(4)
                val seedC = getFData(mod, saltBase, kid + userId)
                val seedF = getFData(mod, String(seedC, StandardCharsets.ISO_8859_1), userId)
                val seedD = getFData(mod, String(seedC, StandardCharsets.ISO_8859_1), kid)

                val keyL = rc4Crypt(getConstList(5), seedF)
                val keyW = rc4Crypt(getConstList(5), seedD)

                val payloadV = decodeBase58(ySlice.dropLast(1))
                val decryptedV = rc4Crypt(keyW, payloadV)
                Log.d(
                    TAG,
                    "[YKEY][v5] payloadV=${payloadV.size}b decV=${decryptedV.size}b keyL=${keyL.size}b keyW=${keyW.size}b"
                )
                returnIr(decryptedV, keyL)
            }
            "4" -> {
                val seedT = getFData(mod, getConstStr(3), getConstStr(2) + kid)
                val seedI = getFData(mod, String(seedT, StandardCharsets.ISO_8859_1), userId + kid)
                val seedO = getFData(mod, String(seedT, StandardCharsets.ISO_8859_1), getConstStr(2) + userId)

                val payloadU = decodeBase58(ySlice)
                val tempS = returnYr(seedO, payloadU)
                Log.d(TAG, "[YKEY][v4] payloadU=${payloadU.size}b tempS=${tempS.size}b")
                returnIr(tempS, seedI)
            }
            else -> {
                val seedT = getFData(mod, getConstStr(1), kid + getConstStr(0))
                val seedI = getFData(mod, String(seedT, StandardCharsets.ISO_8859_1), kid + userId)
                val seedO = getFData(mod, String(seedT, StandardCharsets.ISO_8859_1), userId + getConstStr(0))

                val payloadU = decodeBase58(ySlice)
                val tempS = returnIr(payloadU, seedI)
                Log.d(TAG, "[YKEY][else] payloadU=${payloadU.size}b tempS=${tempS.size}b")
                returnYr(seedO, tempS)
            }
        }

        Log.d(TAG, "[YKEY] done derivedLen=${derived.size}b hex=${bytesToHex(derived.take(16).toByteArray())}")
        return derived
    }

    private fun unpadPkcs7(data: ByteArray, blockSize: Int = 16): ByteArray {
        if (data.isEmpty() || data.size % blockSize != 0) return data
        val padLen = data.last().toInt() and 0xFF
        if (padLen !in 1..blockSize || padLen > data.size) return data
        for (i in (data.size - padLen) until data.size) {
            if ((data[i].toInt() and 0xFF) != padLen) return data
        }
        return data.copyOfRange(0, data.size - padLen)
    }

    fun aesDecryptBytes(ivHex: String, keyList: ByteArray, ciphertextRaw: ByteArray): ByteArray {
        val iv = hexToBytes(ivHex)
        require(iv.size == 16) { "IV harus 16 byte, dapat ${iv.size}" }
        val key = keyList.copyOf(16)
        Log.d(
            TAG,
            "[AES_CBC] iv=${bytesToHex(iv)} key16=${bytesToHex(key)} (origKeyLen=${keyList.size}) ctLen=${ciphertextRaw.size}b"
        )
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val decryptedRaw = cipher.doFinal(ciphertextRaw)
        val unpadded = unpadPkcs7(decryptedRaw, 16)
        Log.d(
            TAG,
            "[AES_CBC] decryptedRaw=${decryptedRaw.size}b hex=${bytesToHex(decryptedRaw)} -> afterUnpad=${unpadded.size}b"
        )
        return unpadded
    }

    fun aesDecrypt(ivHex: String, keyList: ByteArray, ciphertextRaw: ByteArray): String =
        String(aesDecryptBytes(ivHex, keyList, ciphertextRaw), StandardCharsets.UTF_8)
}