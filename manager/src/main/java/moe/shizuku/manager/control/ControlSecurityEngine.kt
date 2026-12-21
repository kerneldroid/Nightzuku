package moe.shizuku.manager.control

import android.os.Process

data class ControlChallenge(
    val nonce: String,
    val expiresAtMs: Long
)

sealed interface AuthDecision {
    data class Allowed(
        val callerLabel: String,
        val client: ControlClient?,
        val isPrivilegedSystemCaller: Boolean = false
    ) : AuthDecision {
        // Stopping a server is distinct from persistently changing the watchdog preference.
        fun mayPauseNightDog(): Boolean =
            isPrivilegedSystemCaller || client?.scopes?.contains(ControlProtocol.SCOPE_NIGHTDOG) == true
    }

    data class Denied(
        val code: String,
        val message: String,
        val callerLabel: String
    ) : AuthDecision
}

/**
 * Cryptographic and caller-identity verification engine for Nightzuku's Automation & Control plane.
 *
 * Defenses implemented:
 * - Constant-time verification for all signatures, hashes, and signing-cert digests.
 * - Single-use 128-bit cryptographic challenges (30 s TTL) for Provider challenge-response.
 * - Timestamp freshness window (±60 s) + bounded replay-protection nonce cache for HMAC Intents.
 * - Per-bucket exponential brute-force rate-limiting / lockout.
 * - Per-client scope enforcement (`start`, `stop`, `restart`, `status`, `nightdog`).
 * - APK signing certificate SHA-256 pinning for app-bound grants.
 */
object ControlSecurityEngine {

    const val CHALLENGE_TTL_MS = 30_000L
    const val TIMESTAMP_WINDOW_SEC = 60L
    const val FAILURE_THRESHOLD = 5
    const val FAILURE_WINDOW_MS = 5 * 60_000L
    const val BASE_LOCKOUT_MS = 60_000L
    const val MAX_LOCKOUT_MS = 15 * 60_000L
    private const val MAX_CHALLENGES = 64
    private const val MAX_CHALLENGES_PER_CALLER = 4
    private const val MAX_REPLAY_NONCES = 512
    private const val MAX_FAILURE_BUCKETS = 512

    private data class PendingChallenge(
        val callerKey: String,
        val expiresAtMs: Long
    )

    private data class FailureBucket(
        var failureCount: Int = 0,
        var windowStartMs: Long = 0L,
        var lockedUntilMs: Long = 0L,
        var lockoutExponent: Int = 0
    )

    private val lock = Any()
    private val challenges = LinkedHashMap<String, PendingChallenge>()
    private val replayNonces = LinkedHashMap<String, Long>()
    private val failureBuckets = LinkedHashMap<String, FailureBucket>()

    fun resetTransientState(clearReplayNonces: Boolean = false) {
        synchronized(lock) {
            challenges.clear()
            if (clearReplayNonces) replayNonces.clear()
            failureBuckets.clear()
        }
    }

    fun clearBucketLockout(bucketKey: String) {
        synchronized(lock) {
            failureBuckets.remove(bucketKey)
        }
    }

    fun issueChallenge(callerKey: String, nowMs: Long = System.currentTimeMillis()): ControlChallenge? {
        synchronized(lock) {
            pruneChallengesLocked(nowMs)
            // Enforce per-caller quota so one caller cannot evict another caller's active challenges.
            val callerNonces = challenges.entries
                .filter { it.value.callerKey == callerKey }
                .map { it.key }
            if (callerNonces.size >= MAX_CHALLENGES_PER_CALLER) {
                val excess = callerNonces.size - MAX_CHALLENGES_PER_CALLER + 1
                for (i in 0 until excess) {
                    challenges.remove(callerNonces[i])
                }
            }
            if (challenges.size >= MAX_CHALLENGES) {
                return null
            }
            val nonce = ControlCrypto.generateNonce()
            val expiresAt = nowMs + CHALLENGE_TTL_MS
            challenges[nonce] = PendingChallenge(callerKey, expiresAt)
            return ControlChallenge(nonce = nonce, expiresAtMs = expiresAt)
        }
    }

