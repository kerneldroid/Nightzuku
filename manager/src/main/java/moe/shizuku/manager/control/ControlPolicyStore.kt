package moe.shizuku.manager.control

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import moe.shizuku.manager.ktx.setComponentEnabled
import moe.shizuku.manager.utils.EmptySharedPreferencesImpl
import org.json.JSONArray
import org.json.JSONObject

data class ControlConfig(
    val enabled: Boolean = false,
    val allowBroadcastIntents: Boolean = true,
    val requireHmacForIntents: Boolean = true,
    val strictSenderIdentity: Boolean = true,
    val allowRootModeOverride: Boolean = true
)

data class ControlClient(
    val keyId: String,
    val label: String,
    val packageName: String? = null,
    val certSha256: String? = null,
    val scopes: Set<String> = ControlProtocol.DEFAULT_SCOPES,
    val enabled: Boolean = true,
    val hmacOnly: Boolean = true,
    val providerAllowed: Boolean = true,
    val intentAllowed: Boolean = true,
    val encryptedSecret: String? = null,
    val secretHash: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val lastUsedAtMs: Long = 0L,
    val useCount: Long = 0L
) {
    val hasSecret: Boolean get() = !encryptedSecret.isNullOrEmpty() && !secretHash.isNullOrEmpty()
}

data class IssuedClient(
    val client: ControlClient,
    val rawSecret: String?
)

data class ControlAuditEntry(
    val timestampMs: Long,
    val transport: String,
    val caller: String,
    val command: String,
    val ok: Boolean,
    val code: String
)

data class ControlSnapshot(
    val config: ControlConfig = ControlConfig(),
    val clients: List<ControlClient> = emptyList(),
    val auditLog: List<ControlAuditEntry> = emptyList(),
    val reloadGeneration: Int = 0,
    val lastReloadedAtMs: Long = 0L
)

/**
 * Persistent policy, per-app/per-profile credential store, and audit ring buffer for Nightzuku's
 * Automation & Control plane.
 *
 * Uses device-protected storage so Direct Boot / early automation works without exposing raw
 * plaintext secrets (all client secrets are stored as Keystore AES-256-GCM ciphertext + SHA-256
 * verifiers).
 */
object ControlPolicyStore {

    private const val PREFS_NAME = "nightzuku_control"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ALLOW_INTENTS = "allow_broadcast_intents"
    private const val KEY_REQUIRE_HMAC = "require_hmac_for_intents"
    private const val KEY_STRICT_SENDER = "strict_sender_identity"
    private const val KEY_ALLOW_ROOT_OVERRIDE = "allow_root_mode_override"
    private const val KEY_CLIENTS_JSON = "clients_json"
    private const val KEY_AUDIT_JSON = "audit_json"
    private const val MAX_AUDIT_ENTRIES = 50

    private val lock = Any()

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _snapshot = MutableStateFlow(ControlSnapshot())
    val snapshot: StateFlow<ControlSnapshot> = _snapshot.asStateFlow()

    val currentConfig: ControlConfig get() = _snapshot.value.config
    val currentClients: List<ControlClient> get() = _snapshot.value.clients
    val currentAuditLog: List<ControlAuditEntry> get() = _snapshot.value.auditLog

    @JvmStatic
    fun initialize(context: Context) {
        synchronized(lock) {
            if (prefs == null) {
                prefs = openPreferences(context)
                loadLocked(incrementGeneration = false)
                syncReceiverComponentLocked(context, _snapshot.value.config)
            }
        }
    }

    /**
     * Reloads configuration and authorized clients from persistent storage, re-synchronizes the
     * manifest [NightControlReceiver] component enabled state, and resets pending challenges
     * and rate-limit lockouts. Consumed intent nonces remain valid until their replay window ends.
     */
    @JvmStatic
    fun reload(context: Context): ControlSnapshot {
        synchronized(lock) {
            if (prefs == null) {
                prefs = openPreferences(context)
            }
            ControlSecurityEngine.resetTransientState()
            loadLocked(incrementGeneration = true)
            syncReceiverComponentLocked(context, _snapshot.value.config)
            return _snapshot.value
        }
    }

    fun updateConfig(context: Context, transform: (ControlConfig) -> ControlConfig): ControlConfig {
        synchronized(lock) {
            ensurePrefsLocked(context)
            val updated = transform(_snapshot.value.config)
            saveConfigLocked(updated)
            _snapshot.value = _snapshot.value.copy(config = updated)
            syncReceiverComponentLocked(context, updated)
            return updated
        }
    }

