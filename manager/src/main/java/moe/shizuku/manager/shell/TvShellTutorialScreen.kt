@file:OptIn(ExperimentalTvMaterial3Api::class)

package moe.shizuku.manager.shell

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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import androidx.tv.material3.Text as TvText
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.TvActionButton
import moe.shizuku.manager.ui.compose.TvActionCard
import moe.shizuku.manager.ui.compose.TvBackButton
import moe.shizuku.manager.ui.compose.TvMenuButton
import moe.shizuku.manager.ui.compose.TvSectionHeader
import moe.shizuku.manager.ui.compose.TvShapes
import moe.shizuku.manager.ui.compose.TvStaticCard
import moe.shizuku.manager.ui.compose.TvTwoPaneLayout
import moe.shizuku.manager.ui.compose.htmlToPlainText

@Composable
fun TvShellTutorialScreen(
    onNavigateUp: () -> Unit,
    shName: String,
    dexName: String,
    onExportFiles: () -> Unit,
    onViewHelp: () -> Unit
) {
    val initialFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { initialFocusRequester.requestFocus() }
    }

    TvTwoPaneLayout(
        title = stringResource(R.string.home_terminal_title),
        subtitle = shName,
        headerIcon = R.drawable.ic_terminal_24,
        statusAccentColor = TvMaterialTheme.colorScheme.onSurfaceVariant,
        sidebarContent = {
            TvBackButton(onClick = onNavigateUp)
            TvMenuButton(
                icon = R.drawable.ic_help_outline_24dp,
                label = R.string.home_adb_button_view_help,
                onClick = onViewHelp
            )
        }
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 28.dp, top = 28.dp, end = 48.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                TvSectionHeader(text = stringResource(R.string.home_terminal_title))
            }
            item {
                TvTutorialStepCard(
                    number = 1,
                    title = htmlToPlainText(stringResource(R.string.terminal_tutorial_1, shName, dexName)),
                    body = stringResource(R.string.terminal_tutorial_1_description),
                    accent = true
                ) {
                    TvActionButton(
                        onClick = onExportFiles,
                        modifier = Modifier.focusRequester(initialFocusRequester)
                    ) {
                        TvText(stringResource(R.string.terminal_export_files))
                    }
                }
            }
            item {
                TvTutorialStepCard(
                    number = 2,
                    title = htmlToPlainText(stringResource(R.string.terminal_tutorial_2, shName)),
                    body = htmlToPlainText(
                        stringResource(
                            R.string.terminal_tutorial_2_description,
                            "Termux",
                            "PKG",
                            "com.termux",
                            "com.termux"
                        )
                    )
                )
            }
            item {
                TvTutorialStepCard(
                    number = 3,
                    title = htmlToPlainText(stringResource(R.string.terminal_tutorial_3, "sh $shName")),
                    body = htmlToPlainText(stringResource(R.string.terminal_tutorial_3_description, shName, "PATH"))
                )
            }
        }
    }
}

@Composable
private fun TvTutorialStepCard(
    number: Int,
    title: String,
    body: String,
    accent: Boolean = false,
    shape: Shape = TvShapes.Card,
    content: (@Composable () -> Unit)? = null
) {
    val cardContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(TvShapes.IconBox)
                    .background(TvMaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)),
                contentAlignment = Alignment.Center
            ) {
                TvText(
                    text = number.toString(),
                    style = TvMaterialTheme.typography.titleMedium,
                    color = TvMaterialTheme.colorScheme.onPrimaryContainer,
                    fontWeight = FontWeight.Bold
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TvText(
                    text = title,
                    style = TvMaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                TvText(
                    text = body,
                    style = TvMaterialTheme.typography.bodySmall,
                    color = if (accent) {
                        TvMaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                    } else {
                        TvMaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                if (content != null) {
                    Spacer(Modifier.height(4.dp))
                    content()
                }
            }
        }
    }

    if (content == null) {
        TvActionCard(
            onClick = {},
            shape = shape
        ) {
            cardContent()
        }
    } else {
        TvStaticCard(
            accent = accent,
            shape = shape
        ) {
            cardContent()
        }
    }
}
