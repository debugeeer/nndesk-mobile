// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.core.MobileAccountSnapshot
import com.nndesk.mobile.core.MobileAuthKind
import com.nndesk.mobile.core.MobileColorKind
import com.nndesk.mobile.core.MobileCursorSnapshot
import com.nndesk.mobile.core.MobileDeviceInfoItem
import com.nndesk.mobile.core.MobileDeviceInfoKind
import com.nndesk.mobile.core.MobileDeviceItem
import com.nndesk.mobile.core.MobileDeviceOs
import com.nndesk.mobile.core.MobileDeviceStatus
import com.nndesk.mobile.core.MobileDiscoverySource
import com.nndesk.mobile.core.MobileDisplayItem
import com.nndesk.mobile.core.MobileException
import com.nndesk.mobile.core.MobileFsEntry
import com.nndesk.mobile.core.MobileFsEntryKind
import com.nndesk.mobile.core.MobileInteractionMode
import com.nndesk.mobile.core.MobileLocalPortCheck
import com.nndesk.mobile.core.MobileMouseButton
import com.nndesk.mobile.core.MobileParsedAssistInput
import com.nndesk.mobile.core.MobilePortForwardTunnel
import com.nndesk.mobile.core.MobilePortTunnelState
import com.nndesk.mobile.core.MobilePowerAction
import com.nndesk.mobile.core.MobileQualityPreset
import com.nndesk.mobile.core.MobileRecentPeer
import com.nndesk.mobile.core.MobileRelayMode
import com.nndesk.mobile.core.MobileRemoteAppItem
import com.nndesk.mobile.core.MobileSessionPhase
import com.nndesk.mobile.core.MobileSessionSnapshot
import com.nndesk.mobile.core.MobileSettings
import com.nndesk.mobile.core.MobileTerminalCell
import com.nndesk.mobile.core.MobileTerminalGridSnapshot
import com.nndesk.mobile.core.MobileTerminalSessionInfo
import com.nndesk.mobile.core.MobileThemeMode
import com.nndesk.mobile.core.MobileTransferDirection
import com.nndesk.mobile.core.MobileTransferItem
import com.nndesk.mobile.core.MobileTransferState
import com.nndesk.mobile.core.MobileTransportPath
import com.nndesk.mobile.theme.NnDeskThemeMode

/**
 * Rust UniFFI `com.nndesk.mobile.core` 与 Android UI `bridge` 模型之间的纯函数映射器。
 */
internal object RustCoreMappers {

    /**
     * 提取 `MobileException` 内部干净的可读中文错误原因，避免展示 UniFFI 默认 `reason=...` 前缀。
     */
    fun readableError(err: Throwable): String =
        when (err) {
            is MobileException.InvalidArgument -> err.reason
            is MobileException.AuthFailed -> err.reason
            is MobileException.InviteCodeInvalid -> err.reason
            is MobileException.RegistrationClosed -> err.reason
            is MobileException.PermissionDenied -> err.reason
            is MobileException.NotFound -> err.reason
            is MobileException.Conflict -> err.reason
            is MobileException.SessionTakeoverConflict -> err.reason
            is MobileException.Network -> err.reason
            is MobileException.Protocol -> err.reason
            is MobileException.Storage -> err.reason
            is MobileException.Media -> err.reason
            is MobileException.Timeout -> err.reason
            is MobileException.Cancelled -> err.reason
            is MobileException.Unsupported -> err.reason
            is MobileException.Internal -> err.reason
            else -> err.message?.ifBlank { null } ?: "操作发生未知异常"
        }

    /**
     * 根据用户输入凭据推导握手鉴权类型；显式保存的模式优先，避免 6 位密码被重新误判为 PIN。
     * 空凭据走同账号/已配对公钥免密，6 位纯数字默认走临时 PIN，其余走无人值守密码。
     */
    fun resolveAuthKind(credential: String, savedKind: MobileAuthKind? = null): MobileAuthKind {
        savedKind?.let { return it }
        val trimmed = credential.trim()
        return when {
            trimmed.isEmpty() -> MobileAuthKind.TRUSTED_PEER
            trimmed.length == 6 && trimmed.all(Char::isDigit) -> MobileAuthKind.TEMPORARY_PIN
            else -> MobileAuthKind.UNATTENDED_PASSWORD
        }
    }

