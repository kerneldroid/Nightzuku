package moe.shizuku.manager.control

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.ShizukuSettings

/**
 * Authenticated BroadcastReceiver for automation tools (Tasker, MacroDroid, Automate, ADB shell).
 *
 * Disabled in `AndroidManifest.xml` by default and dynamically enabled/disabled and reloaded from
 * Nightzuku Settings -> Automation & Intents.
 *
 * Supports:
 * - Replay-protected HMAC-SHA256 signed intents (default, required unless explicitly relaxed).
 * - Scoped per-profile keys (when user explicitly disables global HMAC requirement AND creates a
 *   non-HMAC-only key for simple automation apps).
 * - Android 14+ sender package & APK signing cert verification when bound to a package.
 * - Ordered broadcast responses (`resultCode` + `resultExtras`) so callers receive structured status.
 */
class NightControlReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ControlProtocol.ACTION_CONTROL) return

        ShizukuSettings.initialize(context)
        ControlPolicyStore.initialize(context)

        val (config, clients) = ControlPolicyStore.snapshot.value

        val command = intent.getStringExtra(ControlProtocol.EXTRA_COMMAND)?.trim().orEmpty()
        val mode = ControlProtocol.normalizeMode(intent.getStringExtra(ControlProtocol.EXTRA_MODE))
        val pauseNightDog = intent.getBooleanExtra(ControlProtocol.EXTRA_PAUSE_NIGHTDOG, true)
        val keyId = intent.getStringExtra(ControlProtocol.EXTRA_KEY_ID)
        val rawKey = intent.getStringExtra(ControlProtocol.EXTRA_KEY)
        val nonce = intent.getStringExtra(ControlProtocol.EXTRA_NONCE)
        val signature = intent.getStringExtra(ControlProtocol.EXTRA_SIGNATURE)
        val timestamp = ControlProtocol.readTimestamp(intent.extras)

        val sentFromPkg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { sentFromPackage }.getOrNull()
        } else {
            null
        }
        val sentFromCert = sentFromPkg?.let { ControlCrypto.getSigningCertSha256(context, it) }

        val decision = ControlSecurityEngine.verifyIntentCall(
            config = config,
            clients = clients,
            sentFromPackage = sentFromPkg,
            sentFromCertSha256 = sentFromCert,
            command = command,
            mode = mode,
            keyId = keyId,
            rawKey = rawKey,
            timestampSec = timestamp,
            pauseNightDog = pauseNightDog,
            nonce = nonce,
            signatureHex = signature,
            enforceStrictSenderOnUnknown = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        )

        val responseBundle: Bundle = when (decision) {
            is AuthDecision.Denied -> {
                ControlPolicyStore.recordAudit(
                    context = context,
                    transport = ControlProtocol.TRANSPORT_INTENT,
                    caller = decision.callerLabel,
                    command = command,
                    ok = false,
                    code = decision.code
                )
                ControlProtocol.errorBundle(decision.code, decision.message, command)
            }

            is AuthDecision.Allowed -> {
                decision.client?.let { ControlPolicyStore.recordClientUsage(context, it.keyId) }
                val result = ControlCommandExecutor.execute(
                    context = context,
                    config = config,
                    command = command,
                    mode = mode,
                    pauseNightDog = pauseNightDog && decision.mayPauseNightDog()
                )
                ControlPolicyStore.recordAudit(
                    context = context,
                    transport = ControlProtocol.TRANSPORT_INTENT,
                    caller = decision.callerLabel,
                    command = command,
                    ok = result.getBoolean(ControlProtocol.RESP_OK, false),
                    code = result.getString(ControlProtocol.RESP_CODE, ControlProtocol.CODE_INTERNAL_ERROR)
                )
                result
            }
        }

        val ordered = isOrderedBroadcast
        val ok = responseBundle.getBoolean(ControlProtocol.RESP_OK, false)
        val respCode = responseBundle.getString(ControlProtocol.RESP_CODE)
        val pending = if (ok && respCode == ControlProtocol.CODE_STARTING) {
            runCatching { goAsync() }.getOrNull()
        } else {
            null
        }

        if (pending != null) {
            val resultCodeValue = if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED
            if (ordered) {
                pending.setResult(resultCodeValue, respCode, responseBundle)
            }
            receiverScope.launch {
                try {
                    NightzukuControlRuntime.awaitPendingOperation()
                } finally {
                    pending.finish()
                }
            }
        } else if (ordered) {
            resultCode = if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED
            resultData = respCode
            setResultExtras(responseBundle)
        }
    }

    companion object {
        private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            Log.w(AppConstants.TAG, "Unhandled error in NightControlReceiver coroutine", throwable)
        }
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    }
}
