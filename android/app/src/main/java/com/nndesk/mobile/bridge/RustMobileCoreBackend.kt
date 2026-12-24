// @author kongweiguang
package com.nndesk.mobile.bridge

import android.content.Context
import android.os.Build
import android.util.Log
import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreOs
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreSettings
import com.nndesk.mobile.bridge.RustCoreMappers.toUiAccount
import com.nndesk.mobile.bridge.RustCoreMappers.toUiApp
import com.nndesk.mobile.bridge.RustCoreMappers.toUiCard
import com.nndesk.mobile.bridge.RustCoreMappers.toUiInfo
import com.nndesk.mobile.bridge.RustCoreMappers.toUiParsed
import com.nndesk.mobile.bridge.RustCoreMappers.toUiRecent
import com.nndesk.mobile.bridge.RustSystemHelpers.executeOneShotPower
import com.nndesk.mobile.bridge.RustSystemHelpers.queryScreenMaxRefreshRate
import com.nndesk.mobile.core.MobileAuthKind
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileMasterKeyProvider
import com.nndesk.mobile.core.MobileRuntimeConfig
import com.nndesk.mobile.core.NnDeskNativeBridge
import com.nndesk.mobile.service.ClipboardBridge
import com.nndesk.mobile.service.KeystoreMasterKeyProvider
import com.nndesk.mobile.service.SafUriFileBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 生产环境 Rust `MobileCoreRuntime` 后端实现，由 `AndroidConsoleBridge` 自动装配。
 */
