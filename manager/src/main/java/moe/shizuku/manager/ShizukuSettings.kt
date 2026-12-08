package moe.shizuku.manager

import android.app.ActivityThread
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.IntDef
import androidx.appcompat.app.AppCompatDelegate
import java.util.Locale
import moe.shizuku.manager.utils.EmptySharedPreferencesImpl
import moe.shizuku.manager.utils.EnvironmentUtils

object ShizukuSettings {

    const val NAME = "settings"
    const val NIGHT_MODE = "night_mode"
    const val LANGUAGE = "language"
    const val KEEP_START_ON_BOOT = "start_on_boot"
    private const val LAST_BOOT_COUNT = "last_boot_count"
    private const val LAST_BOOT_START_SENT_COUNT = "last_boot_start_sent_count"
    private const val BOOT_DISCOVERY_TIMEOUT_SECONDS = "boot_discovery_timeout_seconds"
    private const val BOOT_MAX_RETRIES = "boot_max_retries"
    private const val BOOT_FALLBACK_NOTIFICATION = "boot_fallback_notification"
    private const val ADB_TCP_MODE_ENABLED = "adb_tcp_mode_enabled"
    private const val ADB_TCP_PORT = "adb_tcp_port"
    private const val ADB_DISABLE_WIFI_AFTER_START = "adb_disable_wifi_after_start"
    private const val ADB_DISABLE_USB_ON_STOP = "adb_disable_usb_on_stop"
    private const val DEVICE_ADMIN_RECEIVER_ENABLED = "device_admin_receiver_enabled"
    const val DEFAULT_BOOT_DISCOVERY_TIMEOUT_SECONDS = 25
    const val DEFAULT_BOOT_MAX_RETRIES = 4
    const val DEFAULT_ADB_TCP_PORT = 5555
    const val MIN_ADB_TCP_PORT = 1024
    const val MAX_ADB_TCP_PORT = 65535
    private const val STUB_NOTICE_COUNT = "stub_notice_count"
    private const val STUB_NOTICE_DONE = "stub_notice_done"
    private const val STUB_NOTICE_LIMIT = 2

    private var sPreferences: SharedPreferences? = null

    /**
     * Returns true while the Shizuku-stub notice should still be displayed. The notice is
     * shown at most [STUB_NOTICE_LIMIT] times; the done flag is persisted with the last show.
     */
    @JvmStatic
    fun consumeStubNotice(): Boolean {
        val prefs = getPreferences()
        if (prefs.getBoolean(STUB_NOTICE_DONE, false)) {
            return false
        }
        val shown = prefs.getInt(STUB_NOTICE_COUNT, 0)
        if (shown >= STUB_NOTICE_LIMIT) {
            prefs.edit().putBoolean(STUB_NOTICE_DONE, true).apply()
            return false
        }
        val next = shown + 1
        prefs.edit()
            .putInt(STUB_NOTICE_COUNT, next)
            .putBoolean(STUB_NOTICE_DONE, next >= STUB_NOTICE_LIMIT)
            .apply()
        return true
    }

    @JvmStatic
    fun getPreferences(): SharedPreferences {
        return sPreferences!!
    }

    private fun getSettingsStorageContext(context: Context): Context {
        val storageContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.createDeviceProtectedStorageContext()
        } else {
            context
        }

