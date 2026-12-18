@file:OptIn(ExperimentalTvMaterial3Api::class)

package moe.shizuku.manager.management

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import androidx.tv.material3.Switch as TvSwitch
import androidx.tv.material3.Text as TvText
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.TvActionCard
import moe.shizuku.manager.ui.compose.TvBackButton
import moe.shizuku.manager.ui.compose.TvMenuButton
import moe.shizuku.manager.ui.compose.TvSectionHeader
import moe.shizuku.manager.ui.compose.TvShapes
import moe.shizuku.manager.ui.compose.TvStaticCard
import moe.shizuku.manager.ui.compose.TvStatusTag
import moe.shizuku.manager.ui.compose.TvTwoPaneLayout

@Composable
internal fun TvApplicationManagementScreen(
    apps: List<AppRow>,
    loadIcon: LoadManagementIcon,
    onNavigateUp: () -> Unit,
    onToggle: (AppRow) -> Unit,
    onSelectAll: (Boolean) -> Unit
) {
    val initialFocusRequester = remember { FocusRequester() }
    val authorizedCount = remember(apps) { apps.count { it.granted } }

    LaunchedEffect(apps.isEmpty()) {
        runCatching { initialFocusRequester.requestFocus() }
    }

    TvTwoPaneLayout(
        title = stringResource(R.string.home_app_management_title),
        subtitle = if (apps.isNotEmpty()) {
            "${stringResource(R.string.tv_app_authorized)}: $authorizedCount / ${apps.size}"
        } else {
            null
        },
        headerIcon = R.drawable.ic_system_icon,
        statusAccentColor = TvMaterialTheme.colorScheme.onSurfaceVariant,
        sidebarContent = {
            TvBackButton(
                onClick = onNavigateUp,
                modifier = if (apps.isEmpty()) {
                    Modifier.focusRequester(initialFocusRequester)
                } else {
                    Modifier
                }
            )

            if (apps.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                TvMenuButton(
                    icon = R.drawable.ic_server_ok_24dp,
                    label = R.string.app_management_select_all,
                    onClick = { onSelectAll(true) }
                )
                TvMenuButton(
                    icon = R.drawable.ic_close_24,
                    label = R.string.app_management_deselect_all,
                    onClick = { onSelectAll(false) }
                )
            }
        }
    ) {
        if (apps.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = 28.dp, top = 28.dp, end = 48.dp, bottom = 32.dp),
                contentAlignment = Alignment.Center
            ) {
                TvStaticCard(
                    shape = TvShapes.Card,
                    modifier = Modifier.fillMaxWidth(0.70f)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 28.dp, vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(TvShapes.IconBox)
                                .background(TvMaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
                            contentAlignment = Alignment.Center
                        ) {
                            ShizukuIcon(
                                icon = R.drawable.ic_outline_info_24,
                                modifier = Modifier.size(24.dp),
                                tint = TvMaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TvText(
                            text = stringResource(R.string.home_app_management_empty),
                            style = TvMaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 28.dp, top = 28.dp, end = 48.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        TvSectionHeader(text = stringResource(R.string.home_app_management_title))
                        TvStatusTag(
                            label = "$authorizedCount / ${apps.size}",
                            accent = authorizedCount > 0
                        )
                    }
                }

                itemsIndexed(
                    items = apps,
                    key = { _, row -> row.key }
                ) { index, row ->
                    TvAppRow(
                        app = row,
                        loadIcon = loadIcon,
                        modifier = if (index == 0) {
                            Modifier.focusRequester(initialFocusRequester)
                        } else {
                            Modifier
                        },
                        onClick = { onToggle(row) }
                    )
                }
            }
        }
    }
}

@Composable
private fun TvAppRow(
    app: AppRow,
    loadIcon: LoadManagementIcon,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val granted = app.granted
    TvActionCard(
        onClick = onClick,
        modifier = modifier,
        selected = granted,
        shape = TvShapes.ListItem
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Box(modifier = Modifier.size(40.dp).clip(TvShapes.IconBox)) {
                managementIcon(app, loadIcon)?.let {
                    Image(bitmap = it, contentDescription = null, modifier = Modifier.fillMaxSize())
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                TvText(
                    text = app.title,
                    style = TvMaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TvText(
                    text = app.packageName,
                    style = TvMaterialTheme.typography.bodySmall,
                    color = TvMaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TvStatusTag(
                    label = stringResource(
                        if (granted) R.string.tv_app_authorized else R.string.tv_app_denied
                    ),
                    accent = granted
                )
                TvSwitch(
                    checked = granted,
                    onCheckedChange = null,
                    modifier = Modifier.focusProperties { canFocus = false }
                )
            }
        }
    }
}
