// @author kongweiguang
package com.nndesk.mobile.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.HandlerThread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 基于 `ConnectivityManager.NetworkCallback` 的实时网络切换监听器。
 *
 * 设计原因：
 * - Android 11+ 限制了底层 Netlink `RTM_GETLINK` 枚举网卡权限，当手机发生 Wi-Fi ↔ 5G 蜂窝切换或重获本地 IP 时，
 *   由系统级回调第一时间主动通知 Rust 内核平滑重连；
 * - 切网过程中 `onLost` → `onAvailable` → `onCapabilitiesChanged` → `onLinkPropertiesChanged` 会在数百毫秒内连发：
 *   `onLost` 瞬间新网络尚未就绪，绝不盲目触发 `force_rebind`；对就绪网络事件执行 350ms 防抖合并，
 *   避免并发重绑互相打断刚建好的端点。
 */
class NetworkChangeMonitor(
    context: Context,
    private val onNetworkTopologyChanged: () -> Unit,
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _wifiConnected = MutableStateFlow(queryWifiConnected())
    val wifiConnected: StateFlow<Boolean> = _wifiConnected.asStateFlow()

    private val lock = Any()
    private var debounceThread: HandlerThread? = null
    private var debounceHandler: Handler? = null
    private val state = NetworkChangeState(
        lock = lock,
        debounceDelayMs = DEBOUNCE_DELAY_MS,
        schedule = { delayMs, action -> debounceHandler?.postDelayed(action, delayMs) },
        cancel = { action -> debounceHandler?.removeCallbacks(action) },
        onDispatch = onNetworkTopologyChanged,
    )

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            dispatchIfChanged(
                network,
                connectivityManager?.getNetworkCapabilities(network),
                connectivityManager?.getLinkProperties(network),
            )
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) {
            dispatchIfChanged(
                network,
                networkCapabilities,
                connectivityManager?.getLinkProperties(network),
            )
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            dispatchIfChanged(
                network,
                connectivityManager?.getNetworkCapabilities(network),
                linkProperties,
            )
        }

        override fun onLost(network: Network) {
            if (state.onLost(network.networkHandle)) {
                _wifiConnected.value = queryWifiConnected()
            }
        }
    }

    /**
     * 启动默认网络变更订阅（幂等防重入）。
     */
    fun start() {
        synchronized(lock) {
            if (state.isRegisteredLocked()) return
            val cm = connectivityManager ?: return
            val thread = HandlerThread("nndesk-net-monitor").apply { start() }
            val handler = Handler(thread.looper)
            debounceThread = thread
            debounceHandler = handler
            state.startLocked()
            runCatching {
                cm.registerDefaultNetworkCallback(callback)
                _wifiConnected.value = queryWifiConnected()
            }.onFailure {
                state.stopLocked()
                debounceHandler = null
                debounceThread = null
                thread.quitSafely()
            }
        }
    }

    /**
     * 取消注册网络回调并回收防抖后台线程。
     */
    fun stop() {
        synchronized(lock) {
            if (!state.isRegisteredLocked()) return
            state.stopLocked()
            debounceHandler = null
            debounceThread?.quitSafely()
            debounceThread = null
            val cm = connectivityManager ?: return
            runCatching {
                cm.unregisterNetworkCallback(callback)
            }
        }
    }

    private fun dispatchIfChanged(
        network: Network,
        caps: NetworkCapabilities?,
        linkProps: LinkProperties?,
    ) {
        val hasWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val hasCell = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val hasEth = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        val iface = linkProps?.interfaceName.orEmpty()
        val routableAddrs = linkProps?.linkAddresses
            ?.mapNotNull { it.address }
            ?.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .orEmpty()
        // 同一网卡切网时 Android 常先拿到 IPv4、0.5~1s 后再补发 SLAAC/临时 IPv6；
        // 若已有 IPv4 仅追踪 IPv4 变更（纯 IPv6 网络再回退追踪 IPv6），避免同一次切网触发两次重绑。
        val ipv4Addrs = routableAddrs.filterIsInstance<java.net.Inet4Address>()
        val addrs = (ipv4Addrs.ifEmpty { routableAddrs })
            .mapNotNull { it.hostAddress }
            .sorted()
            .joinToString(",")
        val signature = "${network.networkHandle}|w=$hasWifi|c=$hasCell|e=$hasEth|if=$iface|ip=$addrs"
        if (state.onNetworkChanged(network.networkHandle, signature)) {
            _wifiConnected.value = hasWifi
        }
    }

    private fun queryWifiConnected(): Boolean {
        val cm = connectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    companion object {
        private const val DEBOUNCE_DELAY_MS = 350L
    }
}

