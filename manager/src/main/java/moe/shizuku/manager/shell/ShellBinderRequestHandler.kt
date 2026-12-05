package moe.shizuku.manager.shell

import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Parcel
import androidx.annotation.VisibleForTesting
import moe.shizuku.manager.settings.SecurityPolicyClient
import moe.shizuku.manager.settings.SecurityPolicyState
import moe.shizuku.manager.utils.Logger.LOGGER
import rikka.shizuku.Shizuku

object ShellBinderRequestHandler {

    const val ACTION_REQUEST_BINDER_NIGHT = "kerneldroid.nightzuku.intent.action.REQUEST_BINDER"
    const val ACTION_REQUEST_BINDER_LEGACY = "rikka.shizuku.intent.action.REQUEST_BINDER"

    @VisibleForTesting
    internal var binderProvider: () -> IBinder? = { Shizuku.getBinder() }

    @VisibleForTesting
    internal var policyProvider: () -> SecurityPolicyState? = { SecurityPolicyClient.getSecurityPolicy() }

    @VisibleForTesting
    internal fun resetProvidersForTest() {
        binderProvider = { Shizuku.getBinder() }
        policyProvider = { SecurityPolicyClient.getSecurityPolicy() }
    }

    fun isSupportedAction(action: String?): Boolean {
        return action == ACTION_REQUEST_BINDER_NIGHT || action == ACTION_REQUEST_BINDER_LEGACY
    }

    fun shouldBlockBinderRequest(hasBinder: Boolean, policy: SecurityPolicyState?): Boolean {
        if (!hasBinder) {
            return false
        }
        if (policy == null) {
            return true
        }
        return policy.accessPaused ||
            !policy.allowLegacyWire ||
            policy.binderDeliveryMode == SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY
    }

    fun handleRequest(context: Context, intent: Intent): Boolean {
        if (!isSupportedAction(intent.action)) {
            return false
        }

        val binder = intent.getBundleExtra("data")?.getBinder("binder") ?: return false

        val shizukuBinder = binderProvider()
        if (shizukuBinder == null) {
            LOGGER.w("Binder not received or Nightzuku service not running")
        }

        val policy = if (shizukuBinder != null) {
            try {
                policyProvider()
            } catch (e: Throwable) {
                LOGGER.w("Failed to query security policy for shell binder request; failing closed", e)
                null
            }
        } else {
            null
        }
        val blockedByPolicy = shouldBlockBinderRequest(shizukuBinder != null, policy)
        val binderToSend = if (blockedByPolicy) {
            if (policy == null) {
                LOGGER.w("Blocked shell binder request because security policy is unavailable (fail-closed)")
            } else {
                LOGGER.w(
                    "Blocked shell binder request by security policy (paused=%s, legacyWire=%s, deliveryMode=%d)",
                    policy.accessPaused,
                    policy.allowLegacyWire,
                    policy.binderDeliveryMode
                )
            }
            null
        } else {
            shizukuBinder
        }

        val data = Parcel.obtain()
        return try {
            data.writeStrongBinder(binderToSend)
            data.writeString(context.applicationInfo.sourceDir)
            binder.transact(1, data, null, IBinder.FLAG_ONEWAY)
            !blockedByPolicy
        } catch (e: Throwable) {
            LOGGER.w("Failed to reply to shell binder request", e)
            false
        } finally {
            data.recycle()
        }
    }
}
