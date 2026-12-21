package moe.shizuku.manager.control

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface SecretCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String?
}

object ControlCrypto {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "nightzuku_control_master_v1"
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val CIPHER_PREFIX_KS = "ks1:"

    private val secureRandom = SecureRandom()

    @Volatile
    private var cipherOverride: SecretCipher? = null

    fun setCipherForTesting(cipher: SecretCipher?) {
        cipherOverride = cipher
    }

    fun generateKeyId(): String {
        val bytes = ByteArray(6)
        secureRandom.nextBytes(bytes)
        return "nk_" + bytesToHex(bytes)
    }

    fun generateSecretKey(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    fun generateNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytesToHex(bytes)
    }

    fun sha256Hex(input: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input)
        return bytesToHex(digest)
    }

    fun sha256Hex(input: String): String =
        sha256Hex(input.toByteArray(StandardCharsets.UTF_8))

    fun hmacSha256Hex(secret: String, payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        val keySpec = javax.crypto.spec.SecretKeySpec(
            secret.toByteArray(StandardCharsets.UTF_8),
            "HmacSHA256"
        )
        mac.init(keySpec)
        return bytesToHex(mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8)))
    }

    /**
     * Constant-time string equality check using [MessageDigest.isEqual] on UTF-8 bytes.
     */
    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
    }

    fun canonicalPayload(
        command: String,
        timestampSec: Long,
        nonce: String,
        mode: String? = null,
        pauseNightDog: Boolean = true
    ): String {
        val normalizedCmd = command.trim().lowercase(Locale.ROOT)
        val normalizedMode = mode?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val payload = "$normalizedCmd|$timestampSec|$nonce|$normalizedMode"
        // The original four-field wire format always means the default (pause=true).
        return if (!pauseNightDog && ControlProtocol.canPauseNightDog(normalizedCmd)) {
            "$payload|pause_nightdog=false"
        } else {
            payload
        }
    }

    fun verifyHmac(
        secret: String,
        command: String,
        timestampSec: Long,
        nonce: String,
        mode: String?,
        signatureHex: String?,
        pauseNightDog: Boolean = true
    ): Boolean {
        val signature = signatureHex?.trim() ?: return false
        if (signature.length != 64) return false
        val payload = canonicalPayload(command, timestampSec, nonce, mode, pauseNightDog)
        return constantTimeEquals(hmacSha256Hex(secret, payload), signature.lowercase(Locale.ROOT))
    }

    fun encryptSecret(plaintext: String): String {
        cipherOverride?.let { return it.encrypt(plaintext) }
        return KeystoreSecretCipher.encrypt(plaintext)
    }

    fun decryptSecret(ciphertext: String): String? {
        cipherOverride?.let { return it.decrypt(ciphertext) }
        return KeystoreSecretCipher.decrypt(ciphertext)
    }

    fun shortFingerprint(sha256Hex: String?): String {
        if (sha256Hex.isNullOrBlank()) return ""
        val clean = sha256Hex.uppercase(Locale.ROOT)
        return if (clean.length >= 16) {
            "${clean.substring(0, 8)}:${clean.substring(clean.length - 8)}"
        } else {
            clean
        }
    }

    @Suppress("DEPRECATION")
    fun getSigningCertSha256(context: Context, packageName: String): String? {
        return runCatching {
            val pm = context.packageManager
            val certBytesList: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pkgInfo = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val signingInfo = pkgInfo.signingInfo ?: return null
                val signers = if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory
                }
                signers?.map { it.toByteArray() }.orEmpty()
            } else {
                val pkgInfo = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                pkgInfo.signatures?.map { it.toByteArray() }.orEmpty()
            }
            if (certBytesList.isEmpty()) return null
            if (certBytesList.size == 1) {
                sha256Hex(certBytesList[0])
            } else {
                // Deterministic composite digest for multi-signer APKs
                val sorted = certBytesList.map { sha256Hex(it) }.sorted().joinToString(",")
                sha256Hex(sorted)
            }
        }.getOrNull()
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    private object KeystoreSecretCipher : SecretCipher {

        @Synchronized
        private fun getOrCreateMasterKey(): SecretKey {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            return keyGen.generateKey()
        }

        override fun encrypt(plaintext: String): String {
            val key = getOrCreateMasterKey()
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(1 + iv.size + encrypted.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(encrypted, 0, combined, 1 + iv.size, encrypted.size)
            return CIPHER_PREFIX_KS + Base64.encodeToString(combined, Base64.NO_WRAP)
        }

        override fun decrypt(ciphertext: String): String? {
            if (!ciphertext.startsWith(CIPHER_PREFIX_KS)) return null
            return runCatching {
                val combined = Base64.decode(
                    ciphertext.removePrefix(CIPHER_PREFIX_KS),
                    Base64.NO_WRAP
                )
                if (combined.size < 2) return null
                val ivLen = combined[0].toInt() and 0xFF
                if (ivLen <= 0 || combined.size <= 1 + ivLen) return null
                val iv = combined.copyOfRange(1, 1 + ivLen)
                val encrypted = combined.copyOfRange(1 + ivLen, combined.size)
                val key = getOrCreateMasterKey()
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                String(cipher.doFinal(encrypted), StandardCharsets.UTF_8)
            }.getOrNull()
        }
    }
}
