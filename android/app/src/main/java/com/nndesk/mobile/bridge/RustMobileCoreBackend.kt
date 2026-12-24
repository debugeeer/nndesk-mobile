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
import java.util.concurrent.atomic.AtomicLong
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

    /** 账号会话切换代次；登录、注册、退出及确认 401 后递增，使跨挂起的旧快照失效。 */
    private val snapshotEpoch = AtomicLong(0L)

    /** 快照请求序号；即使 epoch 相同，也只允许最新请求提交，防止同代次旧读取倒序覆盖。 */
    private val snapshotRequestSequence = AtomicLong(0L)

    /** 首次启动默认名称仅用于内核初始配置与空白兜底，不参与后续偏好保存覆盖。 */
    private val initialFallbackDeviceName =
        "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "nnDesk Android" }

    private val _state: MutableStateFlow<ConsoleUiState>
    override val state: StateFlow<ConsoleUiState>
    private val accountCoordinator: RustAccountCoordinator
    private val sessionExpiryHandler: AccountSessionExpiryHandler

    init {
        NnDeskNativeBridge.ensureInitialized(appContext)

        val foreignKeyProvider = object : MobileMasterKeyProvider {
            override fun loadMasterKey(): ByteArray? = keystoreProvider.loadMasterKey()
            override fun storeMasterKey(key: ByteArray) { keystoreProvider.storeMasterKey(key) }
            override fun deleteMasterKey() { keystoreProvider.deleteMasterKey() }
        }
        runtime = MobileCoreRuntime.create(
            config = MobileRuntimeConfig(
                filesDir = appContext.filesDir.absolutePath,
                cacheDir = appContext.cacheDir.absolutePath,
                deviceName = initialFallbackDeviceName,
            ),
            keyProvider = foreignKeyProvider,
        )
        val initialDeviceName = runCatching { runtime.loadSettings().deviceName.trim() }
            .getOrNull()
            .orEmpty()
            .ifEmpty { initialFallbackDeviceName }
        _state = MutableStateFlow(
            ConsoleUiState(
                localEndpointId = runtime.localEndpointId(),
                localDeviceName = initialDeviceName,
            ),
        )
        state = _state.asStateFlow()
        sessionExpiryHandler = AccountSessionExpiryHandler(
            state = _state,
            readAccountSnapshot = {
                runtime.accountSnapshot().toUiAccount(_state.value.account)
            },
            onSessionInvalidated = ::invalidateSnapshotReaders,
            reloadLocalDevices = {
                reloadSnapshotNow(autoSelectFirstOnline = false, silentFailure = true)
            },
        )
        accountCoordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = _state,
            reloadSnapshot = ::reloadSnapshotFromCore,
            emitBanner = ::emitBanner,
            onAccountSessionChanged = ::invalidateSnapshotReaders,
            refreshMoreDevices = ::refreshMoreDevicesNow,
            reloadSnapshotAwaitable = { autoSelect ->
                reloadSnapshotNow(autoSelectFirstOnline = autoSelect)
            },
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
                // 保存主题/偏好时整体回写设置，设备名必须沿用内核权威值，绝不被厂商/型号覆盖。
                val authoritativeName = resolveSettingsDeviceName(
                    coreDeviceName = runtime.loadSettings().deviceName,
                    stateDeviceName = _state.value.localDeviceName,
                )
                val saved = runtime.saveSettings(preferences.toCoreSettings(authoritativeName))
                val savedName = saved.deviceName.trim()
                if (savedName.isNotEmpty()) {
                    _state.update { cur ->
                        if (cur.localDeviceName == savedName) cur else cur.copy(localDeviceName = savedName)
                    }
                }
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
            val syncError = if (runtime.accountSnapshot().signedIn) {
                runCatching { runtime.syncAccountDevices() }.exceptionOrNull()
            } else {
                null
            }
            if (syncError == null || !sessionExpiryHandler.handleSyncFailure(syncError)) {
                reloadSnapshotNow(autoSelectFirstOnline = false)
            }
            _state.update { it.copy(refreshingDevices = false) }
        }
    }

    /**
     * 前台心跳同步只拉取账号心跳与设备列表；普通网络抖动仅记日志，
     * 401 会话过期则立即刷新账号快照、清理旧主机/更多列表并展示重新登录提示。
     */
    override fun refreshAccountHeartbeatAndDevices() {
        if (!_state.value.account.loggedIn) return
        if (!heartbeatSyncInFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                val result = runCatching { runtime.refreshAccountHeartbeatAndDevices() }
                val err = result.exceptionOrNull()
                if (err == null) {
                    reloadSnapshotNow(autoSelectFirstOnline = false, silentFailure = true)
                } else if (!sessionExpiryHandler.handleSyncFailure(err)) {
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
                        handleDeviceMutationFailure(err, sessionExpiryHandler, ::emitBanner)
                    },
                )
        }

    override suspend fun renameLocalDevice(newName: String): Result<String> =
        withContext(Dispatchers.IO) {
            val outcome = runCatching { runtime.renameLocalDevice(newName) }
            val canonical = outcome.getOrNull()
            if (canonical != null) {
                reloadSnapshotNow(autoSelectFirstOnline = false)
                _state.update { it.copy(localDeviceName = canonical) }
                emitBanner("已更新本机名称「$canonical」", isError = false)
            } else {
                outcome.exceptionOrNull()?.let { err ->
                    if (isSessionAuthFailure(err)) {
                        sessionExpiryHandler.handleSyncFailure(err)
                    } else {
                        emitBanner(readableError(err), isError = true)
                    }
                }
            }
            outcome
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
                        handleDeviceMutationFailure(err, sessionExpiryHandler, ::emitBanner)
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
                    handleDeviceMutationFailure(err, sessionExpiryHandler, ::emitBanner)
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
                        handleDeviceMutationFailure(err, sessionExpiryHandler, ::emitBanner)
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
                        handleDeviceMutationFailure(err, sessionExpiryHandler, ::emitBanner)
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
            .onSuccess { items ->
                _state.update { cur ->
                    val localName = items.firstOrNull { it.isLocal }?.name?.trim().orEmpty()
                    cur.copy(
                        moreDevices = items,
                        localDeviceName = localName.ifEmpty { cur.localDeviceName },
                    )
                }
            }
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
    ): Boolean {
        // 必须在首次挂起前捕获代次并领取请求序号；账号切换或 401 会同时使二者失效。
        val startEpoch = snapshotEpoch.get()
        val startRequest = snapshotRequestSequence.incrementAndGet()
        return runCatching {
            val activeEp = activeSession?.state?.value?.takeIf { it.hasLiveOwnership }?.endpointId
            // 协程内走 Tokio Reactor 异步快照，避免在宿主线程 block_on 阻塞 SQLite/LAN 发现。
            val snapshot = runtime.loadDeviceSnapshotAsync()
            val allCards = snapshot.devices.map { it.toUiCard(activeEp) }
            val savedOrAccount = allCards.filter { it.discoverySource != DiscoverySourceUi.LAN_MDNS }
            val lanOnly = allCards.filter {
                it.discoverySource == DiscoverySourceUi.LAN_MDNS ||
                    it.lanAddresses.any(::isPrivateOrLocalDirectAddress)
            }
            val recents = runtime.listRecentPeers().map { it.toUiRecent() }
            val moreDevices = snapshot.moreDevices.map { it.toUiInfo() }
            val acct = runtime.accountSnapshot()
            val authoritativeLocalName = runtime.loadSettings().deviceName.trim().ifEmpty {
                moreDevices.firstOrNull { it.isLocal }?.name.orEmpty()
            }

            var committed = false
            _state.update { cur ->
                // update 可能因 CAS 重试而多次执行，每次都要重新核对代次并重置结果。
                committed = false
                cur.commitSnapshotIfEpochCurrent(
                    startEpoch = startEpoch,
                    currentEpoch = snapshotEpoch.get(),
                    startRequest = startRequest,
                    currentRequest = snapshotRequestSequence.get(),
                ) {
                    committed = true
                    val liveSession = activeSession?.state?.value?.takeIf { it.hasLiveOwnership }
                    val nextExpanded = if (
                        autoSelectFirstOnline ||
                        expandedDeviceId == null ||
                        savedOrAccount.none { it.deviceId == expandedDeviceId }
                    ) {
                        savedOrAccount.firstOrNull { it.reachability == DeviceReachability.ONLINE }?.deviceId
                            ?: savedOrAccount.firstOrNull()?.deviceId
                    } else {
                        expandedDeviceId
                    }
                    copy(
                        localEndpointId = runtime.localEndpointId(),
                        localDeviceName = authoritativeLocalName.ifEmpty { localDeviceName },
                        devices = savedOrAccount,
                        lanPeers = lanOnly,
                        recentPeers = recents,
                        moreDevices = moreDevices,
                        expandedDeviceId = nextExpanded,
                        activeSessionPeerName = liveSession?.peerName,
                        activeSessionEndpointId = liveSession?.endpointId,
                        refreshingDevices = false,
                        account = acct.toUiAccount(account),
                    )
                }
            }
            committed
        }.onFailure { err ->
            if (silentFailure) {
                Log.w("NnDeskCore", "silent reloadSnapshotNow failed: ${readableError(err)}")
            } else {
                Log.e("NnDeskCore", "reloadSnapshotNow failed", err)
                _state.update { current ->
                    if (current.account.errorMessage == SESSION_EXPIRED_NOTICE) {
                        // 设备库补载失败不得覆盖已经确认的 401 清理与重新登录提示。
                        current.copy(refreshingDevices = false)
                    } else {
                        current.copy(
                            refreshingDevices = false,
                            bannerMessage = "同步本地设备与账号状态失败：${readableError(err)}",
                            bannerIsError = true,
                        )
                    }
                }
            }
        }.getOrDefault(false)
    }

    /** 原子失效所有尚未提交的快照读取；只操作原子计数，不持有状态锁或调用内核。 */
    private fun invalidateSnapshotReaders() {
        snapshotEpoch.incrementAndGet()
        snapshotRequestSequence.incrementAndGet()
    }

    private fun emitBanner(message: String, isError: Boolean) {
        _state.update { it.copy(bannerMessage = message, bannerIsError = isError) }
    }
}