    fun MobileDeviceOs.toUiOs(): DeviceOsKind =
        when (this) {
            MobileDeviceOs.WINDOWS -> DeviceOsKind.WINDOWS
            MobileDeviceOs.MAC_OS -> DeviceOsKind.MACOS
            MobileDeviceOs.LINUX -> DeviceOsKind.LINUX
            MobileDeviceOs.UNKNOWN -> DeviceOsKind.UNKNOWN
        }

    fun DeviceOsKind.toCoreOs(): MobileDeviceOs =
        when (this) {
            DeviceOsKind.WINDOWS -> MobileDeviceOs.WINDOWS
            DeviceOsKind.MACOS -> MobileDeviceOs.MAC_OS
            DeviceOsKind.LINUX -> MobileDeviceOs.LINUX
            DeviceOsKind.UNKNOWN -> MobileDeviceOs.UNKNOWN
        }

    /**
     * 将内核设备条目映射为主控台设备卡片，完整保留全部候选直连地址（`lanAddresses`）、单设备 `relayUrl` 与同账号免密标记。
     *
     * 设计原因：避免此前只取 `firstOrNull()` 丢弃多网卡或公网候选地址及中继提示导致跨网建连退化。
     */
    fun MobileDeviceItem.toUiCard(activeEndpointId: String?): DeviceCardUi =
        DeviceCardUi(
            deviceId = deviceId,
            endpointId = endpointId,
            name = name,
            os = os.toUiOs(),
            reachability = when (status) {
                MobileDeviceStatus.ONLINE -> DeviceReachability.ONLINE
                MobileDeviceStatus.OFFLINE -> DeviceReachability.OFFLINE
                MobileDeviceStatus.BUSY -> DeviceReachability.BUSY
            },
            favorite = favorite,
            discoverySource = when (discoverySource) {
                MobileDiscoverySource.SAVED ->
                    if (accountOwned) DiscoverySourceUi.ACCOUNT_SYNC else DiscoverySourceUi.SAVED
                MobileDiscoverySource.LAN_MDNS -> DiscoverySourceUi.LAN_MDNS
                MobileDiscoverySource.QUICK_ASSIST -> DiscoverySourceUi.QUICK_ASSIST
            },
            lanAddresses = lanAddresses.map(String::trim).filter(String::isNotEmpty),
            relayUrl = relayUrl?.trim()?.ifEmpty { null },
            sameAccountTrusted = sameAccountTrusted,
            macAddress = wolMac,
            broadcastAddr = wolBroadcast,
            wolPort = wolPort ?: 9,
            lastSeenEpochSecs = lastSeenUnixSecs,
            activeSessionOpen = activeEndpointId != null && activeEndpointId.equals(endpointId, ignoreCase = true),
        )

    /**
     * 将内核「更多」页只读条目映射为 UI 模型，保持无 `deviceId` 与无连接/修改能力的安全边界。
     */
    fun MobileDeviceInfoItem.toUiInfo(): DeviceInfoItemUi =
        DeviceInfoItemUi(
            endpointId = endpointId,
            name = name,
            kind = when (kind) {
                MobileDeviceInfoKind.LOCAL_HOST -> DeviceInfoKindUi.LOCAL_HOST
                MobileDeviceInfoKind.LOCAL_CONTROLLER -> DeviceInfoKindUi.LOCAL_CONTROLLER
                MobileDeviceInfoKind.MOBILE_CONTROLLER -> DeviceInfoKindUi.MOBILE_CONTROLLER
                MobileDeviceInfoKind.DESKTOP_CONTROLLER -> DeviceInfoKindUi.DESKTOP_CONTROLLER
                MobileDeviceInfoKind.BROWSER_CONTROLLER -> DeviceInfoKindUi.BROWSER_CONTROLLER
                MobileDeviceInfoKind.UNKNOWN_CONTROLLER -> DeviceInfoKindUi.UNKNOWN_CONTROLLER
            },
            platform = platform,
            online = online,
            lastSeenEpochSecs = lastSeenUnixSecs,
            relayUrl = relayUrl?.trim()?.ifEmpty { null },
            directAddrs = directAddrs.map(String::trim).filter(String::isNotEmpty),
            isLocal = isLocal,
        )

