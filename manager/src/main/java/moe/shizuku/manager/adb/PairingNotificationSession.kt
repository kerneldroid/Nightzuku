package moe.shizuku.manager.adb

/**
 * Tracks the foreground notification independently of its asynchronous pairing attempt.
 * All calls are made on the service's main thread.
 */
internal class PairingNotificationSession {
    private var attempt: Any? = null
    private var latestStartId = 0

    var discoveredEndpoint: Pair<String, Int>? = null
        private set

    fun updateDiscovery(endpoint: Pair<String, Int>) {
        discoveredEndpoint = endpoint.takeIf { it.first.isNotEmpty() && it.second in 1..65535 }
    }

    fun clearDiscovery() {
        discoveredEndpoint = null
    }

    val isWorking: Boolean
        get() = attempt != null

    fun startCommand(startId: Int) {
        latestStartId = startId
    }

    fun beginAttempt(): Any? {
        if (attempt != null) return null
        return Any().also { attempt = it }
    }

    /** Returns the service start to stop only if the completed attempt is still current. */
    fun finishAttempt(completedAttempt: Any): Int? {
        if (attempt !== completedAttempt) return null
        attempt = null
        return latestStartId
    }

    fun invalidateAttempt() {
        attempt = null
    }
}
