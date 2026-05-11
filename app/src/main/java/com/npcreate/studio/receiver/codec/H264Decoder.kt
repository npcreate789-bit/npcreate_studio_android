package com.npcreate.studio.receiver.codec

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.npcreate.studio.receiver.util.AppLogger
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Async MediaCodec H.264 decoder. Feed Annex-B bytes via [feed]; receive
 * I420-packed YUV frames via [onYuv].
 *
 * The output `width` × `height` reflects the decoder's actual output, NOT
 * the configured input. Trust the values you receive in the callback.
 */
class H264Decoder(
    private val width: Int,
    private val height: Int,
    private val onYuv: (yuv: ByteArray, width: Int, height: Int) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val pending = LinkedBlockingQueue<ByteArray>(QUEUE_CAPACITY)
    private var codec: MediaCodec? = null

    @Volatile private var droppedSinceLastWarn: Long = 0L
    @Volatile private var lastWarnNanos: Long = 0L

    @Volatile private var lastOutputAtMs: Long = 0L
    @Volatile private var recovering: Boolean = false

    fun start() {
        if (!running.compareAndSet(false, true)) return
        codec = newCodec()
        lastOutputAtMs = System.currentTimeMillis()
        AppLogger.i(TAG, "started ${width}x$height")
    }

    /** Milliseconds since the most recent decoded output frame. The watchdog
     *  in StreamPipeline reads this to decide when to call [flushAndRestart]. */
    fun millisSinceLastOutput(): Long {
        if (!running.get() || lastOutputAtMs == 0L) return 0L
        return System.currentTimeMillis() - lastOutputAtMs
    }

    /** Tear down and rebuild the codec. Calling flush() first is unreliable
     *  on some SoCs (MTK in particular), so we drop pending input and let the
     *  next H.264 keyframe resync the stream. */
    fun flushAndRestart() {
        if (!running.get()) return
        if (recovering) return
        recovering = true
        try {
            AppLogger.w(TAG, "stall detected — flush + restart codec")
            try { codec?.stop() } catch (_: Exception) {}
            codec?.release()
            codec = null
            pending.clear()
            codec = newCodec()
            lastOutputAtMs = System.currentTimeMillis()
        } finally {
            recovering = false
        }
    }

    /** Push another chunk of Annex-B bytes. Back-pressures by blocking up to
     *  200 ms when the queue is full; drops with a throttled warning beyond. */
    fun feed(buf: ByteArray, len: Int) {
        if (!running.get()) return
        val copy = buf.copyOf(len)
        if (pending.offer(copy)) return
        try {
            if (pending.offer(copy, FEED_BLOCK_MS, TimeUnit.MILLISECONDS)) return
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        droppedSinceLastWarn++
        val now = System.nanoTime()
        if (now - lastWarnNanos > 1_000_000_000L) {
            AppLogger.w(TAG, "input queue full — dropped $droppedSinceLastWarn chunks in last 1s")
            droppedSinceLastWarn = 0L
            lastWarnNanos = now
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { codec?.stop() } catch (_: Exception) {}
        codec?.release()
        codec = null
        pending.clear()
    }

    private fun newCodec(): MediaCodec {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
        }
        return MediaCodec.createDecoderByType(mime).apply {
            setCallback(callback)
            configure(format, null, null, 0)
            start()
        }
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, idx: Int) {
            // Whole-callback try wraps the race: MediaCodec dispatches callbacks
            // on its own handler thread, so flushAndRestart() may have already
            // .release()'d ``c`` by the time we get here. Every getInputBuffer
            // / queueInputBuffer call on a released codec throws
            // IllegalStateException("codec is released already") — swallow it
            // and exit. Don't check `c !== codec`: MediaCodec.start() may
            // dispatch its first input-buffer event before newCodec() returns
            // and the outer `codec` field is set; rejecting that event leaves
            // the input queue starved and no output frames ever come out.
            if (!running.get()) return
            try {
                val payload = try {
                    pending.poll(50, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                } ?: run {
                    c.queueInputBuffer(idx, 0, 0, 0, 0)
                    return
                }
                val buf = c.getInputBuffer(idx) ?: return
                buf.clear()
                buf.put(payload)
                c.queueInputBuffer(idx, 0, payload.size, System.nanoTime() / 1000, 0)
            } catch (e: IllegalStateException) {
                AppLogger.w(TAG, "onInputBufferAvailable on stale codec: ${e.message}")
            } catch (e: Exception) {
                AppLogger.e(TAG, "onInputBufferAvailable failed", e)
            }
        }

        override fun onOutputBufferAvailable(c: MediaCodec, idx: Int, info: MediaCodec.BufferInfo) {
            // Same staleness logic as input path — never reject by codec identity;
            // a callback may fire on a fresh codec whose reference hasn't been
            // stored yet. Trust the try/catch around the actual MediaCodec calls.
            if (!running.get()) {
                try { c.releaseOutputBuffer(idx, false) } catch (_: IllegalStateException) {}
                return
            }
            try {
                val image = c.getOutputImage(idx)
                if (image != null) {
                    val yuv = imageToI420(image)
                    onYuv(yuv, image.width, image.height)
                    image.close()
                    lastOutputAtMs = System.currentTimeMillis()
                }
            } catch (e: IllegalStateException) {
                AppLogger.w(TAG, "onOutputBufferAvailable on stale codec: ${e.message}")
            } catch (e: Exception) {
                AppLogger.e(TAG, "output handling failed", e)
            } finally {
                try { c.releaseOutputBuffer(idx, false) } catch (_: IllegalStateException) {}
            }
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            AppLogger.e(TAG, "codec error: ${e.message}", e)
            Thread {
                try { Thread.sleep(50) } catch (_: InterruptedException) {}
                flushAndRestart()
            }.apply { isDaemon = true }.start()
        }

        override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
            AppLogger.i(TAG, "format changed: $f")
        }
    }

    private fun imageToI420(image: Image): ByteArray {
        val w = image.width
        val h = image.height
        val ySize = w * h
        val uvSize = ySize / 4
        val out = ByteArray(ySize + uvSize * 2)
        copyPlane(image.planes[0], w, h, out, 0)
        copyPlane(image.planes[1], w / 2, h / 2, out, ySize)
        copyPlane(image.planes[2], w / 2, h / 2, out, ySize + uvSize)
        return out
    }

    private fun copyPlane(
        plane: Image.Plane,
        widthPx: Int,
        heightPx: Int,
        dst: ByteArray,
        dstOffset: Int,
    ) {
        val src = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        var pos = dstOffset
        if (pixelStride == 1 && rowStride == widthPx) {
            src.position(0)
            src.get(dst, pos, widthPx * heightPx)
            return
        }
        val rowBuf = ByteArray(rowStride)
        for (row in 0 until heightPx) {
            src.position(row * rowStride)
            val toRead = minOf(rowStride, src.remaining())
            src.get(rowBuf, 0, toRead)
            if (pixelStride == 1) {
                System.arraycopy(rowBuf, 0, dst, pos, widthPx)
            } else {
                var s = 0
                for (col in 0 until widthPx) {
                    dst[pos + col] = rowBuf[s]
                    s += pixelStride
                }
            }
            pos += widthPx
        }
    }

    private companion object {
        const val TAG = "H264Decoder"
        const val QUEUE_CAPACITY = 256
        const val FEED_BLOCK_MS = 200L
    }
}