    fun consumeChallenge(callerKey: String, nonce: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (nonce.isBlank()) return false
        synchronized(lock) {
            pruneChallengesLocked(nowMs)
            val entry = challenges[nonce] ?: return false
            if (!ControlCrypto.constantTimeEquals(entry.callerKey, callerKey)) return false
            challenges.remove(nonce)
            return true
        }
    }

    fun isBucketLocked(bucketKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        synchronized(lock) {
            val bucket = failureBuckets[bucketKey] ?: return false
            return bucket.lockedUntilMs > nowMs
        }
    }

    fun verifyProviderCall(
        config: ControlConfig,
        clients: List<ControlClient>,
        callingUid: Int,
        callingPackage: String?,
        callerCertSha256: String?,
        command: String,
        mode: String?,
        keyId: String?,
        nonce: String?,
        timestampSec: Long?,
        signatureHex: String?,
        nowMs: Long = System.currentTimeMillis(),
        pauseNightDog: Boolean = true
    ): AuthDecision {
        val callerLabel = callingPackage ?: "uid:$callingUid"

        if (!config.enabled) {
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_DISABLED,
                message = "Automation & Control is disabled in Nightzuku settings",
                callerLabel = callerLabel
            )
        }

        val requiredScopes = ControlProtocol.requiredScopesFor(command)
            ?: return AuthDecision.Denied(
                code = ControlProtocol.CODE_INVALID_COMMAND,
                message = "Unknown control command",
                callerLabel = callerLabel
            )

        if (isPrivilegedSystemUid(callingUid)) {
            return AuthDecision.Allowed(
                callerLabel = callerLabel,
                client = null,
                isPrivilegedSystemCaller = true
            )
        }

