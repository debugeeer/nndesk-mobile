// @author kongweiguang
package com.nndesk.mobile.ui.session

import android.os.SystemClock
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import com.nndesk.mobile.bridge.RemoteMouseButton
import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.bridge.SessionInteractionMode
import kotlin.math.hypot
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 远程桌面四态触控与蓝牙/USB 物理键鼠统一交互引擎（`TouchGestureEngine`）：
 * 1. **鼠标指针（`POINTER`）**：速度加速度曲线 + 0ms 首击即发 + 双击按住/可选长按震动左键拖拽 + 双指惯性滚轮；
 * 2. **触屏直点（`TOUCH`）**：落点归一化直点 + 单指拖拽（键盘遮挡时自动平移视口）+ 长按右键 + 双指惯性滚轮/缩放；
 * 3. **单指滚屏（`SCROLL`）**：单指 60/120Hz 惯性滚远端内容 + 首毫秒急停防误触 + 放大（`>1.03x`）后双指平移本地视口；
 * 4. **观看模式（`VIEW_ONLY`）**：阻断新输入但放行已按下键的抬起，支持画布缩放与平移；
 * 5. **零卡左键闭环**：`.pointerInput` `finally` 与 `DisposableEffect.onDispose` 双重幂等释放拖拽左键与外设按键。
 */
