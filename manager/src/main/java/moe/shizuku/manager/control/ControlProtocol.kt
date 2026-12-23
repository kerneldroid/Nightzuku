package moe.shizuku.manager.control

import android.os.Bundle

/**
 * Public contract for Nightzuku's authenticated Automation & Control plane.
 *
 * Supports two transports:
 * 1. [PROVIDER_AUTHORITY] (`ContentProvider.call`) — kernel-verified caller UID + APK signing
 *    certificate pinning + optional single-use challenge-response HMAC + structured [Bundle] replies.
 * 2. [ACTION_CONTROL] (`BroadcastReceiver`) — replay-protected HMAC-SHA256 signed broadcasts or
 *    explicitly opted-in per-profile scoped keys with rate-limiting and optional Android 14+
 *    sender identity verification.
 *
 * Third-party apps can request user-approved grants and optional per-app HMAC keys via
 * [ACTION_REQUEST_ACCESS].
 */
object ControlProtocol {

    const val PROVIDER_AUTHORITY = "kerneldroid.nightzuku.control"
    const val ACTION_CONTROL = "kerneldroid.nightzuku.action.CONTROL"
    const val ACTION_REQUEST_ACCESS = "kerneldroid.nightzuku.intent.action.REQUEST_CONTROL_ACCESS"

    // ContentProvider.call() methods
    const val METHOD_DESCRIBE = "describe"
    const val METHOD_CHALLENGE = "challenge"
    const val METHOD_EXECUTE = "execute"
    const val METHOD_STATUS = "status"

    // Commands
    const val CMD_START = "start"
    const val CMD_STOP = "stop"
    const val CMD_RESTART = "restart"
    const val CMD_TOGGLE = "toggle"
    const val CMD_STATUS = "status"
    const val CMD_NIGHTDOG_ENABLE = "nightdog_enable"
    const val CMD_NIGHTDOG_DISABLE = "nightdog_disable"

    val ALL_COMMANDS: Set<String> = setOf(
        CMD_START,
        CMD_STOP,
        CMD_RESTART,
        CMD_TOGGLE,
        CMD_STATUS,
        CMD_NIGHTDOG_ENABLE,
        CMD_NIGHTDOG_DISABLE
    )

    // Scopes
    const val SCOPE_START = "start"
    const val SCOPE_STOP = "stop"
    const val SCOPE_RESTART = "restart"
    const val SCOPE_STATUS = "status"
    const val SCOPE_NIGHTDOG = "nightdog"

    val ALL_SCOPES: List<String> = listOf(
        SCOPE_START,
        SCOPE_STOP,
        SCOPE_RESTART,
        SCOPE_STATUS,
        SCOPE_NIGHTDOG
    )

    val DEFAULT_SCOPES: Set<String> = setOf(
        SCOPE_START,
        SCOPE_STOP,
        SCOPE_STATUS
    )

    // Launch modes for start/restart/toggle
    const val MODE_AUTO = "auto"
    const val MODE_ROOT = "root"
    const val MODE_ADB = "adb"

    // Request extras (Intent & Provider Bundle)
    const val EXTRA_COMMAND = "command"
    const val EXTRA_MODE = "mode"
    const val EXTRA_PAUSE_NIGHTDOG = "pause_nightdog"
    const val EXTRA_KEY_ID = "key_id"
    const val EXTRA_KEY = "key"
    const val EXTRA_TIMESTAMP = "timestamp"
    const val EXTRA_NONCE = "nonce"
    const val EXTRA_SIGNATURE = "signature"

    // Access request Activity extras & result keys
    const val EXTRA_REQUEST_SCOPES = "scopes"
    const val EXTRA_REQUEST_KEY = "request_key"
    const val EXTRA_REQUEST_REASON = "reason"
    const val RESULT_GRANTED = "granted"
    const val RESULT_CLIENT_KEY = "client_key"
    const val RESULT_PROVIDER_AUTHORITY = "provider_authority"
    const val RESULT_ACTION_CONTROL = "action_control"

    // Response Bundle / Ordered Broadcast extras
    const val RESP_OK = "ok"
    const val RESP_CODE = "code"
    const val RESP_MESSAGE = "message"
    const val RESP_COMMAND = "command"
    const val RESP_RUNNING = "running"
    const val RESP_UID = "uid"
    const val RESP_VERSION = "version"
    const val RESP_OFFLINE_PHASE = "offline_phase"
    const val RESP_NIGHTDOG_ENABLED = "nightdog_enabled"
    const val RESP_TIMESTAMP = "timestamp"
    const val RESP_NONCE = "nonce"
    const val RESP_EXPIRES_AT = "expires_at"
    const val RESP_AUTHORIZED = "authorized"
    const val RESP_CONTROL_ENABLED = "control_enabled"
    const val RESP_REQUIRE_HMAC = "require_hmac"
    const val RESP_SCOPES = "scopes"