        return object : ContextWrapper(storageContext) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                return try {
                    super.getSharedPreferences(name, mode)
                } catch (e: IllegalStateException) {
                    EmptySharedPreferencesImpl()
                }
            }
        }
    }

    @JvmStatic
    fun initialize(context: Context) {
        if (sPreferences == null) {
            sPreferences = getSettingsStorageContext(context)
                .getSharedPreferences(NAME, Context.MODE_PRIVATE)
        }
    }

    @IntDef(value = [LaunchMethod.UNKNOWN, LaunchMethod.ROOT, LaunchMethod.ADB])
    @Retention(AnnotationRetention.SOURCE)
    annotation class LaunchMethod {
        companion object {
            const val UNKNOWN = -1
            const val ROOT = 0
            const val ADB = 1
        }
    }

    @JvmStatic
    @LaunchMethod
    fun getLastLaunchMode(): Int {
        return getPreferences().getInt("mode", LaunchMethod.UNKNOWN)
    }

    @JvmStatic
    fun setLastLaunchMode(@LaunchMethod method: Int) {
        getPreferences().edit().putInt("mode", method).apply()
    }

    @JvmStatic
    fun isStartOnBootEnabled(): Boolean {
        return getPreferences().getBoolean(KEEP_START_ON_BOOT, true)
    }

    @JvmStatic
    fun setStartOnBootEnabled(enabled: Boolean) {
        getPreferences().edit().putBoolean(KEEP_START_ON_BOOT, enabled).apply()
    }

    @JvmStatic
    fun getLastHandledBootCount(): Int {
        return getPreferences().getInt(LAST_BOOT_COUNT, -1)
    }

    @JvmStatic
    fun setLastHandledBootCount(bootCount: Int) {
        getPreferences().edit().putInt(LAST_BOOT_COUNT, bootCount).apply()
    }

    @JvmStatic
    fun getLastBootStartSentCount(): Int {
        return getPreferences().getInt(LAST_BOOT_START_SENT_COUNT, -1)
    }

    @JvmStatic
    fun setLastBootStartSentCount(bootCount: Int) {
        getPreferences().edit().putInt(LAST_BOOT_START_SENT_COUNT, bootCount).commit()
    }

    @JvmStatic
    @LaunchMethod
    fun resolveBootLaunchMethod(isRooted: Boolean): Int {
        if (!isRooted) {
            return LaunchMethod.ADB
        }
        return when (getLastLaunchMode()) {
            LaunchMethod.ROOT -> LaunchMethod.ROOT
            else -> LaunchMethod.ADB
        }
    }

    @JvmStatic
    fun getBootDiscoveryTimeoutSeconds(): Int {
        return getPreferences()
            .getInt(BOOT_DISCOVERY_TIMEOUT_SECONDS, DEFAULT_BOOT_DISCOVERY_TIMEOUT_SECONDS)
            .coerceIn(10, 120)
    }

    @JvmStatic
    fun setBootDiscoveryTimeoutSeconds(seconds: Int) {
        getPreferences().edit()
            .putInt(BOOT_DISCOVERY_TIMEOUT_SECONDS, seconds.coerceIn(10, 120))
            .apply()
    }

    @JvmStatic
    fun getBootMaxRetries(): Int {
        return getPreferences()
            .getInt(BOOT_MAX_RETRIES, DEFAULT_BOOT_MAX_RETRIES)
            .coerceIn(1, 10)
    }

    @JvmStatic
    fun setBootMaxRetries(retries: Int) {
        getPreferences().edit()
            .putInt(BOOT_MAX_RETRIES, retries.coerceIn(1, 10))
            .apply()
    }

    @JvmStatic
    fun isBootFallbackNotificationEnabled(): Boolean {
        return getPreferences().getBoolean(BOOT_FALLBACK_NOTIFICATION, true)
    }

    @JvmStatic
    fun setBootFallbackNotificationEnabled(enabled: Boolean) {
        getPreferences().edit().putBoolean(BOOT_FALLBACK_NOTIFICATION, enabled).apply()
    }

    @JvmStatic
    fun isAdbTcpModeEnabled(): Boolean {
        if (!EnvironmentUtils.supportsLegacyAdbTcp()) return false
        return getPreferences().getBoolean(ADB_TCP_MODE_ENABLED, false)
    }

    @JvmStatic
    fun setAdbTcpModeEnabled(enabled: Boolean) {
        getPreferences().edit().putBoolean(ADB_TCP_MODE_ENABLED, enabled).apply()
    }

    @JvmStatic
    fun getAdbTcpPort(): Int {
        return getPreferences()
            .getInt(ADB_TCP_PORT, DEFAULT_ADB_TCP_PORT)
            .coerceIn(MIN_ADB_TCP_PORT, MAX_ADB_TCP_PORT)
    }

    @JvmStatic
    fun setAdbTcpPort(port: Int) {
        getPreferences().edit()
            .putInt(ADB_TCP_PORT, port.coerceIn(MIN_ADB_TCP_PORT, MAX_ADB_TCP_PORT))
            .apply()
    }

    @JvmStatic
    fun isDisableWifiAdbAfterStartEnabled(): Boolean {
        return getPreferences().getBoolean(ADB_DISABLE_WIFI_AFTER_START, false)
    }

    @JvmStatic
    fun setDisableWifiAdbAfterStartEnabled(enabled: Boolean) {
        getPreferences().edit().putBoolean(ADB_DISABLE_WIFI_AFTER_START, enabled).apply()
    }

    @JvmStatic
    fun isDisableUsbAdbOnStopEnabled(): Boolean {
        return getPreferences().getBoolean(ADB_DISABLE_USB_ON_STOP, false)
    }

    @JvmStatic
    fun setDisableUsbAdbOnStopEnabled(enabled: Boolean) {
        getPreferences().edit().putBoolean(ADB_DISABLE_USB_ON_STOP, enabled).apply()
    }

    @JvmStatic
    fun isDeviceAdminReceiverEnabled(): Boolean {
        return getPreferences().getBoolean(DEVICE_ADMIN_RECEIVER_ENABLED, false)
    }

    @JvmStatic
    fun setDeviceAdminReceiverEnabled(enabled: Boolean) {
        getPreferences().edit().putBoolean(DEVICE_ADMIN_RECEIVER_ENABLED, enabled).apply()
    }

    @JvmStatic
    @AppCompatDelegate.NightMode
    fun getNightMode(): Int {
        var defValue = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        if (EnvironmentUtils.isWatch(ActivityThread.currentActivityThread().application)) {
            defValue = AppCompatDelegate.MODE_NIGHT_YES
        }
        return getPreferences().getInt(NIGHT_MODE, defValue)
    }

    @JvmStatic
    fun getLocale(): Locale {
        val tag = getPreferences().getString(LANGUAGE, null)
        if (tag.isNullOrEmpty() || "SYSTEM" == tag) {
            return Locale.getDefault()
        }
        return Locale.forLanguageTag(tag)
    }
}
