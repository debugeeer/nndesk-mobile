// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.DeviceInfoItemUi
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.AccentTagPill

/**
 * 「设备」页底部可折叠「更多」只读设备分区：
 * - 默认收起，标题展示总数与展开箭头；
 * - 无论是否有受控电脑都会渲染，确保 0 台远端主机时仍能查看本机手机与主控端状态。
 */
@Composable
internal fun MoreDevicesSection(
    items: List<DeviceInfoItemUi>,
    onSelect: (DeviceInfoItemUi) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    var expanded by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shapes.card)
            .background(colors.surface)
            .border(1.dp, colors.border, shapes.card),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "更多",
                        style = NnDeskTheme.typography.heading,
                        color = colors.foreground,
                    )
                    Box(
                        modifier = Modifier
                            .clip(shapes.pill)
                            .background(colors.surfaceSubtle)
                            .border(1.dp, colors.border, shapes.pill)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = items.size.toString(),
                            style = NnDeskTheme.typography.xs.copy(fontWeight = FontWeight.Medium),
                            color = colors.muted,
                        )
                    }
                }
                Text(
                    text = "本机与账号主控端 · 只读状态",
                    style = NnDeskTheme.typography.xs,
                    color = colors.muted,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = if (expanded) "收起更多设备信息" else "展开更多设备信息",
                tint = colors.muted,
                modifier = Modifier
                    .size(22.dp)
                    .rotate(if (expanded) 180f else 0f),
            )
        }

        if (expanded) {
            HorizontalDivider(thickness = 1.dp, color = colors.border)
            if (items.isEmpty()) {
                Text(
                    text = "暂无设备信息",
                    style = NnDeskTheme.typography.sm,
                    color = colors.muted,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                )
            } else {
                items.forEachIndexed { index, item ->
                    if (index > 0) {
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = colors.border,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                    DeviceInfoRow(item = item, onClick = { onSelect(item) })
                }
            }
        }
    }
}

/**
 * 只读设备单行：状态圆点 + 名称/本机标记 + 平台与角色标签，点击只打开只读详情抽屉。
 */
@Composable
private fun DeviceInfoRow(
    item: DeviceInfoItemUi,
    onClick: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val isOnline = item.online == true

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 60.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (isOnline) colors.successDot else colors.subtle),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = item.name,
                    style = NnDeskTheme.typography.bodyMedium,
                    color = colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.isLocal) {
                    LocalTagPill()
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 4.dp),
            ) {
                AccentTagPill(text = item.platformLabel())
                Text(
                    text = item.kindLabel(),
                    style = NnDeskTheme.typography.xs,
                    color = colors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = "查看设备信息",
            tint = colors.subtle,
            modifier = Modifier.size(18.dp),
        )
    }
}

/**
 * 轻量「本机」胶囊，视觉上弱于可交互标签。
 */
@Composable
private fun LocalTagPill(modifier: Modifier = Modifier) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    Box(
        modifier = modifier
            .clip(shapes.pill)
            .background(colors.surfaceSubtle)
            .border(1.dp, colors.border, shapes.pill)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "本机",
            style = NnDeskTheme.typography.xs.copy(fontWeight = FontWeight.Medium),
            color = colors.muted,
        )
    }
}

/**
 * 「更多」设备只读信息抽屉：仅展示状态与元数据，不提供任何连接、远控、文件、终端或设备管理操作。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DeviceInfoSheet(
    item: DeviceInfoItemUi,
    onDismiss: () -> Unit,
    onCopyEndpointId: (String) -> Unit,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = shapes.bottomSheet,
        containerColor = colors.surface,
        scrimColor = colors.scrim,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 18.dp, end = 18.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PlatformBadge(platformLabel = item.platformLabel(), size = 44.dp)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = item.name,
                            style = NnDeskTheme.typography.heading,
                            color = colors.foreground,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (item.isLocal) {
                            LocalTagPill()
                        }
                    }
                    Text(
                        text = "${item.kindLabel()} · ${item.platformLabel()}",
                        style = NnDeskTheme.typography.xs,
                        color = colors.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                InfoStatusPill(online = item.online)
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shapes.ctrl)
                    .background(colors.surfaceSubtle)
                    .border(1.dp, colors.border, shapes.ctrl)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = colors.muted,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "此设备仅展示状态信息，不支持远程控制或设备操作",
                    style = NnDeskTheme.typography.xs,
                    color = colors.muted,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shapes.ctrl)
                    .background(colors.surfaceSubtle)
                    .border(1.dp, colors.border, shapes.ctrl)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                InfoMetaRow(label = "平台系统", value = item.platformLabel())
                InfoMetaRow(label = "设备类型", value = item.kindLabel())
                InfoMetaRow(label = "在线状态", value = onlineStatusLabel(item.online))
                item.lastSeenEpochSecs?.let { seen ->
                    InfoMetaRow(
                        label = "最近在线时间",
                        value = formatOfflineRelative(seen) ?: "未知",
                    )
                }
                EndpointMetaRow(
                    endpointId = item.endpointId,
                    onCopy = { onCopyEndpointId(item.endpointId) },
                )
                item.relayUrl?.takeIf { it.isNotBlank() }?.let { relay ->
                    InfoMetaRow(label = "中继地址", value = relay, mono = true)
                }
            }
        }
    }
}

@Composable
private fun PlatformBadge(
    platformLabel: String,
    size: Dp,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    val icon = when (platformLabel) {
        "Android", "iOS" -> Icons.Outlined.Smartphone
        "Windows", "macOS", "Linux" -> Icons.Outlined.Computer
        else -> Icons.Outlined.Devices
    }
    Box(
        modifier = Modifier
            .size(size)
            .clip(shapes.ctrl)
            .background(colors.accentSoft)
            .border(1.dp, colors.border, shapes.ctrl),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = platformLabel,
            tint = colors.accent,
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

@Composable
private fun InfoStatusPill(online: Boolean?) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    val isOnline = online == true
    val bg = if (isOnline) colors.successPillBg else colors.hover
    val fg = if (isOnline) colors.success else colors.muted
    val border = if (isOnline) colors.successPillBorder else colors.border

    Row(
        modifier = Modifier
            .clip(shapes.pill)
            .background(bg)
            .border(1.dp, border, shapes.pill)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (isOnline) colors.successDot else colors.subtle),
        )
        Text(
            text = onlineStatusLabel(online),
            style = NnDeskTheme.typography.xs.copy(fontWeight = FontWeight.Medium),
            color = fg,
        )
    }
}

@Composable
private fun InfoMetaRow(
    label: String,
    value: String,
    mono: Boolean = false,
) {
    val colors = NnDeskTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = label,
            style = NnDeskTheme.typography.xs,
            color = colors.muted,
            modifier = Modifier.width(88.dp),
        )
        Text(
            text = value,
            style = if (mono) NnDeskTheme.typography.monoXs else NnDeskTheme.typography.sm,
            color = colors.foreground,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun EndpointMetaRow(
    endpointId: String,
    onCopy: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "EndpointId",
            style = NnDeskTheme.typography.xs,
            color = colors.muted,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = endpointId,
                style = NnDeskTheme.typography.monoXs,
                color = colors.foreground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 36.dp)
                    .clip(shapes.ctrl)
                    .clickable(role = Role.Button, onClick = onCopy)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "复制",
                    style = NnDeskTheme.typography.smMedium,
                    color = colors.accent,
                )
            }
        }
    }
}

private fun onlineStatusLabel(online: Boolean?): String = when (online) {
    true -> "在线"
    false -> "离线"
    null -> "状态未知"
}
