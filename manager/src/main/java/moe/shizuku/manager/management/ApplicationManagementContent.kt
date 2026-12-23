@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package moe.shizuku.manager.management

import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Deselect
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.RemoveDone
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CheckableDropdownMenuItem
import androidx.compose.material3.DockedSearchBar
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PermissionInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kerneldroid.nightzuku.api.NightProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.authorization.AppControlSnapshot
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.ui.compose.AnimatedScreenContent
import moe.shizuku.manager.ui.compose.ExpressiveCard
import moe.shizuku.manager.ui.compose.ExpressiveSwitch
import moe.shizuku.manager.ui.compose.SettingsItem
import moe.shizuku.manager.ui.compose.SettingsSection
import moe.shizuku.manager.ui.compose.SettingsSectionHeader
import moe.shizuku.manager.ui.compose.SettingsSwitchItem
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import moe.shizuku.manager.utils.Logger.LOGGER
import moe.shizuku.manager.utils.ShizukuSystemApis
import moe.shizuku.manager.utils.UserHandleCompat
import rikka.shizuku.Shizuku

@Composable
internal fun PhoneApplicationManagementContent(
    rows: List<AppRow>?,
    loadIcon: LoadManagementIcon,
    onNavigateUp: () -> Unit,
    onToggle: (AppRow) -> Unit,
    onSetAll: (Boolean) -> Unit,
    onRefreshGranted: () -> Unit,
    onAdbLimited: () -> Unit
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var grantedOnly by rememberSaveable { mutableStateOf(false) }
    var grantedFirst by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    var activeControlKey by rememberSaveable { mutableStateOf<String?>(null) }
    val activeControlRow = remember(rows, activeControlKey) {
        activeControlKey?.let { key -> rows?.firstOrNull { it.key == key } }
    }
    var lastActiveControlRow by remember { mutableStateOf<AppRow?>(null) }
    if (activeControlRow != null) {
        lastActiveControlRow = activeControlRow
    }

    BackHandler(enabled = activeControlKey != null || searchQuery.isNotEmpty()) {
        if (activeControlKey != null) {
            activeControlKey = null
            onRefreshGranted()
        } else if (searchQuery.isNotEmpty()) {
            searchQuery = ""
        }
    }

    AnimatedScreenContent(
        targetState = activeControlKey,
        label = "appManagementPhoneRoute",
        depth = { if (it == null) 0 else 1 }
    ) { routeKey ->
        val targetRow = if (routeKey != null) {
            rows?.firstOrNull { it.key == routeKey }
                ?: lastActiveControlRow?.takeIf { it.key == routeKey }
        } else {
            null
        }
        if (routeKey != null && targetRow != null) {
            DeepAppControlScreen(
                row = targetRow,
                loadIcon = loadIcon,
                onBack = {
                    activeControlKey = null
                    onRefreshGranted()
                },
                onAdbLimited = onAdbLimited,
                onStateMutated = onRefreshGranted
            )
        } else {
            val current = rows
            val filteredRows = remember(current, searchQuery, grantedOnly, grantedFirst) {
                val q = searchQuery.trim()
                current?.let { list ->
                    val filtered = list.filter { row ->
                        val matchesQuery = q.isEmpty() ||
                            row.title.contains(q, ignoreCase = true) ||
                            row.packageName.contains(q, ignoreCase = true)
                        matchesQuery && (!grantedOnly || row.granted)
                    }
                    if (grantedFirst) filtered.sortedByDescending { it.granted } else filtered
                }
            }
            val (nativeRows, legacyRows) = remember(filteredRows) {
                filteredRows.orEmpty().partition { it.isNativeWire }
            }

            ShizukuLazyScaffold(
                title = stringResource(R.string.home_app_management_title),
                onNavigateUp = onNavigateUp,
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                actions = {
                    if (!current.isNullOrEmpty()) {
                        var menuExpanded by remember { mutableStateOf(false) }

                        Box {
                            IconButton(onClick = { menuExpanded = true }) {
                                ShizukuIcon(R.drawable.ic_more_vert_24)
                            }
                            DropdownMenuPopup(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false }
                            ) {
                                DropdownMenuGroup(
                                    shapes = MenuDefaults.groupShape(0, 2)
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.app_management_select_all)) },
                                        trailingContent = {
                                            Icon(
                                                imageVector = Icons.Rounded.SelectAll,
                                                contentDescription = null,
                                                modifier = Modifier.size(MenuDefaults.TrailingIconSize)
                                            )
                                        },
                                        shape = MenuDefaults.itemShape(0, 2).shape,
                                        onClick = {
                                            menuExpanded = false
                                            onSetAll(true)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.app_management_deselect_all)) },
                                        trailingContent = {
                                            Icon(
                                                imageVector = Icons.Rounded.Deselect,
                                                contentDescription = null,
                                                modifier = Modifier.size(MenuDefaults.TrailingIconSize)
                                            )
                                        },
                                        shape = MenuDefaults.itemShape(1, 2).shape,
                                        onClick = {
                                            menuExpanded = false
                                            onSetAll(false)
                                        }
                                    )
                                }
                                Spacer(Modifier.height(MenuDefaults.GroupSpacing))
                                DropdownMenuGroup(
                                    shapes = MenuDefaults.groupShape(1, 2)
                                ) {
                                    CheckableDropdownMenuItem(
                                        checked = grantedOnly,
                                        onCheckedChange = {
                                            grantedOnly = it
                                            menuExpanded = false
                                        },
                                        text = { Text(stringResource(R.string.app_management_filter_granted_only)) },
                                        shapes = MenuDefaults.itemShape(0, 2),
                                        trailingContent = {
                                            Icon(
                                                imageVector = if (grantedOnly) Icons.Rounded.Check else Icons.Rounded.FilterList,
                                                contentDescription = null,
                                                modifier = Modifier.size(MenuDefaults.TrailingIconSize)
                                            )
                                        }
                                    )
                                    CheckableDropdownMenuItem(
                                        checked = grantedFirst,
                                        onCheckedChange = {
                                            grantedFirst = it
                                            menuExpanded = false
                                        },
                                        text = { Text(stringResource(R.string.app_management_sort_granted_first)) },
                                        shapes = MenuDefaults.itemShape(1, 2),
                                        trailingContent = {
                                            Icon(
                                                imageVector = if (grantedFirst) Icons.Rounded.Check else Icons.AutoMirrored.Rounded.Sort,
                                                contentDescription = null,
                                                modifier = Modifier.size(MenuDefaults.TrailingIconSize)
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            ) {
                when {
                    current == null -> {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                LoadingIndicator(Modifier.size(36.dp))
                            }
                        }
                    }
                    current.isEmpty() -> {
                        item {
                            ExpressiveCard(
                                icon = R.drawable.ic_system_icon,
                                title = stringResource(R.string.home_app_management_title),
                                body = stringResource(R.string.home_app_management_empty)
                            )
                        }
                    }
                    else -> {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                DockedSearchBar(
                                    inputField = {
                                        SearchBarDefaults.InputField(
                                            query = searchQuery,
                                            onQueryChange = { searchQuery = it },
                                            onSearch = { focus.clearFocus() },
                                            expanded = false,
                                            onExpandedChange = { },
                                            placeholder = {
                                                Text(stringResource(R.string.app_management_search_hint))
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = Icons.Rounded.Search,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            },
                                            trailingIcon = {
                                                if (searchQuery.isNotEmpty()) {
                                                    IconButton(onClick = { searchQuery = "" }) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.Close,
                                                            contentDescription = stringResource(R.string.app_management_search_clear)
                                                        )
                                                    }
                                                }
                                            }
                                        )
                                    },
                                    expanded = false,
                                    onExpandedChange = { },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = MaterialTheme.shapes.extraLarge
                                ) {}
                            }
                        }

                        if (nativeRows.isEmpty() && legacyRows.isEmpty()) {
                            item {
                                ExpressiveCard(
                                    icon = R.drawable.ic_system_icon,
                                    title = stringResource(R.string.home_app_management_title),
                                    body = stringResource(R.string.app_management_search_empty)
                                )
                            }
                        }

                        if (nativeRows.isNotEmpty()) {
                            item {
                                Box(
                                    modifier = Modifier.padding(top = 4.dp, bottom = 6.dp)
                                ) {
                                    SettingsSectionHeader(
                                        title = "${stringResource(R.string.app_management_section_native)} (${nativeRows.size})"
                                    )
                                }
                            }
                            itemsIndexed(nativeRows, key = { _, row -> "native:${row.key}" }) { index, row ->
                                AppPermissionRow(
                                    index = index,
                                    count = nativeRows.size,
                                    row = row,
                                    loadIcon = loadIcon,
                                    onToggle = onToggle,
                                    onOpenDetails = { activeControlKey = row.key }
                                )
                            }
                        }

                        if (legacyRows.isNotEmpty()) {
                            item {
                                Box(
                                    modifier = Modifier.padding(
                                        top = if (nativeRows.isNotEmpty()) 14.dp else 4.dp,
                                        bottom = 6.dp
                                    )
                                ) {
                                    SettingsSectionHeader(
                                        title = "${stringResource(R.string.app_management_section_legacy)} (${legacyRows.size})"
                                    )
                                }
                            }
                            itemsIndexed(legacyRows, key = { _, row -> "legacy:${row.key}" }) { index, row ->
                                AppPermissionRow(
                                    index = index,
                                    count = legacyRows.size,
                                    row = row,
                                    loadIcon = loadIcon,
                                    onToggle = onToggle,
                                    onOpenDetails = { activeControlKey = row.key }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AppPermissionRow(
    index: Int,
    count: Int,
    row: AppRow,
    loadIcon: LoadManagementIcon,
    onToggle: (AppRow) -> Unit,
    onOpenDetails: () -> Unit
) {
    val sessionOnly = row.granted && row.isOneTime
    val timerActive = row.granted && row.timerRemainingMs > 0L
    val switchInteraction = remember { MutableInteractionSource() }

    SegmentedListItem(
        onClick = onOpenDetails,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        contentPadding = PaddingValues(0.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 92.dp, top = 12.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    modifier = Modifier.size(44.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest
                ) {
                    managementIcon(row, loadIcon)?.let { icon ->
                        Image(bitmap = icon, contentDescription = null)
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = row.title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = row.packageName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (sessionOnly || timerActive || row.requiresRoot) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (sessionOnly) {
                                AppStatusLabel(
                                    text = stringResource(R.string.app_control_session_only),
                                    icon = Icons.Rounded.Schedule,
                                    container = MaterialTheme.colorScheme.tertiaryContainer,
                                    content = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                            }
                            if (timerActive) {
                                AppStatusLabel(
                                    text = formatDurationShort(row.timerRemainingMs),
                                    icon = Icons.Rounded.Timer,
                                    container = MaterialTheme.colorScheme.secondaryContainer,
                                    content = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                            if (row.requiresRoot) {
                                AppStatusLabel(
                                    text = stringResource(R.string.app_management_item_summary_requires_root),
                                    container = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    content = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(88.dp)
                    .fillMaxHeight()
                    .toggleable(
                        value = row.granted,
                        role = Role.Switch,
                        interactionSource = switchInteraction,
                        indication = null,
                        onValueChange = { onToggle(row) }
                    )
                    .semantics { contentDescription = row.title }
                    .padding(end = 16.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                ExpressiveSwitch(
                    checked = row.granted,
                    onCheckedChange = { onToggle(row) },
                    interactionSource = switchInteraction,
                    modifier = Modifier.clearAndSetSemantics { }
                )
            }
        }
    }
}

@Composable
private fun AppStatusLabel(
    text: String,
    container: Color,
    content: Color,
    icon: ImageVector? = null
) {
    Surface(shape = MaterialTheme.shapes.small, color = container, contentColor = content) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
            }
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun DeepAppControlScreen(
    row: AppRow,
    loadIcon: LoadManagementIcon,
    onBack: () -> Unit,
    onAdbLimited: () -> Unit,
    onStateMutated: () -> Unit
) {
    val context = LocalContext.current
    val pm = context.packageManager
    val scope = rememberCoroutineScope()
    val userId = remember(row.uid) { UserHandleCompat.getUserId(row.uid) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var snapshot by remember(row.key) {
        mutableStateOf(
            AppControlSnapshot(
                uid = row.uid,
                granted = row.granted,
                isOneTime = row.isOneTime,
                timerRemainingMs = row.timerRemainingMs,
                capabilities = NightProtocol.DEFAULT_CAPABILITIES,
                lastConnectedAt = 0L,
                activePids = emptyList(),
                signerSha256 = ""
            )
        )
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var metadata by remember(row.key) { mutableStateOf<AppMetadata?>(null) }
    var runtimePermissionStates by remember(row.key) { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    val runtimePermissions = metadata?.permissions.orEmpty()

    LaunchedEffect(lifecycle, row.key, refreshTick) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val details = metadata ?: withContext(Dispatchers.IO) {
                readAppMetadata(pm, row.packageName, userId)
            }
            while (true) {
                val previous = runtimePermissionStates
                val (fresh, states) = withContext(Dispatchers.IO) {
                    val info = AuthorizationManager.getAppControlInfo(row.packageName, row.uid)
                    val grants = details.permissions.associate { (name, _) ->
                        val granted = try {
                            ShizukuSystemApis.checkPermission(name, row.packageName, userId) ==
                                PackageManager.PERMISSION_GRANTED
                        } catch (_: Exception) {
                            previous[name] ?: false
                        }
                        name to granted
                    }
                    info to grants
                }
                snapshot = fresh
                metadata = details
                runtimePermissionStates = states
                delay(1000L)
            }
        }
    }

    fun runPrivilegedAction(onSuccess: () -> Unit = {}, block: () -> Unit) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                refreshTick++
                onStateMutated()
                onSuccess()
            } catch (_: SecurityException) {
                val serverUid = withContext(Dispatchers.IO) {
                    runCatching { Shizuku.getUid() }.getOrNull()
                }
                if (serverUid != null && serverUid != 0) {
                    onAdbLimited()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                LOGGER.w("Privileged management action failed", e)
            }
        }
    }

    fun toggleCapability(capBit: Int, enabled: Boolean) {
        val currentCaps = snapshot.capabilities
        val updated = if (enabled) {
            currentCaps or capBit
        } else {
            currentCaps and capBit.inv()
        }
        runPrivilegedAction {
            AuthorizationManager.setCapabilities(row.uid, updated)
        }
    }

    ShizukuLazyScaffold(
        title = row.title,
        onNavigateUp = onBack,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.extraExtraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            modifier = Modifier.size(56.dp),
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest
                        ) {
                            managementIcon(row, loadIcon)?.let { icon ->
                                Image(
                                    bitmap = icon,
                                    contentDescription = null,
                                    modifier = Modifier.size(56.dp)
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = row.title,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = row.packageName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AssistChip(
                            onClick = {},
                            label = { Text("UID ${row.uid}") }
                        )
                        metadata?.versionName?.takeIf { it.isNotBlank() }?.let { ver ->
                            AssistChip(
                                onClick = {},
                                label = { Text("v$ver") }
                            )
                        }
                    }
                }
            }
        }

        item {
            SettingsSection(title = stringResource(R.string.app_control_session_section)) {
                SettingsSwitchItem(
                    index = 0,
                    count = 2,
                    icon = R.drawable.ic_server_restart,
                    title = stringResource(R.string.app_control_session_only),
                    summary = stringResource(R.string.app_control_session_only_summary),
                    checked = snapshot.isOneTime,
                    onCheckedChange = { enabled ->
                        runPrivilegedAction {
                            AuthorizationManager.setOneTime(row.uid, enabled)
                        }
                    }
                )

                val timerShape = ListItemDefaults.segmentedShapes(index = 1, count = 2)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = timerShape.shape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Timer,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.app_control_timer_title),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = if (snapshot.timerRemainingMs > 0L) {
                                        stringResource(
                                            R.string.app_control_timer_active,
                                            formatDurationShort(snapshot.timerRemainingMs)
                                        )
                                    } else {
                                        stringResource(R.string.app_control_timer_off)
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (snapshot.timerRemainingMs > 0L) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }

                        val presets = listOf(
                            5 * 60 * 1000L to R.string.app_control_timer_5m,
                            15 * 60 * 1000L to R.string.app_control_timer_15m,
                            30 * 60 * 1000L to R.string.app_control_timer_30m,
                            60 * 60 * 1000L to R.string.app_control_timer_1h
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            presets.forEach { (durationMs, labelRes) ->
                                FilterChip(
                                    selected = false,
                                    onClick = {
                                        runPrivilegedAction {
                                            AuthorizationManager.setAccessTimer(row.uid, durationMs)
                                        }
                                    },
                                    label = { Text(stringResource(labelRes)) }
                                )
                            }
                            if (snapshot.timerRemainingMs > 0L) {
                                AssistChip(
                                    onClick = {
                                        runPrivilegedAction {
                                            AuthorizationManager.setAccessTimer(row.uid, 0L)
                                        }
                                    },
                                    label = { Text(stringResource(R.string.app_control_timer_cancel)) }
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            val caps = snapshot.capabilities
            SettingsSection(title = stringResource(R.string.app_control_capabilities_section)) {
                SettingsSwitchItem(
                    index = 0,
                    count = 4,
                    icon = R.drawable.ic_terminal_24,
                    title = stringResource(R.string.app_control_cap_shell),
                    summary = stringResource(R.string.app_control_cap_shell_summary),
                    checked = (caps and NightProtocol.CAP_SHELL_EXEC) != 0,
                    onCheckedChange = { toggleCapability(NightProtocol.CAP_SHELL_EXEC, it) }
                )
                SettingsSwitchItem(
                    index = 1,
                    count = 4,
                    icon = R.drawable.ic_code_24dp,
                    title = stringResource(R.string.app_control_cap_binder),
                    summary = stringResource(R.string.app_control_cap_binder_summary),
                    checked = (caps and NightProtocol.CAP_BINDER_PROXY) != 0,
                    onCheckedChange = { toggleCapability(NightProtocol.CAP_BINDER_PROXY, it) }
                )
                SettingsSwitchItem(
                    index = 2,
                    count = 4,
                    icon = R.drawable.ic_adb_24dp,
                    title = stringResource(R.string.app_control_cap_userservice),
                    summary = stringResource(R.string.app_control_cap_userservice_summary),
                    checked = (caps and NightProtocol.CAP_USER_SERVICE) != 0,
                    onCheckedChange = { toggleCapability(NightProtocol.CAP_USER_SERVICE, it) }
                )
                SettingsSwitchItem(
                    index = 3,
                    count = 4,
                    icon = R.drawable.ic_settings_outline_24dp,
                    title = stringResource(R.string.app_control_cap_sysprops),
                    summary = stringResource(R.string.app_control_cap_sysprops_summary),
                    checked = (caps and NightProtocol.CAP_SYSTEM_PROPS) != 0,
                    onCheckedChange = { toggleCapability(NightProtocol.CAP_SYSTEM_PROPS, it) }
                )
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SettingsSectionHeader(title = stringResource(R.string.app_control_runtime_section))
                    if (runtimePermissions.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            Surface(
                                onClick = {
                                    runPrivilegedAction {
                                        runtimePermissions.forEach { (perm, _) ->
                                            ShizukuSystemApis.grantRuntimePermission(row.packageName, perm, userId)
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(
                                    topStart = 16.dp,
                                    bottomStart = 16.dp,
                                    topEnd = 6.dp,
                                    bottomEnd = 6.dp
                                ),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.primary
                            ) {
                                Box(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DoneAll,
                                        contentDescription = stringResource(R.string.app_control_runtime_grant_all),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Surface(
                                onClick = {
                                    runPrivilegedAction {
                                        runtimePermissions.forEach { (perm, _) ->
                                            ShizukuSystemApis.revokeRuntimePermission(row.packageName, perm, userId)
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(
                                    topStart = 6.dp,
                                    bottomStart = 6.dp,
                                    topEnd = 16.dp,
                                    bottomEnd = 16.dp
                                ),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                            ) {
                                Box(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.RemoveDone,
                                        contentDescription = stringResource(R.string.app_control_runtime_revoke_all),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (metadata == null) {
                    LoadingIndicator(Modifier.size(36.dp))
                } else if (runtimePermissions.isEmpty()) {
                    SettingsItem(
                        index = 0,
                        count = 1,
                        title = stringResource(R.string.app_control_runtime_empty),
                        showChevron = false,
                        onClick = null
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                        runtimePermissions.forEachIndexed { idx, (perm, label) ->
                            SettingsSwitchItem(
                                index = idx,
                                count = runtimePermissions.size,
                                title = label,
                                summary = perm,
                                checked = runtimePermissionStates[perm] == true,
                                onCheckedChange = { grant ->
                                    runPrivilegedAction {
                                        if (grant) {
                                            ShizukuSystemApis.grantRuntimePermission(row.packageName, perm, userId)
                                        } else {
                                            ShizukuSystemApis.revokeRuntimePermission(row.packageName, perm, userId)
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }

        item {
            val hasSigner = snapshot.signerSha256.isNotBlank()
            val diagCount = if (hasSigner) 4 else 3
            val lastConnectedText = if (snapshot.lastConnectedAt > 0L) {
                remember(snapshot.lastConnectedAt) {
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                        .format(Date(snapshot.lastConnectedAt))
                }
            } else {
                stringResource(R.string.app_control_last_connected_never)
            }
            val activePidsText = if (snapshot.activePids.isNotEmpty()) {
                snapshot.activePids.joinToString(", ")
            } else {
                stringResource(R.string.app_control_active_pids_none)
            }

            SettingsSection(title = stringResource(R.string.app_control_process_section)) {
                SettingsItem(
                    index = 0,
                    count = diagCount,
                    icon = R.drawable.ic_close_24,
                    title = stringResource(R.string.app_control_force_stop),
                    summary = stringResource(R.string.app_control_force_stop_summary, row.uid),
                    showChevron = false,
                    headerAction = {
                        Button(
                            onClick = {
                                runPrivilegedAction(onSuccess = {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.app_control_force_stopped_toast, row.title),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }) {
                                    AuthorizationManager.forceStopApp(row.packageName, row.uid)
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                Icons.Rounded.StopCircle,
                                contentDescription = stringResource(R.string.app_control_force_stop),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                )
                SettingsItem(
                    index = 1,
                    count = diagCount,
                    icon = R.drawable.ic_terminal_24,
                    title = stringResource(R.string.app_control_active_pids),
                    summary = activePidsText,
                    showChevron = false,
                    onClick = null
                )
                SettingsItem(
                    index = 2,
                    count = diagCount,
                    icon = R.drawable.ic_outline_info_24,
                    title = stringResource(R.string.app_control_last_connected),
                    summary = lastConnectedText,
                    showChevron = false,
                    onClick = null
                )
                if (hasSigner) {
                    val copySigner = {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("SHA-256", snapshot.signerSha256))
                        Toast.makeText(
                            context,
                            context.getString(R.string.toast_copied_to_clipboard, snapshot.signerSha256),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    SettingsItem(
                        index = 3,
                        count = diagCount,
                        icon = R.drawable.ic_shield_24,
                        title = stringResource(R.string.app_control_signer_sha256),
                        summary = snapshot.signerSha256,
                        showChevron = false,
                        onClick = copySigner,
                        headerAction = {
                            Box(
                                modifier = Modifier.size(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Rounded.ContentCopy,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    )
                }
            }
        }
    }
}

private data class AppMetadata(val versionName: String?, val permissions: List<Pair<String, String>>)

private fun readAppMetadata(pm: PackageManager, packageName: String, userId: Int): AppMetadata {
    val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA
    val info = try {
        ShizukuSystemApis.getPackageInfo(packageName, flags.toLong(), userId)
            ?: if (userId == UserHandleCompat.myUserId()) pm.getPackageInfo(packageName, flags) else null
    } catch (_: Exception) {
        null
    }
    val permissions = info?.requestedPermissions.orEmpty().mapNotNull { name ->
        try {
            val permission = pm.getPermissionInfo(name, 0)
            val base = PermissionInfoCompat.getProtection(permission)
            if (base != PermissionInfo.PROTECTION_DANGEROUS) return@mapNotNull null
            name to permission.loadLabel(pm).toString()
        } catch (_: Exception) {
            null
        }
    }
    return AppMetadata(info?.versionName, permissions)
}

private fun formatDurationShort(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

@Composable
internal fun deviceAppSummary(app: AppRow): String {
    val session = if (app.granted && app.isOneTime) stringResource(R.string.app_control_session_only) else null
    val timer = if (app.granted && app.timerRemainingMs > 0L) formatDurationShort(app.timerRemainingMs) else null
    val root = if (app.requiresRoot) stringResource(R.string.app_management_item_summary_requires_root) else null
    return listOfNotNull(session, timer, root, app.packageName).joinToString(" · ")
}
