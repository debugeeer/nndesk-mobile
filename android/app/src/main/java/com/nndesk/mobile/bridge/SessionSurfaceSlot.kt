// @author kongweiguang
package com.nndesk.mobile.bridge

import android.view.Surface
import com.nndesk.mobile.core.MobileRemoteSessionInterface

/**
 * 原子摘除会话时一并带出的 Surface 绑定快照与会话代次，
 * 供锁外同步执行 JNI Surface 解绑并按 `(handle, sessionGeneration)` 精准回收音频泵。
 */
internal data class DetachedSession(
    val session: MobileRemoteSessionInterface,
    val sessionGeneration: Long,
    val attachedHandle: Long,
    val attachedGeneration: Long,
)

/**
 * 远程桌面 `Surface` 预挂载与活跃会话句柄同步锁槽位（从 [RustSessionControllerAdapter] 拆出以保持单文件精简）。
 *
 * 设计原因：支持 `SurfaceView` 在 QUIC 握手完成前先到达时缓存 `Surface`，握手完成后 0ms 自动挂载硬解；
 * `detachSurface` 与终态销毁共享同一把锁，保证不会对已释放的 `ANativeWindow` 或死句柄越界操作。
 */
internal class SessionSurfaceSlot(
    private val attachVideoSurfaceFn: (Long, Surface, Int, Int) -> Long,
    private val detachVideoSurfaceFn: (Long, Long) -> Unit,
    private val captureSurfaceReleaseWatermarkFn: (Long, Long) -> Long,
    private val commitSurfacePresentationFn: (Long, Long, Long) -> Boolean,
) {
    private val lock = Any()
    private var closed: Boolean = false
    private var pendingSurface: Surface? = null
    private var pendingWidth: Int = 0
    private var pendingHeight: Int = 0
    private var attachedHandle: Long = 0L
    private var attachedSurface: Surface? = null
    private var attachedWidth: Int = 0
    private var attachedHeight: Int = 0
    private var attachedGeneration: Long = 0L
    private var sessionGeneration: Long = 0L

    @Volatile
    var session: MobileRemoteSessionInterface? = null
        private set

    /** 安装新的活跃会话句柄及其所属连接代次（纯内存操作，可在 `stateGate.lock` 内安全调用）；关闭后直接忽略。 */
    fun setSession(next: MobileRemoteSessionInterface, generation: Long = 0L) {
        synchronized(lock) {
            if (closed) return@synchronized
            session = next
            sessionGeneration = generation
        }
    }

    /** 原子摘下并清空当前会话句柄，保留已缓存 `Surface` 以便重连后自动复挂。 */
    fun takeSession(): MobileRemoteSessionInterface? = takeSessionWithAttachment()?.session

    /**
     * 原子摘下当前会话及 Surface 绑定信息（纯内存操作，供锁外精准同步解绑与停音频）。
     * `clearPending = true` 同时清空缓存 `Surface`，换代重连保持 `false` 以保留预挂载 `Surface`。
     */
    fun takeSessionWithAttachment(clearPending: Boolean = false): DetachedSession? = synchronized(lock) {
        takeSessionWithAttachmentLocked(clearPending)
    }

    /**
     * 永久关闭槽位并原子摘除当前会话与全部预挂载 `Surface` 引用（纯内存操作，可在 `stateGate.lock` 内调用）。
     * 关闭后 [attach]、[setSession] 与 [bindPendingIfPresent] 一律拒绝，防止并发回调重新缓存 `Surface` 导致泄漏。
     */
    fun closeAndTakeSession(): DetachedSession? = synchronized(lock) {
        closed = true
        takeSessionWithAttachmentLocked(clearPending = true)
    }

    private fun takeSessionWithAttachmentLocked(clearPending: Boolean): DetachedSession? {
        if (clearPending) {
            pendingSurface = null
            pendingWidth = 0
            pendingHeight = 0
        }
        val old = session ?: return null
        val detached = DetachedSession(
            session = old,
            sessionGeneration = sessionGeneration,
            attachedHandle = attachedHandle,
            attachedGeneration = attachedGeneration,
        )
        clearSessionFieldsLocked()
        return detached
    }

    /** 仅当槽位仍持有 [expected] 时原子摘除，防止过期代次误摘或重复回收已接管的新句柄。 */
    fun takeSessionIfSame(expected: MobileRemoteSessionInterface): Boolean =
        takeSessionIfSameWithAttachment(expected) != null

    /** 仅当槽位仍持有 [expected] 时原子摘除并返回其代次与 Surface 绑定快照。 */
    fun takeSessionIfSameWithAttachment(expected: MobileRemoteSessionInterface): DetachedSession? = synchronized(lock) {
        if (session !== expected) return@synchronized null
        val detached = DetachedSession(
            session = expected,
            sessionGeneration = sessionGeneration,
            attachedHandle = attachedHandle,
            attachedGeneration = attachedGeneration,
        )
        clearSessionFieldsLocked()
        detached
    }

    private fun clearSessionFieldsLocked() {
        session = null
        sessionGeneration = 0L
        attachedHandle = 0L
        attachedSurface = null
        attachedWidth = 0
        attachedHeight = 0
        attachedGeneration = 0L
    }

    /**
     * 缓存并串行绑定硬件解码 `Surface`：
     * - 全程在 `synchronized(lock)` 内完成 JNI `attach`/`detach` 串行化，根除 `Dispatchers.IO` 复挂与主线程 `surfaceDestroyed` 的 `ANativeWindow` 释放后使用竞态；
     * - 对相同 `(handle, surface, width, height)` 自动去重，避免 `surfaceCreated` + `surfaceChanged` 连续触发重复重建 `AMediaCodec` 与双倍 IDR 闪烁。
     */
    fun attach(surface: Surface, width: Int, height: Int): Boolean {
        if (!surface.isValid) return false
        return synchronized(lock) {
            if (closed || !surface.isValid) return@synchronized false
            pendingSurface = surface
            pendingWidth = width
            pendingHeight = height
            val handle = session?.nativeHandle() ?: 0L
            if (handle == 0L || !surface.isValid) return@synchronized false
            if (attachedHandle == handle &&
                attachedSurface === surface &&
                attachedWidth == width &&
                attachedHeight == height
            ) {
                return@synchronized false
            }
            val generation = attachVideoSurfaceFn(handle, surface, width, height)
            if (generation <= 0L) return@synchronized false
            attachedHandle = handle
            attachedSurface = surface
            attachedWidth = width
            attachedHeight = height
            attachedGeneration = generation
            true
        }
    }

    /**
     * 握手完成后若槽位未关闭且仍归属 `(expectedSession, expectedGeneration)`，将缓存 `Surface` 串行挂载硬解。
     *
     * 设计原因：防止迟到的旧代次握手在调用 JNI `attach` 前后覆盖新代次已建立的 `attachedHandle` / `attachedGeneration`。
     */
    fun bindPendingIfPresent(
        expectedSession: MobileRemoteSessionInterface,
        expectedGeneration: Long,
        handle: Long,
    ): Boolean {
        if (handle == 0L) return false
        return synchronized(lock) {
            if (closed || session !== expectedSession || sessionGeneration != expectedGeneration) {
                return@synchronized false
            }
            val surf = pendingSurface
            if (surf == null || !surf.isValid) return@synchronized false
            if (attachedHandle == handle &&
                attachedSurface === surf &&
                attachedWidth == pendingWidth &&
                attachedHeight == pendingHeight
            ) {
                return@synchronized false
            }
            val generation = attachVideoSurfaceFn(handle, surf, pendingWidth, pendingHeight)
            if (generation <= 0L) return@synchronized false
            attachedHandle = handle
            attachedSurface = surf
            attachedWidth = pendingWidth
            attachedHeight = pendingHeight
            attachedGeneration = generation
            true
        }
    }

    /** 同步解绑底层硬解 `Surface` 并清空缓存（与 `attach`/`bindPendingIfPresent` 共享互斥锁）。 */
    fun detach() = detachInternal(null)

    /**
     * 处理指定 Surface 的销毁回调。若该 Surface 已被新 Surface 替换，直接忽略；
     * 原生 JNI 再按代次二次校验，形成 Kotlin Surface 身份 + Rust generation 双重保护。
     */
    fun detach(destroyedSurface: Surface) = detachInternal(destroyedSurface)

    private fun detachInternal(destroyedSurface: Surface?) {
        synchronized(lock) {
            if (destroyedSurface != null && attachedSurface !== destroyedSurface) {
                // 只清理已缓存但尚未挂载的旧 Surface；绝不能触碰当前 attachedSurface。
                if (pendingSurface === destroyedSurface) {
                    pendingSurface = null
                    pendingWidth = 0
                    pendingHeight = 0
                }
                return@synchronized
            }
            val oldGeneration = attachedGeneration
            pendingSurface = null
            pendingWidth = 0
            pendingHeight = 0
            val oldHandle = attachedHandle
            attachedHandle = 0L
            attachedSurface = null
            attachedWidth = 0
            attachedHeight = 0
            attachedGeneration = 0L
            if (oldHandle != 0L && oldGeneration > 0L) {
                // 仅在确有已挂载正代次 Surface 时解绑，避免传 0L 触发 Rust 无条件解绑（expected_generation = None）。
                detachVideoSurfaceFn(oldHandle, oldGeneration)
            }
        }
    }

    /**
     * 在 doFrame 内同步采样水位，并把 handle／generation 一起封进不可变凭据。
     * JNI 放在槽位锁外执行；返回 0 水位也保留凭据，方便调用方显式无操作。
     */
    fun capturePresentationCutoff(): SurfacePresentationCutoff? {
        val (handle, generation) = synchronized(lock) {
            attachedHandle to attachedGeneration
        }
        if (handle == 0L || generation <= 0L) return null
        val watermark = captureSurfaceReleaseWatermarkFn(handle, generation)
        return SurfacePresentationCutoff(handle, generation, watermark)
    }

    /**
     * 只按 doFrame 凭据提交；槽位代次变化或 cutoff 为 0 时直接拒绝，Rust 会再次校验。
     * 晚于采样的释放不会被这里读取或顺带排空。
     */
    fun commitPresentation(cutoff: SurfacePresentationCutoff): Boolean {
        if (cutoff.releaseWatermark <= 0L) return false
        val isCurrent = synchronized(lock) {
            attachedHandle == cutoff.sessionHandle && attachedGeneration == cutoff.surfaceGeneration
        }
        if (!isCurrent) return false
        return commitSurfacePresentationFn(
            cutoff.sessionHandle,
            cutoff.surfaceGeneration,
            cutoff.releaseWatermark,
        )
    }
}
