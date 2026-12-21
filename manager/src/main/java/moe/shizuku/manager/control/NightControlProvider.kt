package moe.shizuku.manager.control

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import moe.shizuku.manager.ShizukuSettings

/**
 * Kernel-authenticated ContentProvider control plane (`content://kerneldroid.nightzuku.control`).
 *
 * Unlike exported BroadcastReceivers where caller identity cannot be reliably enforced,
 * `ContentProvider.call()` runs over Binder so [Binder.getCallingUid] and [callingPackage]
 * (cross-checked against `PackageManager.getPackagesForUid`) are enforced by the Android kernel,
 * combined with APK signing certificate SHA-256 pinning and optional single-use challenge-response
 * HMAC-SHA256 signatures.
 */
class NightControlProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        context?.let {
            ShizukuSettings.initialize(it)
            ControlPolicyStore.initialize(it)
        }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return ControlProtocol.errorBundle(
            ControlProtocol.CODE_INTERNAL_ERROR,
            "Provider context unavailable"
        )
        ShizukuSettings.initialize(ctx)
        ControlPolicyStore.initialize(ctx)

        val callingUid = Binder.getCallingUid()
        val verifiedPkg = resolveVerifiedCallingPackage(ctx, callingUid, callingPackage)
        val callerCert = verifiedPkg?.let { ControlCrypto.getSigningCertSha256(ctx, it) }
        val (config, clients) = ControlPolicyStore.snapshot.value

        return when (method) {
            ControlProtocol.METHOD_DESCRIBE -> handleDescribe(config, clients, callingUid, verifiedPkg, callerCert)
            ControlProtocol.METHOD_CHALLENGE -> handleChallenge(config, callingUid, verifiedPkg)
            ControlProtocol.METHOD_STATUS -> handleExecute(
                ctx = ctx,
                config = config,
                clients = clients,
                callingUid = callingUid,
                verifiedPkg = verifiedPkg,
                callerCert = callerCert,
                command = ControlProtocol.CMD_STATUS,
                extras = extras
            )
            ControlProtocol.METHOD_EXECUTE -> {
                val cmd = extras?.getString(ControlProtocol.EXTRA_COMMAND)
                    ?: arg
                    ?: ""
                handleExecute(
                    ctx = ctx,
                    config = config,
                    clients = clients,
                    callingUid = callingUid,
                    verifiedPkg = verifiedPkg,
                    callerCert = callerCert,
                    command = cmd,
                    extras = extras
                )
            }
            else -> ControlProtocol.errorBundle(
                ControlProtocol.CODE_INVALID_COMMAND,
                "Unsupported provider method"
            )
        }
    }

    private fun handleDescribe(
        config: ControlConfig,
        clients: List<ControlClient>,
        callingUid: Int,
        verifiedPkg: String?,
        callerCert: String?
    ): Bundle {
        val isPrivileged = callingUid == Process.myUid() || callingUid == 0 || callingUid == 2000
        val client = if (!verifiedPkg.isNullOrBlank()) {
            clients.firstOrNull { it.packageName == verifiedPkg }
        } else {
            null
        }
        val certMatches = ControlCrypto.constantTimeEquals(client?.certSha256, callerCert)
        val authorized = isPrivileged || (client != null && client.enabled && client.providerAllowed && certMatches)
        val scopes = when {
            isPrivileged -> ArrayList(ControlProtocol.ALL_SCOPES)
            authorized && client != null -> ArrayList(client.scopes)
            else -> ArrayList()
        }

        return Bundle().apply {
            putBoolean(ControlProtocol.RESP_OK, true)
            putString(ControlProtocol.RESP_CODE, ControlProtocol.CODE_OK)
            putBoolean(ControlProtocol.RESP_CONTROL_ENABLED, config.enabled)
            putBoolean(ControlProtocol.RESP_REQUIRE_HMAC, config.requireHmacForIntents)
            putBoolean(ControlProtocol.RESP_AUTHORIZED, authorized)
            putStringArrayList(ControlProtocol.RESP_SCOPES, scopes)
            if (authorized && client != null) {
                putString(ControlProtocol.EXTRA_KEY_ID, client.keyId)
            }
            putLong(ControlProtocol.RESP_TIMESTAMP, System.currentTimeMillis() / 1000L)
        }
    }

    private fun handleChallenge(
        config: ControlConfig,
        callingUid: Int,
        verifiedPkg: String?
    ): Bundle {
        if (!config.enabled) {
            return ControlProtocol.errorBundle(
                ControlProtocol.CODE_DISABLED,
                "Automation & Control is disabled in Nightzuku settings"
            )
        }
        val bucketKey = verifiedPkg ?: "uid:$callingUid"
        if (ControlSecurityEngine.isBucketLocked(bucketKey)) {
            return ControlProtocol.errorBundle(
                ControlProtocol.CODE_RATE_LIMITED,
                "Too many failed authentication attempts; temporarily locked"
            )
        }
        val challenge = ControlSecurityEngine.issueChallenge(bucketKey)
            ?: return ControlProtocol.errorBundle(
                ControlProtocol.CODE_RATE_LIMITED,
                "Too many pending challenges; try again shortly"
            )
        return Bundle().apply {
            putBoolean(ControlProtocol.RESP_OK, true)
            putString(ControlProtocol.RESP_CODE, ControlProtocol.CODE_OK)
            putString(ControlProtocol.RESP_NONCE, challenge.nonce)
            putLong(ControlProtocol.RESP_EXPIRES_AT, challenge.expiresAtMs / 1000L)
            putLong(ControlProtocol.RESP_TIMESTAMP, System.currentTimeMillis() / 1000L)
        }
    }

    private fun handleExecute(
        ctx: Context,
        config: ControlConfig,
        clients: List<ControlClient>,
        callingUid: Int,
        verifiedPkg: String?,
        callerCert: String?,
        command: String,
        extras: Bundle?
    ): Bundle {
        val mode = ControlProtocol.normalizeMode(extras?.getString(ControlProtocol.EXTRA_MODE))
        val pauseNightDog = extras?.getBoolean(ControlProtocol.EXTRA_PAUSE_NIGHTDOG, true) ?: true
        val keyId = extras?.getString(ControlProtocol.EXTRA_KEY_ID)
        val nonce = extras?.getString(ControlProtocol.EXTRA_NONCE)
        val signature = extras?.getString(ControlProtocol.EXTRA_SIGNATURE)
        val timestamp = readTimestamp(extras)

        val decision = ControlSecurityEngine.verifyProviderCall(
            config = config,
            clients = clients,
            callingUid = callingUid,
            callingPackage = verifiedPkg,
            callerCertSha256 = callerCert,
            command = command,
            mode = mode,
            keyId = keyId,
            nonce = nonce,
            timestampSec = timestamp,
            pauseNightDog = pauseNightDog,
            signatureHex = signature
        )

        return when (decision) {
            is AuthDecision.Denied -> {
                ControlPolicyStore.recordAudit(
                    context = ctx,
                    transport = ControlProtocol.TRANSPORT_PROVIDER,
                    caller = decision.callerLabel,
                    command = command,
                    ok = false,
                    code = decision.code
                )
                ControlProtocol.errorBundle(decision.code, decision.message, command)
            }

            is AuthDecision.Allowed -> {
                decision.client?.let { ControlPolicyStore.recordClientUsage(ctx, it.keyId) }
                val result = ControlCommandExecutor.execute(
                    context = ctx,
                    config = config,
                    command = command,
                    mode = mode,
                    pauseNightDog = pauseNightDog && decision.mayPauseNightDog()
                )
                ControlPolicyStore.recordAudit(
                    context = ctx,
                    transport = ControlProtocol.TRANSPORT_PROVIDER,
                    caller = decision.callerLabel,
                    command = command,
                    ok = result.getBoolean(ControlProtocol.RESP_OK, false),
                    code = result.getString(ControlProtocol.RESP_CODE, ControlProtocol.CODE_INTERNAL_ERROR)
                )
                result
            }
        }
    }

    private fun resolveVerifiedCallingPackage(
        context: Context,
        callingUid: Int,
        reportedPackage: String?
    ): String? {
        val uidPackages = runCatching {
            context.packageManager.getPackagesForUid(callingUid)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        if (!reportedPackage.isNullOrBlank() && uidPackages.contains(reportedPackage)) {
            return reportedPackage
        }
        return if (uidPackages.size == 1) uidPackages[0] else null
    }

    private fun readTimestamp(extras: Bundle?): Long? {
        if (extras == null || !extras.containsKey(ControlProtocol.EXTRA_TIMESTAMP)) return null
        val raw = extras.get(ControlProtocol.EXTRA_TIMESTAMP)
        return when (raw) {
            is Long -> raw
            is Int -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
