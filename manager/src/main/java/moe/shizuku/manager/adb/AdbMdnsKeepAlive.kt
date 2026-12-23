package moe.shizuku.manager.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Keeps a passive `_adb-tls-connect._tcp` NSD listener alive briefly after successful wireless
 * pairing on Android 12–13 (API 31–33).
 *
 * On API 31–33, `NsdService` tears down `mdnsd` ~10 s after the last NSD listener closes, dropping
 * the connect-service announcement before the user taps Start. Holding a passive discovery
 * registration (without calling `resolveService`) prevents premature teardown.
 */
object AdbMdnsKeepAlive {

    private const val TAG = "AdbMdnsKeepAlive"
    private const val KEEP_ALIVE_MS = 4 * 60_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeNsdManager: NsdManager? = null
    private var activeListener: NsdManager.DiscoveryListener? = null
    private val stopRunnable = Runnable { stop() }

    @JvmStatic
    fun startAfterPairing(context: Context) {
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.S..Build.VERSION_CODES.TIRAMISU) {
            return
        }
        val appContext = context.applicationContext ?: context
        mainHandler.post {
            startOnMain(appContext)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun startOnMain(appContext: Context) {
        stopOnMain()
        val nsdManager = appContext.getSystemService(NsdManager::class.java) ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.d(TAG, "Keep-alive discovery start failed: $errorCode")
                mainHandler.post {
                    if (activeListener === this) {
                        activeListener = null
                        activeNsdManager = null
                        mainHandler.removeCallbacks(stopRunnable)
                    }
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
            override fun onDiscoveryStarted(serviceType: String?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo?) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo?) = Unit
        }
        activeNsdManager = nsdManager
        activeListener = listener
        try {
            nsdManager.discoverServices(AdbMdns.TLS_CONNECT, NsdManager.PROTOCOL_DNS_SD, listener)
            mainHandler.postDelayed(stopRunnable, KEEP_ALIVE_MS)
        } catch (t: Throwable) {
            Log.d(TAG, "Failed to start mdnsd keep-alive listener", t)
            activeListener = null
            activeNsdManager = null
        }
    }

    @JvmStatic
    fun stop() {
        mainHandler.post { stopOnMain() }
    }

    private fun stopOnMain() {
        mainHandler.removeCallbacks(stopRunnable)
        val listener = activeListener ?: return
        val nsdManager = activeNsdManager
        activeListener = null
        activeNsdManager = null
        runCatching {
            nsdManager?.stopServiceDiscovery(listener)
        }
    }
}
