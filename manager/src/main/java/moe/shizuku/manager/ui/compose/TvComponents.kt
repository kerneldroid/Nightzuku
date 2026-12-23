@file:OptIn(
    ExperimentalTvMaterial3Api::class,
    ExperimentalComposeUiApi::class
)

package moe.shizuku.manager.ui.compose

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.tv.material3.Border
import androidx.tv.material3.Button as TvButton
import androidx.tv.material3.ButtonDefaults as TvButtonDefaults
import androidx.tv.material3.ClickableSurfaceBorder
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ClickableSurfaceScale
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Glow
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import androidx.tv.material3.OutlinedButton as TvOutlinedButton
import androidx.tv.material3.OutlinedButtonDefaults as TvOutlinedButtonDefaults
import androidx.tv.material3.Surface as TvSurface
import androidx.tv.material3.SurfaceDefaults as TvSurfaceDefaults
import androidx.tv.material3.Switch as TvSwitch
import androidx.tv.material3.Text as TvText
import moe.shizuku.manager.R

/**
 * Standard Android TV Material 3 shape tokens aligned with TV Design Guidelines.
 */
object TvShapes {
    val Card: Shape = RoundedCornerShape(12.dp)
    val ListItem: Shape = RoundedCornerShape(8.dp)
    val Button: Shape = RoundedCornerShape(8.dp)
    val IconBox: Shape = RoundedCornerShape(8.dp)
    val Tag: Shape = RoundedCornerShape(6.dp)
    val Dialog: Shape = RoundedCornerShape(16.dp)
}

@Composable
fun tvFocusBorder(
    shape: Shape = TvShapes.Card,
    focusedColor: Color = TvMaterialTheme.colorScheme.inverseSurface,
    unfocusedColor: Color = TvMaterialTheme.colorScheme.borderVariant.copy(alpha = 0.24f)
): ClickableSurfaceBorder {
    val focused = Border(
        border = BorderStroke(2.dp, focusedColor),
        inset = 0.dp,
        shape = shape
    )
    return ClickableSurfaceDefaults.border(
        border = Border(
            border = BorderStroke(1.dp, unfocusedColor),
            shape = shape
        ),
        focusedBorder = focused,
        pressedBorder = focused,
        disabledBorder = Border(
            border = BorderStroke(1.dp, unfocusedColor.copy(alpha = 0.14f)),
            shape = shape
        )
    )
}

@Composable
fun tvFocusScale(focusedScale: Float = 1.02f): ClickableSurfaceScale {
    return ClickableSurfaceDefaults.scale(
        scale = 1f,
        focusedScale = focusedScale,
        pressedScale = 0.99f
    )
}

@Composable
fun TvSectionHeader(
    text: String,
    modifier: Modifier = Modifier
) {
    TvText(
        text = text,
        style = TvMaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = TvMaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(top = 4.dp, bottom = 2.dp)
    )
}

