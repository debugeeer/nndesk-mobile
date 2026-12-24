// @author kongweiguang
package com.nndesk.mobile.service

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 面向远控会话的低延迟 PCM16 双工音频泵（48kHz 双声道播放 + 48kHz 单声道 10ms 麦克风上行）。
 *
 * 设计原因：通过预分配固定长度 `ShortArray` 循环对接 Rust JNI 零分配缓冲，
 * 避免每 10ms 产生 GC 抖动，并在启用麦克风时优先挂载硬件级回声消除（`AcousticEchoCanceler`）。
 *
 * 并发契约（根治切会话永久静音与快速开关麦克风争抢崩溃）：
 * 1. 每条硬件线程都持有自己的 [Worker]（含独立 `running` 标志与绑定句柄），旧线程的退出绝不会误清新线程的运行标志；
 * 2. 句柄变更（重连换代/切会话）时先释放旧硬件以解除 write/read 阻塞，再 **`join` 等待旧线程真正退出**；旧线程仍存活绝不启动替换实例；
 * 3. 播放侧连续静音（内核无数据或全零帧）达到阈值后暂停 `AudioTrack` 进入低功耗轮询，不再每秒 100 次阻塞写全零 PCM。
 */
class SessionAudioPump(
    private val pullPlaybackPcm16: (sessionHandle: Long, outInterleaved: ShortArray, framesPerChannel: Int) -> Int,
    private val pushMicPcm16: (sessionHandle: Long, inMono: ShortArray, samples: Int) -> Boolean,
    private val hardware: AudioHardware = AndroidAudioHardware,
) {
    /** 单条音频硬件线程的句柄与代次归属、运行标志与可跨线程释放的硬件引用。 */
    private class Worker(val handle: Long, val generation: Long) {
        val running = AtomicBoolean(true)
        @Volatile var thread: Thread? = null
        private val closeRequested = AtomicBoolean(false)
        private val playbackSink = AtomicReference<PlaybackSink?>(null)
        private val captureSource = AtomicReference<CaptureSource?>(null)

        fun attachPlayback(sink: PlaybackSink): Boolean {
            playbackSink.set(sink)
            if (!running.get() || closeRequested.get()) {
                releasePlayback()
                return false
            }
            return true
        }

        fun attachCapture(source: CaptureSource): Boolean {
            captureSource.set(source)
            if (!running.get() || closeRequested.get()) {
                releaseCapture()
                return false
            }
            return true
        }

        /** shutdown 先释放硬件，解除 write/read 阻塞；getAndSet 保证每实例只释放一次。 */
        fun closeHardware() {
            closeRequested.set(true)
            releasePlayback()
            releaseCapture()
        }

        fun releasePlayback() {
            val sink = playbackSink.getAndSet(null) ?: return
            runCatching { sink.pauseAndFlush() }
            runCatching { sink.release() }
        }

        fun releaseCapture() {
            val source = captureSource.getAndSet(null) ?: return
            runCatching { source.release() }
        }
    }

    private val lock = Any()
    private var ownerGeneration: Long = 0L
    private var retiredThroughGeneration: Long = 0L
    private var permanentlyClosed: Boolean = false
    private var playback: Worker? = null
    private var mic: Worker? = null

    /** 当前播放线程绑定的会话句柄（无播放时为 `0`），供测试与诊断核对热更新是否生效。 */
    val playbackHandle: Long get() = synchronized(lock) { playback?.takeIf { it.running.get() }?.handle ?: 0L }

    /** 当前麦克风线程绑定的会话句柄（未采集时为 `0`）。 */
    val micHandle: Long get() = synchronized(lock) { mic?.takeIf { it.running.get() }?.handle ?: 0L }

    /**
     * 按会话句柄与静音状态启停 48kHz 双声道低延迟音频播放线程。
     *
     * 约束：同句柄重复调用幂等；句柄变化时安全重启到新句柄（先 join 旧线程释放 `AudioTrack`）；永久关闭后直接忽略。
     */
    fun setPlaybackActive(sessionHandle: Long, active: Boolean) = synchronized(lock) {
        if (permanentlyClosed) return@synchronized
        setPlaybackActiveLocked(sessionHandle, active, ownerGeneration)
    }

    /**
     * 按会话句柄与权限状态启停 48kHz 单声道 10ms（480 样本）麦克风采集上行线程。
     *
     * 约束：快速开关时必须等待旧 `AudioRecord` 真正 `release()` 后才创建新实例；永久关闭后直接忽略。
     */
    fun setMicCaptureActive(sessionHandle: Long, active: Boolean) = synchronized(lock) {
        if (permanentlyClosed) return@synchronized
        setMicCaptureActiveLocked(sessionHandle, active, ownerGeneration)
    }

    /**
     * 按连接代次原子更新播放与麦克风线程归属：若泵已永久关闭，或 [gen] 已被回收水位
     * （[retiredThroughGeneration]）/ 当前 [ownerGeneration] 覆盖则直接忽略，防止迟到的旧代次拉起音频线程。
     */
    fun updateForGeneration(
        gen: Long,
        sessionHandle: Long,
        playbackActive: Boolean,
        micActive: Boolean,
    ) = synchronized(lock) {
        if (permanentlyClosed || gen <= retiredThroughGeneration || gen < ownerGeneration) return@synchronized
        ownerGeneration = gen
        setPlaybackActiveLocked(sessionHandle, playbackActive, gen)
        setMicCaptureActiveLocked(sessionHandle, micActive, gen)
    }

    /**
     * 仅停止归属于 [sessionHandle] 且代次不超过 [maxGeneration]（缺省不限代次）的音频线程，
     * 并同步推进 [retiredThroughGeneration] 水位拦截尚未进入 [updateForGeneration] 的迟到旧代次调用。
     */
    fun shutdownForHandle(sessionHandle: Long, maxGeneration: Long? = null) = synchronized(lock) {
        if (maxGeneration != null && maxGeneration > retiredThroughGeneration) {
            retiredThroughGeneration = maxGeneration
        }
        if (sessionHandle == 0L) return@synchronized
        val curPlay = playback
        if (curPlay != null && curPlay.handle == sessionHandle &&
            (maxGeneration == null || curPlay.generation <= maxGeneration)
        ) {
            if (stopWorker(curPlay)) playback = null
        }
        val curMic = mic
        if (curMic != null && curMic.handle == sessionHandle &&
            (maxGeneration == null || curMic.generation <= maxGeneration)
        ) {
            if (stopWorker(curMic)) mic = null
        }
    }

    private fun setPlaybackActiveLocked(sessionHandle: Long, active: Boolean, generation: Long) {
        if (permanentlyClosed) return
        val cur = playback
        if (!active || sessionHandle == 0L) {
            if (stopWorker(cur)) playback = null
            return
        }
        if (cur != null && cur.handle == sessionHandle && cur.generation == generation && cur.running.get()) return
        if (!stopWorker(cur)) return
        playback = startWorker(sessionHandle, generation, "nndesk-audio-play") { w -> runPlaybackLoop(w) }
    }

    private fun setMicCaptureActiveLocked(sessionHandle: Long, active: Boolean, generation: Long) {
        if (permanentlyClosed) return
        val cur = mic
        if (!active || sessionHandle == 0L) {
            if (stopWorker(cur)) mic = null
            return
        }
        if (cur != null && cur.handle == sessionHandle && cur.generation == generation && cur.running.get()) return
        if (!stopWorker(cur)) return
        mic = startWorker(sessionHandle, generation, "nndesk-audio-mic") { w -> runMicLoop(w) }
    }

    /**
     * 会话断开或句柄回收前同步停止播放与麦克风线程，并等待其释放全部底层硬件资源（保持可复用语义）。
     *
     * 约束：调用方随后可安全 `close()` Rust 句柄——返回时已无线程再通过 JNI 访问该句柄（有界等待防止 ANR）。
     */
    fun shutdown() = synchronized(lock) {
        if (stopWorker(playback)) playback = null
        if (stopWorker(mic)) mic = null
    }

    /**
     * 永久关闭音频泵：同一临界区内先置 `permanentlyClosed = true` 再停清播放与麦克风线程，
     * 即使此前从未调用过 [updateForGeneration]，也能彻底阻断迟到调用在 `disconnect()` 后拉起新线程。
     */
    fun shutdownPermanently() = synchronized(lock) {
        permanentlyClosed = true
        if (stopWorker(playback)) playback = null
        if (stopWorker(mic)) mic = null
    }

    private fun startWorker(handle: Long, generation: Long, name: String, body: (Worker) -> Unit): Worker {
        val worker = Worker(handle, generation)
        worker.thread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            try {
                body(worker)
            } finally {
                worker.running.set(false)
            }
        }, name).apply {
            isDaemon = true
            start()
        }
        return worker
    }

    /** 先释放硬件解除阻塞，再有界 join；旧线程仍存活时返回 false，调用方绝不能启动替换线程。 */
    private fun stopWorker(worker: Worker?): Boolean {
        if (worker == null) return true
        worker.running.set(false)
        worker.closeHardware()
        val t = worker.thread ?: return true
        if (t === Thread.currentThread()) return false
        t.interrupt()
        runCatching { t.join(JOIN_TIMEOUT_MS) }
        return !t.isAlive
    }

    private fun runPlaybackLoop(worker: Worker) {
        val initialTrack = hardware.openTrack(SAMPLE_RATE_HZ, FRAMES_PER_10MS) ?: return
        if (!worker.attachPlayback(initialTrack)) return
        var track: PlaybackSink? = initialTrack
        val pending = PendingPlaybackBlock(ShortArray(FRAMES_PER_10MS * 2))
        val gate = PlaybackSilenceGate()
        try {
            track?.play()
            while (worker.running.get() && !Thread.currentThread().isInterrupted) {
                // 一个 PCM 块在完整写完前不能再次 pull，否则重试会覆盖尚未写入的尾部。
                if (pending.samples == 0) {
                    val pulledFrames = runCatching {
                        pullPlaybackPcm16(worker.handle, pending.buffer, FRAMES_PER_10MS)
                    }.getOrDefault(0)
                    val samples = (pulledFrames * 2).coerceIn(0, pending.buffer.size)
                    val decision = gate.onBlock(pending.buffer, samples)
                    if (decision != PlaybackSilenceGate.Decision.WRITE || samples == 0) {
                        when (decision) {
                            PlaybackSilenceGate.Decision.SKIP -> Thread.sleep(SHORT_WAIT_MS)
                            PlaybackSilenceGate.Decision.IDLE -> {
                                if (track?.isPlaying() == true) track?.pauseAndFlush()
                                Thread.sleep(IDLE_POLL_MS)
                            }
                            PlaybackSilenceGate.Decision.WRITE -> Unit
                        }
                        continue
                    }
                    pending.samples = samples
                    pending.offset = 0
                    pending.retries = 0
                    pending.trackRecreations = 0
                }

                val activeTrack = track
                if (activeTrack == null) {
                    // 死设备或重试耗尽后重建 track，但保留当前块的 offset 与 PCM。
                    if (pending.trackRecreations >= MAX_TRACK_RECREATIONS) return
                    pending.trackRecreations += 1
                    val newTrack = hardware.openTrack(SAMPLE_RATE_HZ, FRAMES_PER_10MS)
                    if (newTrack == null) {
                        Thread.sleep(SHORT_WAIT_MS)
                        continue
                    }
                    if (!worker.attachPlayback(newTrack)) return
                    track = newTrack
                    newTrack.play()
                    continue
                }
                if (!activeTrack.isPlaying()) activeTrack.play()
                when (writeBlockFully(activeTrack, pending, worker)) {
                    PlaybackWriteOutcome.COMPLETE -> pending.clear()
                    PlaybackWriteOutcome.RETRY -> Thread.sleep(SHORT_WAIT_MS)
                    PlaybackWriteOutcome.RECREATE_TRACK -> {
                        worker.releasePlayback()
                        track = null
                        Thread.sleep(SHORT_WAIT_MS)
                    }
                }
            }
        } catch (_: InterruptedException) {
            // 正常退出音频播放循环
        } finally {
            worker.releasePlayback()
        }
    }

    private fun runMicLoop(worker: Worker) {
        val record = hardware.openRecord(SAMPLE_RATE_HZ, FRAMES_PER_10MS) ?: return
        if (!worker.attachCapture(record)) return
        // 短读不丢样本：carry 最多保存一个不完整 10ms 块，chunk/compose 均复用预分配数组。
        val carry = ShortArray(FRAMES_PER_10MS * 2)
        val chunk = ShortArray(FRAMES_PER_10MS)
        var carryCount = 0
        try {
            record.start()
            while (worker.running.get() && !Thread.currentThread().isInterrupted) {
                val readSamples = record.read(chunk, chunk.size)
                if (readSamples > 0) {
                    val count = readSamples.coerceAtMost(chunk.size)
                    System.arraycopy(chunk, 0, carry, carryCount, count)
                    carryCount += count
                    while (carryCount >= FRAMES_PER_10MS) {
                        runCatching { pushMicPcm16(worker.handle, carry, FRAMES_PER_10MS) }
                        val remainder = carryCount - FRAMES_PER_10MS
                        if (remainder > 0) {
                            System.arraycopy(carry, FRAMES_PER_10MS, carry, 0, remainder)
                        }
                        carryCount = remainder
                    }
                } else if (readSamples < 0) {
                    break
                }
            }
        } catch (_: InterruptedException) {
            // 正常停止麦克风采集
        } finally {
            worker.releaseCapture()
        }
    }

    /** 单个待写 PCM 块；offset/retry/track 重建次数跨外层循环保留，避免重试时丢尾。 */
    private class PendingPlaybackBlock(val buffer: ShortArray) {
        var samples: Int = 0
        var offset: Int = 0
        var retries: Int = 0
        var trackRecreations: Int = 0

        fun clear() {
            samples = 0
            offset = 0
            retries = 0
            trackRecreations = 0
        }
    }

    private enum class PlaybackWriteOutcome { COMPLETE, RETRY, RECREATE_TRACK }

    /**
     * 推进 partial write offset；零进度/负错误码有界退避，ERROR_DEAD_OBJECT 立即要求重建。
     * 返回时 `pending` 仍保留未写区间，调用方绝不能用下一个 pull 覆盖它。
     */
    private fun writeBlockFully(
        track: PlaybackSink,
        pending: PendingPlaybackBlock,
        worker: Worker,
    ): PlaybackWriteOutcome {
        while (pending.offset < pending.samples && worker.running.get() && !Thread.currentThread().isInterrupted) {
            val remaining = pending.samples - pending.offset
            val written = runCatching {
                track.write(pending.buffer, pending.offset, remaining)
            }.getOrDefault(-1)
            if (written > 0) {
                pending.offset += written.coerceAtMost(remaining)
                continue
            }
            if (written == ERROR_DEAD_OBJECT) return PlaybackWriteOutcome.RECREATE_TRACK
            pending.retries += 1
            if (pending.retries >= MAX_WRITE_RETRIES) return PlaybackWriteOutcome.RECREATE_TRACK
            return PlaybackWriteOutcome.RETRY
        }
        return if (pending.offset >= pending.samples) {
            PlaybackWriteOutcome.COMPLETE
        } else {
            PlaybackWriteOutcome.RETRY
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ: Int = 48_000
        const val FRAMES_PER_10MS: Int = 480
        private const val SHORT_WAIT_MS: Long = 5L
        private const val IDLE_POLL_MS: Long = 10L
        private const val JOIN_TIMEOUT_MS: Long = 500L
        private const val ERROR_DEAD_OBJECT: Int = -6
        private const val MAX_WRITE_RETRIES: Int = 4
        private const val MAX_TRACK_RECREATIONS: Int = 3
    }
}