    fun createClient(
        context: Context,
        label: String,
        packageName: String? = null,
        certSha256: String? = null,
        scopes: Set<String> = ControlProtocol.DEFAULT_SCOPES,
        issueSecret: Boolean = true,
        hmacOnly: Boolean = true,
        providerAllowed: Boolean = true,
        intentAllowed: Boolean = true
    ): IssuedClient {
        synchronized(lock) {
            ensurePrefsLocked(context)
            val normalizedScopes = scopes.filterTo(LinkedHashSet()) { it in ControlProtocol.ALL_SCOPES }
            val normalizedPkg = packageName?.trim()?.takeIf { it.isNotEmpty() }
            val normalizedCert = certSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            require(normalizedPkg == null || normalizedCert != null) { "Package-bound grants require a signing certificate" }

            val rawSecret = if (issueSecret) ControlCrypto.generateSecretKey() else null
            val encryptedSecret = rawSecret?.let { ControlCrypto.encryptSecret(it) }
            val secretHash = rawSecret?.let { ControlCrypto.sha256Hex(it) }

            val existing = if (normalizedPkg != null) {
                _snapshot.value.clients.firstOrNull { it.packageName == normalizedPkg }
            } else {
                null
            }

            val client = if (existing != null) {
                val sameSigner = existing.certSha256 == normalizedCert
                existing.copy(
                    label = label.trim().ifEmpty { existing.label },
                    certSha256 = normalizedCert,
                    scopes = normalizedScopes,
                    enabled = true,
                    hmacOnly = hmacOnly,
                    providerAllowed = providerAllowed,
                    intentAllowed = intentAllowed,
                    encryptedSecret = encryptedSecret ?: existing.encryptedSecret.takeIf { sameSigner },
                    secretHash = secretHash ?: existing.secretHash.takeIf { sameSigner }
                )
            } else {
                ControlClient(
                    keyId = ControlCrypto.generateKeyId(),
                    label = label.trim().ifEmpty { normalizedPkg ?: "Automation Key" },
                    packageName = normalizedPkg,
                    certSha256 = normalizedCert,
                    scopes = normalizedScopes,
                    enabled = true,
                    hmacOnly = hmacOnly,
                    providerAllowed = providerAllowed,
                    intentAllowed = intentAllowed,
                    encryptedSecret = encryptedSecret,
                    secretHash = secretHash,
                    createdAtMs = System.currentTimeMillis()
                )
            }

            val updatedList = _snapshot.value.clients
                .filterNot { it.keyId == client.keyId }
                .plus(client)
            saveClientsLocked(updatedList)
            _snapshot.value = _snapshot.value.copy(clients = updatedList)
            return IssuedClient(client = client, rawSecret = rawSecret)
        }
    }

    fun updateClient(
        context: Context,
        keyId: String,
        transform: (ControlClient) -> ControlClient
    ): ControlClient? {
        synchronized(lock) {
            ensurePrefsLocked(context)
            val current = _snapshot.value.clients.firstOrNull { it.keyId == keyId } ?: return null
            val updated = transform(current).copy(keyId = current.keyId)
            val updatedList = _snapshot.value.clients.map { if (it.keyId == keyId) updated else it }
            saveClientsLocked(updatedList)
            _snapshot.value = _snapshot.value.copy(clients = updatedList)
            return updated
        }
    }

    fun rotateClientKey(context: Context, keyId: String): IssuedClient? {
        synchronized(lock) {
            ensurePrefsLocked(context)
            val current = _snapshot.value.clients.firstOrNull { it.keyId == keyId } ?: return null
            val rawSecret = ControlCrypto.generateSecretKey()
            val encrypted = ControlCrypto.encryptSecret(rawSecret)
            val hash = ControlCrypto.sha256Hex(rawSecret)
            val updated = current.copy(
                encryptedSecret = encrypted,
                secretHash = hash
            )
            val updatedList = _snapshot.value.clients.map { if (it.keyId == keyId) updated else it }
            saveClientsLocked(updatedList)
            _snapshot.value = _snapshot.value.copy(clients = updatedList)
            ControlSecurityEngine.clearBucketLockout(keyId)
            return IssuedClient(client = updated, rawSecret = rawSecret)
        }
    }

