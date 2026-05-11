package com.npcreate.studio.receiver.net

import com.npcreate.studio.receiver.util.AppLogger
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-connection byte-stream TCP client. Connects to (host, port), reads
 * raw bytes into a 64 KiB buffer, hands them to [onBytes]. On disconnect,
 * waits 1 s and retries — keeps the receiver resilient to PC-side restarts.
 *
 * State transitions are reported via [onState] so the UI can render a pill.
 *
 * Designed to consume H.264 Annex-B over `adb reverse tcp:<port>`. The
 * PC-side stream_server.py keeps a 1-client policy, so reconnect is the
 * recovery path; we don't try to multiplex.
 */
class TcpClient(
    private val host: String,
    private val port: Int,
    private val onBytes: (ByteArray, Int) -> Unit,
    private val onState: (State) -> Unit = {},
) {
    enum class State { Idle, Connecting, Connected, Disconnected, Stopped }

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ runLoop() }, "np-receiver-tcp").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        thread?.interrupt()
        thread = null
        onState(State.Stopped)
    }

    private fun runLoop() {
        val buf = ByteArray(READ_BUF)
        while (running.get()) {
            onState(State.Connecting)
            try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    sock.soTimeout = READ_TIMEOUT_MS
                    sock.tcpNoDelay = true
                    AppLogger.i(TAG, "connected $host:$port")
                    onState(State.Connected)
                    val input = sock.getInputStream()
                    while (running.get()) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        onBytes(buf, n)
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                AppLogger.w(TAG, "tcp loop: ${e.message}")
            }
            if (!running.get()) break
            onState(State.Disconnected)
            try {
                Thread.sleep(RECONNECT_DELAY_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        onState(State.Stopped)
    }

    private companion object {
        const val TAG = "TcpClient"
        const val READ_BUF = 64 * 1024
        const val CONNECT_TIMEOUT_MS = 3000
        const val READ_TIMEOUT_MS = 5000
        const val RECONNECT_DELAY_MS = 1000L
    }
}