/**
 * 播放侧静音门：连续静音块（无数据或全零 PCM）超过阈值即判定进入低功耗空闲。
 *
 * 设计原因：内核在远端无声时可能持续返回全零帧，若照常 `WRITE_BLOCKING` 会让音频线程每秒 100 次阻塞写零、
 * 持续占用 AudioFlinger 混音通路耗电；短暂静音（< 阈值，如字间停顿）仍照常写入以免爆音与重新缓冲。
 */
class PlaybackSilenceGate(private val idleAfterBlocks: Int = IDLE_AFTER_SILENT_BLOCKS) {
    /** 单个 10ms 块的处理决策。 */
    enum class Decision { WRITE, SKIP, IDLE }

    private var silentBlocks: Int = 0

    /** 根据本块样本给出写入/短等/低功耗空闲决策。 */
    fun onBlock(buffer: ShortArray, samples: Int): Decision {
        if (samples <= 0) {
            silentBlocks++
            return if (silentBlocks >= idleAfterBlocks) Decision.IDLE else Decision.SKIP
        }
        var allZero = true
        for (i in 0 until samples) {
            if (buffer[i].toInt() != 0) {
                allZero = false
                break
            }
        }
        if (!allZero) {
            silentBlocks = 0
            return Decision.WRITE
        }
        silentBlocks++
        return if (silentBlocks >= idleAfterBlocks) Decision.IDLE else Decision.WRITE
    }

