package com.npcreate.studio.receiver.core

import com.npcreate.studio.receiver.codec.H264Decoder
import com.npcreate.studio.receiver.io.YuvFileWriter
import com.npcreate.studio.receiver.net.TcpClient
import com.npcreate.studio.receiver.preview.PreviewBus
import com.npcreate.studio.receiver.util.AppLogger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Wires TcpClient → H264Decoder → (YuvFileWriter + PreviewBus). Also runs
 * a watchdog timer that triggers [H264Decoder.flushAndRestart] when decoder
 * output stops while bytes are still arriving on the socket — observed on
 * MTK SoCs where the input port silently stops draining.
 */
class StreamPipeline(
    private val host: String,
    private val port: Int,
    private val initialWidth: Int = 720,
    private val initialHeight: Int = 1280,
) {
    private val running = AtomicBoolean(false)
    private val bytesSinceLastTick = AtomicLong(0L)
    @Volatile private var clientState: TcpClient.State = TcpClient.State.Idle

    private val decoder = H264Decoder(initialWidth, initialHeight) { yuv, w, h ->
        YuvFileWriter.write(yuv, w, h)
        PreviewBus.publish(yuv, w, h)
    }

    private val tcp = TcpClient(
        host = host,
        port = port,
        onBytes = { buf, n ->
            bytesSinceLastTick.addAndGet(n.toLong())
            decoder.feed(buf, n)
        },
        onState = { st ->
            clientState = st
            AppLogger.i(TAG, "tcp state → $st")
        },
    )

    private var watchdogThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        decoder.start()
        tcp.start()
        watchdogThread = Thread({ watchdogLoop() }, "np-receiver-watchdog").apply {
            isDaemon = true
            start()
        }
        AppLogger.i(TAG, "pipeline started → $host:$port")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        tcp.stop()
        decoder.stop()
        watchdogThread?.interrupt()
        watchdogThread = null
        AppLogger.i(TAG, "pipeline stopped")
    }

    fun clientState(): TcpClient.State = clientState

    fun framesWritten(): Int = YuvFileWriter.framesWritten()

    private fun watchdogLoop() {
        while (running.get()) {
            try {
                Thread.sleep(WATCHDOG_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            if (!running.get()) break
            val bytes = bytesSinceLastTick.getAndSet(0L)
            val silentMs = decoder.millisSinceLastOutput()
            if (silentMs >= STALL_THRESHOLD_MS && bytes >= MIN_BYTES_FOR_STALL) {
                AppLogger.w(
                    TAG,
                    "watchdog: ${silentMs}ms since last frame, $bytes bytes flowing — restarting codec",
                )
                decoder.flushAndRestart()
            }
        }
    }

    private companion object {
        const val TAG = "StreamPipeline"
        const val STALL_THRESHOLD_MS = 8000L
        const val WATCHDOG_INTERVAL_MS = 2000L
        const val MIN_BYTES_FOR_STALL = 16 * 1024L
    }
}