@Composable
fun TouchGestureEngine(
    controller: RemoteSessionController,
    interactionMode: SessionInteractionMode,
    canSendRemoteInput: Boolean,
    activeDisplayId: Int,
    geometry: SessionViewportGeometry,
    cursorU: Float,
    cursorV: Float,
    activeModifiersMask: Int,
    canvasFocusRequester: FocusRequester,
    onCursorMoved: (Float, Float) -> Unit,
    onTransformChanged: (ViewportTransform) -> Unit,
    onRemoteClickCompleted: () -> Unit,
    onDirectTouchTapRipple: (Float, Float) -> Unit,
    onExternalMouseDetected: () -> Unit,
    onExternalKeyboardDetected: () -> Unit,
    modifier: Modifier = Modifier,
    longPressDragEnabled: Boolean = false,
    suspendTouchInput: Boolean = false,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current.density
    val haptics = LocalHapticFeedback.current
    val momentumScope = rememberCoroutineScope()

    val latestController = rememberUpdatedState(controller)
    val latestMode = rememberUpdatedState(interactionMode)
    val latestCanSend = rememberUpdatedState(canSendRemoteInput && interactionMode != SessionInteractionMode.VIEW_ONLY)
    val latestDisplayId = rememberUpdatedState(activeDisplayId)
    val latestGeometry = rememberUpdatedState(geometry)
    val latestCursorU = rememberUpdatedState(cursorU)
    val latestCursorV = rememberUpdatedState(cursorV)
    val latestModMask = rememberUpdatedState(activeModifiersMask)
    val latestLongPressDrag = rememberUpdatedState(longPressDragEnabled)
    val latestOnCursorMoved = rememberUpdatedState(onCursorMoved)
    val latestOnTransformChanged = rememberUpdatedState(onTransformChanged)
    val latestOnRemoteClickCompleted = rememberUpdatedState(onRemoteClickCompleted)
    val latestOnTapRipple = rememberUpdatedState(onDirectTouchTapRipple)
    val latestOnExtMouse = rememberUpdatedState(onExternalMouseDetected)
    val latestOnExtKeyboard = rememberUpdatedState(onExternalKeyboardDetected)

    val refs = remember { TouchGestureRuntimeRefs() }
    refs.trackpadMachine.longPressDragEnabled = longPressDragEnabled

    // 模式切换、开抽屉/弹键盘、旋转尺寸变化、退后台或组件销毁时立即刹停惯性并释放全部按键
    TouchGestureLifecycleBrakeEffect(
        refs = refs,
        controller = controller,
        interactionMode = interactionMode,
        canSendRemoteInput = canSendRemoteInput,
        suspendTouchInput = suspendTouchInput,
        containerWidthPx = geometry.containerWidthPx,
        containerHeightPx = geometry.containerHeightPx,
        getDisplayId = { latestDisplayId.value },
        getCursorU = { latestCursorU.value },
        getCursorV = { latestCursorV.value },
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .focusRequester(canvasFocusRequester)
            .focusable()
            .onPreviewKeyEvent { keyEvent ->
                handleHardwareKeyEvent(
                    nativeEvent = keyEvent.nativeKeyEvent,
                    canSend = latestCanSend.value,
                    baseModifiersMask = latestModMask.value,
                    controller = latestController.value,
                    keyLatch = refs.hardwareKeyLatch,
                    onExternalKeyboard = latestOnExtKeyboard.value,
                )
            }
            .pointerInput(interactionMode) {
                coroutineScope {
                    var holdCheckJob: Job? = null
                    val twoFinger = TwoFingerGestureTracker()
                    val singleScroll = SingleTouchScrollTracker()
                    var maxTouchCountInGesture = 0

                    var singleTouchActive = false
                    var singleTouchPanningViewport = false
                    var singleTouchScrolling = false
                    var singleTouchLongPressDragArmed = false
                    var singleTouchLongPressed = false
                    var singleDownMs = 0L
                    var singleDownX = 0f
                    var singleDownY = 0f
                    var prevSingleX = 0f
                    var prevSingleY = 0f

                    fun dispatchTrackpad(actions: List<TrackpadAction>) = dispatchTrackpadActions(
                        actions = actions,
                        ctrl = latestController.value,
                        dispId = latestDisplayId.value,
                        allowRemote = latestCanSend.value,
                        geo = latestGeometry.value,
                        cursorU = latestCursorU.value,
                        cursorV = latestCursorV.value,
                        haptics = haptics,
                        onCursorMoved = latestOnCursorMoved.value,
                        onTransformChanged = latestOnTransformChanged.value,
                        onRemoteClickCompleted = latestOnRemoteClickCompleted.value,
                    )

                    fun launchMomentumIfEligible(nowMs: Long) = refs.maybeLaunchWheelMomentum(
                        scope = momentumScope,
                        nowMs = nowMs,
                        density = density,
                        canSend = { latestCanSend.value },
                        onWheelStep = { wx, wy -> latestController.value.sendMouseWheel(wx, wy, highRes = true) },
                    )

                    try {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                val firstChange = event.changes.firstOrNull() ?: continue

                                if (firstChange.type == PointerType.Mouse) {
                                    refs.heldExternalMouseMask = handleExternalMousePointerEvent(
                                        event = event,
                                        firstChange = firstChange,
                                        heldRemoteMask = refs.heldExternalMouseMask,
                                        canSendRemote = latestCanSend.value,
                                        displayId = latestDisplayId.value,
                                        geometry = latestGeometry.value,
                                        fallbackCursorU = latestCursorU.value,
                                        fallbackCursorV = latestCursorV.value,
                                        controller = latestController.value,
                                        onCursorMoved = latestOnCursorMoved.value,
                                        onClickCompleted = latestOnRemoteClickCompleted.value,
                                        onExternalMouseDetected = latestOnExtMouse.value,
                                    )
                                    continue
                                }

                                val pressedChanges = event.changes.filter { it.pressed }
                                val pointerCount = pressedChanges.size
                                val nowMs = SystemClock.uptimeMillis()
                                val mode = latestMode.value
                                val geo = latestGeometry.value
                                val ctrl = latestController.value
                                val dispId = latestDisplayId.value
                                val allowRemote = latestCanSend.value

                                if (pointerCount > maxTouchCountInGesture) maxTouchCountInGesture = pointerCount

                                if (pointerCount == 0) {
                                    holdCheckJob?.cancel()
                                    holdCheckJob = null

                                    if (twoFinger.active) {
                                        if (mode == SessionInteractionMode.POINTER &&
                                            allowRemote &&
                                            maxTouchCountInGesture == 2 &&
                                            twoFinger.intent == TwoFingerIntent.Undecided &&
                                            (nowMs - twoFinger.downTimeMs) <= TWO_FINGER_TAP_MAX_MS &&
                                            twoFinger.isEligibleForTwoFingerTap()
                                        ) {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            val u = latestCursorU.value
                                            val v = latestCursorV.value
                                            ctrl.sendMouseButtonUnit(RemoteMouseButton.RIGHT, true, dispId, u, v)
                                            ctrl.sendMouseButtonUnit(RemoteMouseButton.RIGHT, false, dispId, u, v)
                                            latestOnRemoteClickCompleted.value()
                                        }
                                        if (twoFinger.intent == TwoFingerIntent.WheelScroll) {
                                            launchMomentumIfEligible(nowMs)
                                        } else {
                                            refs.scrollVelocityTracker.reset()
                                        }
                                        if (twoFinger.intent == TwoFingerIntent.CanvasZoomPan) {
                                            val snapped = SessionViewportGeometry.snapNearIdentityTransform(
                                                candidate = geo.transform,
                                                preservePanYWhenUnzoomed = geo.bottomOccludedPx > 0.5f,
                                            )
                                            if (snapped != geo.transform) latestOnTransformChanged.value(snapped)
                                        }
                                        twoFinger.reset()
                                        refs.wheelAccumulator.reset()
                                    } else if (mode == SessionInteractionMode.POINTER) {
                                        dispatchTrackpad(refs.trackpadMachine.onUp(nowMs))
                                    } else if (
                                        (mode == SessionInteractionMode.TOUCH || mode == SessionInteractionMode.SCROLL) &&
                                        singleTouchActive
                                    ) {
                                        when {
                                            refs.directTouchDragging -> {
                                                refs.directTouchDragging = false
                                                ctrl.sendMouseButton(RemoteMouseButton.LEFT, false, dispId)
                                                if (allowRemote) latestOnRemoteClickCompleted.value()
                                            }
                                            singleTouchScrolling -> {
                                                launchMomentumIfEligible(nowMs)
                                                refs.wheelAccumulator.reset()
                                            }
                                            singleTouchLongPressDragArmed &&
                                                (nowMs - singleDownMs) >= DIRECT_TOUCH_LONG_PRESS_MS &&
                                                allowRemote -> {
                                                dispatchContainerClick(
                                                    geo, singleDownX, singleDownY, true, RemoteMouseButton.RIGHT, dispId, ctrl,
                                                    onClickCompleted = latestOnRemoteClickCompleted.value,
                                                )
                                            }
                                            !singleTouchPanningViewport &&
                                                !singleTouchLongPressed &&
                                                !singleTouchLongPressDragArmed &&
                                                !refs.momentumBrake.shouldSwallowTap() &&
                                                allowRemote -> {
                                                dispatchContainerClick(
                                                    geo, singleDownX, singleDownY, false, RemoteMouseButton.LEFT, dispId, ctrl,
                                                    onCursorMoved = latestOnCursorMoved.value,
                                                    onTapRipple = latestOnTapRipple.value,
                                                    onClickCompleted = latestOnRemoteClickCompleted.value,
                                                )
                                            }
                                        }
                                        if (!singleTouchScrolling) {
                                            singleScroll.invalidateAnchorAndBuffers(refs)
                                        }
                                    }

                                    singleTouchActive = false
                                    singleTouchPanningViewport = false
                                    singleTouchScrolling = false
                                    singleTouchLongPressDragArmed = false
                                    singleTouchLongPressed = false
                                    refs.momentumBrake.reset()
                                    maxTouchCountInGesture = 0
                                    event.changes.forEach { it.consume() }
                                    continue
                                }

                                if (pointerCount >= 2) {
                                    holdCheckJob?.cancel()
                                    holdCheckJob = null
                                    refs.brakeMomentum()
                                    dispatchTrackpad(refs.trackpadMachine.cancel())
                                    if (refs.directTouchDragging) {
                                        refs.directTouchDragging = false
                                        ctrl.sendMouseButton(RemoteMouseButton.LEFT, false, dispId)
                                    }
                                    if (singleTouchActive) {
                                        singleScroll.invalidateAnchorAndBuffers(refs)
                                    }
                                    singleTouchActive = false
                                    singleTouchPanningViewport = false
                                    singleTouchScrolling = false
                                    singleTouchLongPressDragArmed = false

                                    val (firstPointer, secondPointer) = selectTwoFingerPair(
                                        items = pressedChanges,
                                        active = twoFinger.active,
                                        pointerId0 = twoFinger.pointerId0,
                                        pointerId1 = twoFinger.pointerId1,
                                        idOf = { it.id.value },
                                    )
                                    twoFinger.onFrameWithIds(
                                        id0 = firstPointer.id.value,
                                        x0 = firstPointer.position.x,
                                        y0 = firstPointer.position.y,
                                        id1 = secondPointer.id.value,
                                        x1 = secondPointer.position.x,
                                        y1 = secondPointer.position.y,
                                        nowMs = nowMs,
                                        mode = mode,
                                        geo = geo,
                                        density = density,
                                        allowRemote = allowRemote,
                                        dispId = dispId,
                                        ctrl = ctrl,
                                        refs = refs,
                                        onCursorMoved = latestOnCursorMoved.value,
                                        onTransformChanged = latestOnTransformChanged.value,
                                    )
                                    event.changes.forEach { it.consume() }
                                    continue
                                }

                                if (twoFinger.active) {
                                    event.changes.forEach { it.consume() }
                                    continue
                                }

                                val finger = pressedChanges[0]
                                val x = finger.position.x
                                val y = finger.position.y

                                when (mode) {
                                    SessionInteractionMode.POINTER -> {
                                        if (!finger.previousPressed) {
                                            val braked = refs.momentumBrake.onFirstDown(refs.brakeMomentum())
                                            dispatchTrackpad(
                                                refs.trackpadMachine.onDown(x, y, nowMs, brakedMomentum = braked),
                                            )
                                            holdCheckJob?.cancel()
                                            holdCheckJob = launch {
                                                delay(TrackpadSingleFingerMachine.DOUBLE_TAP_HOLD_LOCK_MS + 5L)
                                                dispatchTrackpad(
                                                    refs.trackpadMachine.onHoldTimeoutCheck(SystemClock.uptimeMillis()),
                                                )
                                                delay(
                                                    TrackpadSingleFingerMachine.LONG_PRESS_DRAG_ARM_MS -
                                                        TrackpadSingleFingerMachine.DOUBLE_TAP_HOLD_LOCK_MS,
                                                )
                                                dispatchTrackpad(
                                                    refs.trackpadMachine.onHoldTimeoutCheck(SystemClock.uptimeMillis()),
                                                )
                                                delay(
                                                    TrackpadSingleFingerMachine.LONG_PRESS_TIMEOUT_MS -
                                                        TrackpadSingleFingerMachine.LONG_PRESS_DRAG_ARM_MS,
                                                )
                                                dispatchTrackpad(
                                                    refs.trackpadMachine.onHoldTimeoutCheck(SystemClock.uptimeMillis()),
                                                )
                                            }
                                        } else {
                                            val moveActions = refs.trackpadMachine.onMove(
                                                x = x,
                                                y = y,
                                                nowMs = nowMs,
                                                density = density,
                                                currentCursorU = latestCursorU.value,
                                                currentCursorV = latestCursorV.value,
                                                remoteWidth = geo.remoteWidth,
                                                remoteHeight = geo.remoteHeight,
                                            )
                                            if (moveActions.isNotEmpty()) {
                                                holdCheckJob?.cancel()
                                                dispatchTrackpad(moveActions)
                                            }
                                        }
                                    }

                                    SessionInteractionMode.TOUCH,
                                    SessionInteractionMode.SCROLL,
                                    -> {
                                        if (!finger.previousPressed) {
                                            refs.momentumBrake.onFirstDown(refs.brakeMomentum())
                                            if (geo.containerToNormalized(x, y, clampToBounds = false) != null) {
                                                singleTouchActive = true
                                                refs.directTouchDragging = false
                                                singleTouchPanningViewport = false
                                                singleTouchScrolling = false
                                                singleTouchLongPressDragArmed = false
                                                singleTouchLongPressed = false
                                                singleDownMs = nowMs
                                                singleDownX = x
                                                singleDownY = y
                                                prevSingleX = x
                                                prevSingleY = y
                                                // TOUCH 与 SCROLL 共用按下入口时始终同步锚点，并在禁用远端时置失效等待恢复重锚
                                                singleScroll.onDown(x, y, refs, allowRemote = allowRemote)
                                                holdCheckJob?.cancel()
                                                holdCheckJob = launch {
                                                    if (mode == SessionInteractionMode.SCROLL && latestLongPressDrag.value) {
                                                        delay(TrackpadSingleFingerMachine.LONG_PRESS_DRAG_ARM_MS)
                                                        if (singleTouchActive && !singleTouchScrolling &&
                                                            !refs.directTouchDragging && !singleTouchPanningViewport &&
                                                            latestCanSend.value
                                                        ) {
                                                            singleTouchLongPressDragArmed = true
                                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        }
                                                    } else {
                                                        delay(DIRECT_TOUCH_LONG_PRESS_MS)
                                                        if (singleTouchActive && !singleTouchScrolling &&
                                                            !refs.directTouchDragging && !singleTouchPanningViewport &&
                                                            latestCanSend.value
                                                        ) {
                                                            singleTouchLongPressed = true
                                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                            dispatchContainerClick(
                                                                latestGeometry.value, singleDownX, singleDownY, true, RemoteMouseButton.RIGHT,
                                                                latestDisplayId.value, latestController.value,
                                                                onClickCompleted = latestOnRemoteClickCompleted.value,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        } else if (singleTouchActive && !singleTouchLongPressed) {
                                            val dist = hypot(x - singleDownX, y - singleDownY)
                                            val keyboardOccluding = geo.bottomOccludedPx > 0.5f &&
                                                geo.videoRect.height > geo.visibleHeightPx + 0.5f
                                            var justEnteredSingleScroll = false
                                            if (!refs.directTouchDragging && !singleTouchPanningViewport &&
                                                !singleTouchScrolling && dist > 8f * density
                                            ) {
                                                holdCheckJob?.cancel()
                                                when {
                                                    singleTouchLongPressDragArmed && allowRemote -> {
                                                        singleScroll.invalidateAnchorAndBuffers(refs)
                                                        singleTouchLongPressDragArmed = false
                                                        refs.directTouchDragging = true
                                                        geo.containerToNormalized(singleDownX, singleDownY, true)?.let { s ->
                                                            ctrl.sendMouseMove(dispId, s.x, s.y)
                                                            ctrl.sendMouseButton(RemoteMouseButton.LEFT, true, dispId, s.x, s.y)
                                                        }
                                                    }
                                                    mode == SessionInteractionMode.SCROLL && allowRemote -> {
                                                        val hadValidAnchor = singleScroll.hasValidAnchor()
                                                        singleTouchScrolling = true
                                                        justEnteredSingleScroll = true
                                                        // 恢复首帧无有效锚点时跳过定位移动，避免既不发滚轮却先发出一笔无语义鼠标移动
                                                        if (hadValidAnchor) {
                                                            geo.containerToUnit(singleDownX, singleDownY, true)?.let { (u, v) ->
                                                                latestOnCursorMoved.value(u, v)
                                                                val s = SessionNormalizedCoord.fromUnit(u, v)
                                                                ctrl.sendMouseMove(dispId, s.x, s.y)
                                                            }
                                                        }
                                                    }
                                                    keyboardOccluding -> {
                                                        singleScroll.invalidateAnchorAndBuffers(refs)
                                                        singleTouchPanningViewport = true
                                                    }
                                                    mode == SessionInteractionMode.TOUCH && allowRemote -> {
                                                        singleScroll.invalidateAnchorAndBuffers(refs)
                                                        refs.directTouchDragging = true
                                                        geo.containerToNormalized(singleDownX, singleDownY, true)?.let { s ->
                                                            ctrl.sendMouseMove(dispId, s.x, s.y)
                                                            ctrl.sendMouseButton(RemoteMouseButton.LEFT, true, dispId, s.x, s.y)
                                                        }
                                                    }
                                                }
                                            }
                                            val dx = x - prevSingleX
                                            val dy = y - prevSingleY
                                            when {
                                                singleTouchPanningViewport -> latestOnTransformChanged.value(geo.applyPinchAndPan(x, y, 1f, dx, dy))
                                                singleTouchScrolling -> singleScroll.onScrollMove(
                                                    x = x,
                                                    y = y,
                                                    nowMs = nowMs,
                                                    density = density,
                                                    justEntered = justEnteredSingleScroll,
                                                    allowRemote = allowRemote,
                                                    refs = refs,
                                                    onWheelStep = { wx, wy -> ctrl.sendMouseWheel(wx, wy, highRes = true) },
                                                )
                                                refs.directTouchDragging && allowRemote -> geo.containerToNormalized(x, y, true)?.let {
                                                    ctrl.sendMouseMove(dispId, it.x, it.y)
                                                }
                                                mode == SessionInteractionMode.SCROLL -> singleScroll.onPreScrollMove(
                                                    x = x,
                                                    y = y,
                                                    nowMs = nowMs,
                                                    density = density,
                                                    canCollectScroll = shouldCollectSingleTouchScrollPreMove(
                                                        mode = mode,
                                                        allowRemote = allowRemote,
                                                        longPressDragArmed = singleTouchLongPressDragArmed,
                                                    ),
                                                    refs = refs,
                                                )
                                            }
                                            prevSingleX = x; prevSingleY = y
                                        }
                                    }

                                    SessionInteractionMode.VIEW_ONLY -> {
                                        if (!finger.previousPressed) {
                                            refs.brakeMomentum()
                                            prevSingleX = x; prevSingleY = y
                                        } else if (geo.canPanViewport) {
                                            latestOnTransformChanged.value(geo.applyPinchAndPan(x, y, 1f, x - prevSingleX, y - prevSingleY))
                                            prevSingleX = x; prevSingleY = y
                                        }
                                    }
                                }
                                event.changes.forEach { it.consume() }
                            }
                        }
                    } finally {
                        holdCheckJob?.cancel()
                        refs.releaseAllHeldInputs(latestController.value, latestDisplayId.value, latestCursorU.value, latestCursorV.value)
                    }
                }
            },
    ) {
        content()
    }
}

private const val TWO_FINGER_TAP_MAX_MS: Long = 230L
private const val DIRECT_TOUCH_LONG_PRESS_MS: Long = 450L
