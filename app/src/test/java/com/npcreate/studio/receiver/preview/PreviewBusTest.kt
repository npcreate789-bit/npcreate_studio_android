package com.npcreate.studio.receiver.preview

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreviewBusTest {

    @After
    fun tearDown() {
        PreviewBus.reset()
    }

    @Test
    fun publish_storesLatestFrameAndIncrementsCounter() {
        val yuv = ByteArray(640 * 480 * 3 / 2) { (it % 256).toByte() }
        PreviewBus.publish(yuv, 640, 480)

        val frame = PreviewBus.peek()
        assertEquals(640, frame!!.width)
        assertEquals(480, frame.height)
        assertArrayEquals(yuv, frame.i420)
        assertEquals(1L, PreviewBus.framesPublished())
    }

    @Test
    fun publish_overwritesPriorFrameButKeepsCumulativeCounter() {
        PreviewBus.publish(ByteArray(6) { 1 }, 2, 2)
        PreviewBus.publish(ByteArray(6) { 2 }, 2, 2)

        val frame = PreviewBus.peek()!!
        assertArrayEquals(ByteArray(6) { 2 }, frame.i420)
        assertEquals(2L, PreviewBus.framesPublished())
    }

    @Test
    fun peek_returnsNullBeforeAnyPublish() {
        PreviewBus.reset()
        assertNull(PreviewBus.peek())
        assertEquals(0L, PreviewBus.framesPublished())
    }
}
