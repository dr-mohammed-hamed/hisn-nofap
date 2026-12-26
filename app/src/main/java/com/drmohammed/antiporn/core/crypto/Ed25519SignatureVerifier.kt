package com.drmohammed.antiporn.core.crypto

import timber.log.Timber
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Pure-Kotlin RFC 8032 §5.1.7 Ed25519 signature verifier.
 *
 * Works identically on Android API 24–36 and plain JVM unit tests without BouncyCastle
 * or platform crypto API version gates. Supports raw 32-byte Ed25519 public keys and
 * 44-byte X.509/SPKI DER-encoded public keys, plus standard Base64 and Base64Url signatures.
 */
object Ed25519SignatureVerifier {

    private const val TAG = "Ed25519Verifier"
    private const val ED25519_RAW_KEY_BYTES = 32
    private const val ED25519_SPKI_KEY_BYTES = 44
    private const val ED25519_SIGNATURE_BYTES = 64

    private val ED25519_SPKI_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    )

    private val BASE64_URL_REGEX = Regex("^[A-Za-z0-9_-]+$")

    /**
     * Verifies a Base64 or Base64Url-encoded Ed25519 signature over [payloadBytes] using
     * a Base64-encoded public key (raw 32-byte or 44-byte X.509/SPKI DER).
     */
    fun verify(
        payloadBytes: ByteArray,
        signatureB64: String,
        publicKeyB64: String
    ): Boolean {
        return try {
            val cleanSig = signatureB64.trim()
            if (cleanSig.isEmpty()) return false
            val sigBytes = decodeBase64Flexible(cleanSig) ?: return false
            verifyRawSignature(payloadBytes, sigBytes, publicKeyB64)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Ed25519 signature verification failed")
            false
        }
    }

    /**
     * Verifies a raw 64-byte Ed25519 [signatureBytes] over [payloadBytes] using
     * a Base64-encoded public key (raw 32-byte or 44-byte X.509/SPKI DER).
     */
    fun verifyRawSignature(
        payloadBytes: ByteArray,
        signatureBytes: ByteArray,
        publicKeyB64: String
    ): Boolean {
        return try {
            val cleanKey = publicKeyB64.trim()
            if (cleanKey.isEmpty() || signatureBytes.size != ED25519_SIGNATURE_BYTES) {
                return false
            }
            val decodedKey = decodeBase64Flexible(cleanKey) ?: return false
            val rawKey = extractRawEd25519PublicKey(decodedKey) ?: return false
            Ed25519Math.verify(payloadBytes, signatureBytes, rawKey)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Ed25519 raw signature verification failed")
            false
        }
    }

    /**
     * Decodes a strict RFC 4648 canonical unpadded Base64Url string into bytes, returning null on invalid input.
     */
    fun decodeBase64Url(input: String): ByteArray? {
        val clean = input.trim()
        if (clean.isEmpty() || !BASE64_URL_REGEX.matches(clean)) return null
        val standard = clean.replace('-', '+').replace('_', '/')
        val padLen = (4 - (standard.length % 4)) % 4
        if (padLen == 3) return null
        val padded = standard + "=".repeat(padLen)
        val decoded = decodeBase64Standard(padded) ?: return null
        return if (encodeBase64UrlNoPadding(decoded) == clean) decoded else null
    }

    private fun encodeBase64UrlNoPadding(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
            out.append(alphabet[b0 ushr 2])
            out.append(alphabet[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (hasB1) out.append(alphabet[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            if (hasB2) out.append(alphabet[b2 and 0x3F])
            i += 3
        }
        return out.toString()
    }

    private fun extractRawEd25519PublicKey(decoded: ByteArray): ByteArray? {
        if (decoded.size == ED25519_RAW_KEY_BYTES) return decoded
        if (decoded.size == ED25519_SPKI_KEY_BYTES &&
            decoded.copyOfRange(0, ED25519_SPKI_PREFIX.size).contentEquals(ED25519_SPKI_PREFIX)
        ) {
            return decoded.copyOfRange(ED25519_SPKI_PREFIX.size, ED25519_SPKI_KEY_BYTES)
        }
        return null
    }

    private fun decodeBase64Flexible(input: String): ByteArray? {
        if (input.contains('-') || input.contains('_')) {
            return decodeBase64Url(input)
        }
        return decodeBase64Standard(input) ?: decodeBase64Url(input)
    }

    private fun decodeBase64Standard(b64: String): ByteArray? = try {
        android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            ?: decodeJvmBase64Fallback(b64)
    } catch (e: IllegalArgumentException) {
        Timber.tag(TAG).d(e, "Android Base64 decode failed")
        null
    } catch (_: RuntimeException) {
        // Plain JVM unit test stub where android.util.Base64 throws "not mocked"
        decodeJvmBase64Fallback(b64)
    }

    @Suppress("NewApi")
    private fun decodeJvmBase64Fallback(b64: String): ByteArray? = try {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O ||
            android.os.Build.VERSION.SDK_INT == 0
        ) {
            java.util.Base64.getDecoder().decode(b64)
        } else {
            null
        }
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "JVM Base64 decode failed")
        null
    }

    private object Ed25519Math {
        private val TWO = BigInteger.valueOf(2)
        private val P = TWO.pow(255).subtract(BigInteger.valueOf(19))
        private val L = TWO.pow(252).add(BigInteger("27742317777372353535851937790883648493"))
        private val D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P))
            .mod(P)
        private val TWO_D = TWO.multiply(D).mod(P)
        private val SQRT_M1 = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
        private val P_MINUS_5_OVER_8 = P.subtract(BigInteger.valueOf(5)).shiftRight(3)

        private data class ExtPoint(
            val x: BigInteger,
            val y: BigInteger,
            val z: BigInteger,
            val t: BigInteger
        )

        private val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

        private val BASE_POINT: ExtPoint by lazy {
            val by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
            val bx = recoverX(by, 0) ?: error("Invalid Ed25519 base point")
            ExtPoint(bx, by, BigInteger.ONE, bx.multiply(by).mod(P))
        }

        fun verify(message: ByteArray, signature: ByteArray, publicKey: ByteArray): Boolean {
            if (signature.size != ED25519_SIGNATURE_BYTES || publicKey.size != ED25519_RAW_KEY_BYTES) {
                return false
            }

            val rEnc = signature.copyOfRange(0, 32)
            val sEnc = signature.copyOfRange(32, 64)

            val s = fromLittleEndian(sEnc)
            if (s >= L) return false

            val aPoint = decodePoint(publicKey) ?: return false
            val rPoint = decodePoint(rEnc) ?: return false

            val digest = MessageDigest.getInstance("SHA-512").apply {
                update(rEnc)
                update(publicKey)
                update(message)
            }.digest()
            val k = fromLittleEndian(digest).mod(L)

            val lhs = scalarMul(BASE_POINT, s)
            val rhs = pointAdd(rPoint, scalarMul(aPoint, k))
            return pointsEqual(lhs, rhs)
        }

        private fun fromLittleEndian(bytes: ByteArray): BigInteger {
            val be = ByteArray(bytes.size)
            for (i in bytes.indices) {
                be[i] = bytes[bytes.size - 1 - i]
            }
            return BigInteger(1, be)
        }

        private fun decodePoint(encoded: ByteArray): ExtPoint? {
            if (encoded.size != ED25519_RAW_KEY_BYTES) return null
            val yBytes = encoded.copyOf()
            val xSign = (yBytes[31].toInt() ushr 7) and 1
            yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()

            val y = fromLittleEndian(yBytes)
            if (y >= P) return null

            val x = recoverX(y, xSign) ?: return null
            return ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P))
        }

        private fun recoverX(y: BigInteger, xSign: Int): BigInteger? {
            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y2).add(BigInteger.ONE).mod(P)

            val v3 = v.multiply(v).mod(P).multiply(v).mod(P)
            val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
            var x = u.multiply(v3).mod(P)
                .multiply(u.multiply(v7).mod(P).modPow(P_MINUS_5_OVER_8, P))
                .mod(P)

            val check = v.multiply(x).mod(P).multiply(x).mod(P)
            when (check) {
                u -> Unit
                P.subtract(u).mod(P) -> x = x.multiply(SQRT_M1).mod(P)
                else -> return null
            }

            if (x == BigInteger.ZERO && xSign == 1) return null
            val isOdd = x.testBit(0)
            if (isOdd != (xSign == 1)) {
                x = P.subtract(x)
            }
            return x
        }

        private fun pointAdd(p1: ExtPoint, p2: ExtPoint): ExtPoint {
            val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
            val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
            val c = TWO_D.multiply(p1.t).mod(P).multiply(p2.t).mod(P)
            val d = TWO.multiply(p1.z).mod(P).multiply(p2.z).mod(P)
            val e = b.subtract(a).mod(P)
            val f = d.subtract(c).mod(P)
            val g = d.add(c).mod(P)
            val h = b.add(a).mod(P)
            return ExtPoint(
                x = e.multiply(f).mod(P),
                y = g.multiply(h).mod(P),
                z = f.multiply(g).mod(P),
                t = e.multiply(h).mod(P)
            )
        }

        private fun scalarMul(point: ExtPoint, scalar: BigInteger): ExtPoint {
            var acc = IDENTITY
            var base = point
            val bitLen = scalar.bitLength()
            for (i in 0 until bitLen) {
                if (scalar.testBit(i)) {
                    acc = pointAdd(acc, base)
                }
                base = pointAdd(base, base)
            }
            return acc
        }

        private fun pointsEqual(p1: ExtPoint, p2: ExtPoint): Boolean {
            val xEq = p1.x.multiply(p2.z).mod(P) == p2.x.multiply(p1.z).mod(P)
            val yEq = p1.y.multiply(p2.z).mod(P) == p2.y.multiply(p1.z).mod(P)
            return xEq && yEq
        }
    }
}
