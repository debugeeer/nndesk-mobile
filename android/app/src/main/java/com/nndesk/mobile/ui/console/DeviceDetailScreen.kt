// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.ConsoleBridge
import com.nndesk.mobile.bridge.DeviceAppsSectionUi
import com.nndesk.mobile.bridge.DeviceCardUi
import com.nndesk.mobile.bridge.DeviceMutationResultUi
import com.nndesk.mobile.bridge.DiscoverySourceUi
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.nndesk.mobile.bridge.SessionLifecyclePhase
import com.nndesk.mobile.bridge.RemoteAppItemUi
import com.nndesk.mobile.bridge.RemotePowerCommand
import com.nndesk.mobile.bridge.SessionInteractionMode
import com.nndesk.mobile.bridge.requiresCredentialForQuickLaunch
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.ConfirmActionDialog
import com.nndesk.mobile.ui.components.SingleInputDialog
import kotlinx.coroutines.launch

/**
 * 删除受控主机的诚实确认文案：服务端会持久解除主机绑定，不会在下次同步时自动重新出现。
 */
internal const val DELETE_DEVICE_TOMBSTONE_MESSAGE =
    "删除后将从当前账号的所有设备列表移除，如需恢复请在目标电脑上重新绑定。"

/** 本地保存设备只删除本机记录，不得暗示已经解绑服务端或目标电脑。 */
internal const val DELETE_LOCAL_DEVICE_MESSAGE =
    "仅从本机保存的设备列表移除，不会解绑服务端账号或目标电脑；之后仍可通过局域网发现或重新添加。"

/**
 * 指挥卡和管理菜单共享本机会话归属，所有远端动作经过同一授权入口。
 */
