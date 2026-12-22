package moe.shizuku.manager.starter

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal const val STARTER_CONFIRMATION_TIMEOUT_MS = 15_000L
private const val STARTER_CONFIRMATION_POLL_MS = 250L

// A successful command confirms the launcher exited, not that the manager received a live service.
internal suspend fun awaitStarterConfirmation(
    timeoutMs: Long = STARTER_CONFIRMATION_TIMEOUT_MS,
    isServiceAlive: () -> Boolean
): Boolean {
    return withTimeoutOrNull(timeoutMs) {
        while (!isServiceAlive()) delay(STARTER_CONFIRMATION_POLL_MS)
        true
    } ?: isServiceAlive()
}