/**
 * 网络切换防抖与活跃网络归属状态机（纯 JVM 可测，不依赖 Android 框架线程或 Robolectric）。
 *
 * 设计原因：
 * - 单锁同时保护 `registered`、`activeNetworkHandle`、`lastSignature` 与待发任务代次，
 *   确保 `onAvailable(new)` 后迟到的 `onLost(old)` 绝不会覆盖新签名或取消已排队的防抖通知；
 * - 执行回调前立即释放锁，避免外部 `onNetworkTopologyChanged` 内部重入 `stop()` 时死锁。
 */
internal class NetworkChangeState(
    private val lock: Any = Any(),
    private val debounceDelayMs: Long,
    private val schedule: (delayMs: Long, action: Runnable) -> Unit,
    private val cancel: (action: Runnable) -> Unit,
    private val onDispatch: () -> Unit,
) {
    private var registered = false
    private var activeNetworkHandle: Long? = null
    private var lastSignature: String = ""
    private var activeGeneration: Long = 0L
    private var pendingGeneration: Long = 0L
    private var pendingTask: Runnable? = null

    fun start() {
        synchronized(lock) { startLocked() }
    }

    fun startLocked() {
        registered = true
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    fun stopLocked() {
        registered = false
        activeNetworkHandle = null
        lastSignature = ""
        cancelPendingLocked()
    }

    fun isRegisteredLocked(): Boolean = registered

    fun isRegistered(): Boolean = synchronized(lock) { registered }

    /**
     * 处理新网络就绪或属性变化事件，更新当前活跃网络句柄并在签名变化时重置防抖窗口。
     */
    fun onNetworkChanged(networkHandle: Long, signature: String): Boolean {
        synchronized(lock) {
            if (!registered) return false
            val previous = lastSignature
            activeNetworkHandle = networkHandle
            lastSignature = signature
            if (previous.isNotEmpty() && previous != signature) {
                schedulePendingLocked()
            }
            return true
        }
    }

    /**
     * 处理网络丢失事件：仅当丢失的是当前活跃网络（或尚无活跃记录）时才清理签名并取消待发防抖。
     */
    fun onLost(networkHandle: Long): Boolean {
        synchronized(lock) {
            if (!registered) return false
            if (activeNetworkHandle != null && networkHandle != activeNetworkHandle) {
                return false
            }
            activeNetworkHandle = null
            lastSignature = "lost:$networkHandle"
            cancelPendingLocked()
            return true
        }
    }

    private fun schedulePendingLocked() {
        pendingTask?.let(cancel)
        val gen = ++activeGeneration
        pendingGeneration = gen
        val task = Runnable { executeIfCurrent(gen) }
        pendingTask = task
        schedule(debounceDelayMs, task)
    }

    private fun cancelPendingLocked() {
        pendingGeneration = ++activeGeneration
        pendingTask?.let(cancel)
        pendingTask = null
    }

    private fun executeIfCurrent(gen: Long) {
        val shouldDispatch = synchronized(lock) {
            if (!registered || pendingGeneration != gen) {
                false
            } else {
                pendingTask = null
                true
            }
        }
        if (shouldDispatch) {
            onDispatch()
        }
    }
}
