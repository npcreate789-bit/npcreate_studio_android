package com.npcreate.studio.receiver.preview

/**
 * Single-slot publish/subscribe for the latest decoded I420 frame. The
 * decoder pushes via [publish]; the UI polls via [peek] at ~5 Hz. Atomicity
 * is provided by `@Volatile` reference swap — readers either see a complete
 * frame or the previous one, never a torn buffer.
 */
object PreviewBus {
    data class Frame(val i420: ByteArray, val width: Int, val height: Int) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return width == other.width && height == other.height && i420.contentEquals(other.i420)
        }
        override fun hashCode(): Int {
            var r = i420.contentHashCode()
            r = 31 * r + width
            r = 31 * r + height
            return r
        }
    }

    @Volatile private var latest: Frame? = null
    @Volatile private var totalPublished: Long = 0L

    fun publish(i420: ByteArray, width: Int, height: Int) {
        latest = Frame(i420, width, height)
        totalPublished++
    }

    fun peek(): Frame? = latest

    fun framesPublished(): Long = totalPublished

    fun reset() {
        latest = null
        totalPublished = 0L
    }
}
