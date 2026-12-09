@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package moe.shizuku.manager.control

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import kerneldroid.nightzuku.util.LabelSanitizer
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.utils.Logger.LOGGER

/**
 * Interactive user-consent Activity (`kerneldroid.nightzuku.intent.action.REQUEST_CONTROL_ACCESS`)
 * allowing third-party apps to request scoped Automation & Control authorization and optionally
 * receive a one-time per-app 256-bit HMAC key.
 *
 * Caller identity is strictly resolved from the Android Activity Manager (`callingActivity` or
 * `launchedFromPackage` on API 34+) — never from untrusted Intent extras.
 */
class ControlAccessRequestActivity : AppActivity() {

    private class ObscuredTouchFilteringWindowCallback(
        val delegate: Window.Callback,
        private val isObscured: (MotionEvent) -> Boolean
    ) : Window.Callback by delegate {
        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            if (event != null && isObscured(event)) {
                LOGGER.w("Rejected obscured control consent dialog touch (flags=0x%x)", event.flags)
                return true
            }
            return delegate.dispatchTouchEvent(event)
        }
    }

    private var buttonsShownAtElapsedMs: Long = 0L

    private fun isObscuredTouch(ev: MotionEvent): Boolean {
        val partialFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        } else {
            FLAG_WINDOW_IS_PARTIALLY_OBSCURED_COMPAT
        }
        return (ev.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or partialFlag)) != 0
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev != null && isObscuredTouch(ev)) {
            LOGGER.w("Rejected obscured control consent touch (flags=0x%x)", ev.flags)
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun isPastTapGraceWindow(): Boolean {
        val shownAt = buttonsShownAtElapsedMs
        if (shownAt <= 0L) {
            LOGGER.w("Ignored premature control grant tap before dialog rendered")
            return false
        }
        val elapsed = SystemClock.elapsedRealtime() - shownAt
        if (elapsed < TAP_GRACE_WINDOW_MS) {
            LOGGER.w("Ignored premature control grant tap (%dms < %dms)", elapsed, TAP_GRACE_WINDOW_MS)
            return false
        }
        return true
    }

    @Composable
    private fun HardenDialogWindow() {
        val dialogView = LocalView.current
        val dialogWindow = generateSequence(dialogView.parent) { it.parent }
            .filterIsInstance<DialogWindowProvider>()
            .firstOrNull()
            ?.window
        SideEffect {
            dialogView.rootView.filterTouchesWhenObscured = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { dialogWindow?.setHideOverlayWindows(true) }
            }
        }
        DisposableEffect(dialogWindow) {
            if (dialogWindow != null) {
                dialogWindow.decorView.filterTouchesWhenObscured = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { dialogWindow.setHideOverlayWindows(true) }
                }
                val currentCallback = dialogWindow.callback
                if (currentCallback != null && currentCallback !is ObscuredTouchFilteringWindowCallback) {
                    val wrapped = ObscuredTouchFilteringWindowCallback(currentCallback, ::isObscuredTouch)
                    dialogWindow.callback = wrapped
                    onDispose {
                        if (dialogWindow.callback === wrapped) {
                            dialogWindow.callback = wrapped.delegate
                        }
                    }
                } else {
                    onDispose { }
                }
            } else {
                onDispose { }
            }
        }
        LaunchedEffect(Unit) {
            withFrameNanos { }
            buttonsShownAtElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { window.setHideOverlayWindows(true) }
        }
        window.decorView.filterTouchesWhenObscured = true
        buttonsShownAtElapsedMs = 0L

        ShizukuSettings.initialize(this)
        ControlPolicyStore.initialize(this)

        val callerPackage = resolveCallerPackage()
        if (callerPackage.isNullOrBlank()) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        val certSha256 = ControlCrypto.getSigningCertSha256(this, callerPackage)
        if (certSha256.isNullOrBlank()) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        val rawLabel = runCatching {
            val ai = packageManager.getApplicationInfo(callerPackage, 0)
            packageManager.getApplicationLabel(ai)
        }.getOrDefault(callerPackage)
        val appLabel = LabelSanitizer.sanitize(rawLabel, callerPackage)

        val requestedScopes = intent.getStringArrayListExtra(ControlProtocol.EXTRA_REQUEST_SCOPES)
            ?.filter { it in ControlProtocol.ALL_SCOPES }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
            ?: ControlProtocol.DEFAULT_SCOPES
        val requestedKey = intent.getBooleanExtra(ControlProtocol.EXTRA_REQUEST_KEY, false)
        val reason = sanitizeRequestReason(intent.getStringExtra(ControlProtocol.EXTRA_REQUEST_REASON))
        val shortCert = ControlCrypto.shortFingerprint(certSha256)

        setContent {
            ShizukuExpressiveTheme {
                var selectedScopes by remember { mutableStateOf(requestedScopes) }
                var issueHmacKey by remember { mutableStateOf(requestedKey) }

                AlertDialog(
                    onDismissRequest = {
                        setResult(Activity.RESULT_CANCELED)
                        finish()
                    },
                    title = {
                        HardenDialogWindow()
                        Text(stringResource(R.string.control_request_title))
                    },
                    text = {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 420.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.control_request_app_message, appLabel),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                text = "$callerPackage\nSHA-256: $shortCert",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (reason.isNotEmpty()) {
                                Text(
                                    text = reason,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = stringResource(R.string.control_scopes_label),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                ControlProtocol.ALL_SCOPES.forEach { scope ->
                                    val selected = scope in selectedScopes
                                    FilterChip(
                                        selected = selected,
                                        onClick = {
                                            selectedScopes = if (selected) {
                                                selectedScopes - scope
                                            } else {
                                                selectedScopes + scope
                                            }
                                        },
                                        label = { Text(scope) }
                                    )
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Checkbox(
                                    checked = issueHmacKey,
                                    onCheckedChange = { issueHmacKey = it }
                                )
                                Text(
                                    text = stringResource(R.string.control_request_issue_key),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                        }
                    },
                    confirmButton = {
                        Button(
                            enabled = selectedScopes.isNotEmpty(),
                            onClick = {
                                if (!isPastTapGraceWindow()) return@Button
                                if (!ControlPolicyStore.currentConfig.enabled) {
                                    ControlPolicyStore.updateConfig(this@ControlAccessRequestActivity) {
                                        it.copy(enabled = true)
                                    }
                                }
                                val issued = ControlPolicyStore.createClient(
                                    context = this@ControlAccessRequestActivity,
                                    label = appLabel,
                                    packageName = callerPackage,
                                    certSha256 = certSha256,
                                    scopes = selectedScopes,
                                    issueSecret = issueHmacKey,
                                    hmacOnly = true,
                                    providerAllowed = true,
                                    intentAllowed = issueHmacKey
                                )
                                val resultIntent = Intent().apply {
                                    putExtra(ControlProtocol.RESULT_GRANTED, true)
                                    putExtra(ControlProtocol.EXTRA_KEY_ID, issued.client.keyId)
                                    putStringArrayListExtra(
                                        ControlProtocol.RESP_SCOPES,
                                        ArrayList(issued.client.scopes)
                                    )
                                    putExtra(
                                        ControlProtocol.RESULT_PROVIDER_AUTHORITY,
                                        ControlProtocol.PROVIDER_AUTHORITY
                                    )
                                    putExtra(
                                        ControlProtocol.RESULT_ACTION_CONTROL,
                                        ControlProtocol.ACTION_CONTROL
                                    )
                                    if (issued.rawSecret != null) {
                                        putExtra(ControlProtocol.RESULT_CLIENT_KEY, issued.rawSecret)
                                    }
                                }
                                setResult(Activity.RESULT_OK, resultIntent)
                                finish()
                            }
                        ) {
                            Text(stringResource(R.string.control_request_allow))
                        }
                    },
                    dismissButton = {
                        OutlinedButton(
                            onClick = {
                                setResult(Activity.RESULT_CANCELED)
                                finish()
                            }
                        ) {
                            Text(stringResource(android.R.string.cancel))
                        }
                    }
                )
            }
        }
    }

    private fun resolveCallerPackage(): String? {
        callingActivity?.packageName?.takeIf { it.isNotBlank() }?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { launchedFromPackage }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    companion object {
        private const val TAP_GRACE_WINDOW_MS = 400L
        private const val FLAG_WINDOW_IS_PARTIALLY_OBSCURED_COMPAT = 0x2

        internal fun sanitizeRequestReason(rawReason: CharSequence?): String =
            LabelSanitizer.sanitize(
                rawReason,
                fallback = "",
                maxCodePoints = LabelSanitizer.DEFAULT_MAX_CODE_POINTS
            )
    }
}
