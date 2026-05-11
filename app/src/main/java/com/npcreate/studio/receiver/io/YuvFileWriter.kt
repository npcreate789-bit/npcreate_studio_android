package com.npcreate.studio.receiver.io

import android.content.Context
import com.npcreate.studio.receiver.util.AppLogger
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Writes YUV420 (I420) frames to a file with a 16-byte little-endian header:
 *
 *   uint32 magic = 'VCAM' (0x564D4143)
 *   uint32 width
 *   uint32 height
 *   uint32 frame_counter
 *
 * The file lives in the app's private files dir (`<filesDir>/vcam.yuv`),
 * which on Android resolves to `/data/data/com.npcreate.studio.receiver/files/vcam.yuv`.
 * This is the path the Python-side HealthMonitor pulls to verify frame
 * delivery, so do not change it without updating the Python service.
 *
 * Atomic swap: write to `vcam.yuv.tmp`, then `rename(2)`.
 */
object YuvFileWriter {
    private const val MAGIC = 0x564D4143
    private const val HEADER_SIZE = 16
    private const val TAG = "YuvFileWriter"

    private val frameCounter = AtomicInteger(0)

    @Volatile private var target: File? = null
    @Volatile private var tmp: File? = null

    /** Must be called once before the first [write]. The service does this on
     *  start; passing a Context that survives the calling scope is essential
     *  so `filesDir` is valid for the lifetime of the stream. */
    fun init(ctx: Context) {
        val app = ctx.applicationContext
        target = File(app.filesDir, "vcam.yuv")
        tmp = File(app.filesDir, "vcam.yuv.tmp")
        AppLogger.i(TAG, "writing to ${target?.absolutePath}")
    }

    fun write(yuv: ByteArray, width: Int, height: Int): Boolean {
        val expected = width * height * 3 / 2
        if (yuv.size != expected) {
            AppLogger.w(TAG, "yuv size mismatch: got=${yuv.size}, expected=$expected")
            return false
        }
        val dst = target ?: run {
            AppLogger.e(TAG, "init(context) not called yet")
            return false
        }
        val tmpFile = tmp ?: return false

        return try {
            val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(MAGIC)
                putInt(width)
                putInt(height)
                putInt(frameCounter.incrementAndGet())
            }.array()

            FileOutputStream(tmpFile).use { out ->
                out.write(header)
                out.write(yuv)
                out.fd.sync()
            }
            if (!tmpFile.renameTo(dst)) {
                tmpFile.copyTo(dst, overwrite = true)
                tmpFile.delete()
            }
            true
        } catch (e: Exception) {
            AppLogger.e(TAG, "write failed (target=$dst)", e)
            false
        }
    }

    fun reset() {
        frameCounter.set(0)
        target?.runCatching { delete() }
    }

    fun framesWritten(): Int = frameCounter.get()

    fun activePath(): String = target?.absolutePath ?: "(unresolved)"
}