    fun MobileRecentPeer.toUiRecent(): RecentPeerUi =
        RecentPeerUi(
            endpointId = endpointId,
            displayName = displayName,
            ticketOrId = ticketOrId,
            os = os.toUiOs(),
            favorite = starred,
            lastConnectedEpochSecs = lastConnectedUnixSecs,
        )

    fun MobileParsedAssistInput.toUiParsed(): ParsedAssistInputUi =
        ParsedAssistInputUi(
            targetTicketOrEndpoint = normalizedTicket ?: endpointId.orEmpty(),
            endpointId = endpointId,
            pin = extractedPin.orEmpty(),
            deviceHint = deviceName,
            osHint = os.toUiOs(),
            validTarget = valid,
        )

    fun MobileAccountSnapshot.toUiAccount(prev: AccountStateUi): AccountStateUi {
        val resolvedUrl = serverUrl.ifBlank { prev.serverUrl }
        val normalizedUrl = normalizeServerUrl(resolvedUrl)
        val registration = if (prev.registration.matches(normalizedUrl)) {
            prev.registration.copy(normalizedUrl = normalizedUrl, errorCode = null)
        } else {
            RegistrationPolicyStateUi(normalizedUrl = normalizedUrl)
        }
        // 401 过期提示写入后，后续快照刷新仍保持未登录，必须保留该提示直到用户重新登录或换服。
        val preservedErrorMessage = if (!signedIn && prev.errorMessage == SESSION_EXPIRED_NOTICE) {
            SESSION_EXPIRED_NOTICE
        } else {
            null
        }
        return prev.copy(
            loggedIn = signedIn,
            serverUrl = resolvedUrl,
            username = username.orEmpty(),
            syncedDeviceCount = syncedHostCount,
            syncSummary = syncSummary,
            lastSyncEpochSecs = lastSyncedUnixSecs,
            authenticating = false,
            syncing = false,
            errorMessage = preservedErrorMessage,
            registration = registration,
        )
    }

    fun SessionInteractionMode.toCoreMode(): MobileInteractionMode =
        when (this) {
            SessionInteractionMode.POINTER -> MobileInteractionMode.MOUSE_POINTER
            SessionInteractionMode.TOUCH -> MobileInteractionMode.DIRECT_TOUCH
            SessionInteractionMode.SCROLL -> MobileInteractionMode.TOUCH_SCROLL
            SessionInteractionMode.VIEW_ONLY -> MobileInteractionMode.VIEW_ONLY
        }

    fun MobileInteractionMode.toUiMode(): SessionInteractionMode =
        when (this) {
            MobileInteractionMode.MOUSE_POINTER -> SessionInteractionMode.POINTER
            MobileInteractionMode.DIRECT_TOUCH -> SessionInteractionMode.TOUCH
            MobileInteractionMode.TOUCH_SCROLL -> SessionInteractionMode.SCROLL
            MobileInteractionMode.VIEW_ONLY -> SessionInteractionMode.VIEW_ONLY
        }

    fun StreamQualityTier.toCorePreset(): MobileQualityPreset =
        when (this) {
            StreamQualityTier.AUTO -> MobileQualityPreset.AUTO
            StreamQualityTier.ULTRA -> MobileQualityPreset.ULTRA
            StreamQualityTier.HD -> MobileQualityPreset.HIGH
            StreamQualityTier.SMOOTH -> MobileQualityPreset.SMOOTH
        }