class RustMobileCoreBackend(
    private val appContext: Context,
    private val keystoreProvider: KeystoreMasterKeyProvider,
    private val clipboardBridge: ClipboardBridge,
    private val safUriBridge: SafUriFileBridge,
    private val deviceCredentials: DeviceCredentialCache = DeviceCredentialCache(),
) : MobileRuntimeBackend {

    private var ownershipJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtime: MobileCoreRuntime

    @Volatile
    private var activeSession: RustSessionControllerAdapter? = null

    /** 前台心跳同步单次并发闸门，避免恢复回调与 30s 定时器叠加请求。 */
    private val heartbeatSyncInFlight = AtomicBoolean(false)

    private val _state: MutableStateFlow<ConsoleUiState>
    override val state: StateFlow<ConsoleUiState>
    private val accountCoordinator: RustAccountCoordinator

    init {
        NnDeskNativeBridge.ensureInitialized(appContext)

        val foreignKeyProvider = object : MobileMasterKeyProvider {
            override fun loadMasterKey(): ByteArray? = keystoreProvider.loadMasterKey()
            override fun storeMasterKey(key: ByteArray) { keystoreProvider.storeMasterKey(key) }
            override fun deleteMasterKey() { keystoreProvider.deleteMasterKey() }
        }
        val friendlyDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "nnDesk Android" }
        runtime = MobileCoreRuntime.create(
            config = MobileRuntimeConfig(
                filesDir = appContext.filesDir.absolutePath,
                cacheDir = appContext.cacheDir.absolutePath,
                deviceName = friendlyDeviceName,
            ),
            keyProvider = foreignKeyProvider,
        )
        _state = MutableStateFlow(ConsoleUiState(localEndpointId = runtime.localEndpointId()))
        state = _state.asStateFlow()
        accountCoordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = _state,
            reloadSnapshot = ::reloadSnapshotFromCore,
            emitBanner = ::emitBanner,
            refreshMoreDevices = ::refreshMoreDevicesNow,
        )
        // 本机手机条目不依赖账号或远端主机，初始化后立即入列。
        refreshMoreDevicesNow()
        reloadSnapshotFromCore(autoSelectFirstOnline = true)
        if (runtime.accountSnapshot().signedIn) {
            refreshDevices()
        }
    }

    override fun syncPreferences(preferences: MobilePreferencesUi) {
        scope.launch {
            runCatching {
                val friendlyName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "nnDesk Android" }
                runtime.saveSettings(preferences.toCoreSettings(friendlyName))
            }
        }
    }

    override fun onNetworkChanged() {
        scope.launch {
            runCatching { runtime.notifyNetworkChanged() }
            reloadSnapshotFromCore(autoSelectFirstOnline = false)
        }
    }

    override fun setLanDiscoveryEnabled(enabled: Boolean) {
        scope.launch {
            runCatching { runtime.setLanDiscoveryEnabled(enabled) }
            if (enabled) {
                reloadSnapshotFromCore(autoSelectFirstOnline = false)
            }
        }
    }

    override fun refreshDevices() {
        _state.update { it.copy(refreshingDevices = true) }
        scope.launch {
            if (runtime.accountSnapshot().signedIn) {
                runCatching { runtime.syncAccountDevices() }
            }
            reloadSnapshotNow(autoSelectFirstOnline = false)
            _state.update { it.copy(refreshingDevices = false) }
        }
    }

    /**
     * 前台心跳同步只拉取账号心跳与设备列表，任何后台网络抖动只记日志不打扰用户。
     */
    override fun refreshAccountHeartbeatAndDevices() {
        if (!_state.value.account.loggedIn) return
        if (!heartbeatSyncInFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                runCatching { runtime.refreshAccountHeartbeatAndDevices() }
                    .onSuccess {
                        reloadSnapshotNow(autoSelectFirstOnline = false, silentFailure = true)
                    }
                    .onFailure { err ->
                        Log.w("NnDeskCore", "silent account heartbeat sync failed: ${readableError(err)}")
                    }
            } finally {
                heartbeatSyncInFlight.set(false)
            }
        }
    }

    override suspend fun renameDevice(deviceId: String, newName: String): DeviceMutationResultUi =
        withContext(Dispatchers.IO) {
            runCatching { runtime.renameDevice(deviceId, newName) }
                .fold(
                    onSuccess = {
                        reloadSnapshotNow(autoSelectFirstOnline = false)
                        emitBanner("已重命名电脑", isError = false)
                        DeviceMutationResultUi.Success
                    },
                    onFailure = { err ->
                        val message = readableError(err)
                        emitBanner(message, isError = true)
                        DeviceMutationResultUi.Failure(message)
                    },
                )
        }

    override suspend fun setDeviceFavorite(deviceId: String, favorite: Boolean): DeviceMutationResultUi =
        withContext(Dispatchers.IO) {
            runCatching { runtime.setDeviceFavorite(deviceId, favorite) }
                .fold(
                    onSuccess = {
                        reloadSnapshotNow(autoSelectFirstOnline = false)
                        DeviceMutationResultUi.Success
                    },
                    onFailure = { err ->
                        val message = readableError(err)
                        emitBanner(message, isError = true)
                        DeviceMutationResultUi.Failure(message)
                    },
                )
        }

    override suspend fun configureDeviceWol(
        deviceId: String,
        macAddress: String,
        broadcastAddr: String,
        port: Int,
    ): DeviceMutationResultUi = withContext(Dispatchers.IO) {
        val macOpt = macAddress.trim().ifEmpty { null }
        val bcastOpt = broadcastAddr.trim().ifEmpty { null }
        runCatching { runtime.configureDeviceWol(deviceId, macOpt, bcastOpt, port) }
            .fold(
                onSuccess = {
                    reloadSnapshotNow(autoSelectFirstOnline = false)
                    emitBanner("已保存远程开机物理地址", isError = false)
                    DeviceMutationResultUi.Success
                },
                onFailure = { err ->
                    val message = readableError(err)
                    emitBanner(message, isError = true)
                    DeviceMutationResultUi.Failure(message)
                },
            )
    }

    override suspend fun wakeDevice(deviceId: String): DeviceMutationResultUi =
        withContext(Dispatchers.IO) {
            runCatching { runtime.wakeDevice(deviceId) }
                .fold(
                    onSuccess = {
                        emitBanner("已发送 WoL 唤醒指令，等待电脑上线…", isError = false)
                        DeviceMutationResultUi.Success
                    },
                    onFailure = { err ->
                        val message = readableError(err)
                        emitBanner(message, isError = true)
                        DeviceMutationResultUi.Failure(message)
                    },
                )
        }

    /** 与详情页共用端点归属判定，避免删除正在连接的局域网设备。 */
    override suspend fun deleteDevice(deviceId: String): DeviceMutationResultUi {
        val current = knownDevices().find { it.deviceId == deviceId }
        if (current?.ownsSession(activeSession?.state?.value?.takeIf { it.hasLiveOwnership }?.endpointId) == true) {
            val message = "正在远控该电脑，请先断开连接后再删除"
            emitBanner(message, isError = true)
            return DeviceMutationResultUi.Failure(message)
        }
        return withContext(Dispatchers.IO) {
            runCatching { runtime.deleteDevice(deviceId) }
                .fold(
                    onSuccess = {
                        reloadSnapshotNow(autoSelectFirstOnline = true)
                        emitBanner("已移除设备", isError = false)
                        DeviceMutationResultUi.Success
                    },
                    onFailure = { err ->
                        val message = readableError(err)
                        emitBanner(message, isError = true)
                        DeviceMutationResultUi.Failure(message)
                    },
                )
        }
    }

    override fun triggerRemotePower(device: DeviceCardUi, command: RemotePowerCommand, pinOrPassword: String) {
        val live = activeSession
        if (live != null && live.state.value.hasLiveOwnership && live.state.value.endpointId.equals(device.endpointId, ignoreCase = true)) {
            live.sendPowerCommand(command)
            return
        }
        scope.launch {
            runCatching {
                executeOneShotPower(
                    runtime, device, command, pinOrPassword,
                    deviceCredentials,
                )
                emitBanner("已向「${device.name}」发送电源指令", isError = false)
            }.onFailure {
                deviceCredentials.rejected(device.deviceId, device.endpointId, pinOrPassword, it)
                emitBanner(readableError(it), isError = true)
            }
        }
    }

    override fun parseAssistInput(rawText: String): ParsedAssistInputUi {
        val coreParsed = runCatching { runtime.parseAssistInput(rawText).toUiParsed() }
            .getOrElse { return AssistTicketParser.parse(rawText) }
        if (coreParsed.pin.isNotEmpty()) return coreParsed
        val fallbackPin = AssistTicketParser.parse(rawText).pin
        return if (fallbackPin.isNotEmpty()) coreParsed.copy(pin = fallbackPin) else coreParsed
    }

    override fun toggleRecentPeerFavorite(endpointId: String) {
        val cur = _state.value.recentPeers.find { it.endpointId == endpointId } ?: return
        scope.launch {
            runCatching {
                runtime.saveRecentPeer(
                    endpointId = cur.endpointId,
                    displayName = cur.displayName,
                    ticketOrId = cur.ticketOrId,
                    os = cur.os.toCoreOs(),
                    starred = !cur.favorite,
                )
                reloadSnapshotFromCore(autoSelectFirstOnline = false)
            }
        }
    }

    override fun removeRecentPeer(endpointId: String) {
        scope.launch {
            runCatching {
                runtime.removeRecentPeer(endpointId)
                reloadSnapshotFromCore(autoSelectFirstOnline = false)
            }
        }
    }

    override fun clearRecentPeers() {
        scope.launch {
            runCatching {
                runtime.clearRecentPeers()
                reloadSnapshotFromCore(autoSelectFirstOnline = false)
                emitBanner("已清空最近连接记录", isError = false)
            }
        }
    }

    override fun probeServer(serverUrl: String) =
        accountCoordinator.probeServer(serverUrl)

    override fun onServerUrlDraftChanged(serverUrl: String) =
        accountCoordinator.onServerUrlDraftChanged(serverUrl)

    override fun loginAccount(serverUrl: String, username: String, password: String) =
        accountCoordinator.loginAccount(serverUrl, username, password)

    override fun registerAccount(
        serverUrl: String,
        username: String,
        password: String,
        inviteCode: String?,
    ) = accountCoordinator.registerAccount(serverUrl, username, password, inviteCode)

    override fun syncAccountDevices() =
        accountCoordinator.syncAccountDevices()

    override fun logoutAccount() =
        accountCoordinator.logoutAccount()

    override fun exportDiagnosticLogs(): String = runtime.exportDiagnosticLogs()

    override fun openRemoteSession(
        params: ConnectSessionParams,
        preferences: MobilePreferencesUi,
        onSessionActiveChanged: (active: Boolean, peerName: String?, micActive: Boolean) -> Unit,
    ): RemoteSessionController {
        val existing = activeSession
        if (
            existing != null && existing.state.value.hasLiveOwnership &&
            existing.state.value.endpointId.equals(params.targetTicketOrEndpoint, ignoreCase = true)
        ) {
            params.initialMode?.let { existing.setInteractionMode(it) }
            params.initialLaunchApp?.let { existing.launchRemoteApp(it) }
            return existing
        }
        existing?.disconnect()

        val allKnownDevices = _state.value.devices + _state.value.lanPeers
        val savedCard = params.deviceId?.let { id -> allKnownDevices.find { it.deviceId == id } }
            ?: allKnownDevices.find { it.endpointId.equals(params.targetTicketOrEndpoint, ignoreCase = true) }
        val peerLabel = params.displayNameHint
            ?: savedCard?.name
            ?: shortenEndpointId(params.targetTicketOrEndpoint)
        val maxHz = queryScreenMaxRefreshRate(appContext)
        val req = buildMobileConnectRequest(
            params = params,
            matchedCard = savedCard,
            preferences = preferences,
            maxScreenFps = maxHz,
            savedAuthKind = savedCard?.let { cachedAuthKind(it.deviceId, it.endpointId) },
        )

        val controller = RustSessionControllerAdapter(
            runtime = runtime,
            connectRequest = req,
            initialDisplayName = peerLabel,
            initialDeviceId = req.deviceId,
            defaultLandscape = preferences.defaultLandscape,
            initialLaunchApp = params.initialLaunchApp,
            clipboardBridge = clipboardBridge,
            onForegroundStateChanged = onSessionActiveChanged,
            onConnectionFailure = { deviceCredentials.rejected(savedCard?.deviceId, savedCard?.endpointId.orEmpty(), params.pinOrPassword, it) },
            onSessionClosed = { closedCtrl ->
                if (activeSession === closedCtrl) {
                    ownershipJob?.cancel()
                    activeSession = null
                    _state.update { it.copy(activeSessionPeerName = null, activeSessionEndpointId = null) }
                    reloadSnapshotFromCore(autoSelectFirstOnline = false)
                }
            },
            onAuthKindConfirmed = { authKind ->
                savedCard?.let { deviceCredentials.confirmed(it, params.pinOrPassword, authKind) }
            },
        )
        ownershipJob?.cancel()
        activeSession = controller
        ownershipJob = scope.launch {
            controller.state.map { if (it.hasLiveOwnership) it.endpointId to it.peerName else null }
                .distinctUntilChanged().collect { owner ->
                    _state.update { if (activeSession !== controller) it else it.copy(activeSessionEndpointId = owner?.first, activeSessionPeerName = owner?.second) }
                }
        }
        reloadSnapshotFromCore(autoSelectFirstOnline = false)
        return controller
    }

    override fun activeSessionController(): RemoteSessionController? = activeSession

    override fun openTerminal(
        endpointOrTicket: String,
        peerName: String,
        pinOrPassword: String,
        deviceId: String?,
    ): TerminalController =
        RustTerminalControllerAdapter(
            runtime = runtime,
            target = createMobileToolTarget(endpointOrTicket, pinOrPassword, activeSession, knownDevices(), deviceId, cachedAuthKind(deviceId, endpointOrTicket)),
            peerName = peerName,
            onConnectionFailure = { deviceCredentials.rejected(deviceId, endpointOrTicket, pinOrPassword, it) },
            clipboardBridge = clipboardBridge,
        )

    override fun openFileTransfer(
        endpointOrTicket: String,
        peerName: String,
        pinOrPassword: String,
        deviceId: String?,
    ): FileTransferController =
        RustFileTransferControllerAdapter(
            runtime = runtime,
            target = createMobileToolTarget(endpointOrTicket, pinOrPassword, activeSession, knownDevices(), deviceId, cachedAuthKind(deviceId, endpointOrTicket)),
            peerName = peerName,
            onConnectionFailure = { deviceCredentials.rejected(deviceId, endpointOrTicket, pinOrPassword, it) },
            safUriBridge = safUriBridge,
        )

    override fun openPortForward(
        endpointOrTicket: String,
        peerName: String,
        pinOrPassword: String,
        deviceId: String?,
    ): PortForwardController =
        RustPortForwardControllerAdapter(
            appContext = appContext,
            runtime = runtime,
            target = createMobileToolTarget(endpointOrTicket, pinOrPassword, activeSession, knownDevices(), deviceId, cachedAuthKind(deviceId, endpointOrTicket)),
            peerName = peerName,
            onConnectionFailure = { deviceCredentials.rejected(deviceId, endpointOrTicket, pinOrPassword, it) },
            clipboardBridge = clipboardBridge,
        )

    /** 与工具共用可达门禁，失败只撤销此次提交的凭据。 */
    override fun refreshRemoteApps(device: DeviceCardUi, pinOrPassword: String) = refreshDeviceCatalog(
        scope, _state, device,
        fetch = {
            val target = createMobileToolTarget(device.endpointId, pinOrPassword, activeSession, knownDevices(), device.deviceId, cachedAuthKind(device.deviceId, device.endpointId))
            runtime.listRemoteAppsV2(target).map { it.toUiApp() }
        },
        onFailure = { deviceCredentials.rejected(device.deviceId, device.endpointId, pinOrPassword, it) },
    )

    override fun runLocalLinkDiagnosis() {
        if (_state.value.localLinkDiagnosing) return
        _state.update { it.copy(localLinkDiagnosing = true) }
        scope.launch {
            val liveHandle = activeSession?.takeIf { it.state.value.phase == SessionLifecyclePhase.STREAMING }
                ?.activeNativeHandleOrNull()?.takeIf { it != 0L }
            runCatching {
                val raw = liveHandle?.let { runCatching { runtime.diagnoseSessionLink(it) }.getOrNull() }
                    ?: runtime.diagnoseLocalLink()
                raw.toUiDiagnosis()
            }.onSuccess { diag ->
                _state.update { it.copy(localLinkDiagnosis = diag, localLinkDiagnosing = false) }
            }.onFailure { err ->
                _state.update { it.copy(localLinkDiagnosing = false, bannerMessage = "网络体检失败：${readableError(err)}", bannerIsError = true) }
            }
        }
    }

    override fun disconnectAllSessions(reason: String) {
        activeSession?.disconnect()
        ownershipJob?.cancel()
        activeSession = null
        _state.update { it.copy(activeSessionPeerName = null, activeSessionEndpointId = null) }
        scope.launch {
            runCatching { runtime.disconnectAllSessions(reason) }
            reloadSnapshotFromCore(autoSelectFirstOnline = false)
        }
    }

    /** 统一读取设备+端点作用域的已确认模式，避免各入口分别拼接缓存键。 */
    private fun cachedAuthKind(deviceId: String?, endpoint: String): MobileAuthKind? =
        deviceCredentials.authKind(deviceId, endpoint)

    private fun knownDevices(): List<DeviceCardUi> = _state.value.devices + _state.value.lanPeers

    /** 立即同步读取「更多」只读列表，不携带任何建连/修改能力。 */
    private fun refreshMoreDevicesNow() {
        runCatching { runtime.listMoreDevices().map { it.toUiInfo() } }
            .onSuccess { items -> _state.update { it.copy(moreDevices = items) } }
            .onFailure { err -> Log.w("NnDeskCore", "refreshMoreDevicesNow failed: ${readableError(err)}") }
    }

    /** 列表读取可能跨过连接或断开事件，发布时再次读取本机连接归属。 */
    private fun reloadSnapshotFromCore(autoSelectFirstOnline: Boolean) {
        scope.launch { reloadSnapshotNow(autoSelectFirstOnline) }
    }

    /**
     * 统一重读设备、局域网、最近连接、「更多」与账号快照；
     * `silentFailure` 用于前台后台心跳，失败仅记日志不覆盖顶部提示。
     */
    private suspend fun reloadSnapshotNow(
        autoSelectFirstOnline: Boolean,
        silentFailure: Boolean = false,
    ) {
        runCatching {
            val activeEp = activeSession?.state?.value?.takeIf { it.hasLiveOwnership }?.endpointId
            val allCards = runtime.listDevices().map { it.toUiCard(activeEp) }
            val savedOrAccount = allCards.filter { it.discoverySource != DiscoverySourceUi.LAN_MDNS }
            val lanOnly = allCards.filter {
                it.discoverySource == DiscoverySourceUi.LAN_MDNS ||
                    it.lanAddresses.any(::isPrivateOrLocalDirectAddress)
            }
            val recents = runtime.listRecentPeers().map { it.toUiRecent() }
            val moreDevices = runtime.listMoreDevices().map { it.toUiInfo() }
            val acct = runtime.accountSnapshot()

            _state.update { cur ->
                val liveSession = activeSession?.state?.value?.takeIf { it.hasLiveOwnership }
                val nextExpanded = if (
                    autoSelectFirstOnline ||
                    cur.expandedDeviceId == null ||
                    savedOrAccount.none { it.deviceId == cur.expandedDeviceId }
                ) {
                    savedOrAccount.firstOrNull { it.reachability == DeviceReachability.ONLINE }?.deviceId
                        ?: savedOrAccount.firstOrNull()?.deviceId
                } else {
                    cur.expandedDeviceId
                }
                cur.copy(
                    localEndpointId = runtime.localEndpointId(),
                    devices = savedOrAccount,
                    lanPeers = lanOnly,
                    recentPeers = recents,
                    moreDevices = moreDevices,
                    expandedDeviceId = nextExpanded,
                    activeSessionPeerName = liveSession?.peerName,
                    activeSessionEndpointId = liveSession?.endpointId,
                    refreshingDevices = false,
                    account = acct.toUiAccount(cur.account),
                )
            }
        }.onFailure { err ->
            if (silentFailure) {
                Log.w("NnDeskCore", "silent reloadSnapshotNow failed: ${readableError(err)}")
            } else {
                Log.e("NnDeskCore", "reloadSnapshotNow failed", err)
                _state.update {
                    it.copy(
                        refreshingDevices = false,
                        bannerMessage = "同步本地设备与账号状态失败：${readableError(err)}",
                        bannerIsError = true,
                    )
                }
            }
        }
    }

    private fun emitBanner(message: String, isError: Boolean) {
        _state.update { it.copy(bannerMessage = message, bannerIsError = isError) }
    }
}