        val bucketKey = callingPackage ?: "uid:$callingUid"
        if (isBucketLocked(bucketKey, nowMs)) {
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_RATE_LIMITED,
                message = "Too many failed authentication attempts; temporarily locked",
                callerLabel = callerLabel
            )
        }

        val client = when {
            !keyId.isNullOrBlank() -> clients.firstOrNull { it.keyId == keyId }
            !callingPackage.isNullOrBlank() -> clients.firstOrNull { it.packageName == callingPackage }
            else -> null
        } ?: run {
            recordFailure(bucketKey, nowMs)
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_UNAUTHORIZED,
                message = "Caller is not authorized for Nightzuku Control",
                callerLabel = callerLabel
            )
        }

        if (!client.enabled || !client.providerAllowed) {
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_KEY_DISABLED,
                message = "Client authorization is disabled",
                callerLabel = callerLabel
            )
        }

        // Kernel-verified package & APK signing certificate pinning
        if (client.packageName != null) {
            if (callingPackage != client.packageName) {
                recordFailure(bucketKey, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_PACKAGE_MISMATCH,
                    message = "Calling package does not match authorized package",
                    callerLabel = callerLabel
                )
            }
            if (!ControlCrypto.constantTimeEquals(client.certSha256, callerCertSha256)) {
                recordFailure(bucketKey, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_SIGNATURE_MISMATCH,
                    message = "APK signing certificate digest does not match pinned grant",
                    callerLabel = callerLabel
                )
            }
        } else {
            // Unbound profile calling via Provider MUST prove possession of its secret via challenge-response HMAC
            if (signatureHex.isNullOrBlank() || nonce.isNullOrBlank() || timestampSec == null) {
                recordFailure(bucketKey, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_HMAC_REQUIRED,
                    message = "Unbound key requires challenge-response HMAC signature",
                    callerLabel = callerLabel
                )
            }
        }

        // Optional (or mandatory for unbound keys) challenge-response HMAC verification
        if (!signatureHex.isNullOrBlank()) {
            val challengeNonce = nonce.orEmpty()
            val ts = timestampSec ?: 0L
            if (!consumeChallenge(bucketKey, challengeNonce, nowMs)) {
                recordFailure(bucketKey, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_INVALID_CHALLENGE,
                    message = "Missing, expired, or already-used challenge nonce",
                    callerLabel = callerLabel
                )
            }
            val nowSec = nowMs / 1000L
            if (isTimestampOutsideWindow(nowSec, ts)) {
                recordFailure(bucketKey, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_TIMESTAMP_SKEW,
                    message = "Timestamp outside allowed freshness window",
                    callerLabel = callerLabel
                )
            }
            val secret = client.encryptedSecret?.let { ControlCrypto.decryptSecret(it) }
            if (secret == null || !ControlCrypto.verifyHmac(secret, command, ts, challengeNonce, mode, signatureHex, pauseNightDog)) {
                recordFailure(bucketKey, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_INVALID_SIGNATURE,
                    message = "HMAC-SHA256 signature verification failed",
                    callerLabel = callerLabel
                )
            }
        }

        if (!client.scopes.containsAll(requiredScopes)) {
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_SCOPE_DENIED,
                message = "Client lacks required scope(s): ${requiredScopes.joinToString(",")}",
                callerLabel = callerLabel
            )
        }

        recordSuccess(bucketKey)
        return AuthDecision.Allowed(
            callerLabel = "${client.label} (${client.keyId})",
            client = client
        )
    }

    fun verifyIntentCall(
        config: ControlConfig,
        clients: List<ControlClient>,
        sentFromPackage: String?,
        sentFromCertSha256: String?,
        command: String,
        mode: String?,
        keyId: String?,
        rawKey: String?,
        timestampSec: Long?,
        nonce: String?,
        signatureHex: String?,
        nowMs: Long = System.currentTimeMillis(),
        enforceStrictSenderOnUnknown: Boolean = false,
        pauseNightDog: Boolean = true
    ): AuthDecision {
        val initialLabel = sentFromPackage ?: "intent_anonymous"

        if (!config.enabled) {
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_DISABLED,
                message = "Automation & Control is disabled in Nightzuku settings",
                callerLabel = initialLabel
            )
        }

        if (!config.allowBroadcastIntents) {
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_INTENTS_DISABLED,
                message = "Broadcast Intents are disabled; use ContentProvider control",
                callerLabel = initialLabel
            )
        }

        val requiredScopes = ControlProtocol.requiredScopesFor(command)
            ?: return AuthDecision.Denied(
                code = ControlProtocol.CODE_INVALID_COMMAND,
                message = "Unknown control command",
                callerLabel = initialLabel
            )

        val namedClient = keyId?.takeIf { it.isNotBlank() }?.let { id -> clients.firstOrNull { it.keyId == id } }
        val bucketKey = namedClient?.keyId ?: sentFromPackage ?: "intent_global"

        if (isBucketLocked(bucketKey, nowMs)) {
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_RATE_LIMITED,
                message = "Too many failed authentication attempts; temporarily locked",
                callerLabel = initialLabel
            )
        }

        val client = (if (keyId.isNullOrBlank()) resolveIntentClient(clients, rawKey) else namedClient) ?: run {
            recordFailure(bucketKey, nowMs)
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_KEY_NOT_FOUND,
                message = "Invalid or unknown control key",
                callerLabel = initialLabel
            )
        }

        val callerLabel = "${client.label} (${client.keyId})"

        if (client.keyId != bucketKey && isBucketLocked(client.keyId, nowMs)) {
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_RATE_LIMITED,
                message = "Too many failed authentication attempts; temporarily locked",
                callerLabel = callerLabel
            )
        }

        if (!client.enabled || !client.intentAllowed) {
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_KEY_DISABLED,
                message = "Key is disabled or not permitted for Broadcast Intents",
                callerLabel = callerLabel
            )
        }

        // Optional package + cert binding check when sender identity is available or strictly required
        if (client.packageName != null && config.strictSenderIdentity) {
            if (sentFromPackage != null) {
                if (sentFromPackage != client.packageName) {
                    recordFailure(client.keyId, nowMs)
                    return AuthDecision.Denied(
                        code = ControlProtocol.CODE_PACKAGE_MISMATCH,
                        message = "Broadcast sender package does not match bound key",
                        callerLabel = callerLabel
                    )
                }
                if (!ControlCrypto.constantTimeEquals(client.certSha256, sentFromCertSha256)) {
                    recordFailure(client.keyId, nowMs)
                    return AuthDecision.Denied(
                        code = ControlProtocol.CODE_SIGNATURE_MISMATCH,
                        message = "Broadcast sender signing certificate mismatch",
                        callerLabel = callerLabel
                    )
                }
            } else if (enforceStrictSenderOnUnknown) {
                recordFailure(client.keyId, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_PACKAGE_MISMATCH,
                    message = "Strict sender identity enabled: sender must share identity (BroadcastOptions.setShareIdentityEnabled)",
                    callerLabel = callerLabel
                )
            }
        }

        // Authenticate via HMAC-SHA256 (preferred) or direct scoped key (only when explicitly allowed)
        if (!signatureHex.isNullOrBlank()) {
            val ts = timestampSec ?: run {
                recordFailure(client.keyId, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_TIMESTAMP_SKEW,
                    message = "Missing timestamp for HMAC-signed intent",
                    callerLabel = callerLabel
                )
            }
            val nowSec = nowMs / 1000L
            if (isTimestampOutsideWindow(nowSec, ts)) {
                recordFailure(client.keyId, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_TIMESTAMP_SKEW,
                    message = "Intent timestamp outside ±${TIMESTAMP_WINDOW_SEC}s window",
                    callerLabel = callerLabel
                )
            }
            val intentNonce = nonce?.trim().orEmpty()
            if (intentNonce.length !in 8..128 || intentNonce.any { it == '|' || it.isISOControl() }) {
                recordFailure(client.keyId, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_REPLAY_DETECTED,
                    message = "Nonce must contain 8 to 128 characters without delimiters or control characters",
                    callerLabel = callerLabel
                )
            }
            val secret = client.encryptedSecret?.let { ControlCrypto.decryptSecret(it) }
            if (secret == null || !ControlCrypto.verifyHmac(secret, command, ts, intentNonce, mode, signatureHex, pauseNightDog)) {
                recordFailure(client.keyId, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_INVALID_SIGNATURE,
                    message = "HMAC-SHA256 signature verification failed",
                    callerLabel = callerLabel
                )
            }
            val expiresAtMs = (ts + TIMESTAMP_WINDOW_SEC + 1) * 1000L
            when (registerReplayNonce("${client.keyId}:$intentNonce", nowMs, expiresAtMs)) {
                NonceResult.ACCEPTED -> Unit
                NonceResult.FULL -> return AuthDecision.Denied(
                    code = ControlProtocol.CODE_RATE_LIMITED,
                    message = "Too many recent signed intents; try again shortly",
                    callerLabel = callerLabel
                )
                NonceResult.REPLAY -> {
                    recordFailure(client.keyId, nowMs)
                    return AuthDecision.Denied(
                        code = ControlProtocol.CODE_REPLAY_DETECTED,
                        message = "Replay detected: nonce already consumed",
                        callerLabel = callerLabel
                    )
                }
            }
        } else if (!rawKey.isNullOrBlank()) {
            if (config.requireHmacForIntents || client.hmacOnly) {
                recordFailure(client.keyId, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_HMAC_REQUIRED,
                    message = "HMAC-SHA256 signature is required by policy",
                    callerLabel = callerLabel
                )
            }
            val candidateHash = ControlCrypto.sha256Hex(rawKey)
            if (!ControlCrypto.constantTimeEquals(candidateHash, client.secretHash)) {
                recordFailure(client.keyId, nowMs)
                return AuthDecision.Denied(
                    code = ControlProtocol.CODE_INVALID_SIGNATURE,
                    message = "Scoped key verification failed",
                    callerLabel = callerLabel
                )
            }
        } else {
            recordFailure(client.keyId, nowMs)
            return AuthDecision.Denied(
                code = if (config.requireHmacForIntents || client.hmacOnly) {
                    ControlProtocol.CODE_HMAC_REQUIRED
                } else {
                    ControlProtocol.CODE_UNAUTHORIZED
                },
                message = "Missing authentication credentials",
                callerLabel = callerLabel
            )
        }

        if (!client.scopes.containsAll(requiredScopes)) {
            return AuthDecision.Denied(
                code = ControlProtocol.CODE_SCOPE_DENIED,
                message = "Key lacks required scope(s): ${requiredScopes.joinToString(",")}",
                callerLabel = callerLabel
            )
        }

        recordSuccess(client.keyId)
        recordSuccess(bucketKey)
        return AuthDecision.Allowed(
            callerLabel = callerLabel,
            client = client
        )
    }

    private fun resolveIntentClient(
        clients: List<ControlClient>,
        rawKey: String?
    ): ControlClient? {
        if (rawKey.isNullOrBlank()) return null
        val candidateHash = ControlCrypto.sha256Hex(rawKey)
        var matched: ControlClient? = null
        // Scan all clients without short-circuiting to avoid timing side-channels
        for (client in clients) {
            if (client.secretHash != null && ControlCrypto.constantTimeEquals(candidateHash, client.secretHash)) {
                matched = client
            }
        }
        return matched
    }

    private enum class NonceResult { ACCEPTED, REPLAY, FULL }

    private fun registerReplayNonce(compositeKey: String, nowMs: Long, expiresAtMs: Long): NonceResult {
        synchronized(lock) {
            pruneReplayNoncesLocked(nowMs)
            if (replayNonces.containsKey(compositeKey)) return NonceResult.REPLAY
            if (replayNonces.size >= MAX_REPLAY_NONCES) return NonceResult.FULL
            replayNonces[compositeKey] = expiresAtMs
            return NonceResult.ACCEPTED
        }
    }

    private fun recordFailure(bucketKey: String, nowMs: Long) {
        synchronized(lock) {
            val bucket = failureBuckets.remove(bucketKey) ?: FailureBucket(windowStartMs = nowMs)
            if (failureBuckets.size >= MAX_FAILURE_BUCKETS) {
                failureBuckets.remove(failureBuckets.keys.first())
            }
            failureBuckets[bucketKey] = bucket
            if (nowMs - bucket.windowStartMs > FAILURE_WINDOW_MS) {
                bucket.failureCount = 0
                bucket.windowStartMs = nowMs
            }
            bucket.failureCount++
            if (bucket.failureCount >= FAILURE_THRESHOLD) {
                val multiplier = 1L shl bucket.lockoutExponent.coerceAtMost(4)
                val duration = (BASE_LOCKOUT_MS * multiplier).coerceAtMost(MAX_LOCKOUT_MS)
                bucket.lockedUntilMs = nowMs + duration
                bucket.lockoutExponent++
                bucket.failureCount = 0
                bucket.windowStartMs = nowMs
            }
        }
    }

    private fun recordSuccess(bucketKey: String) {
        synchronized(lock) {
            failureBuckets.remove(bucketKey)
        }
    }

    private fun pruneChallengesLocked(nowMs: Long) {
        val it = challenges.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.expiresAtMs < nowMs) {
                it.remove()
            }
        }
    }

    private fun pruneReplayNoncesLocked(nowMs: Long) {
        val it = replayNonces.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value <= nowMs) {
                it.remove()
            }
        }
    }

    private fun isTimestampOutsideWindow(nowSec: Long, timestampSec: Long): Boolean {
        val minAllowed = nowSec - TIMESTAMP_WINDOW_SEC
        val maxAllowed = nowSec + TIMESTAMP_WINDOW_SEC
        return timestampSec < minAllowed || timestampSec > maxAllowed
    }

    private fun isPrivilegedSystemUid(uid: Int): Boolean =
        uid == Process.myUid() || uid == 0 || uid == 2000
}
