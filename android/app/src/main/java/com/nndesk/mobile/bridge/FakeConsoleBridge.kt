// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.theme.NnDeskThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 内存可交互主控台桥接实现，供 Compose `@Preview` 与主控台单元测试直接验证全链路状态闭环。
 */
class FakeConsoleBridge(
    initialState: ConsoleUiState = defaultPreviewState(),
) : ConsoleBridge {
    override val deviceCredentials = DeviceCredentialCache()
    private val _state = MutableStateFlow(initialState)
    override val state: StateFlow<ConsoleUiState> = _state.asStateFlow()

    private var activeSession: FakeRemoteSessionController? = null
    var clipboardCandidate: String? = null
    /** 测试注入：模拟服务端拒绝写操作，验证失败时不乐观更新且保留旧状态。 */
    internal var forcedMutationError: String? = null

    private fun forcedFailureOrNull(): DeviceMutationResultUi.Failure? {
        val message = forcedMutationError ?: return null
        _state.update { it.copy(bannerMessage = message, bannerIsError = true) }
        return DeviceMutationResultUi.Failure(message)
    }

    override fun refreshDevices() {
        _state.update { it.copy(refreshingDevices = false) }
    }

    override fun toggleExpandedDevice(deviceId: String) {
        _state.update { cur ->
            val next = if (cur.expandedDeviceId == deviceId) null else deviceId
            cur.copy(expandedDeviceId = next)
        }
    }

    override suspend fun renameDevice(deviceId: String, newName: String): DeviceMutationResultUi {
        forcedFailureOrNull()?.let { return it }
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            val message = "设备名称不能为空"
            _state.update { it.copy(bannerMessage = message, bannerIsError = true) }
            return DeviceMutationResultUi.Failure(message)
        }
        _state.update { cur ->
            cur.copy(
                devices = cur.devices.map {
                    if (it.deviceId == deviceId) it.copy(name = trimmed) else it
                },
                bannerMessage = "已重命名为「$trimmed」",
                bannerIsError = false,
            )
        }
        return DeviceMutationResultUi.Success
    }

    override suspend fun renameLocalDevice(newName: String): Result<String> {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("本机设备名称不能为空"))
        }
        if (trimmed.codePointCount(0, trimmed.length) > 64) {
            return Result.failure(IllegalArgumentException("本机设备名称不能超过 64 个字符"))
        }
        forcedMutationError?.let { message ->
            return Result.failure(IllegalStateException(message))
        }
        val canonical = trimmed
        _state.update { cur ->
            cur.copy(
                localDeviceName = canonical,
                moreDevices = cur.moreDevices.map {
                    if (it.isLocal) it.copy(name = canonical) else it
                },
                bannerMessage = "已更新本机名称「$canonical」",
                bannerIsError = false,
            )
        }
        return Result.success(canonical)
    }

    override suspend fun setDeviceFavorite(deviceId: String, favorite: Boolean): DeviceMutationResultUi {
        forcedFailureOrNull()?.let { return it }
        _state.update { cur ->
            val updated = cur.devices.map {
                if (it.deviceId == deviceId) it.copy(favorite = favorite) else it
            }
            cur.copy(devices = sortConsoleDevices(updated))
        }
        return DeviceMutationResultUi.Success
    }

    override suspend fun configureDeviceWol(
        deviceId: String,
        macAddress: String,
        broadcastAddr: String,
        port: Int,
    ): DeviceMutationResultUi {
        forcedFailureOrNull()?.let { return it }
        val cleanMac = macAddress.trim().uppercase()
        _state.update { cur ->
            cur.copy(
                devices = cur.devices.map {
                    if (it.deviceId == deviceId) {
                        it.copy(
                            macAddress = cleanMac.ifEmpty { null },
                            broadcastAddr = broadcastAddr.trim().ifEmpty { "255.255.255.255" },
                            wolPort = port.coerceIn(1, 65535),
                        )
                    } else {
                        it
                    }
                },
                bannerMessage = "已保存远程开机物理地址",
                bannerIsError = false,
            )
        }
        return DeviceMutationResultUi.Success
    }

    override suspend fun wakeDevice(deviceId: String): DeviceMutationResultUi {
        forcedFailureOrNull()?.let { return it }
        var result: DeviceMutationResultUi = DeviceMutationResultUi.Success
        _state.update { cur ->
            val dev = cur.devices.find { it.deviceId == deviceId }
            if (dev == null || !dev.canWakeOnLan) {
                val message = "请先为该电脑配置网卡 MAC 地址"
                result = DeviceMutationResultUi.Failure(message)
                cur.copy(bannerMessage = message, bannerIsError = true)
            } else {
                cur.copy(bannerMessage = "已向 ${dev.name} 发送唤醒指令，等待电脑上线…", bannerIsError = false)
            }
        }
        return result
    }

    override suspend fun deleteDevice(deviceId: String): DeviceMutationResultUi {
        forcedFailureOrNull()?.let { return it }
        var result: DeviceMutationResultUi = DeviceMutationResultUi.Success
        _state.update { cur ->
            val target = cur.devices.find { it.deviceId == deviceId }
            if (target == null) {
                val message = "设备不存在或已被移除"
                result = DeviceMutationResultUi.Failure(message)
                return@update cur.copy(bannerMessage = message, bannerIsError = true)
            }
            if (target.activeSessionOpen) {
                val message = "当前正在远控该电脑，请先断开连接后再删除"
                result = DeviceMutationResultUi.Failure(message)
                return@update cur.copy(bannerMessage = message, bannerIsError = true)
            }
            val rest = cur.devices.filterNot { it.deviceId == deviceId }
            cur.copy(
                devices = rest,
                expandedDeviceId = if (cur.expandedDeviceId == deviceId) {
                    rest.firstOrNull { it.reachability == DeviceReachability.ONLINE }?.deviceId
                } else {
                    cur.expandedDeviceId
                },
                bannerMessage = "已移除设备「${target.name}」",
                bannerIsError = false,
            )
        }
        return result
    }

    override fun triggerRemotePower(device: DeviceCardUi, command: RemotePowerCommand, pinOrPassword: String) {
        val label = when (command) {
            RemotePowerCommand.RESTART -> "重启"
            RemotePowerCommand.SHUTDOWN -> "关机"
            RemotePowerCommand.LOCK_SCREEN -> "锁屏"
            else -> command.name
        }
        _state.update {
            it.copy(bannerMessage = "已向「${device.name}」发送${label}指令", bannerIsError = false)
        }
    }

    override fun parseAssistInput(rawText: String): ParsedAssistInputUi =
        AssistTicketParser.parse(rawText)

    override fun readClipboardAssistCandidate(): ParsedAssistInputUi? {
        val raw = clipboardCandidate ?: return null
        val parsed = AssistTicketParser.parse(raw)
        return parsed.takeIf { it.validTarget || it.pin.isNotEmpty() }
    }

    override fun toggleRecentPeerFavorite(endpointId: String) {
        _state.update { cur ->
            cur.copy(
                recentPeers = cur.recentPeers.map {
                    if (it.endpointId == endpointId) it.copy(favorite = !it.favorite) else it
                },
            )
        }
    }

    override fun removeRecentPeer(endpointId: String) {
        _state.update { cur ->
            cur.copy(recentPeers = cur.recentPeers.filterNot { it.endpointId == endpointId })
        }
    }

    override fun clearRecentPeers() {
        _state.update { it.copy(recentPeers = emptyList(), bannerMessage = "已清空最近连接记录", bannerIsError = false) }
    }

    override fun setAssistTabVisible(visible: Boolean) {
        _state.update { cur ->
            cur.copy(lanDiscoveryActive = visible && cur.preferences.enableLanDiscovery)
        }
    }

    override fun copyTextToClipboard(label: String, text: String) {
        clipboardCandidate = text
        _state.update { it.copy(bannerMessage = "已复制$label", bannerIsError = false) }
    }

    override fun probeServer(serverUrl: String) {
        val trimmed = serverUrl.trim()
        if (trimmed.isEmpty()) {
            _state.update {
                it.copy(account = it.account.copy(probeMessage = "请输入自建服务器地址", probeLatencyMs = null))
            }
            return
        }
        _state.update {
            it.copy(
                account = it.account.copy(
                    serverUrl = trimmed,
                    probing = false,
                    probeLatencyMs = 16,
                    probeRelayReady = true,
                    probeMessage = "连通正常 · 16 ms",
                    errorMessage = null,
                ),
            )
        }
    }

    override fun loginAccount(serverUrl: String, username: String, password: String) {
        if (serverUrl.isBlank() || username.isBlank() || password.isBlank()) {
            _state.update {
                it.copy(account = it.account.copy(errorMessage = "请填写完整服务器地址、账号与密码"))
            }
            return
        }
        _state.update { cur ->
            cur.copy(
                account = cur.account.copy(
                    loggedIn = true,
                    serverUrl = serverUrl.trim(),
                    username = username.trim(),
                    syncedDeviceCount = cur.devices.size,
                    lastSyncEpochSecs = System.currentTimeMillis() / 1000L,
                    errorMessage = null,
                ),
                moreDevices = if (cur.moreDevices.any { !it.isLocal }) {
                    cur.moreDevices
                } else {
                    defaultPreviewMoreDevices()
                },
                preferences = cur.preferences.copy(serverUrl = serverUrl.trim()),
                bannerMessage = "登录成功，已同步名下受控电脑",
                bannerIsError = false,
            )
        }
    }

    override fun registerAccount(
        serverUrl: String,
        username: String,
        password: String,
        inviteCode: String?,
    ) {
        loginAccount(serverUrl, username, password)
    }

    override fun syncAccountDevices() {
        _state.update { cur ->
            cur.copy(
                account = cur.account.copy(
                    syncedDeviceCount = cur.devices.size,
                    lastSyncEpochSecs = System.currentTimeMillis() / 1000L,
                    syncing = false,
                ),
                bannerMessage = "设备列表已同步更新",
                bannerIsError = false,
            )
        }
    }

    override fun logoutAccount() {
        _state.update { cur ->
            cur.copy(
                account = AccountStateUi(serverUrl = cur.account.serverUrl),
                // 退出后立即移除账号主控端，仅保留本机手机只读条目。
                moreDevices = cur.moreDevices.filter { it.isLocal },
                bannerMessage = "已退出登录并从服务端解绑本手机免密凭证",
                bannerIsError = false,
            )
        }
    }

    override fun updateThemeMode(mode: NnDeskThemeMode) {
        updatePreferences { it.copy(themeMode = mode) }
    }

    override fun updatePreferences(transform: (MobilePreferencesUi) -> MobilePreferencesUi) {
        _state.update { cur ->
            val next = transform(cur.preferences).copy(revision = cur.preferences.revision + 1L)
            cur.copy(preferences = next)
        }
    }

    override fun exportAndShareDiagnostics() {
        _state.update { it.copy(bannerMessage = "诊断日志已打包准备分享", bannerIsError = false) }
    }

    override fun dismissBanner() {
        _state.update { it.copy(bannerMessage = null, bannerIsError = false) }
    }

    override fun openRemoteSession(params: ConnectSessionParams): RemoteSessionController {
        val prefs = _state.value.preferences
        val mode = params.initialMode ?: prefs.defaultInteractionMode
        val peerName = params.displayNameHint ?: shortenEndpointId(params.targetTicketOrEndpoint)
        val controller = FakeRemoteSessionController(
            initialState = RemoteSessionUiState(
                deviceId = params.deviceId,
                endpointId = params.targetTicketOrEndpoint,
                peerName = peerName,
                phase = SessionLifecyclePhase.STREAMING,
                interactionMode = mode,
                landscapeLocked = prefs.defaultLandscape,
                localAudioMuted = !prefs.defaultAudioEnabled,
            ),
            onDisconnected = {
                activeSession = null
                _state.update { cur ->
                    cur.copy(
                        activeSessionPeerName = null,
                        activeSessionEndpointId = null,
                        devices = cur.devices.map { it.copy(activeSessionOpen = false) },
                    )
                }
            },
        )
        activeSession = controller
        _state.update { cur ->
            cur.copy(
                activeSessionPeerName = peerName,
                activeSessionEndpointId = params.targetTicketOrEndpoint,
                devices = cur.devices.map {
                    it.copy(activeSessionOpen = it.deviceId == params.deviceId)
                },
            )
        }
        return controller
    }

    override fun activeSessionController(): RemoteSessionController? = activeSession

    override fun openTerminal(
        endpointOrTicket: String,
        peerName: String,
        pinOrPassword: String,
        deviceId: String?,
    ): TerminalController = FakeTerminalController(peerName = peerName, endpointId = endpointOrTicket)

    override fun openFileTransfer(
        endpointOrTicket: String,
        peerName: String,
        pinOrPassword: String,
        deviceId: String?,
    ): FileTransferController =
        FakeFileTransferController(peerName = peerName, endpointId = endpointOrTicket)

    override fun openPortForward(
        endpointOrTicket: String,
        peerName: String,
        pinOrPassword: String,
        deviceId: String?,
    ): PortForwardController =
        FakePortForwardController(peerName = peerName, endpointId = endpointOrTicket)

    override fun refreshRemoteApps(device: DeviceCardUi, pinOrPassword: String) {
        val epKey = device.endpointId.trim().lowercase()
        _state.update { cur ->
            val existing = cur.deviceApps[epKey] ?: DeviceAppsSectionUi()
            val sampleApps = if (device.reachable(device.ownsSession(cur.activeSessionEndpointId))) {
                listOf(
                    RemoteAppItemUi("Microsoft Edge", "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe", "browser"),
                    RemoteAppItemUi("Windows 终端", "C:\\Users\\kong\\AppData\\Local\\Microsoft\\WindowsApps\\wt.exe", "terminal"),
                    RemoteAppItemUi("Visual Studio Code", "C:\\Users\\kong\\AppData\\Local\\Programs\\Microsoft VS Code\\Code.exe", "code"),
                    RemoteAppItemUi("文件资源管理器", "C:\\Windows\\explorer.exe", "explorer"),
                )
            } else {
                existing.remoteApps
            }
            val nextSection = existing.copy(
                loading = false,
                hasLoadedOnce = device.reachable(device.ownsSession(cur.activeSessionEndpointId)) || existing.hasLoadedOnce,
                remoteApps = sampleApps,
                errorMessage = if (device.reachable(device.ownsSession(cur.activeSessionEndpointId))) null else "电脑当前离线，连接后可同步已安装应用",
            )
            cur.copy(deviceApps = cur.deviceApps + (epKey to nextSection))
        }
    }

    override fun addCustomRemoteApp(
        endpointId: String,
        name: String,
        executablePath: String,
        args: List<String>,
    ) {
        val cleanName = name.trim()
        val cleanPath = executablePath.trim()
        if (cleanName.isEmpty() || cleanPath.isEmpty()) return
        val epKey = endpointId.trim().lowercase()
        _state.update { cur ->
            val prev = cur.deviceApps[epKey] ?: DeviceAppsSectionUi()
            val item = RemoteAppItemUi(
                name = cleanName,
                executablePath = cleanPath,
                args = args.map(String::trim).filter(String::isNotEmpty),
                isCustom = true,
            )
            val custom = listOf(item) + prev.customApps.filterNot { it.stableKey == item.stableKey }
            cur.copy(
                deviceApps = cur.deviceApps + (epKey to prev.copy(customApps = custom)),
                bannerMessage = "已添加快速启动应用「$cleanName」",
                bannerIsError = false,
            )
        }
    }

    override fun removeCustomRemoteApp(endpointId: String, executablePath: String) {
        val epKey = endpointId.trim().lowercase()
        val key = executablePath.trim().lowercase()
        _state.update { cur ->
            val prev = cur.deviceApps[epKey] ?: return@update cur
            val nextCustom = prev.customApps.filterNot { it.stableKey == key }
            cur.copy(deviceApps = cur.deviceApps + (epKey to prev.copy(customApps = nextCustom)))
        }
    }

    override fun runLocalLinkDiagnosis() {
        _state.update {
            it.copy(
                localLinkDiagnosing = false,
                localLinkDiagnosis = LinkDiagnosisUi(
                    level = LinkDiagHealthUi.GOOD,
                    pathLabel = "本机网络环境体检",
                    headline = "本机网络环境正常，具备直连条件",
                    detail = "未检测到本机代理 TUN 网卡劫持，支持 P2P 直连打洞。",
                    localEnv = PeerNetEnvUi(natLabelZh = "锥型 NAT", hasGlobalIpv6 = true),
                    clashMihomoRules = "  - PROCESS-NAME,nndesk-desktop.exe,DIRECT",
                    clashFakeIpFilter = "  - '*.nndesk.local'",
                    surgeRules = "PROCESS-NAME,nndesk-desktop,DIRECT",
                    singBoxRules = "{\"process_name\":[\"nndesk-desktop\"],\"outbound\":\"direct\"}",
                    aiAgentPrompt = "请帮我核对本机代理规则，确保 nnDesk 走 DIRECT。",
                    aiChatPrompt = "请帮我排查手机与电脑跨网直连的 NAT 穿透问题。",
                ),
            )
        }
    }

    override fun disconnectAllSessions(reason: String) {
        activeSession?.disconnect()
        activeSession = null
    }

    companion object {
        /**
         * 严格按「已收藏 → 在线 → 离线，同组按最近时间倒序」排序受控电脑列表。
         */
        fun sortConsoleDevices(items: List<DeviceCardUi>): List<DeviceCardUi> =
            items.sortedWith(
                compareByDescending<DeviceCardUi> { it.favorite }
                    .thenByDescending { it.reachability == DeviceReachability.ONLINE }
                    .thenByDescending { it.lastSeenEpochSecs ?: 0L }
                    .thenBy { it.name.lowercase() },
            )

        /** 预览与单测用的「更多」只读列表：本机手机居首，附带示例账号主控端。 */
        fun defaultPreviewMoreDevices(): List<DeviceInfoItemUi> = listOf(
            DeviceInfoItemUi(
                endpointId = "a9f8e7d6c5b4a39281706f5e4d3c2b1a",
                name = "Pixel 9 Pro",
                kind = DeviceInfoKindUi.LOCAL_CONTROLLER,
                platform = "android",
                online = true,
                lastSeenEpochSecs = 1_733_500_000L,
                relayUrl = "https://relay.nndesk.app",
                directAddrs = listOf("192.168.31.42:11204"),
                isLocal = true,
            ),
            DeviceInfoItemUi(
                endpointId = "75181fff98ab45ef0ac4",
                name = "家里主力台式机",
                kind = DeviceInfoKindUi.DESKTOP_CONTROLLER,
                platform = "windows",
                online = true,
                lastSeenEpochSecs = 1_733_499_000L,
                relayUrl = null,
                directAddrs = listOf("192.168.31.18:11204"),
                isLocal = false,
            ),
            DeviceInfoItemUi(
                endpointId = "e0e1e2e3e4e5e6e7e8e9",
                name = "iPhone 16 Pro",
                kind = DeviceInfoKindUi.MOBILE_CONTROLLER,
                platform = "ios",
                online = false,
                lastSeenEpochSecs = 1_733_400_000L,
                relayUrl = "https://relay.nndesk.app",
                directAddrs = emptyList(),
                isLocal = false,
            ),
        )

        fun defaultPreviewState(): ConsoleUiState {
            val devices = sortConsoleDevices(
                listOf(
                    DeviceCardUi(
                        deviceId = "dev-win-1",
                        endpointId = "75181fff98ab45ef0ac4",
                        name = "家里主力台式机",
                        os = DeviceOsKind.WINDOWS,
                        reachability = DeviceReachability.ONLINE,
                        favorite = true,
                        discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
                        lanAddresses = listOf("192.168.31.18"),
                        sameAccountTrusted = true,
                        lastSeenEpochSecs = 1_733_400_000L,
                    ),
                    DeviceCardUi(
                        deviceId = "dev-mac-2",
                        endpointId = "91ab23cd45ef6789aa12",
                        name = "Studio-MacBook",
                        os = DeviceOsKind.MACOS,
                        reachability = DeviceReachability.ONLINE,
                        favorite = false,
                        lastSeenEpochSecs = 1_733_390_000L,
                    ),
                    DeviceCardUi(
                        deviceId = "dev-linux-3",
                        endpointId = "44cc88dd11ee22ff3399",
                        name = "Home-Ubuntu-NAS",
                        os = DeviceOsKind.LINUX,
                        reachability = DeviceReachability.OFFLINE,
                        favorite = false,
                        macAddress = "AA:BB:CC:11:22:33",
                        lastSeenEpochSecs = 1_733_300_000L,
                    ),
                ),
            )
            val moreDevices = defaultPreviewMoreDevices()
            return ConsoleUiState(
                localEndpointId = "a9f8e7d6c5b4a39281706f5e4d3c2b1a",
                localDeviceName = moreDevices.firstOrNull { it.isLocal }?.name.orEmpty(),
                devices = devices,
                lanPeers = devices.filter { it.lanAddress != null },
                moreDevices = moreDevices,
                recentPeers = listOf(
                    RecentPeerUi(
                        endpointId = "75181fff98ab45ef0ac4",
                        displayName = "家里主力台式机",
                        ticketOrId = "75181fff98ab45ef0ac4",
                        os = DeviceOsKind.WINDOWS,
                        favorite = true,
                    ),
                ),
                expandedDeviceId = devices.firstOrNull()?.deviceId,
            )
        }
    }
}
