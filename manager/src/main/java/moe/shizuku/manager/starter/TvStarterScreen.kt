@file:OptIn(ExperimentalTvMaterial3Api::class)

package moe.shizuku.manager.starter

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import androidx.tv.material3.Surface as TvSurface
import androidx.tv.material3.SurfaceDefaults as TvSurfaceDefaults
import androidx.tv.material3.Text as TvText
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.TvBackButton
import moe.shizuku.manager.ui.compose.TvSectionHeader
import moe.shizuku.manager.ui.compose.TvShapes
import moe.shizuku.manager.ui.compose.TvStaticCard
import moe.shizuku.manager.ui.compose.TvStatusTag
import moe.shizuku.manager.ui.compose.TvTwoPaneLayout

@Composable
fun TvStarterScreen(
    onNavigateUp: () -> Unit,
    output: String,
    failed: Boolean,
    startedWithRoot: Boolean
) {
    val backFocusRequester = remember { FocusRequester() }
    val logScrollState = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()
    val scrollStepPx = with(LocalDensity.current) { 120.dp.toPx() }
    var logFocused by remember { mutableStateOf(false) }

    val statusAccentColor = if (failed) {
        TvMaterialTheme.colorScheme.error
    } else {
        TvMaterialTheme.colorScheme.primary
    }
    val modeLabel = stringResource(
        if (startedWithRoot) R.string.home_root_title else R.string.home_wireless_adb_title
    )
    val statusLabel = stringResource(
        if (failed) R.string.notification_service_start_failed else R.string.notification_service_starting
    )
    val lineCount = remember(output) {
        if (output.isBlank()) 0 else output.lines().size
    }

    LaunchedEffect(Unit) {
        runCatching { backFocusRequester.requestFocus() }
    }

    LaunchedEffect(output) {
        if (!logFocused) {
            logScrollState.scrollTo(logScrollState.maxValue)
        }
    }

    TvTwoPaneLayout(
        title = stringResource(R.string.starter),
        subtitle = statusLabel,
        headerIcon = if (startedWithRoot) R.drawable.ic_root_24dp else R.drawable.ic_adb_24dp,
        statusAccentColor = statusAccentColor,
        sidebarContent = {
            TvBackButton(
                onClick = onNavigateUp,
                modifier = Modifier.focusRequester(backFocusRequester)
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 28.dp, top = 28.dp, end = 48.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            TvStaticCard(
                danger = failed,
                accent = !failed,
                shape = TvShapes.Card
            ) {
                TvStarterStatus(
                    failed = failed,
                    startedWithRoot = startedWithRoot,
                    modeLabel = modeLabel,
                    statusLabel = statusLabel
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                TvSectionHeader(text = stringResource(R.string.starter))
                if (lineCount > 0) {
                    TvStatusTag(
                        label = "$lineCount",
                        accent = logFocused
                    )
                }
            }

            val logShape = TvShapes.Card
            TvSurface(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onFocusChanged { logFocused = it.isFocused }
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown) {
                            when (event.key) {
                                Key.DirectionDown -> {
                                    if (logScrollState.value < logScrollState.maxValue) {
                                        coroutineScope.launch {
                                            logScrollState.animateScrollBy(scrollStepPx)
                                        }
                                        true
                                    } else {
                                        false
                                    }
                                }
                                Key.DirectionUp -> {
                                    if (logScrollState.value > 0) {
                                        coroutineScope.launch {
                                            logScrollState.animateScrollBy(-scrollStepPx)
                                        }
                                        true
                                    } else {
                                        false
                                    }
                                }
                                else -> false
                            }
                        } else {
                            false
                        }
                    }
                    .focusable(),
                shape = logShape,
                colors = TvSurfaceDefaults.colors(
                    containerColor = TvMaterialTheme.colorScheme.surfaceVariant.copy(
                        alpha = if (logFocused) 0.44f else 0.28f
                    ),
                    contentColor = TvMaterialTheme.colorScheme.onSurface
                ),
                border = Border(
                    border = if (logFocused) {
                        BorderStroke(2.dp, TvMaterialTheme.colorScheme.inverseSurface)
                    } else {
                        BorderStroke(1.dp, TvMaterialTheme.colorScheme.borderVariant.copy(alpha = 0.26f))
                    },
                    shape = logShape
                )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(logScrollState)
                        .padding(20.dp)
                ) {
                    TvText(
                        text = output.ifBlank { stringResource(R.string.starting_root_shell) },
                        style = TvMaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 20.sp,
                        color = TvMaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun TvStarterStatus(
    failed: Boolean,
    startedWithRoot: Boolean,
    modeLabel: String,
    statusLabel: String
) {
    val accentTint = if (failed) {
        TvMaterialTheme.colorScheme.error
    } else {
        TvMaterialTheme.colorScheme.primary
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(TvShapes.IconBox)
                .background(accentTint.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center
        ) {
            ShizukuIcon(
                icon = if (startedWithRoot) R.drawable.ic_root_24dp else R.drawable.ic_adb_24dp,
                modifier = Modifier.size(24.dp),
                tint = accentTint
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            TvText(
                text = modeLabel,
                style = TvMaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            TvText(
                text = statusLabel,
                style = TvMaterialTheme.typography.bodySmall,
                color = if (failed) {
                    TvMaterialTheme.colorScheme.onErrorContainer
                } else {
                    TvMaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
        TvStatusTag(
            label = statusLabel,
            accent = !failed,
            danger = failed
        )
    }
}
