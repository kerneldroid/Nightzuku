@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package moe.shizuku.manager.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import moe.shizuku.manager.R
import moe.shizuku.manager.control.ControlDialogs
import moe.shizuku.manager.control.ControlPolicyStore
import moe.shizuku.manager.control.Host
import moe.shizuku.manager.ui.compose.TvBackButton
import moe.shizuku.manager.ui.compose.TvMenuButton
import moe.shizuku.manager.ui.compose.TvSettingsClickRow
import moe.shizuku.manager.ui.compose.TvSettingsToggleRow
import moe.shizuku.manager.ui.compose.TvStaticCard
import moe.shizuku.manager.ui.compose.TvTwoPaneLayout

@Composable
internal fun TvSettingsScreen(
    state: SettingsUiState,
    initialPage: DevicePage?,
    language: String,
    night: String,
    openLab: () -> Unit,
    navigateUp: () -> Unit
) {
    var selected by rememberSaveable { mutableStateOf((initialPage ?: DevicePage.BOOT).name) }
    val page = DevicePage.entries.firstOrNull { it.name == selected } ?: DevicePage.BOOT
    val rail = remember { DevicePage.entries.associateWith { FocusRequester() } }
    val dialogs = remember { ControlDialogs() }
    val rows = deviceRows(page, state, language, night, dialogs)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val enter = if (rtl) Key.DirectionLeft else Key.DirectionRight
    val leave = if (rtl) Key.DirectionRight else Key.DirectionLeft
    var inList by remember { mutableStateOf(false) }
    var enterList by remember { mutableStateOf(initialPage != null) }
    val modal = state.isAnyDialogOpen || dialogs.isOpen

    LaunchedEffect(Unit) {
        withFrameNanos { }
        if (!enterList) rail.getValue(page).requestFocus()
    }
    BackHandler(enabled = inList && !modal) { rail.getValue(page).requestFocus() }

    TvTwoPaneLayout(
        title = stringResource(R.string.settings_title),
        headerIcon = R.drawable.ic_action_settings_24dp,
        sidebarContent = {
            DevicePage.entries.forEach { section ->
                TvMenuButton(
                    icon = section.icon,
                    label = section.title,
                    isSelected = page == section,
                    modifier = Modifier
                        .focusRequester(rail.getValue(section))
                        .onFocusChanged { if (it.isFocused) selected = section.name }
                        .onPreviewKeyEvent {
                            if (it.type != KeyEventType.KeyDown || it.key != enter) false
                            else {
                                selected = section.name
                                enterList = true
                                true
                            }
                        },
                    onClick = {
                        selected = section.name
                        enterList = true
                    }
                )
            }
            TvMenuButton(R.drawable.ic_code_24dp, R.string.lab_features_title, openLab)
            TvBackButton(navigateUp)
        }
    ) {
        key(page) {
            val list = rememberLazyListState()
            val focus = remember { mutableMapOf<String, FocusRequester>() }
            var last by rememberSaveable { mutableStateOf<String?>(null) }
            var restore by remember { mutableStateOf(false) }
            val ids = rows.map { it.id }
            LaunchedEffect(enterList, modal, ids) {
                if (modal) return@LaunchedEffect
                if (!enterList && !restore && !(inList && last !in ids)) return@LaunchedEffect
                val index = ids.indexOf(last).coerceAtLeast(0)
                val target = ids[index]
                if (list.layoutInfo.visibleItemsInfo.none { it.key == target }) list.scrollToItem(index)
                // A new category may still be measuring when the remote sends the next key.
                snapshotFlow { list.layoutInfo.visibleItemsInfo.any { it.key == target } }.first { it }
                withFrameNanos { }
                focus[target]?.requestFocus()
                restore = false
                enterList = false
            }
            LazyColumn(
                state = list,
                modifier = Modifier
                    .fillMaxSize()
                    .onFocusChanged { inList = it.hasFocus }
                    .onPreviewKeyEvent {
                        it.type == KeyEventType.KeyDown && it.key == leave && rail.getValue(page).requestFocus()
                    },
                contentPadding = PaddingValues(start = 24.dp, top = 28.dp, end = 40.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(rows, key = { it.id }) { row ->
                    val requester = remember(row.id) { focus.getOrPut(row.id) { FocusRequester() } }
                    val target = Modifier.focusRequester(requester).onFocusChanged {
                        if (it.isFocused) last = row.id
                    }
                    val click = row.activate
                    when {
                        click == null -> {
                            var focused by remember { mutableStateOf(false) }
                            TvStaticCard(
                                modifier = target.onFocusChanged { focused = it.isFocused }.focusable(),
                                accent = focused
                            ) {
                                Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                                    Text(row.title, style = MaterialTheme.typography.titleSmall)
                                    row.summary?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                        }
                        row.checked != null -> TvSettingsToggleRow(
                            title = row.title, summary = row.summary, checked = row.checked,
                            modifier = target, onCheckedChange = { click() }
                        )
                        else -> TvSettingsClickRow(
                            title = row.title, summary = row.summary, modifier = target,
                            onClick = {
                                last = row.id
                                click()
                                restore = state.isAnyDialogOpen || dialogs.isOpen
                            }
                        )
                    }
                }
            }
        }
    }
    if (dialogs.isOpen) {
        val snapshot by ControlPolicyStore.snapshot.collectAsState()
        dialogs.Host(snapshot)
    }
}