@Composable
fun TvStatusTag(
    label: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    danger: Boolean = false
) {
    val bgColor = when {
        danger -> TvMaterialTheme.colorScheme.errorContainer.copy(alpha = 0.80f)
        accent -> TvMaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
        else -> TvMaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
    }
    val fgColor = when {
        danger -> TvMaterialTheme.colorScheme.onErrorContainer
        accent -> TvMaterialTheme.colorScheme.onPrimaryContainer
        else -> TvMaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = modifier
            .clip(TvShapes.Tag)
            .background(bgColor)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        TvText(
            text = label,
            style = TvMaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = fgColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun TvMenuButton(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isSelected: Boolean = false,
    enabled: Boolean = true
) {
    val shape = TvShapes.ListItem
    TvSurface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 46.dp)
            .alpha(if (enabled) 1f else 0.45f),
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        scale = tvFocusScale(focusedScale = 1f),
        glow = ClickableSurfaceDefaults.glow(
            glow = Glow.None,
            focusedGlow = Glow.None,
            pressedGlow = Glow.None
        ),
        border = ClickableSurfaceDefaults.border(
            border = if (isSelected) {
                Border(
                    border = BorderStroke(1.dp, TvMaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                    shape = shape
                )
            } else {
                Border.None
            },
            focusedBorder = Border.None,
            pressedBorder = Border.None
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (isSelected) {
                TvMaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
            } else {
                Color.Transparent
            },
            contentColor = if (isSelected) {
                TvMaterialTheme.colorScheme.onPrimaryContainer
            } else {
                TvMaterialTheme.colorScheme.onSurface
            },
            focusedContainerColor = TvMaterialTheme.colorScheme.inverseSurface,
            focusedContentColor = TvMaterialTheme.colorScheme.inverseOnSurface
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 12.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ShizukuIcon(icon = icon, modifier = Modifier.size(20.dp), tint = androidx.tv.material3.LocalContentColor.current)
            TvText(
                text = stringResource(label),
                style = TvMaterialTheme.typography.titleSmall,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun TvBackButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @StringRes labelRes: Int = R.string.tv_action_back,
    @DrawableRes icon: Int = R.drawable.ic_arrow_back_24
) {
    TvMenuButton(
        icon = icon,
        label = labelRes,
        onClick = onClick,
        modifier = modifier
    )
}

@Composable
fun TvTwoPaneLayout(
    title: String,
    sidebarContent: @Composable ColumnScope.() -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    @DrawableRes headerIcon: Int? = null,
    headerIconSize: androidx.compose.ui.unit.Dp = 20.dp,
    statusAccentColor: Color = TvMaterialTheme.colorScheme.primary,
    sidebarModifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    mainContent: @Composable BoxScope.() -> Unit
) {
    val bgBase = TvMaterialTheme.colorScheme.background
    val sidebarBg = TvMaterialTheme.colorScheme.surfaceVariant.copy(
        alpha = if (isSystemInDarkTheme()) 0.16f else 0.08f
    )
    val windowWidth = LocalWindowInfo.current.containerSize.width
    val railWidth = with(LocalDensity.current) { (windowWidth * 0.29f).toDp().coerceIn(214.dp, 320.dp) }
    val dividerColor = TvMaterialTheme.colorScheme.borderVariant.copy(alpha = 0.22f)

    Row(
        modifier = modifier
            .fillMaxSize()
            .background(bgBase)
    ) {
        Column(
            modifier = Modifier
                .width(railWidth)
                .fillMaxHeight()
                .background(sidebarBg)
                .focusRestorer()
                .focusGroup()
                .verticalScroll(rememberScrollState())
                .padding(start = 28.dp, top = 26.dp, end = 16.dp, bottom = 28.dp)
                .then(sidebarModifier),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
            ) {
                if (headerIcon != null) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(TvShapes.IconBox)
                            .background(TvMaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)),
                        contentAlignment = Alignment.Center
                    ) {
                        ShizukuIcon(
                            icon = headerIcon,
                            tint = TvMaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.requiredSize(headerIconSize)
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    TvText(
                        text = title,
                        style = TvMaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = TvMaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!subtitle.isNullOrBlank()) {
                        TvText(
                            text = subtitle,
                            style = TvMaterialTheme.typography.labelMedium,
                            color = statusAccentColor,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            sidebarContent()
        }

        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(dividerColor)
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .focusRestorer()
                .focusGroup()
                .then(contentModifier),
            content = mainContent
        )
    }
}

@Composable
fun TvStaticCard(
    modifier: Modifier = Modifier,
    danger: Boolean = false,
    accent: Boolean = false,
    shape: Shape = TvShapes.Card,
    content: @Composable BoxScope.() -> Unit
) {
    val alpha = if (isSystemInDarkTheme()) 0.28f else 0.12f
    val containerColor = when {
        danger -> TvMaterialTheme.colorScheme.errorContainer.copy(alpha = alpha + 0.08f)
        accent -> TvMaterialTheme.colorScheme.primaryContainer.copy(alpha = alpha + 0.06f)
        else -> TvMaterialTheme.colorScheme.surfaceVariant.copy(alpha = alpha)
    }
    val contentColor = when {
        danger -> TvMaterialTheme.colorScheme.onErrorContainer
        accent -> TvMaterialTheme.colorScheme.onPrimaryContainer
        else -> TvMaterialTheme.colorScheme.onSurface
    }
    val borderColor = when {
        danger -> TvMaterialTheme.colorScheme.error.copy(alpha = 0.50f)
        accent -> TvMaterialTheme.colorScheme.primary.copy(alpha = 0.40f)
        else -> TvMaterialTheme.colorScheme.borderVariant.copy(alpha = 0.26f)
    }

    TvSurface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        colors = TvSurfaceDefaults.colors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        border = Border(
            border = BorderStroke(1.dp, borderColor),
            shape = shape
        ),
        content = content
    )
}

@Composable
fun TvActionCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    danger: Boolean = false,
    shape: Shape = TvShapes.Card,
    content: @Composable BoxScope.() -> Unit
) {
    val alpha = if (isSystemInDarkTheme()) 0.28f else 0.12f
    val containerColor = when {
        danger -> TvMaterialTheme.colorScheme.errorContainer.copy(alpha = alpha + 0.06f)
        selected -> TvMaterialTheme.colorScheme.primaryContainer.copy(alpha = alpha + 0.10f)
        else -> TvMaterialTheme.colorScheme.surfaceVariant.copy(alpha = alpha)
    }
    val focusedContainerColor = when {
        danger -> TvMaterialTheme.colorScheme.errorContainer
        selected -> TvMaterialTheme.colorScheme.primaryContainer
        else -> TvMaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f)
    }
    val focusedContentColor = when {
        danger -> TvMaterialTheme.colorScheme.onErrorContainer
        selected -> TvMaterialTheme.colorScheme.onPrimaryContainer
        else -> TvMaterialTheme.colorScheme.onSurface
    }
    val focusedBorderColor = if (danger) {
        TvMaterialTheme.colorScheme.error
    } else {
        TvMaterialTheme.colorScheme.inverseSurface
    }

    TvSurface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f),
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        scale = tvFocusScale(focusedScale = 1.01f),
        glow = ClickableSurfaceDefaults.glow(
            glow = Glow.None,
            focusedGlow = Glow.None,
            pressedGlow = Glow.None
        ),
        border = tvFocusBorder(shape = shape, focusedColor = focusedBorderColor),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = containerColor,
            contentColor = TvMaterialTheme.colorScheme.onSurface,
            focusedContainerColor = focusedContainerColor,
            focusedContentColor = focusedContentColor
        ),
        content = content
    )
}

