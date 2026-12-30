// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.bridge.RustCoreMappers.mergeIntoUiState
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreApp
import com.nndesk.mobile.bridge.RustCoreMappers.toUiApp
import com.nndesk.mobile.bridge.RustCoreMappers.toUiCheck
import com.nndesk.mobile.bridge.RustCoreMappers.toUiGrid
import com.nndesk.mobile.bridge.RustCoreMappers.toUiTunnel
import com.nndesk.mobile.core.MobileAuthKind
import com.nndesk.mobile.core.MobileColorKind
import com.nndesk.mobile.core.MobileDeviceOs
import com.nndesk.mobile.core.MobileException
import com.nndesk.mobile.core.MobileHostCapabilities
import com.nndesk.mobile.core.MobileInteractionMode
import com.nndesk.mobile.core.MobileLocalPortCheck
import com.nndesk.mobile.core.MobilePortForwardTunnel
import com.nndesk.mobile.core.MobilePortTunnelState
import com.nndesk.mobile.core.MobileQualityPreset
import com.nndesk.mobile.core.MobileRemoteAppItem
import com.nndesk.mobile.core.MobileSessionPhase
import com.nndesk.mobile.core.MobileSessionSnapshot
import com.nndesk.mobile.core.MobileTelemetry
import com.nndesk.mobile.core.MobileTerminalCell
import com.nndesk.mobile.core.MobileTerminalGridSnapshot
import com.nndesk.mobile.core.MobileTransportPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RustCoreMappersTest {

    @Test
    fun `resolves auth kind accurately from credential format`() {
        assertEquals(MobileAuthKind.TRUSTED_PEER, RustCoreMappers.resolveAuthKind(""))
        assertEquals(MobileAuthKind.TRUSTED_PEER, RustCoreMappers.resolveAuthKind("   "))
        assertEquals(MobileAuthKind.TEMPORARY_PIN, RustCoreMappers.resolveAuthKind("847291"))
        assertEquals(MobileAuthKind.UNATTENDED_PASSWORD, RustCoreMappers.resolveAuthKind("p@ssw0rd!"))
        assertEquals(MobileAuthKind.UNATTENDED_PASSWORD, RustCoreMappers.resolveAuthKind("12345a"))
    }

    @Test
    fun `preserves explicit auth kind for six digit credentials`() {
        assertEquals(
            MobileAuthKind.UNATTENDED_PASSWORD,
            RustCoreMappers.resolveAuthKind("123456", MobileAuthKind.UNATTENDED_PASSWORD),
        )
        assertEquals(
            MobileAuthKind.TEMPORARY_PIN,
            RustCoreMappers.resolveAuthKind("123456", MobileAuthKind.TEMPORARY_PIN),
        )
    }

    @Test
    fun `unwraps clean Chinese reason from MobileException without reason prefix`() {
        val authErr = MobileException.AuthFailed("临时验证码已过期")
        assertEquals("临时验证码已过期", RustCoreMappers.readableError(authErr))
    }

    @Test
    fun `maps flat Rust terminal cells and flags bitmask into 2D grid snapshot`() {
        val boldUnderlineWide = (1 shl 0) or (1 shl 3) or (1 shl 6)
        val rawCells = listOf(
            MobileTerminalCell(
                text = "好",
                fgKind = MobileColorKind.ANSI16,
                fgAnsiIndex = 2,
                fgR = 0,
                fgG = 0,
                fgB = 0,
                bgKind = MobileColorKind.DEFAULT,
                bgAnsiIndex = 0,
                bgR = 0,
                bgG = 0,
                bgB = 0,
                flagsBitmask = boldUnderlineWide,
            ),
            MobileTerminalCell(
                text = " ",
                fgKind = MobileColorKind.DEFAULT,
                fgAnsiIndex = 0,
                fgR = 0,
                fgG = 0,
                fgB = 0,
                bgKind = MobileColorKind.RGB,
                bgAnsiIndex = 0,
                bgR = 12,
                bgG = 34,
                bgB = 56,
                flagsBitmask = 1 shl 7,
            ),
        )
        val snap = MobileTerminalGridSnapshot(
            sessionId = "s-1",
            rows = 1,
            cols = 2,
            cursorRow = 0,
            cursorCol = 1,
            cursorVisible = true,
            isAlternateScreen = false,
            scrollOffset = 3,
            scrollbackLen = 40,
            title = "pwsh",
            cells = rawCells,
        )

        val uiGrid = snap.toUiGrid()
        assertEquals(1, uiGrid.visibleLines.size)
        assertEquals(2, uiGrid.visibleLines[0].size)

        val c0 = uiGrid.visibleLines[0][0]
        assertEquals("好", c0.text)
        assertEquals(TerminalColorSpec.Ansi(2), c0.fg)
        assertTrue(c0.bold && c0.underline && c0.wide)

        val c1 = uiGrid.visibleLines[0][1]
        assertEquals(TerminalColorSpec.Rgb(12, 34, 56), c1.bg)
        assertTrue(c1.wideSpacer)
    }

    /** 验证终端网格完整保留 `isAlternateScreen` 与非 BMP Emoji / Nerd Font UTF-16 代理对字簇，杜绝单 Char 截断乱码。 */
    @Test
    fun `preserves alternate screen flag and full utf16 surrogate pair glyphs in terminal grid`() {
        val rocket = "\uD83D\uDE80" // 🚀
        val nerdIcon = "\uDB80\uDC01" // U+F0001
        val cell = { text: String, flags: Int ->
            MobileTerminalCell(
                text = text,
                fgKind = MobileColorKind.DEFAULT, fgAnsiIndex = 0, fgR = 0, fgG = 0, fgB = 0,
                bgKind = MobileColorKind.DEFAULT, bgAnsiIndex = 0, bgR = 0, bgG = 0, bgB = 0,
                flagsBitmask = flags,
            )
        }
        val snap = MobileTerminalGridSnapshot(
            sessionId = "vim-1",
            rows = 1,
            cols = 3,
            cursorRow = 0,
            cursorCol = 0,
            cursorVisible = true,
            isAlternateScreen = true,
            scrollOffset = 0,
            scrollbackLen = 0,
            title = "vim",
            cells = listOf(cell(rocket, 1 shl 6), cell("", 1 shl 7), cell(nerdIcon, 0)),
        )
        val grid = snap.toUiGrid()
        assertTrue(grid.isAlternateScreen)
        assertEquals(rocket, grid.visibleLines[0][0].text)
        assertEquals(" ", grid.visibleLines[0][1].text)
        assertEquals(nerdIcon, grid.visibleLines[0][2].text)
    }

    @Test
    fun `maps MobileRemoteAppItem and MobilePortForwardTunnel cleanly between UniFFI and UI`() {
        val coreApp = MobileRemoteAppItem(
            name = "Windows PowerShell",
            executablePath = "C:\\Program Files\\PowerShell\\7\\pwsh.exe",
            iconKey = "terminal",
            args = listOf("-NoLogo"),
        )
        val uiApp = coreApp.toUiApp()
        assertEquals("Windows PowerShell", uiApp.name)
        assertEquals(RemoteAppCategoryUi.TERMINAL, uiApp.category)
        assertEquals(listOf("-NoLogo"), uiApp.toCoreApp().args)

        val check = MobileLocalPortCheck(
            requestedPort = 22,
            available = false,
            suggestedPort = 10022,
            reason = "特权端口受限",
        ).toUiCheck()
        assertEquals(10022, check.suggestedPort)

        val tunnel = MobilePortForwardTunnel(
            ruleId = "r-1",
            name = "Web 5173",
            bindHost = "127.0.0.1",
            localPort = 5173,
            remoteHost = "127.0.0.1",
            remotePort = 5173,
            enabled = true,
            state = MobilePortTunnelState.LISTENING,
            activeConnections = 2,
            totalConnections = 9L,
            bytesTx = 1024L,
            bytesRx = 4096L,
            localUrlHint = "http://127.0.0.1:5173",
            lastError = null,
        ).toUiTunnel()
        assertEquals(PortTunnelStateUi.LISTENING, tunnel.state)
        assertTrue(tunnel.supportsBrowserPreview)
        assertEquals("http://127.0.0.1:5173", tunnel.browserPreviewUrl)
    }

    @Test
    fun accountStateUi_preservesCoreSyncSummaryAndDetectsLegacyServerMode() {
        val legacy = AccountStateUi(
            loggedIn = true,
            serverUrl = "http://47.95.236.2:21116",
            username = "kong",
            syncedDeviceCount = 4,
            syncSummary = "已同步 4 台电脑 · 兼容旧服只读列表",
        )
        assertTrue(legacy.isLegacyServerMode)
        assertEquals("已同步 4 台电脑 · 兼容旧服只读列表", legacy.displaySyncStatusLine)

        val ready = AccountStateUi(
            loggedIn = true,
            serverUrl = "http://47.95.236.2:21116",
            username = "kong",
            syncedDeviceCount = 4,
            syncSummary = "已同步 4 台电脑 · 同账号免密已就绪",
        )
        assertEquals(false, ready.isLegacyServerMode)
        assertEquals("已同步 4 台电脑 · 同账号免密已就绪", ready.displaySyncStatusLine)
    }

    /** 验证单代次内协商原因首次弹出、关闭后重复推送 100 次及空列表往返均不会再次弹出。 */
    @Test
    fun `shows adjustment reason once and suppresses repeats across dismiss and empty snapshots`() {
        val base = RemoteSessionUiState(phase = SessionLifecyclePhase.STREAMING)
        val first = sampleSnapshot(adjustmentReasons = listOf("已降级为 H.264")).mergeIntoUiState(base)
        assertEquals("已降级为 H.264", first.bannerMessage)
        assertEquals(setOf("已降级为 H.264"), first.seenAdjustmentReasons)
        assertTrue(first.pendingAdjustmentReasons.isEmpty())

        var dismissed = RustCoreMappers.dismissBannerState(first)
        assertNull(dismissed.bannerMessage)
        repeat(100) {
            dismissed = sampleSnapshot(adjustmentReasons = listOf("已降级为 H.264")).mergeIntoUiState(dismissed)
            assertNull(dismissed.bannerMessage)
        }

        val afterEmpty = sampleSnapshot(adjustmentReasons = emptyList()).mergeIntoUiState(dismissed)
        assertNull(afterEmpty.bannerMessage)
        val afterReturn = sampleSnapshot(adjustmentReasons = listOf("已降级为 H.264")).mergeIntoUiState(afterEmpty)
        assertNull(afterReturn.bannerMessage)
        assertEquals(setOf("已降级为 H.264"), afterReturn.seenAdjustmentReasons)
    }

    /** 验证追加原因仅提示新增项、空白与重复项按首次出现顺序合并，以及乱序重推不再弹出。 */
    @Test
    fun `deduplicates trims orders and ignores reordered adjustment reasons`() {
        val base = RemoteSessionUiState(phase = SessionLifecyclePhase.STREAMING)
        val onlyA = sampleSnapshot(adjustmentReasons = listOf("A")).mergeIntoUiState(base)
        assertEquals("A", onlyA.bannerMessage)

        val dismissedA = RustCoreMappers.dismissBannerState(onlyA)
        val addedB = sampleSnapshot(adjustmentReasons = listOf("A", "B")).mergeIntoUiState(dismissedA)
        assertEquals("B", addedB.bannerMessage)
        assertEquals(setOf("A", "B"), addedB.seenAdjustmentReasons)

        val normalized = sampleSnapshot(adjustmentReasons = listOf("", "  ", " A ", "A", "B"))
            .mergeIntoUiState(base)
        assertEquals("A；B", normalized.bannerMessage)
        assertEquals(setOf("A", "B"), normalized.seenAdjustmentReasons)

        val dismissedAB = RustCoreMappers.dismissBannerState(normalized)
        val reordered = sampleSnapshot(adjustmentReasons = listOf("B", "A")).mergeIntoUiState(dismissedAB)
        assertNull(reordered.bannerMessage)
        assertEquals(setOf("A", "B"), reordered.seenAdjustmentReasons)
    }

    /** 验证既有提示或高优先级错误占用横幅时新原因仅暂存不标已读，关闭占用后立即补弹，且终态会清空暂存队列。 */
    @Test
    fun `defers adjustment reasons behind active or priority banners and non streaming phases`() {
        val withCopyBanner = RemoteSessionUiState(
            phase = SessionLifecyclePhase.STREAMING,
            bannerMessage = "已复制设备 ID",
        )
        val deferredCopy = sampleSnapshot(adjustmentReasons = listOf("A")).mergeIntoUiState(withCopyBanner)
        assertEquals("已复制设备 ID", deferredCopy.bannerMessage)
        assertTrue(deferredCopy.seenAdjustmentReasons.isEmpty())
        assertEquals(listOf("A"), deferredCopy.pendingAdjustmentReasons)

        val shownAfterCopy = RustCoreMappers.dismissBannerState(deferredCopy)
        assertEquals("A", shownAfterCopy.bannerMessage)
        assertEquals(setOf("A"), shownAfterCopy.seenAdjustmentReasons)
        assertTrue(shownAfterCopy.pendingAdjustmentReasons.isEmpty())

        val withErrorBanner = RemoteSessionUiState(
            phase = SessionLifecyclePhase.STREAMING,
            bannerMessage = "窗口适配发送失败",
        )
        val deferredPrevError = sampleSnapshot(adjustmentReasons = listOf("B")).mergeIntoUiState(withErrorBanner)
        assertEquals("窗口适配发送失败", deferredPrevError.bannerMessage)
        assertEquals(listOf("B"), deferredPrevError.pendingAdjustmentReasons)
        val shownAfterPrevError = RustCoreMappers.dismissBannerState(deferredPrevError)
        assertEquals("B", shownAfterPrevError.bannerMessage)

        val cleanStreaming = RemoteSessionUiState(phase = SessionLifecyclePhase.STREAMING)
        val deferredPriority = sampleSnapshot(adjustmentReasons = listOf("C"))
            .mergeIntoUiState(cleanStreaming, priorityBanner = "麦克风开启失败")
        assertEquals("麦克风开启失败", deferredPriority.bannerMessage)
        assertTrue(deferredPriority.seenAdjustmentReasons.isEmpty())
        assertEquals(listOf("C"), deferredPriority.pendingAdjustmentReasons)
        val shownAfterPriority = RustCoreMappers.dismissBannerState(deferredPriority)
        assertEquals("C", shownAfterPriority.bannerMessage)
        assertEquals(setOf("C"), shownAfterPriority.seenAdjustmentReasons)

        val negotiating = sampleSnapshot(
            phase = MobileSessionPhase.NEGOTIATING,
            adjustmentReasons = listOf("D"),
        ).mergeIntoUiState(cleanStreaming)
        assertNull(negotiating.bannerMessage)
        assertEquals(listOf("D"), negotiating.pendingAdjustmentReasons)
        val streamingAfterNegotiating = sampleSnapshot(
            phase = MobileSessionPhase.STREAMING,
            adjustmentReasons = emptyList(),
        ).mergeIntoUiState(negotiating)
        assertEquals("D", streamingAfterNegotiating.bannerMessage)
        assertEquals(setOf("D"), streamingAfterNegotiating.seenAdjustmentReasons)

        val closedFromPending = sampleSnapshot(
            phase = MobileSessionPhase.CLOSED,
            adjustmentReasons = listOf("E"),
        ).mergeIntoUiState(negotiating)
        assertNull(closedFromPending.bannerMessage)
        assertTrue(closedFromPending.pendingAdjustmentReasons.isEmpty())
    }

    /** 验证关闭横幅不会抹除 `FAILED` 终态错误，且恢复 `STREAMING` 且 `lastError == null` 时清除旧错误。 */
    @Test
    fun `decouples dismissBannerState from failed errorMessage and clears stale error on streaming`() {
        val base = RemoteSessionUiState(phase = SessionLifecyclePhase.CONNECTING_TRANSPORT)
        val failed = sampleSnapshot(
            phase = MobileSessionPhase.FAILED,
            adjustmentReasons = listOf("降级提示"),
            lastError = "临时验证码已过期",
        ).mergeIntoUiState(base)
        assertEquals(SessionLifecyclePhase.FAILED, failed.phase)
        assertEquals("临时验证码已过期", failed.errorMessage)
        assertNull(failed.bannerMessage)
        assertTrue(failed.pendingAdjustmentReasons.isEmpty())

        val failedWithoutError = sampleSnapshot(
            phase = MobileSessionPhase.FAILED,
            lastError = null,
        ).mergeIntoUiState(failed)
        assertEquals("临时验证码已过期", failedWithoutError.errorMessage)

        val failedWithBlankError = sampleSnapshot(
            phase = MobileSessionPhase.FAILED,
            lastError = "   ",
        ).mergeIntoUiState(failedWithoutError)
        assertEquals("临时验证码已过期", failedWithBlankError.errorMessage)

        val afterDismiss = RustCoreMappers.dismissBannerState(failedWithBlankError.copy(bannerMessage = "已复制诊断"))
        assertNull(afterDismiss.bannerMessage)
        assertEquals("临时验证码已过期", afterDismiss.errorMessage)

        val recovered = sampleSnapshot(
            phase = MobileSessionPhase.STREAMING,
            lastError = null,
        ).mergeIntoUiState(afterDismiss)
        assertEquals(SessionLifecyclePhase.STREAMING, recovered.phase)
        assertNull(recovered.errorMessage)
    }

    /** 验证同一 FAILED 态迟到快照保留 takeoverConflict，切至非 FAILED 阶段自动清零。 */
    @Test
    fun `preserves takeoverConflict across late failed snapshots and clears on non failed phases`() {
        val conflict = SessionTakeoverConflictUi(
            holderName = "Office-PC",
            takeoverAllowed = true,
            reason = "当前会话正由 Office-PC 占用，确认后可接管",
        )
        val failedWithConflict = RemoteSessionUiState(
            phase = SessionLifecyclePhase.FAILED,
            errorMessage = conflict.reason,
            takeoverConflict = conflict,
        )

        val lateFailed = sampleSnapshot(
            phase = MobileSessionPhase.FAILED,
            lastError = null,
        ).mergeIntoUiState(failedWithConflict)
        assertEquals(SessionLifecyclePhase.FAILED, lateFailed.phase)
        assertEquals(conflict, lateFailed.takeoverConflict)
        assertEquals(conflict.reason, lateFailed.errorMessage)

        val connecting = sampleSnapshot(phase = MobileSessionPhase.CONNECTING)
            .mergeIntoUiState(lateFailed)
        assertEquals(SessionLifecyclePhase.CONNECTING_TRANSPORT, connecting.phase)
        assertNull(connecting.takeoverConflict)

        val streaming = sampleSnapshot(phase = MobileSessionPhase.STREAMING)
            .mergeIntoUiState(lateFailed)
        assertEquals(SessionLifecyclePhase.STREAMING, streaming.phase)
        assertNull(streaming.takeoverConflict)

        val closed = sampleSnapshot(phase = MobileSessionPhase.CLOSED)
            .mergeIntoUiState(lateFailed)
        assertEquals(SessionLifecyclePhase.CLOSED, closed.phase)
        assertNull(closed.takeoverConflict)

        val failedFromConnecting = sampleSnapshot(
            phase = MobileSessionPhase.FAILED,
            lastError = "连接超时",
        ).mergeIntoUiState(connecting.copy(takeoverConflict = conflict))
        assertEquals(SessionLifecyclePhase.FAILED, failedFromConnecting.phase)
        assertNull(failedFromConnecting.takeoverConflict)
    }

    /** 构造最小有效会话快照，供横幅与错误状态映射纯函数测试复用。 */
    private fun sampleSnapshot(
        phase: MobileSessionPhase = MobileSessionPhase.STREAMING,
        adjustmentReasons: List<String> = emptyList(),
        lastError: String? = null,
    ) = MobileSessionSnapshot(
        sessionId = "sid-mapper",
        phase = phase,
        reconnectAttempt = 0,
        targetEndpoint = "ep-mapper",
        remoteHostName = "Work-PC",
        remoteOs = MobileDeviceOs.WINDOWS,
        grantedFullControl = true,
        interactionMode = MobileInteractionMode.MOUSE_POINTER,
        qualityPreset = MobileQualityPreset.AUTO,
        targetFps = 60,
        videoWidth = 1920,
        videoHeight = 1080,
        activeDisplayId = 0,
        displays = emptyList(),
        adaptiveDisplayEnabled = false,
        adaptiveVirtualDisplayId = null,
        forceRelay = false,
        localAudioMuted = true,
        micPassthroughEnabled = false,
        hostAudioMuted = false,
        privacyCurtainEnabled = false,
        autoLockOnDisconnect = false,
        capabilities = MobileHostCapabilities(
            supportsPrivacyScreen = true,
            supportsHostMute = true,
            supportsVirtualDisplay = true,
            supportsCtrlAltDel = true,
            supportsSystemAudio = true,
            supportsClipboard = true,
            supportsMicPassthrough = true,
            supportsDisplayScaleSwitch = true,
            supportsRemoteTerminal = true,
            supportsMobileViewportFit = true,
            missingPermissions = emptyList(),
        ),
        telemetry = MobileTelemetry(
            pathKind = MobileTransportPath.DIRECT_LAN,
            rttMs = 6,
            fps = 60f,
            bitrateKbps = 4500,
            encodeMs = 2f,
            decodeMs = 2f,
            frameDelayMs = 8f,
            packetLossPct = 0f,
            codecName = "HEVC",
            hwAccelerated = true,
        ),
        adjustmentReasons = adjustmentReasons,
        lastError = lastError,
        authKind = MobileAuthKind.TRUSTED_PEER,
    )
}