@Composable
internal fun DeviceDetailScreen(
    device: DeviceCardUi,
    appsSection: DeviceAppsSectionUi,
    activeSessionPeerName: String?,
    bridge: ConsoleBridge,
    onBack: () -> Unit,
    onEnterDesktop: (mode: SessionInteractionMode?, launchApp: RemoteAppItemUi?, pinOrPassword: String) -> Unit,
    onReturnActiveSession: () -> Unit,
    onOpenFileTransfer: (pinOrPassword: String) -> Unit,
    onOpenTerminal: (pinOrPassword: String) -> Unit,
    onOpenPortForward: (pinOrPassword: String) -> Unit,
    modifier: Modifier = Modifier,
    activeSessionEndpointId: String? = null,
    cachedCredential: String? = null,
    legacyServerMode: Boolean = false,
    onCacheCredential: (String) -> Unit = {},
) {
    val colors = NnDeskTheme.colors
    val scope = rememberCoroutineScope()
    val activeSessionForThisPeer = device.ownsSession(activeSessionEndpointId)
    val reachable = device.reachable(activeSessionForThisPeer)
    val controller = if (activeSessionForThisPeer) bridge.activeSessionController() else null
    val phase = controller?.let { live ->
        remember(live) { live.state.map { it.phase }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(initialValue = live.state.value.phase).value
    }
    val reusableSession = phase == SessionLifecyclePhase.STREAMING || phase == SessionLifecyclePhase.RECONNECTING
    val needsQuickLaunchCredential = requiresCredentialForQuickLaunch(
        device = device,
        cachedCredential = cachedCredential,
        hasActiveSession = reusableSession,
    )
    val reusableCredential = if (device.isSameAccountTrusted || reusableSession) {
        ""
    } else {
        cachedCredential.orEmpty().trim()
    }

    var showMoreDrawer by remember(device.deviceId) { mutableStateOf(false) }
    var showRenameDialog by remember(device.deviceId) { mutableStateOf(false) }
    var renameSubmitting by remember(device.deviceId) { mutableStateOf(false) }
    var renameError by remember(device.deviceId) { mutableStateOf<String?>(null) }
    var showDeleteConfirm by remember(device.deviceId, activeSessionForThisPeer) { mutableStateOf(false) }
    var deleteSubmitting by remember(device.deviceId) { mutableStateOf(false) }
    var deleteError by remember(device.deviceId) { mutableStateOf<String?>(null) }
    var showWolDialog by remember(device.deviceId) { mutableStateOf(false) }
    var wolSubmitting by remember(device.deviceId) { mutableStateOf(false) }
    var wolError by remember(device.deviceId) { mutableStateOf<String?>(null) }
    var pendingPowerConfirm by remember(device.deviceId, reachable) { mutableStateOf<RemotePowerCommand?>(null) }
    var pendingCredentialAction by remember(device.deviceId, device.endpointId, reachable) {
        mutableStateOf<PendingDeviceCredentialAction?>(null)
    }
    var offlineHint by remember(device.deviceId, reachable) { mutableStateOf<String?>(null) }

    /** 离线点击仍解释恢复条件，自定义路径管理不经过远端门禁。 */
    fun requireOnlineOrHint(featureName: String, action: () -> Unit) {
        if (reachable) {
            offlineHint = null
            action()
        } else {
            offlineHint = "「${device.name}」当前离线，无法打开$featureName"
        }
    }

    /** 统一凭据闭环：同账号信任/活跃会话/已缓存凭据直接执行，否则弹出凭据抽屉验证后再执行。 */
    fun runWithCredential(action: PendingDeviceCredentialAction) {
        if (needsQuickLaunchCredential) {
            pendingCredentialAction = action
        } else {
            dispatchCredentialAction(
                action = action,
                credential = reusableCredential,
                device = device,
                bridge = bridge,
                onEnterDesktop = onEnterDesktop,
                onOpenFileTransfer = onOpenFileTransfer,
                onOpenTerminal = onOpenTerminal,
                onOpenPortForward = onOpenPortForward,
            )
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.surfaceSubtle),
    ) {
        DeviceDetailTopBar(
            device = device,
            activeSession = activeSessionForThisPeer,
            onForgetCredential = if (!cachedCredential.isNullOrBlank()) ({ onCacheCredential("") }) else null,
            onBack = onBack,
            onRefreshAll = {
                bridge.refreshDevices()
                if (reachable) {
                    runWithCredential(PendingDeviceCredentialAction.RefreshApps)
                }
            },
            onRename = {
                renameError = null
                showRenameDialog = true
            },
            onToggleFavorite = {
                scope.launch { bridge.setDeviceFavorite(device.deviceId, !device.favorite) }
            },
            onConfigureWol = {
                wolError = null
                showWolDialog = true
            },
            onDelete = {
                deleteError = null
                showDeleteConfirm = true
            },
        )

        androidx.compose.material3.HorizontalDivider(color = colors.border, thickness = 1.dp)
        if (!activeSessionForThisPeer && !activeSessionPeerName.isNullOrBlank()) {
            ActiveSessionReturnStrip(
                peerName = activeSessionPeerName,
                onReturnSession = onReturnActiveSession,
                onDisconnect = { bridge.disconnectAllSessions("detail_banner_disconnect") },
            )
        }

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val isWideTablet = maxWidth >= 560.dp
            val contentMaxWidth = if (isWideTablet) 760.dp else NnDeskTheme.spacing.consoleMaxWidth
            val appGridCols = if (isWideTablet) 3 else 2

            Column(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                if (offlineHint != null) {
                    OfflineActionHintRow(
                        hint = offlineHint.orEmpty(),
                        onDismiss = { offlineHint = null },
                    )
                }

                DeviceCommandCard(device, reachable, activeSessionForThisPeer,
                    phase = phase,
                    onPrimary = {
                        when {
                            activeSessionForThisPeer -> onReturnActiveSession()
                            reachable -> runWithCredential(PendingDeviceCredentialAction.EnterDesktop(null, null))
                            device.canWakeOnLan -> scope.launch { bridge.wakeDevice(device.deviceId) }
                        }
                    },
                    onSecondary = {
                        when {
                            activeSessionForThisPeer -> bridge.disconnectAllSessions("detail_disconnect")
                            reachable -> runWithCredential(PendingDeviceCredentialAction.EnterDesktop(SessionInteractionMode.VIEW_ONLY, null))
                            else -> showWolDialog = true
                        }
                    },
                )
                DeviceToolCards(reachable,
                    onFiles = { requireOnlineOrHint("文件传输") { runWithCredential(PendingDeviceCredentialAction.OpenFileTransfer) } },
                    onTerminal = { requireOnlineOrHint("远程终端") { runWithCredential(PendingDeviceCredentialAction.OpenTerminal) } },
                    onPorts = { requireOnlineOrHint("端口映射") { runWithCredential(PendingDeviceCredentialAction.OpenPortForward) } },
                    onPower = { showMoreDrawer = true },
                )
                QuickLaunchAppsSection(
                    endpointId = device.endpointId,
                    reachable = reachable,
                    columns = appGridCols,
                    section = appsSection,
                    autoRefreshOnAppear = !needsQuickLaunchCredential,
                    onRefreshApps = {
                        if (reachable) {
                            runWithCredential(PendingDeviceCredentialAction.RefreshApps)
                        } else {
                            offlineHint = "「${device.name}」当前离线，待电脑上线后即可刷新加载应用"
                        }
                    },
                    onLaunchApp = { app ->
                        requireOnlineOrHint("应用「${app.name}」") {
                            runWithCredential(PendingDeviceCredentialAction.EnterDesktop(mode = null, app = app))
                        }
                    },
                    onAddCustomApp = { name, path, args ->
                        bridge.addCustomRemoteApp(device.endpointId, name, path, args)
                    },
                    onRemoveCustomApp = { app ->
                        bridge.removeCustomRemoteApp(device.endpointId, app.executablePath)
                    },
                )
            }
        }
    }

    if (showMoreDrawer) {
        DeviceMoreActionsSheet(
            device = device,
            isOnline = reachable,
            onDismiss = { showMoreDrawer = false },
            onLockRemoteScreen = {
                showMoreDrawer = false
                requireOnlineOrHint("远程锁屏") {
                    runWithCredential(PendingDeviceCredentialAction.PowerAction(RemotePowerCommand.LOCK_SCREEN))
                }
            },
            onWakeOnLan = {
                showMoreDrawer = false
                scope.launch { bridge.wakeDevice(device.deviceId) }
            },
            onConfigureWol = {
                showMoreDrawer = false
                showWolDialog = true
            },
            onRequestRestart = {
                showMoreDrawer = false
                requireOnlineOrHint("重启指令") {
                    pendingPowerConfirm = RemotePowerCommand.RESTART
                }
            },
            onRequestShutdown = {
                showMoreDrawer = false
                requireOnlineOrHint("关机指令") {
                    pendingPowerConfirm = RemotePowerCommand.SHUTDOWN
                }
            },
        )
    }

    if (showRenameDialog) {
        SingleInputDialog(
            title = "重命名电脑",
            initialValue = device.name,
            placeholder = "输入便于识别的备注名",
            confirmEnabled = !renameSubmitting,
            errorMessage = renameError,
            onConfirm = { newName ->
                if (!renameSubmitting) {
                    renameSubmitting = true
                    renameError = null
                    scope.launch {
                        when (val result = bridge.renameDevice(device.deviceId, newName)) {
                            DeviceMutationResultUi.Success -> {
                                showRenameDialog = false
                                renameError = null
                            }
                            is DeviceMutationResultUi.Failure -> renameError = result.message
                        }
                        renameSubmitting = false
                    }
                }
            },
            onDismiss = {
                if (!renameSubmitting) {
                    showRenameDialog = false
                    renameError = null
                }
            },
        )
    }

    if (showDeleteConfirm && !activeSessionForThisPeer) {
        ConfirmActionDialog(
            title = "删除设备",
            message = if (device.discoverySource == DiscoverySourceUi.ACCOUNT_SYNC) {
                DELETE_DEVICE_TOMBSTONE_MESSAGE
            } else {
                DELETE_LOCAL_DEVICE_MESSAGE
            },
            confirmLabel = if (deleteSubmitting) "删除中…" else "删除",
            confirmEnabled = !deleteSubmitting,
            errorMessage = deleteError,
            onConfirm = {
                if (!deleteSubmitting) {
                    deleteSubmitting = true
                    deleteError = null
                    scope.launch {
                        when (val result = bridge.deleteDevice(device.deviceId)) {
                            DeviceMutationResultUi.Success -> {
                                deleteSubmitting = false
                                showDeleteConfirm = false
                                onBack()
                            }
                            is DeviceMutationResultUi.Failure -> {
                                deleteError = result.message
                                deleteSubmitting = false
                            }
                        }
                    }
                }
            },
            onDismiss = {
                if (!deleteSubmitting) {
                    showDeleteConfirm = false
                    deleteError = null
                }
            },
        )
    }

    if (showWolDialog) {
        WolConfigurationDialog(
            device = device,
            submitting = wolSubmitting,
            errorMessage = wolError,
            onDraftEdited = { wolError = null },
            onSave = { mac, broadcast, port ->
                if (!wolSubmitting) {
                    wolSubmitting = true
                    wolError = null
                    scope.launch {
                        when (val result = bridge.configureDeviceWol(device.deviceId, mac, broadcast, port)) {
                            DeviceMutationResultUi.Success -> {
                                showWolDialog = false
                                wolError = null
                            }
                            is DeviceMutationResultUi.Failure -> wolError = result.message
                        }
                        wolSubmitting = false
                    }
                }
            },
            onDismiss = {
                if (!wolSubmitting) {
                    showWolDialog = false
                    wolError = null
                }
            },
        )
    }

    pendingCredentialAction?.takeIf { reachable }?.let { action ->
        QuickLaunchCredentialSheet(
            deviceName = device.name,
            appName = (action as? PendingDeviceCredentialAction.EnterDesktop)?.app?.name.orEmpty(),
            initialCredential = cachedCredential.orEmpty(),
            actionTitle = action.confirmLabel(),
            legacyServerMode = legacyServerMode,
            onDismiss = { pendingCredentialAction = null },
            onConfirm = { enteredCredential ->
                onCacheCredential(enteredCredential)
                pendingCredentialAction = null
                dispatchCredentialAction(
                    action = action,
                    credential = enteredCredential,
                    device = device,
                    bridge = bridge,
                    onEnterDesktop = onEnterDesktop,
                    onOpenFileTransfer = onOpenFileTransfer,
                    onOpenTerminal = onOpenTerminal,
                    onOpenPortForward = onOpenPortForward,
                )
            },
        )
    }

    pendingPowerConfirm?.let { cmd ->
        val actionText = if (cmd == RemotePowerCommand.RESTART) "重启" else "关闭"
        ConfirmActionDialog(
            title = "${actionText}远端电脑",
            message = "确定立即${actionText}「${device.name}」吗？远端未保存的工作可能会丢失。",
            confirmLabel = "确认$actionText",
            onConfirm = {
                pendingPowerConfirm = null
                requireOnlineOrHint(actionText) { runWithCredential(PendingDeviceCredentialAction.PowerAction(cmd)) }
            },
            onDismiss = { pendingPowerConfirm = null },
        )
    }
}

