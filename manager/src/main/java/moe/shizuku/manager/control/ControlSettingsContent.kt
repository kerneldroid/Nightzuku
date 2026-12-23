@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package moe.shizuku.manager.control

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.SettingsItem
import moe.shizuku.manager.ui.compose.SettingsSection
import moe.shizuku.manager.ui.compose.SettingsSwitchItem
import moe.shizuku.manager.ui.compose.ShizukuIcon

@Composable
fun ControlSettingsContent() {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ControlPolicyStore.initialize(context)
    }

    val snapshot by ControlPolicyStore.snapshot.collectAsState()
    val config = snapshot.config
    val clients = snapshot.clients
    val auditLog = snapshot.auditLog

    val dialogs = remember { ControlDialogs() }

    val activeCount = clients.count { it.enabled }
    val masterSummary = if (config.enabled) {
        stringResource(R.string.settings_automation_status_on, activeCount, snapshot.reloadGeneration)
    } else {
        stringResource(R.string.settings_automation_status_off)
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SettingsSwitchItem(
            index = 0,
            count = 1,
            icon = R.drawable.ic_terminal_24,
            title = stringResource(R.string.settings_automation),
            summary = masterSummary,
            checked = config.enabled,
            onCheckedChange = { enabled ->
                ControlPolicyStore.updateConfig(context) { it.copy(enabled = enabled) }
            }
        )

        if (config.enabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                ControlQuickAction(
                    modifier = Modifier.weight(1f),
                    icon = R.drawable.ic_add_24,
                    label = stringResource(R.string.settings_automation_action_new_key),
                    shape = RoundedCornerShape(
                        topStart = 20.dp,
                        bottomStart = 20.dp,
                        topEnd = 6.dp,
                        bottomEnd = 6.dp
                    ),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    onClick = { dialogs.showCreateDialog = true }
                )
                ControlQuickAction(
                    modifier = Modifier.weight(1f),
                    icon = R.drawable.ic_server_restart,
                    label = stringResource(R.string.settings_automation_action_reload),
                    shape = RoundedCornerShape(6.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    onClick = {
                        val reloaded = ControlPolicyStore.reload(context)
                        Toast.makeText(
                            context,
                            context.getString(
                                R.string.settings_automation_reloaded_toast,
                                reloaded.reloadGeneration
                            ),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
                ControlQuickAction(
                    modifier = Modifier.weight(1f),
                    icon = R.drawable.ic_code_24dp,
                    label = stringResource(R.string.settings_automation_action_protocol),
                    shape = RoundedCornerShape(
                        topStart = 6.dp,
                        bottomStart = 6.dp,
                        topEnd = 20.dp,
                        bottomEnd = 20.dp
                    ),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    onClick = { dialogs.showProtocolDialog = true }
                )
            }

            val showStrictSender = config.allowBroadcastIntents &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            val policyCount = 1 +
                (if (config.allowBroadcastIntents) 1 else 0) +
                (if (showStrictSender) 1 else 0)
            SettingsSection(stringResource(R.string.settings_automation_section_security)) {
                SettingsSwitchItem(
                    index = 0,
                    count = policyCount,
                    icon = R.drawable.ic_baseline_link_24,
                    title = stringResource(R.string.settings_automation_allow_intents_title),
                    summary = stringResource(R.string.settings_automation_allow_intents_summary),
                    checked = config.allowBroadcastIntents,
                    onCheckedChange = { allow ->
                        ControlPolicyStore.updateConfig(context) { it.copy(allowBroadcastIntents = allow) }
                    }
                )
                if (config.allowBroadcastIntents) {
                    SettingsSwitchItem(
                        index = 1,
                        count = policyCount,
                        icon = R.drawable.ic_shield_24,
                        title = stringResource(R.string.settings_automation_require_hmac_title),
                        summary = stringResource(R.string.settings_automation_require_hmac_summary),
                        checked = config.requireHmacForIntents,
                        onCheckedChange = { req ->
                            ControlPolicyStore.updateConfig(context) { it.copy(requireHmacForIntents = req) }
                        }
                    )
                }
                if (showStrictSender) {
                    SettingsSwitchItem(
                        index = 2,
                        count = policyCount,
                        icon = R.drawable.ic_shield_24,
                        title = stringResource(R.string.settings_automation_strict_sender_title),
                        summary = stringResource(R.string.settings_automation_strict_sender_summary),
                        checked = config.strictSenderIdentity,
                        onCheckedChange = { strict ->
                            ControlPolicyStore.updateConfig(context) { it.copy(strictSenderIdentity = strict) }
                        }
                    )
                }
            }

            if (clients.isNotEmpty()) {
                SettingsSection(stringResource(R.string.settings_automation_section_clients)) {
                    clients.forEachIndexed { idx, client ->
                        val modeLabel = when {
                            !client.enabled -> stringResource(R.string.settings_automation_client_disabled)
                            client.hasSecret && client.hmacOnly -> "HMAC"
                            client.hasSecret -> stringResource(R.string.settings_automation_client_scoped_key)
                            else -> "UID+Cert"
                        }
                        val pkgBadge = client.packageName ?: stringResource(R.string.settings_automation_profile_unbound)
                        val summary = "$pkgBadge • $modeLabel • ${client.scopes.size} scopes"
                        SettingsItem(
                            index = idx,
                            count = clients.size,
                            icon = if (client.enabled) R.drawable.ic_shield_24 else R.drawable.ic_warning_24,
                            title = "${client.label} (${client.keyId})",
                            summary = summary,
                            onClick = { dialogs.managingClient = client }
                        )
                    }
                }
            }

            if (auditLog.isNotEmpty()) {
                SettingsSection(stringResource(R.string.settings_automation_section_audit)) {
                    val visible = auditLog.take(5)
                    val count = visible.size + 1
                    visible.forEachIndexed { idx, entry ->
                        val timeText = formatAuditTime(entry.timestampMs)
                        val statusTag = if (entry.ok) "OK" else "DENY"
                        SettingsItem(
                            index = idx,
                            count = count,
                            icon = if (entry.ok) R.drawable.ic_outline_info_24 else R.drawable.ic_warning_24,
                            title = "[$statusTag] ${entry.command} • ${entry.code}",
                            summary = "$timeText • ${entry.transport} • ${entry.caller}",
                            showChevron = false,
                            onClick = null
                        )
                    }
                    SettingsItem(
                        index = visible.size,
                        count = count,
                        icon = R.drawable.ic_close_24,
                        title = stringResource(R.string.settings_automation_audit_clear),
                        showChevron = false,
                        onClick = { ControlPolicyStore.clearAuditLog(context) }
                    )
                }
            }
        }
    }

    dialogs.Host(snapshot)
}

// Shared between phone and TV. Issued secrets live only in the current composition.
internal class ControlDialogs {
    var showCreateDialog by mutableStateOf(false)
    var showProtocolDialog by mutableStateOf(false)
    var issuedSecretDialog by mutableStateOf<IssuedClient?>(null)
    var managingClient by mutableStateOf<ControlClient?>(null)

    val isOpen: Boolean
        get() = showCreateDialog || showProtocolDialog || issuedSecretDialog != null || managingClient != null
}

@Composable
internal fun ControlDialogs.Host(snapshot: ControlSnapshot) {
    val context = LocalContext.current
    val config = snapshot.config
    val clients = snapshot.clients
    if (showCreateDialog) {
        CreateControlKeyDialog(
            globalRequireHmac = config.requireHmacForIntents,
            onDismiss = { showCreateDialog = false },
            onCreate = { label, pkg, cert, scopes, hmacOnly ->
                val issued = ControlPolicyStore.createClient(
                    context = context,
                    label = label,
                    packageName = pkg,
                    certSha256 = cert,
                    scopes = scopes,
                    issueSecret = true,
                    hmacOnly = hmacOnly,
                    providerAllowed = true,
                    intentAllowed = true
                )
                showCreateDialog = false
                issuedSecretDialog = issued
            }
        )
    }

    issuedSecretDialog?.let { issued ->
        IssuedSecretDialog(
            issued = issued,
            packageName = context.packageName,
            onCopy = { label, value -> copyText(context, label, value) },
            onDismiss = { issuedSecretDialog = null }
        )
    }

    managingClient?.let { current ->
        val latest = clients.firstOrNull { it.keyId == current.keyId } ?: current
        ManageClientDialog(
            client = latest,
            onDismiss = { managingClient = null },
            onToggleEnabled = { enabled ->
                ControlPolicyStore.updateClient(context, latest.keyId) { it.copy(enabled = enabled) }
            },
            onUpdateScopes = { scopes ->
                ControlPolicyStore.updateClient(context, latest.keyId) { it.copy(scopes = scopes) }
            },
            onRotateKey = {
                val rotated = ControlPolicyStore.rotateClientKey(context, latest.keyId)
                managingClient = null
                if (rotated != null) {
                    issuedSecretDialog = rotated
                }
            },
            onDelete = {
                ControlPolicyStore.removeClient(context, latest.keyId)
                managingClient = null
            }
        )
    }

    if (showProtocolDialog) {
        ProtocolReferenceDialog(
            packageName = context.packageName,
            onCopy = { label, value -> copyText(context, label, value) },
            onDismiss = { showProtocolDialog = false }
        )
    }
}

@Composable
private fun CreateControlKeyDialog(
    globalRequireHmac: Boolean,
    onDismiss: () -> Unit,
    onCreate: (label: String, packageName: String?, certSha256: String?, scopes: Set<String>, hmacOnly: Boolean) -> Unit
) {
    val context = LocalContext.current
    var label by remember { mutableStateOf("") }
    var packageName by remember { mutableStateOf("") }
    var packageError by remember { mutableStateOf(false) }
    var selectedScopes by remember { mutableStateOf(ControlProtocol.DEFAULT_SCOPES) }
    var hmacOnly by remember { mutableStateOf(globalRequireHmac) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_automation_create_key_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text(stringResource(R.string.control_key_label_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = packageName,
                    onValueChange = {
                        packageName = it
                        packageError = false
                    },
                    label = { Text(stringResource(R.string.control_key_package_hint)) },
                    isError = packageError,
                    supportingText = if (packageError) {
                        { Text(stringResource(R.string.control_key_package_unverified)) }
                    } else null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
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
                                selectedScopes = if (selected) selectedScopes - scope else selectedScopes + scope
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
                        checked = hmacOnly,
                        onCheckedChange = { hmacOnly = it }
                    )
                    Text(
                        text = stringResource(R.string.control_key_hmac_only_label),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = label.isNotBlank() && selectedScopes.isNotEmpty(),
                onClick = {
                    val pkg = packageName.trim().takeIf { it.isNotEmpty() }
                    val cert = pkg?.let { ControlCrypto.getSigningCertSha256(context, it) }
                    if (pkg != null && cert == null) {
                        packageError = true
                    } else {
                        onCreate(label.trim(), pkg, cert, selectedScopes, hmacOnly)
                    }
                }
            ) {
                Text(stringResource(R.string.control_create_button))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
private fun IssuedSecretDialog(
    issued: IssuedClient,
    packageName: String,
    onCopy: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    val secret = issued.rawSecret.orEmpty()
    val adbSample = if (issued.client.hmacOnly) {
        "Action: ${ControlProtocol.ACTION_CONTROL}\n" +
            "key_id: ${issued.client.keyId}\n" +
            "Payload: \"<command>|<epoch_sec>|<nonce>|<mode>\"\n" +
            "signature: hex(HMAC-SHA256(secret, payload))"
    } else {
        "adb shell am broadcast -a ${ControlProtocol.ACTION_CONTROL} " +
            "-n $packageName/${NightControlReceiver::class.java.name} " +
            "--es command status --es key_id ${issued.client.keyId} --es key $secret"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.control_issued_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = stringResource(R.string.control_issued_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "key_id: ${issued.client.keyId}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                        if (secret.isNotEmpty()) {
                            Text(
                                text = "secret: $secret",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        Text(
                            text = adbSample,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (secret.isNotEmpty()) {
                    OutlinedButton(onClick = { onCopy("Nightzuku Control Key", secret) }) {
                        Text(stringResource(R.string.home_adb_dialog_view_command_copy_button))
                    }
                }
                Button(onClick = onDismiss) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        }
    )
}

@Composable
private fun ManageClientDialog(
    client: ControlClient,
    onDismiss: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onUpdateScopes: (Set<String>) -> Unit,
    onRotateKey: () -> Unit,
    onDelete: () -> Unit
) {
    var selectedScopes by remember(client.keyId, client.scopes) { mutableStateOf(client.scopes) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(client.label) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = buildString {
                        append("key_id: ${client.keyId}\n")
                        if (client.packageName != null) append("pkg: ${client.packageName}\n")
                        if (client.certSha256 != null) {
                            append("cert: ${ControlCrypto.shortFingerprint(client.certSha256)}\n")
                        }
                        append("uses: ${client.useCount}")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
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
                                val next = if (selected) selectedScopes - scope else selectedScopes + scope
                                if (next.isNotEmpty()) {
                                    selectedScopes = next
                                    onUpdateScopes(next)
                                }
                            },
                            label = { Text(scope) }
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = { onToggleEnabled(!client.enabled) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            if (client.enabled) {
                                stringResource(R.string.control_disable_button)
                            } else {
                                stringResource(R.string.control_enable_button)
                            }
                        )
                    }
                    OutlinedButton(
                        onClick = onRotateKey,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.control_rotate_key_button))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDelete) {
                Text(
                    text = stringResource(R.string.control_revoke_button),
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    )
}

@Composable
private fun ProtocolReferenceDialog(
    packageName: String,
    onCopy: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    val referenceText = remember(packageName) {
        """
        ContentProvider (recommended for apps):
        Authority: ${ControlProtocol.PROVIDER_AUTHORITY}
        Methods: describe | challenge | status | execute
        Access Request Activity: ${ControlProtocol.ACTION_REQUEST_ACCESS}

        Broadcast Intent (Tasker / MacroDroid / ADB):
        Action: ${ControlProtocol.ACTION_CONTROL}
        Component: $packageName/${NightControlReceiver::class.java.name}

        Commands (extra: command):
        start | stop | restart | toggle | status | nightdog_enable | nightdog_disable
        Optional extras: mode (auto|root|adb), pause_nightdog (boolean)

        HMAC-SHA256 Signing:
        Extras: key_id, timestamp (epoch sec), nonce (8–128 characters), signature (hex)
        Payload: "<command>|<timestamp>|<nonce>|<mode>"
        """.trimIndent()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_automation_protocol_title)) },
        text = {
            SelectionContainer {
                Text(
                    text = referenceText,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onCopy("Nightzuku Control Protocol", referenceText) }) {
                    Text(stringResource(R.string.home_adb_dialog_view_command_copy_button))
                }
                Button(onClick = onDismiss) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        }
    )
}

@Composable
private fun ControlQuickAction(
    @androidx.annotation.DrawableRes icon: Int,
    label: String,
    shape: RoundedCornerShape,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 60.dp)
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
        ) {
            ShizukuIcon(
                icon = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun copyText(context: Context, label: String, text: String) {
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, R.string.control_copied_toast, Toast.LENGTH_SHORT).show()
}

internal fun formatAuditTime(timestampMs: Long): String {
    val formatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    return formatter.format(Date(timestampMs))
}