    companion object {
        /** 连续 50 块（约 500ms）静音后进入低功耗空闲。 */
        const val IDLE_AFTER_SILENT_BLOCKS: Int = 50
    }
}

/** 音频硬件抽象：便于 JVM 单测注入假硬件验证线程交接，生产走 [AndroidAudioHardware]。 */
interface AudioHardware {
    /** 打开低延迟立体声播放轨，失败返回 `null`。 */
    fun openTrack(sampleRate: Int, framesPer10ms: Int): PlaybackSink?

    /** 打开 10ms 单声道录音源（自动挂回声消除），失败返回 `null`。 */
    fun openRecord(sampleRate: Int, framesPer10ms: Int): CaptureSource?
}

/** 播放轨最小操作集。 */
interface PlaybackSink {
    fun play()
    fun isPlaying(): Boolean

    /** 写入交错 PCM16 样本，返回实际写入样本数或负错误码（允许 partial write）。 */
    fun write(buffer: ShortArray, offset: Int, samples: Int): Int
    fun pauseAndFlush()
    fun release()
}

/** 录音源最小操作集。 */
interface CaptureSource {
    fun start()
    fun read(buffer: ShortArray, samples: Int): Int
    fun release()
}

/** 基于 `AudioTrack` / `AudioRecord` 的生产硬件实现。 */
object AndroidAudioHardware : AudioHardware {
    override fun openTrack(sampleRate: Int, framesPer10ms: Int): PlaybackSink? {
        val minBufBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(framesPer10ms * 2 * 2 * 2)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(minBufBytes)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null
        return object : PlaybackSink {
            override fun play() { runCatching { track.play() } }
            override fun isPlaying(): Boolean = track.playState == AudioTrack.PLAYSTATE_PLAYING
            override fun write(buffer: ShortArray, offset: Int, samples: Int): Int =
                track.write(buffer, offset, samples, AudioTrack.WRITE_BLOCKING)
            override fun pauseAndFlush() {
                runCatching { track.pause() }
                runCatching { track.flush() }
            }
            override fun release() {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun openRecord(sampleRate: Int, framesPer10ms: Int): CaptureSource? {
        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(framesPer10ms * 2 * 4)
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufBytes,
            )
        }.getOrNull()
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record?.release() }
            return null
        }
        val aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            } else {
                null
            }
        }.getOrNull()
        return object : CaptureSource {
            override fun start() = record.startRecording()
            override fun read(buffer: ShortArray, samples: Int): Int = record.read(buffer, 0, samples)
            override fun release() {
                runCatching { aec?.release() }
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }
    }
}
