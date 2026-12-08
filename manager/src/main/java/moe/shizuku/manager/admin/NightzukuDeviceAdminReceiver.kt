package moe.shizuku.manager.admin

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import moe.shizuku.manager.AppConstants

/**
 * Legacy recovery `DeviceAdminReceiver` retained solely so devices already provisioned as Device
 * Owner, Profile Owner, or Device Admin on `r66` can upgrade in place and revoke or transfer
 * ownership safely.
 *
 * Hidden from Android Settings (`android:visible="false"`) and unconditionally disabled at runtime
 * on all normal devices via [DeviceAdminRecovery.reconcileReceiverState].
 */
class NightzukuDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        Log.i(AppConstants.TAG, "NightzukuDeviceAdminReceiver enabled")
        DeviceAdminRecovery.refreshStatus(context)
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence? {
        Log.i(AppConstants.TAG, "NightzukuDeviceAdminReceiver disable requested")
        return null
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        Log.i(AppConstants.TAG, "NightzukuDeviceAdminReceiver disabled")
        DeviceAdminRecovery.onAdminDisabled(context)
    }

    companion object {
        @JvmStatic
        fun getComponentName(context: Context): ComponentName =
            ComponentName(context.applicationContext ?: context, NightzukuDeviceAdminReceiver::class.java)
    }
}