    fun MobileQualityPreset.toUiTier(): StreamQualityTier =
        when (this) {
            MobileQualityPreset.AUTO -> StreamQualityTier.AUTO
            MobileQualityPreset.ULTRA -> StreamQualityTier.ULTRA
            MobileQualityPreset.HIGH -> StreamQualityTier.HD
            MobileQualityPreset.SMOOTH -> StreamQualityTier.SMOOTH
        }

    fun RemoteMouseButton.toCoreButton(): MobileMouseButton =
        when (this) {
            RemoteMouseButton.LEFT -> MobileMouseButton.LEFT
            RemoteMouseButton.RIGHT -> MobileMouseButton.RIGHT
            RemoteMouseButton.MIDDLE -> MobileMouseButton.MIDDLE
            RemoteMouseButton.BACK -> MobileMouseButton.BACK
            RemoteMouseButton.FORWARD -> MobileMouseButton.FORWARD
        }

    fun RemotePowerCommand.toCorePower(): MobilePowerAction =
        when (this) {
            RemotePowerCommand.LOCK_SCREEN -> MobilePowerAction.LOCK_SCREEN
            RemotePowerCommand.SIGN_OUT -> MobilePowerAction.SIGN_OUT
            RemotePowerCommand.RESTART -> MobilePowerAction.RESTART
            RemotePowerCommand.SHUTDOWN -> MobilePowerAction.SHUTDOWN
            RemotePowerCommand.SEND_CTRL_ALT_DEL -> MobilePowerAction.SEND_CTRL_ALT_DEL
        }

    fun MobilePreferencesUi.toCoreSettings(deviceName: String): MobileSettings =
        MobileSettings(
            deviceName = deviceName,
            themeMode = when (themeMode) {
                NnDeskThemeMode.LIGHT -> MobileThemeMode.LIGHT
                NnDeskThemeMode.DARK -> MobileThemeMode.DARK
                NnDeskThemeMode.SYSTEM -> MobileThemeMode.SYSTEM
            },
            defaultInteractionMode = defaultInteractionMode.toCoreMode(),
            defaultQualityPreset = MobileQualityPreset.AUTO,
            defaultTargetFps = 60,
            defaultLandscape = defaultLandscape,
            audioEnabled = defaultAudioEnabled,
            clipboardSyncEnabled = true,
            autoReadClipboardAssist = autoReadClipboardTicket,
            relayMode = when (relayStrategy) {
                RelayStrategyUi.DEFAULT_N0 -> MobileRelayMode.DEFAULT_PUBLIC
                RelayStrategyUi.CUSTOM_RELAY -> MobileRelayMode.CUSTOM_SERVER
                RelayStrategyUi.LAN_ONLY -> MobileRelayMode.DIRECT_ONLY
            },
            customRelayUrls = customRelayUrl.trim().takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty(),
        )