/** 设备详情页所有需要凭据鉴权的远端操作联合模型（桌面/应用/独立工具/刷新应用/远程电源）。 */
private sealed interface PendingDeviceCredentialAction {
    data class EnterDesktop(val mode: SessionInteractionMode?, val app: RemoteAppItemUi?) : PendingDeviceCredentialAction
    data object OpenFileTransfer : PendingDeviceCredentialAction
    data object OpenTerminal : PendingDeviceCredentialAction
    data object OpenPortForward : PendingDeviceCredentialAction
    data object RefreshApps : PendingDeviceCredentialAction
    data class PowerAction(val command: RemotePowerCommand) : PendingDeviceCredentialAction

    fun confirmLabel(): String = when (this) {
        is EnterDesktop -> when {
            app != null -> "连接并启动"
            mode == SessionInteractionMode.VIEW_ONLY -> "进入观看模式"
            else -> "连接远程桌面"
        }
        OpenFileTransfer -> "连接并打开文件"
        OpenTerminal -> "连接并打开终端"
        OpenPortForward -> "连接并端口映射"
        RefreshApps -> "验证并刷新应用"
        is PowerAction -> "验证并执行指令"
    }
}

private fun dispatchCredentialAction(
    action: PendingDeviceCredentialAction,
    credential: String,
    device: DeviceCardUi,
    bridge: ConsoleBridge,
    onEnterDesktop: (SessionInteractionMode?, RemoteAppItemUi?, String) -> Unit,
    onOpenFileTransfer: (String) -> Unit,
    onOpenTerminal: (String) -> Unit,
    onOpenPortForward: (String) -> Unit,
) = when (action) {
    is PendingDeviceCredentialAction.EnterDesktop -> onEnterDesktop(action.mode, action.app, credential)
    PendingDeviceCredentialAction.OpenFileTransfer -> onOpenFileTransfer(credential)
    PendingDeviceCredentialAction.OpenTerminal -> onOpenTerminal(credential)
    PendingDeviceCredentialAction.OpenPortForward -> onOpenPortForward(credential)
    PendingDeviceCredentialAction.RefreshApps -> bridge.refreshRemoteApps(device, credential)
    is PendingDeviceCredentialAction.PowerAction -> bridge.triggerRemotePower(device, action.command, credential)
}