    fun removeClient(context: Context, keyId: String): Boolean {
        synchronized(lock) {
            ensurePrefsLocked(context)
            val before = _snapshot.value.clients
            val after = before.filterNot { it.keyId == keyId }
            if (after.size == before.size) return false
            saveClientsLocked(after)
            _snapshot.value = _snapshot.value.copy(clients = after)
            ControlSecurityEngine.clearBucketLockout(keyId)
            return true
        }
    }

    fun findClientByKeyId(keyId: String): ControlClient? =
        _snapshot.value.clients.firstOrNull { it.keyId == keyId }

    fun findClientByPackage(packageName: String): ControlClient? =
        _snapshot.value.clients.firstOrNull { it.packageName == packageName }

    fun recordClientUsage(context: Context, keyId: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ensurePrefsLocked(context)
            val updatedList = _snapshot.value.clients.map { client ->
                if (client.keyId == keyId) {
                    client.copy(lastUsedAtMs = nowMs, useCount = client.useCount + 1L)
                } else {
                    client
                }
            }
            saveClientsLocked(updatedList)
            _snapshot.value = _snapshot.value.copy(clients = updatedList)
        }
    }

    fun recordAudit(
        context: Context,
        transport: String,
        caller: String,
        command: String,
        ok: Boolean,
        code: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            ensurePrefsLocked(context)
            val entry = ControlAuditEntry(
                timestampMs = nowMs,
                transport = transport,
                caller = caller.take(128).ifBlank { "unknown" },
                command = command.take(128).ifBlank { "-" },
                ok = ok,
                code = code
            )
            val next = (listOf(entry) + _snapshot.value.auditLog).take(MAX_AUDIT_ENTRIES)
            saveAuditLocked(next)
            _snapshot.value = _snapshot.value.copy(auditLog = next)
        }
    }

    fun clearAuditLog(context: Context) {
        synchronized(lock) {
            ensurePrefsLocked(context)
            saveAuditLocked(emptyList())
            _snapshot.value = _snapshot.value.copy(auditLog = emptyList())
        }
    }

    internal fun resetForTesting(context: Context) {
        synchronized(lock) {
            prefs = openPreferences(context)
            prefs?.edit()?.clear()?.commit()
            ControlSecurityEngine.resetTransientState(clearReplayNonces = true)
            _snapshot.value = ControlSnapshot()
        }
    }

    private fun openPreferences(context: Context): SharedPreferences {
        val appCtx = context.applicationContext ?: context
        val storageCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            appCtx.createDeviceProtectedStorageContext()
        } else {
            appCtx
        }
        return try {
            storageCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (_: IllegalStateException) {
            EmptySharedPreferencesImpl()
        }
    }

    private fun ensurePrefsLocked(context: Context) {
        if (prefs == null) {
            prefs = openPreferences(context)
            loadLocked(incrementGeneration = false)
        }
    }

    private fun loadLocked(incrementGeneration: Boolean) {
        val p = prefs ?: return
        val config = ControlConfig(
            enabled = p.getBoolean(KEY_ENABLED, false),
            allowBroadcastIntents = p.getBoolean(KEY_ALLOW_INTENTS, true),
            requireHmacForIntents = p.getBoolean(KEY_REQUIRE_HMAC, true),
            strictSenderIdentity = p.getBoolean(KEY_STRICT_SENDER, true),
            allowRootModeOverride = p.getBoolean(KEY_ALLOW_ROOT_OVERRIDE, true)
        )
        val clients = parseClients(p.getString(KEY_CLIENTS_JSON, null))
        val audit = parseAudit(p.getString(KEY_AUDIT_JSON, null))
        val nextGen = if (incrementGeneration) _snapshot.value.reloadGeneration + 1 else _snapshot.value.reloadGeneration
        _snapshot.value = ControlSnapshot(
            config = config,
            clients = clients,
            auditLog = audit,
            reloadGeneration = nextGen,
            lastReloadedAtMs = System.currentTimeMillis()
        )
    }

    private fun saveConfigLocked(config: ControlConfig) {
        prefs?.edit()
            ?.putBoolean(KEY_ENABLED, config.enabled)
            ?.putBoolean(KEY_ALLOW_INTENTS, config.allowBroadcastIntents)
            ?.putBoolean(KEY_REQUIRE_HMAC, config.requireHmacForIntents)
            ?.putBoolean(KEY_STRICT_SENDER, config.strictSenderIdentity)
            ?.putBoolean(KEY_ALLOW_ROOT_OVERRIDE, config.allowRootModeOverride)
            ?.apply()
    }

    private fun saveClientsLocked(clients: List<ControlClient>) {
        val array = JSONArray()
        for (c in clients) {
            val obj = JSONObject().apply {
                put("keyId", c.keyId)
                put("label", c.label)
                if (c.packageName != null) put("packageName", c.packageName)
                if (c.certSha256 != null) put("certSha256", c.certSha256)
                put("scopes", JSONArray(c.scopes.toList()))
                put("enabled", c.enabled)
                put("hmacOnly", c.hmacOnly)
                put("providerAllowed", c.providerAllowed)
                put("intentAllowed", c.intentAllowed)
                if (c.encryptedSecret != null) put("encryptedSecret", c.encryptedSecret)
                if (c.secretHash != null) put("secretHash", c.secretHash)
                put("createdAtMs", c.createdAtMs)
                put("lastUsedAtMs", c.lastUsedAtMs)
                put("useCount", c.useCount)
            }
            array.put(obj)
        }
        prefs?.edit()?.putString(KEY_CLIENTS_JSON, array.toString())?.apply()
    }

    private fun saveAuditLocked(entries: List<ControlAuditEntry>) {
        val array = JSONArray()
        for (e in entries) {
            val obj = JSONObject().apply {
                put("timestampMs", e.timestampMs)
                put("transport", e.transport)
                put("caller", e.caller)
                put("command", e.command)
                put("ok", e.ok)
                put("code", e.code)
            }
            array.put(obj)
        }
        prefs?.edit()?.putString(KEY_AUDIT_JSON, array.toString())?.apply()
    }

    private fun parseClients(raw: String?): List<ControlClient> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val result = ArrayList<ControlClient>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val keyId = obj.optString("keyId").takeIf { it.isNotBlank() } ?: continue
                val scopesArr = obj.optJSONArray("scopes")
                val scopes = LinkedHashSet<String>()
                if (scopesArr != null) {
                    for (j in 0 until scopesArr.length()) {
                        val s = scopesArr.optString(j)
                        if (s in ControlProtocol.ALL_SCOPES) scopes.add(s)
                    }
                }
                result.add(
                    ControlClient(
                        keyId = keyId,
                        label = obj.optString("label", keyId),
                        packageName = obj.optString("packageName").takeIf { it.isNotBlank() },
                        certSha256 = obj.optString("certSha256").takeIf { it.isNotBlank() },
                        scopes = scopes,
                        enabled = obj.optBoolean("enabled", true),
                        hmacOnly = obj.optBoolean("hmacOnly", true),
                        providerAllowed = obj.optBoolean("providerAllowed", true),
                        intentAllowed = obj.optBoolean("intentAllowed", true),
                        encryptedSecret = obj.optString("encryptedSecret").takeIf { it.isNotBlank() },
                        secretHash = obj.optString("secretHash").takeIf { it.isNotBlank() },
                        createdAtMs = obj.optLong("createdAtMs", 0L),
                        lastUsedAtMs = obj.optLong("lastUsedAtMs", 0L),
                        useCount = obj.optLong("useCount", 0L)
                    )
                )
            }
            result
        }.getOrDefault(emptyList())
    }

    private fun parseAudit(raw: String?): List<ControlAuditEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val result = ArrayList<ControlAuditEntry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                result.add(
                    ControlAuditEntry(
                        timestampMs = obj.optLong("timestampMs", 0L),
                        transport = obj.optString("transport", ControlProtocol.TRANSPORT_INTENT),
                        caller = obj.optString("caller", "unknown"),
                        command = obj.optString("command", "-"),
                        ok = obj.optBoolean("ok", false),
                        code = obj.optString("code", ControlProtocol.CODE_INTERNAL_ERROR)
                    )
                )
            }
            result
        }.getOrDefault(emptyList())
    }

    private fun syncReceiverComponentLocked(context: Context, config: ControlConfig) {
        val appCtx = context.applicationContext ?: context
        val receiverEnabled = config.enabled && config.allowBroadcastIntents
        val component = ComponentName(appCtx.packageName, NightControlReceiver::class.java.name)
        runCatching {
            appCtx.packageManager.setComponentEnabled(component, receiverEnabled)
        }
    }
}
