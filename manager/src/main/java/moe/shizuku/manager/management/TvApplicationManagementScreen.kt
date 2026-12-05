@file:OptIn(ExperimentalTvMaterial3Api::class)

package moe.shizuku.manager.management

import android.content.pm.PackageInfo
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import androidx.tv.material3.Switch as TvSwitch
import androidx.tv.material3.Text as TvText
import kerneldroid.nightzuku.util.LabelSanitizer
import moe.shizuku.manager.R
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.TvActionCard
import moe.shizuku.manager.ui.compose.TvBackButton
import moe.shizuku.manager.ui.compose.TvMenuButton
import moe.shizuku.manager.ui.compose.TvSectionHeader
import moe.shizuku.manager.ui.compose.TvShapes
import moe.shizuku.manager.ui.compose.TvStaticCard
import moe.shizuku.manager.ui.compose.TvStatusTag
import moe.shizuku.manager.ui.compose.TvTwoPaneLayout
import moe.shizuku.manager.utils.ShizukuSystemApis
import moe.shizuku.manager.utils.UserHandleCompat

@Composable
fun TvApplicationManagementScreen(
    packages: List<PackageInfo>,
    tick: Int,
    onNavigateUp: () -> Unit,
    onToggle: (PackageInfo) -> Unit,
    onSelectAll: (Boolean) -> Unit
) {
    val initialFocusRequester = remember { FocusRequester() }
    val authorizedCount = remember(packages, tick) {
        packages.count { pkg ->
            val uid = pkg.applicationInfo?.uid ?: return@count false
            AuthorizationManager.granted(pkg.packageName, uid)
        }
    }

    LaunchedEffect(packages.isEmpty()) {
        runCatching { initialFocusRequester.requestFocus() }
    }

    TvTwoPaneLayout(
        title = stringResource(R.string.home_app_management_title),
        subtitle = if (packages.isNotEmpty()) {
            "${stringResource(R.string.tv_app_authorized)}: $authorizedCount / ${packages.size}"
        } else {
            null
        },
        headerIcon = R.drawable.ic_system_icon,
        statusAccentColor = TvMaterialTheme.colorScheme.onSurfaceVariant,
        sidebarContent = {
            TvBackButton(
                onClick = onNavigateUp,
                modifier = if (packages.isEmpty()) {
                    Modifier.focusRequester(initialFocusRequester)
                } else {
                    Modifier
                }
            )

            if (packages.isNotEmpty()) {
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
        if (packages.isEmpty()) {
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
                            label = "$authorizedCount / ${packages.size}",
                            accent = authorizedCount > 0
                        )
                    }
                }

                itemsIndexed(
                    items = packages,
                    key = { _, pkg -> "${pkg.packageName}:${pkg.applicationInfo?.uid ?: 0}" }
                ) { index, pkg ->
                    TvAppRow(
                        packageInfo = pkg,
                        tick = tick,
                        modifier = if (index == 0) {
                            Modifier.focusRequester(initialFocusRequester)
                        } else {
                            Modifier
                        },
                        onClick = { onToggle(pkg) }
                    )
                }
            }
        }
    }
}

@Composable
private fun TvAppRow(
    packageInfo: PackageInfo,
    tick: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val pm = context.packageManager
    val applicationInfo = packageInfo.applicationInfo ?: return
    val uid = applicationInfo.uid
    val packageName = packageInfo.packageName
    val granted = remember(packageName, uid, tick) {
        AuthorizationManager.granted(packageName, uid)
    }
    val userId = UserHandleCompat.getUserId(uid)
    val title = remember(packageName, userId) {
        val rawLabel = try {
            applicationInfo.loadLabel(pm)
        } catch (_: Exception) {
            packageName
        }
        val label = LabelSanitizer.sanitize(rawLabel, packageName)
        if (userId != UserHandleCompat.myUserId()) {
            val userInfo = ShizukuSystemApis.getUserInfo(userId)
            "$label - ${userInfo.name} ($userId)"
        } else {
            label
        }
    }
    val icon = remember(packageName) {
        applicationInfo.loadIcon(pm).toBitmap(width = 88, height = 88).asImageBitmap()
    }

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
            Image(
                bitmap = icon,
                contentDescription = null,
                modifier = Modifier
                    .size(40.dp)
                    .clip(TvShapes.IconBox)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                TvText(
                    text = title,
                    style = TvMaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TvText(
                    text = packageName,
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