@Composable
fun TvToggleCard(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null,
    shape: Shape = TvShapes.ListItem
) {
    TvActionCard(
        onClick = { onCheckedChange(!checked) },
        modifier = modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(checked)
        },
        enabled = enabled,
        selected = checked,
        shape = shape
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (icon != null) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(TvShapes.IconBox)
                        .background(
                            if (checked) {
                                TvMaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                            } else {
                                TvMaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.50f)
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    ShizukuIcon(
                        icon = icon,
                        modifier = Modifier.size(20.dp),
                        tint = if (checked) {
                            TvMaterialTheme.colorScheme.primary
                        } else {
                            TvMaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                TvText(
                    text = title,
                    style = TvMaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (!summary.isNullOrBlank()) {
                    TvText(
                        text = summary,
                        style = TvMaterialTheme.typography.bodySmall,
                        color = TvMaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            TvSwitch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
                modifier = Modifier.focusProperties { canFocus = false }
            )
        }
    }
}

@Composable
fun TvSettingsToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null
) {
    TvToggleCard(
        title = title,
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        summary = summary,
        enabled = enabled,
        icon = icon,
        shape = TvShapes.ListItem
    )
}

@Composable
fun TvSettingsClickRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null
) {
    TvActionCard(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = TvShapes.ListItem
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (icon != null) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(TvShapes.IconBox)
                        .background(TvMaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.50f)),
                    contentAlignment = Alignment.Center
                ) {
                    ShizukuIcon(
                        icon = icon,
                        modifier = Modifier.size(20.dp),
                        tint = TvMaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                TvText(
                    text = title,
                    style = TvMaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (!summary.isNullOrBlank()) {
                    TvText(
                        text = summary,
                        style = TvMaterialTheme.typography.bodySmall,
                        color = TvMaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
fun TvActionButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) {
    val shape = TvShapes.Button
    TvButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
        shape = TvButtonDefaults.shape(shape = shape),
        scale = TvButtonDefaults.scale(focusedScale = 1.04f),
        glow = TvButtonDefaults.glow(
            glow = Glow.None,
            focusedGlow = Glow.None,
            pressedGlow = Glow.None
        ),
        border = TvButtonDefaults.border(
            border = Border.None,
            focusedBorder = Border(
                border = BorderStroke(2.dp, TvMaterialTheme.colorScheme.inverseSurface),
                shape = shape
            ),
            pressedBorder = Border(
                border = BorderStroke(2.dp, TvMaterialTheme.colorScheme.inverseSurface),
                shape = shape
            )
        ),
        colors = TvButtonDefaults.colors(
            containerColor = TvMaterialTheme.colorScheme.primaryContainer,
            contentColor = TvMaterialTheme.colorScheme.onPrimaryContainer,
            focusedContainerColor = TvMaterialTheme.colorScheme.inverseSurface,
            focusedContentColor = TvMaterialTheme.colorScheme.inverseOnSurface
        ),
        content = content
    )
}

@Composable
fun TvSecondaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) {
    val shape = TvShapes.Button
    TvOutlinedButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
        shape = TvOutlinedButtonDefaults.shape(shape = shape),
        scale = TvOutlinedButtonDefaults.scale(focusedScale = 1.04f),
        border = TvOutlinedButtonDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, TvMaterialTheme.colorScheme.border.copy(alpha = 0.55f)),
                shape = shape
            ),
            focusedBorder = Border(
                border = BorderStroke(2.dp, TvMaterialTheme.colorScheme.inverseSurface),
                shape = shape
            ),
            pressedBorder = Border(
                border = BorderStroke(2.dp, TvMaterialTheme.colorScheme.inverseSurface),
                shape = shape
            )
        ),
        colors = TvOutlinedButtonDefaults.colors(
            contentColor = TvMaterialTheme.colorScheme.onSurface,
            focusedContainerColor = TvMaterialTheme.colorScheme.inverseSurface,
            focusedContentColor = TvMaterialTheme.colorScheme.inverseOnSurface
        ),
        content = content
    )
}

@Composable
fun TvDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    initialFocusRequester: FocusRequester? = null
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            if (initialFocusRequester != null) {
                LaunchedEffect(initialFocusRequester) {
                    runCatching { initialFocusRequester.requestFocus() }
                }
            }
            title()
        },
        text = text,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
        containerColor = TvMaterialTheme.colorScheme.surfaceVariant,
        shape = TvShapes.Dialog
    )
}