    /**
     * 将内核会话快照合并进响应式 UI 状态。
     *
     * 设计原因与约束：
     * - 通过不可变状态维护当前连接代次的协商调整原因已读集合与暂存队列，避免 `MutableStateFlow.update`
     *   CAS 重试下可变集合提前标已读却未真正展示；
     * - 允许异步操作失败路径显式传入 `priorityBanner`，确保高优先级错误占用横幅时不会吞掉同帧新到的调整原因；
     * - `errorMessage` 仅在 `FAILED` 终态保留，非失败阶段一律归空，防止旧错误在恢复后残留；
     * - `takeoverConflict` 仅在同一连接代次已处于 `FAILED` 且新快照仍为 `FAILED` 时保留，防止排队的迟到 `FAILED`
     *   快照擦除刚刚展示的接管冲突详情；切至其他任意阶段一律清零（`startConnection`/`disconnect` 已显式清零）。
     */
    fun MobileSessionSnapshot.mergeIntoUiState(
        prev: RemoteSessionUiState,
        priorityBanner: String? = null,
    ): RemoteSessionUiState {
        val uiDisplays = displays.map { it.toUiDisplay() }.ifEmpty { prev.displays }
        val mappedPhase = when (phase) {
            MobileSessionPhase.IDLE -> SessionLifecyclePhase.IDLE
            MobileSessionPhase.CONNECTING -> SessionLifecyclePhase.CONNECTING_TRANSPORT
            MobileSessionPhase.AUTHENTICATING -> SessionLifecyclePhase.AUTHENTICATING
            MobileSessionPhase.NEGOTIATING -> SessionLifecyclePhase.NEGOTIATING_STREAM
            MobileSessionPhase.STREAMING -> SessionLifecyclePhase.STREAMING
            MobileSessionPhase.RECONNECTING -> SessionLifecyclePhase.RECONNECTING
            MobileSessionPhase.DISCONNECTING -> SessionLifecyclePhase.DISCONNECTING
            MobileSessionPhase.CLOSED -> SessionLifecyclePhase.CLOSED
            MobileSessionPhase.FAILED -> SessionLifecyclePhase.FAILED
        }
        val bannerResolution = mergeAdjustmentReasons(
            adjustmentReasons = adjustmentReasons,
            mappedPhase = mappedPhase,
            prev = prev,
            priorityBanner = priorityBanner,
        )
        return prev.copy(
            sessionId = sessionId,
            endpointId = targetEndpoint,
            peerName = remoteHostName.ifBlank { prev.peerName },
            peerOs = remoteOs.toUiOs(),
            phase = mappedPhase,
            reconnectAttempt = reconnectAttempt,
            grantedFullControl = grantedFullControl,
            interactionMode = if (!grantedFullControl) SessionInteractionMode.VIEW_ONLY else interactionMode.toUiMode(),
            qualityTier = qualityPreset.toUiTier(),
            targetFps = targetFps,
            forceRelay = forceRelay,
            displays = uiDisplays,
            activeDisplayId = activeDisplayId,
            phoneAspectVirtualDisplayEnabled = adaptiveDisplayEnabled,
            phoneAspectVirtualDisplayExclusive = adaptiveDisplayExclusive,
            phoneAspectVirtualDisplayPending = adaptiveDisplayPending,
            videoWidth = videoWidth.coerceAtLeast(1),
            videoHeight = videoHeight.coerceAtLeast(1),
            localAudioMuted = localAudioMuted,
            micPassthroughEnabled = micPassthroughEnabled,
            hostAudioMuted = hostAudioMuted,
            privacyScreenEnabled = privacyCurtainEnabled,
            lockOnDisconnectEnabled = autoLockOnDisconnect,
            telemetry = SessionTelemetryUi(
                path = when (telemetry.pathKind) {
                    MobileTransportPath.CONNECTING -> TransportPathUi.CONNECTING
                    MobileTransportPath.DIRECT_LAN -> TransportPathUi.DIRECT_LAN
                    MobileTransportPath.DIRECT_WAN -> TransportPathUi.DIRECT_WAN
                    MobileTransportPath.RELAY -> TransportPathUi.RELAY
                },
                rttMs = telemetry.rttMs,
                fps = telemetry.fps,
                bitrateKbps = telemetry.bitrateKbps,
                frameDelayMs = telemetry.frameDelayMs,
                packetLossPct = telemetry.packetLossPct,
                width = videoWidth.coerceAtLeast(1),
                height = videoHeight.coerceAtLeast(1),
                codecLabel = telemetry.codecName,
                hwAccelerated = telemetry.hwAccelerated,
                jitterMs = telemetry.jitterMs,
                txBitrateKbps = telemetry.txBitrateKbps,
                hostHwEncode = telemetry.hostHwEncode,
                captureBackend = telemetry.captureBackend,
            ),
            mobileWindowFitEnabled = mobileWindowFitEnabled,
            mobileWindowFitActive = mobileWindowFitActive,
            mobileWindowFitUserOverridden = mobileWindowFitUserOverridden,
            mobileWindowFitDetail = mobileWindowFitDetail,
            remoteFontZoomSteps = remoteFontZoomSteps,
            videoRecoveryStage = videoRecoveryStage,
            activeDecoderName = activeDecoderName,
            videoStallWarning = videoStallWarning,
            capabilities = HostCapabilityUi(
                supportsVirtualDisplay = capabilities.supportsVirtualDisplay,
                supportsPrivacyScreen = capabilities.supportsPrivacyScreen,
                supportsHostMute = capabilities.supportsHostMute,
                supportsCtrlAltDel = capabilities.supportsCtrlAltDel,
                supportsMicPassthrough = capabilities.supportsMicPassthrough,
                supportsDpiScale = capabilities.supportsDisplayScaleSwitch,
                supportsRemoteTerminal = capabilities.supportsRemoteTerminal,
                supportsMobileViewportFit = capabilities.supportsMobileViewportFit,
                missingPermissions = capabilities.missingPermissions,
            ),
            bannerMessage = bannerResolution.bannerMessage,
            seenAdjustmentReasons = bannerResolution.seenReasons,
            pendingAdjustmentReasons = bannerResolution.pendingReasons,
            errorMessage = when (phase) {
                MobileSessionPhase.FAILED ->
                    lastError?.takeIf { it.isNotBlank() }
                        ?: prev.errorMessage?.takeIf { prev.phase == SessionLifecyclePhase.FAILED }
                else -> null
            },
            takeoverConflict = if (
                mappedPhase == SessionLifecyclePhase.FAILED &&
                prev.phase == SessionLifecyclePhase.FAILED
            ) {
                prev.takeoverConflict
            } else {
                null
            },
        )
    }

