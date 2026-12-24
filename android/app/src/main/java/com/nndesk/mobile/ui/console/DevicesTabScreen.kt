// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.ConsoleUiState
import com.nndesk.mobile.bridge.DeviceCardUi
import com.nndesk.mobile.bridge.DeviceInfoItemUi
import com.nndesk.mobile.bridge.DeviceReachability
import com.nndesk.mobile.bridge.DiscoverySourceUi
import com.nndesk.mobile.bridge.formatDeviceAddressLabel
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.AccentTagPill
import com.nndesk.mobile.ui.components.DeviceOsBadge
import com.nndesk.mobile.ui.components.OutlineActionButton
import com.nndesk.mobile.ui.components.PrimaryActionButton
import com.nndesk.mobile.ui.components.StatusPill

/**
 * Tab 1「设备」列表页：
 * - 非空态：清爽展示已绑定/同账号同步受控电脑卡片（点击任意电脑平滑进入独立设备详情页），
 *   并在底部顺滑衔接尚未绑定的局域网发现电脑；
 * - 空状态：修复首轮顶部大片空白失衡问题，使引导卡视觉重心自然舒展，并在下方直接衔接局域网已发现电脑快捷入口。
 */
@Composable
fun DevicesTabScreen(
    state: ConsoleUiState,
    onSwitchToAccount: () -> Unit,
    onSwitchToAssist: () -> Unit,
    onSelectDevice: (DeviceCardUi) -> Unit,
    onConnectLanPeer: (DeviceCardUi) -> Unit,
    onCopyEndpointId: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val savedEndpointSet = remember(state.devices) {
        state.devices.map { it.endpointId.lowercase() }.toSet()
    }
    val unsavedLanPeers = remember(state.lanPeers, savedEndpointSet) {
        state.lanPeers.filterNot { it.endpointId.lowercase() in savedEndpointSet }
    }
    // 只保存端点标识，显示条目始终从最新 moreDevices 响应式派生，避免同步/改名后抽屉展示旧快照。
    var selectedMoreEndpointId by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedMoreDevice = resolveSelectedMoreDevice(selectedMoreEndpointId, state.moreDevices)
    LaunchedEffect(selectedMoreEndpointId, state.moreDevices) {
        val reconciled = reconcileSelectedMoreEndpointId(selectedMoreEndpointId, state.moreDevices)
        if (reconciled != selectedMoreEndpointId) {
            selectedMoreEndpointId = reconciled
        }
    }

    if (state.devices.isEmpty()) {
        EmptyDevicesBalancedView(
            lanPeers = state.lanPeers,
            lanDiscoveryEnabled = state.preferences.enableLanDiscovery,
            lanDiscoveryActive = state.lanDiscoveryActive,
            moreDevices = state.moreDevices,
            onLoginServer = onSwitchToAccount,
            onEnterAssistCode = onSwitchToAssist,
            onConnectLanPeer = onConnectLanPeer,
            onSelectMoreDevice = { selectedMoreEndpointId = it.endpointId },
            modifier = modifier.fillMaxSize(),
        )
    } else {
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(items = state.devices, key = { it.deviceId }) { device ->
                DeviceSummaryCard(
                    device = device,
                    active = device.ownsSession(state.activeSessionEndpointId),
                    onClick = { onSelectDevice(device) },
                )
            }

            if (unsavedLanPeers.isNotEmpty()) {
                item(key = "lan-discovered-section") {
                    LanQuickDiscoveryCard(
                        lanPeers = unsavedLanPeers,
                        lanDiscoveryEnabled = state.preferences.enableLanDiscovery,
                        lanDiscoveryActive = state.lanDiscoveryActive,
                        onConnectLanPeer = onConnectLanPeer,
                        onOpenAssistTab = onSwitchToAssist,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }

            item(key = "more-devices-section") {
                MoreDevicesSection(
                    items = state.moreDevices,
                    onSelect = { selectedMoreEndpointId = it.endpointId },
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }

    selectedMoreDevice?.let { info ->
        DeviceInfoSheet(
            item = info,
            onDismiss = { selectedMoreEndpointId = null },
            onCopyEndpointId = onCopyEndpointId,
        )
    }
}

/**
 * 单台受控电脑列表卡片：点击整卡进入独立设备详情视图（指挥卡 + 快捷工具 + 常用应用网格）。
 */
@Composable
private fun DeviceSummaryCard(
    device: DeviceCardUi,
    active: Boolean,
    onClick: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    val isOnline = device.reachable(active)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 76.dp)
            .clip(shapes.card)
            .background(colors.surface)
            .border(
                width = 1.dp,
                color = if (active) colors.accent else colors.border,
                shape = shapes.card,
            )
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceOsBadge(os = device.os, online = isOnline, size = 40.dp)

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = device.name,
                    style = NnDeskTheme.typography.heading,
                    color = colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (device.favorite) {
                    Icon(
                        imageVector = Icons.Rounded.Star,
                        contentDescription = "已收藏",
                        tint = colors.warning,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (device.discoverySource == DiscoverySourceUi.ACCOUNT_SYNC) {
                    AccentTagPill(text = "同账号")
                }
            }

            Spacer(modifier = Modifier.height(3.dp))

            val metaText = when {
                active -> "远控会话进行中 · 点击管理或进入"
                !device.lanAddress.isNullOrBlank() -> formatDeviceAddressLabel(device.lanAddress.orEmpty())
                else -> device.shortEndpointLabel()
            }
            Text(
                text = metaText,
                style = if (active) {
                    NnDeskTheme.typography.xs
                } else {
                    NnDeskTheme.typography.monoXs
                },
                color = if (active) colors.accent else colors.subtle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        StatusPill(
            reachability = if (isOnline) DeviceReachability.ONLINE else device.reachability,
            offlineDetail = formatOfflineRelative(device.lastSeenEpochSecs),
        )

        Spacer(modifier = Modifier.width(4.dp))

        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = "进入设备详情",
            tint = colors.muted,
            modifier = Modifier.size(22.dp),
        )
    }
}

/**
 * 视觉重心自然舒展的空状态引导视图 + 下方顺滑衔接的局域网已发现电脑快捷卡片。
 */
@Composable
private fun EmptyDevicesBalancedView(
    lanPeers: List<DeviceCardUi>,
    lanDiscoveryEnabled: Boolean,
    lanDiscoveryActive: Boolean,
    moreDevices: List<DeviceInfoItemUi>,
    onLoginServer: () -> Unit,
    onEnterAssistCode: () -> Unit,
    onConnectLanPeer: (DeviceCardUi) -> Unit,
    onSelectMoreDevice: (DeviceInfoItemUi) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "empty-guide-card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shapes.card)
                    .background(colors.surface)
                    .border(1.dp, colors.border, shapes.card)
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(shapes.panel)
                            .background(colors.accentSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Devices,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(23.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "添加你的第一台远程电脑",
                            style = NnDeskTheme.typography.heading,
                            color = colors.foreground,
                        )
                        Text(
                            text = "同账号免密直连 · 常用应用 · 文件互传与终端",
                            style = NnDeskTheme.typography.xs,
                            color = colors.muted,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }

                Text(
                    text = "登录自建服务器即可自动同步名下全部受控电脑并开启免验证码直连；也可直接输入伙伴发来的 nnd1: 协助口令临时连接。",
                    style = NnDeskTheme.typography.body,
                    color = colors.muted,
                )

                PrimaryActionButton(
                    text = "登录自建服同步我的电脑",
                    onClick = onLoginServer,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlineActionButton(
                    text = "输入协助口令远控他人",
                    onClick = onEnterAssistCode,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        item(key = "empty-lan-card") {
            LanQuickDiscoveryCard(
                lanPeers = lanPeers,
                lanDiscoveryEnabled = lanDiscoveryEnabled,
                lanDiscoveryActive = lanDiscoveryActive,
                onConnectLanPeer = onConnectLanPeer,
                onOpenAssistTab = onEnterAssistCode,
            )
        }

        // 即使 0 台远端受控电脑，也保留本机手机与主控端的只读「更多」入口。
        item(key = "empty-more-devices-section") {
            MoreDevicesSection(
                items = moreDevices,
                onSelect = onSelectMoreDevice,
            )
        }
    }
}

@Composable
private fun LanQuickDiscoveryCard(
    lanPeers: List<DeviceCardUi>,
    lanDiscoveryEnabled: Boolean,
    lanDiscoveryActive: Boolean,
    onConnectLanPeer: (DeviceCardUi) -> Unit,
    onOpenAssistTab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shapes.card)
            .background(colors.surface)
            .border(1.dp, colors.border, shapes.card)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "局域网已发现电脑",
                style = NnDeskTheme.typography.heading,
                color = colors.foreground,
            )
            AccentTagPill(
                text = if (lanDiscoveryActive) "LAN 实时发现" else "同网段直连",
                isSuccess = lanDiscoveryActive,
            )
        }

        if (lanPeers.isEmpty()) {
            val emptyDesc = if (lanDiscoveryEnabled) {
                "手机与电脑连接同一 Wi-Fi 后，开启局域网发现的电脑会自动出现在此处，一键低延迟直连。"
            } else {
                "当前已关闭局域网自动发现，可在「我的 → 网络」中重新开启。"
            }
            Text(
                text = emptyDesc,
                style = NnDeskTheme.typography.sm,
                color = colors.muted,
            )
            Box(
                modifier = Modifier
                    .defaultMinSize(minHeight = NnDeskTheme.spacing.minTouchTarget)
                    .clip(shapes.ctrl)
                    .clickable(role = Role.Button, onClick = onOpenAssistTab),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = "前往「远程协助」通过 IP 或口令连接 ›",
                    style = NnDeskTheme.typography.smMedium,
                    color = colors.accent,
                )
            }
        } else {
            lanPeers.forEachIndexed { idx, peer ->
                if (idx > 0) {
                    HorizontalDivider(thickness = 1.dp, color = colors.border)
                }
                LanPeerRow(
                    peer = peer,
                    onConnect = { onConnectLanPeer(peer) },
                )
            }
        }
    }
}