    // Transport labels for audit log
    const val TRANSPORT_PROVIDER = "PROVIDER"
    const val TRANSPORT_INTENT = "INTENT"

    // Status / Error codes
    const val CODE_OK = "OK"
    const val CODE_STARTING = "STARTING"
    const val CODE_ALREADY_RUNNING = "ALREADY_RUNNING"
    const val CODE_ALREADY_STOPPED = "ALREADY_STOPPED"
    const val CODE_DISABLED = "DISABLED"
    const val CODE_INTENTS_DISABLED = "INTENTS_DISABLED"
    const val CODE_UNAUTHORIZED = "UNAUTHORIZED"
    const val CODE_KEY_NOT_FOUND = "KEY_NOT_FOUND"
    const val CODE_KEY_DISABLED = "KEY_DISABLED"
    const val CODE_SIGNATURE_MISMATCH = "SIGNATURE_MISMATCH"
    const val CODE_PACKAGE_MISMATCH = "PACKAGE_MISMATCH"
    const val CODE_INVALID_SIGNATURE = "INVALID_SIGNATURE"
    const val CODE_INVALID_CHALLENGE = "INVALID_CHALLENGE"
    const val CODE_REPLAY_DETECTED = "REPLAY_DETECTED"
    const val CODE_TIMESTAMP_SKEW = "TIMESTAMP_SKEW"
    const val CODE_HMAC_REQUIRED = "HMAC_REQUIRED"
    const val CODE_SCOPE_DENIED = "SCOPE_DENIED"
    const val CODE_RATE_LIMITED = "RATE_LIMITED"
    const val CODE_INVALID_COMMAND = "INVALID_COMMAND"
    const val CODE_ROOT_UNAVAILABLE = "ROOT_UNAVAILABLE"
    const val CODE_INTERNAL_ERROR = "INTERNAL_ERROR"

    fun requiredScopesFor(command: String): Set<String>? = when (command.lowercase()) {
        CMD_START -> setOf(SCOPE_START)
        CMD_STOP -> setOf(SCOPE_STOP)
        CMD_RESTART -> setOf(SCOPE_RESTART)
        CMD_TOGGLE -> setOf(SCOPE_START, SCOPE_STOP)
        CMD_STATUS -> setOf(SCOPE_STATUS)
        CMD_NIGHTDOG_ENABLE, CMD_NIGHTDOG_DISABLE -> setOf(SCOPE_NIGHTDOG)
        else -> null
    }

    internal fun canPauseNightDog(command: String): Boolean = when (command) {
        CMD_STOP, CMD_RESTART, CMD_TOGGLE -> true
        else -> false
    }

    fun normalizeMode(mode: String?): String = when (mode?.trim()?.lowercase()) {
        MODE_ROOT -> MODE_ROOT
        MODE_ADB -> MODE_ADB
        else -> MODE_AUTO
    }

    fun errorBundle(code: String, message: String, command: String = ""): Bundle = Bundle().apply {
        putBoolean(RESP_OK, false)
        putString(RESP_CODE, code)
        putString(RESP_MESSAGE, message)
        if (command.isNotEmpty()) {
            putString(RESP_COMMAND, command.take(128))
        }
        putLong(RESP_TIMESTAMP, System.currentTimeMillis() / 1000L)
    }

    /**
     * Reads [EXTRA_TIMESTAMP] accepting `Long`, `Int`, or numeric `String` without using the
     * deprecated untyped `Bundle.get(String)`.
     */
    internal fun readTimestamp(extras: Bundle?): Long? {
        if (extras == null || !extras.containsKey(EXTRA_TIMESTAMP)) return null
        val sentinel = Long.MIN_VALUE
        val asLong = extras.getLong(EXTRA_TIMESTAMP, sentinel)
        if (asLong != sentinel) return asLong
        val intSentinel = Int.MIN_VALUE
        val asInt = extras.getInt(EXTRA_TIMESTAMP, intSentinel)
        if (asInt != intSentinel) return asInt.toLong()
        return extras.getString(EXTRA_TIMESTAMP)?.trim()?.toLongOrNull()
    }
}