    /**
     * 仅关闭顶部提示横幅，绝不清除连接失败终态的 `errorMessage`；
     * 若当前处于 `STREAMING` 且仍有暂存的协商调整原因，则立即消费并展示下一批。
     *
     * 设计原因：解耦可关闭的临时横幅与失败卡片的真实错误原因，并确保因占用而延后的降级原因在关闭后及时呈现。
     */
    fun dismissBannerState(cur: RemoteSessionUiState): RemoteSessionUiState {
        if (cur.phase == SessionLifecyclePhase.STREAMING && cur.pendingAdjustmentReasons.isNotEmpty()) {
            val nextBatch = cur.pendingAdjustmentReasons
            return cur.copy(
                bannerMessage = nextBatch.joinToString("；"),
                seenAdjustmentReasons = cur.seenAdjustmentReasons + nextBatch,
                pendingAdjustmentReasons = emptyList(),
            )
        }
        return cur.copy(bannerMessage = null)
    }

    private data class AdjustmentBannerResolution(
        val bannerMessage: String?,
        val seenReasons: Set<String>,
        val pendingReasons: List<String>,
    )

    /**
     * 在单个连接代次内对协商调整原因去重、暂存与按时机消费。
     *
     * 约束与不变量：
     * - 仅对去空白且未出现在 `seenAdjustmentReasons`/`pendingAdjustmentReasons` 中的原因按首次出现顺序入队；
     * - 终态（`FAILED` / `CLOSED`）清空暂存队列且不弹出调整原因，保留既有横幅或高优先级提示；
     * - 若当前存在非空 `priorityBanner` 或既有 `prev.bannerMessage`，保留占用文案，新原因仅暂存不标已读；
     * - 仅在无横幅占用且已进入 `STREAMING` 时以 `"；"` 拼接消费暂存原因并记入 `seenAdjustmentReasons`。
     */
    private fun mergeAdjustmentReasons(
        adjustmentReasons: List<String>,
        mappedPhase: SessionLifecyclePhase,
        prev: RemoteSessionUiState,
        priorityBanner: String?,
    ): AdjustmentBannerResolution {
        if (mappedPhase == SessionLifecyclePhase.FAILED || mappedPhase == SessionLifecyclePhase.CLOSED) {
            return AdjustmentBannerResolution(
                bannerMessage = priorityBanner?.takeIf { it.isNotBlank() } ?: prev.bannerMessage,
                seenReasons = prev.seenAdjustmentReasons,
                pendingReasons = emptyList(),
            )
        }

        val normalizedUnique = linkedSetOf<String>()
        for (raw in adjustmentReasons) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) normalizedUnique.add(trimmed)
        }
        val existingPending = prev.pendingAdjustmentReasons
        val existingPendingSet = existingPending.toSet()
        val newReasons = normalizedUnique.filter {
            it !in prev.seenAdjustmentReasons && it !in existingPendingSet
        }
        val pending = if (newReasons.isEmpty()) existingPending else existingPending + newReasons

        val occupiedBanner = priorityBanner?.takeIf { it.isNotBlank() }
            ?: prev.bannerMessage?.takeIf { it.isNotBlank() }
        if (occupiedBanner != null) {
            return AdjustmentBannerResolution(
                bannerMessage = occupiedBanner,
                seenReasons = prev.seenAdjustmentReasons,
                pendingReasons = pending,
            )
        }

        if (mappedPhase == SessionLifecyclePhase.STREAMING && pending.isNotEmpty()) {
            return AdjustmentBannerResolution(
                bannerMessage = pending.joinToString("；"),
                seenReasons = prev.seenAdjustmentReasons + pending,
                pendingReasons = emptyList(),
            )
        }

        return AdjustmentBannerResolution(
            bannerMessage = null,
            seenReasons = prev.seenAdjustmentReasons,
            pendingReasons = pending,
        )
    }

    private fun MobileDisplayItem.toUiDisplay(): RemoteDisplayInfo =
        RemoteDisplayInfo(
            id = id,
            name = name,
            modelName = modelName,
            width = width,
            height = height,
            refreshHz = refreshHz,
            isPrimary = isPrimary,
            isVirtual = isVirtual,
            dpiScalePercent = dpiScalePercent,
        )

    fun MobileCursorSnapshot.mergeIntoCursor(prev: RemoteCursorState): RemoteCursorState =
        prev.copy(
            shapeId = shapeId,
            visible = visible,
            width = width,
            height = height,
            hotspotX = hotspotX,
            hotspotY = hotspotY,
            rgbaBytes = rgbaPixels,
        )

    fun MobileTerminalSessionInfo.toUiTab(): TerminalSessionTabUi =
        TerminalSessionTabUi(
            sessionId = sessionId,
            name = name,
            shell = shell,
            rows = rows,
            cols = cols,
            alive = alive,
        )

    fun MobileTerminalGridSnapshot.toUiGrid(): TerminalGridUiSnapshot {
        val safeRows = rows.coerceAtLeast(1)
        val safeCols = cols.coerceAtLeast(1)
        val lines = List(safeRows) { r ->
            val offset = r * safeCols
            List(safeCols) { c ->
                cells.getOrNull(offset + c)?.toUiCell() ?: TerminalCellUi()
            }
        }
        return TerminalGridUiSnapshot(
            sessionId = sessionId,
            rows = safeRows,
            cols = safeCols,
            visibleLines = lines,
            cursor = TerminalCursorUi(row = cursorRow, col = cursorCol, visible = cursorVisible),
            scrollOffset = scrollOffset,
            scrollbackLen = scrollbackLen,
            isAlternateScreen = isAlternateScreen,
        )
    }

    private fun MobileTerminalCell.toUiCell(): TerminalCellUi {
        val glyph = text.ifEmpty { " " }
        val fgSpec = when (fgKind) {
            MobileColorKind.DEFAULT -> TerminalColorSpec.Default
            MobileColorKind.ANSI16 -> TerminalColorSpec.Ansi(fgAnsiIndex)
            MobileColorKind.RGB -> TerminalColorSpec.Rgb(fgR, fgG, fgB)
        }
        val bgSpec = when (bgKind) {
            MobileColorKind.DEFAULT -> TerminalColorSpec.Default
            MobileColorKind.ANSI16 -> TerminalColorSpec.Ansi(bgAnsiIndex)
            MobileColorKind.RGB -> TerminalColorSpec.Rgb(bgR, bgG, bgB)
        }
        return TerminalCellUi(
            text = glyph,
            fg = fgSpec,
            bg = bgSpec,
            bold = (flagsBitmask and (1 shl 0)) != 0,
            dim = (flagsBitmask and (1 shl 1)) != 0,
            italic = (flagsBitmask and (1 shl 2)) != 0,
            underline = (flagsBitmask and (1 shl 3)) != 0,
            inverse = (flagsBitmask and (1 shl 4)) != 0,
            strikethrough = (flagsBitmask and (1 shl 5)) != 0,
            wide = (flagsBitmask and (1 shl 6)) != 0,
            wideSpacer = (flagsBitmask and (1 shl 7)) != 0,
        )
    }

    fun MobileFsEntry.toUiEntry(): RemoteFsEntryUi =
        RemoteFsEntryUi(
            name = name,
            path = path,
            kind = when (kind) {
                MobileFsEntryKind.DRIVE -> RemoteEntryKind.DRIVE
                MobileFsEntryKind.DIRECTORY -> RemoteEntryKind.DIRECTORY
                MobileFsEntryKind.FILE -> RemoteEntryKind.FILE
            },
            sizeBytes = sizeBytes,
            modifiedUnixSecs = modifiedUnixSecs,
        )

    fun MobileTransferItem.toUiTransfer(): TransferItemUi =
        TransferItemUi(
            transferId = transferId,
            direction = when (direction) {
                MobileTransferDirection.UPLOAD -> TransferDirectionUi.UPLOAD
                MobileTransferDirection.DOWNLOAD -> TransferDirectionUi.DOWNLOAD
            },
            fileName = fileName,
            localPathOrUri = localPath,
            remotePath = remotePath,
            totalBytes = totalBytes,
            transferredBytes = transferredBytes,
            bytesPerSec = bytesPerSec,
            state = when (state) {
                MobileTransferState.QUEUED -> TransferPhaseUi.QUEUED
                MobileTransferState.IN_PROGRESS -> TransferPhaseUi.IN_PROGRESS
                MobileTransferState.PAUSED -> TransferPhaseUi.PAUSED
                MobileTransferState.VERIFYING -> TransferPhaseUi.VERIFYING
                MobileTransferState.COMPLETED -> TransferPhaseUi.COMPLETED
                MobileTransferState.CANCELLED -> TransferPhaseUi.CANCELLED
                MobileTransferState.FAILED -> TransferPhaseUi.FAILED
            },
            blake3Hex = blake3Hex,
            blake3Verified = blake3Verified,
            errorMessage = errorMessage,
        )

    fun MobileRemoteAppItem.toUiApp(): RemoteAppItemUi =
        RemoteAppItemUi(
            name = name,
            executablePath = executablePath,
            iconKey = iconKey,
            args = args,
            isCustom = false,
            englishName = englishName,
            isRunning = isRunning,
            windowTitles = windowTitles,
        )

    fun RemoteAppItemUi.toCoreApp(): MobileRemoteAppItem =
        MobileRemoteAppItem(
            name = name,
            executablePath = executablePath,
            iconKey = iconKey,
            args = args,
            englishName = englishName,
            isRunning = isRunning,
            windowTitles = windowTitles,
        )

    fun MobileLocalPortCheck.toUiCheck(): LocalPortCheckUi =
        LocalPortCheckUi(
            requestedPort = requestedPort,
            available = available,
            suggestedPort = suggestedPort,
            reason = reason,
        )

    fun MobilePortForwardTunnel.toUiTunnel(): PortForwardTunnelUi =
        PortForwardTunnelUi(
            ruleId = ruleId,
            name = name,
            bindHost = bindHost,
            localPort = localPort,
            remoteHost = remoteHost,
            remotePort = remotePort,
            enabled = enabled,
            state = when (state) {
                MobilePortTunnelState.STARTING -> PortTunnelStateUi.STARTING
                MobilePortTunnelState.LISTENING -> PortTunnelStateUi.LISTENING
                MobilePortTunnelState.STOPPED -> PortTunnelStateUi.STOPPED
                MobilePortTunnelState.ERROR -> PortTunnelStateUi.ERROR
            },
            activeConnections = activeConnections,
            totalConnections = totalConnections,
            bytesTx = bytesTx,
            bytesRx = bytesRx,
            localUrlHint = localUrlHint,
            lastError = lastError,
        )
}
