package ca.cgagnier.wlednativeandroid.service.ble

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BleJsonFramingTest {
    @Test
    fun roundTripsBodiesAcrossChunkSizes() {
        val sizes = listOf(1, 19, 20, 21, 180, 181, 2500)
        val mtus = listOf(23, 185, 247, 517)
        val random = Random(1)
        for (size in sizes) {
            for (mtu in mtus) {
                val body = Random(random.nextInt()).nextBytes(size)
                val chunk = minOf(mtu - BleJsonProtocol.ATT_OVERHEAD, BleJsonProtocol.MAX_WRITE_CHUNK)
                val reassembler = BleReassembler()
                var message: ByteArray? = null
                for (part in BleJsonFraming.frame(body, chunk)) {
                    assertTrue(part.size <= chunk)
                    message = reassembler.feed(part) ?: message
                }
                assertContentEquals(body, message)
            }
        }
    }

    @Test
    fun roundTripsWhenNotificationsAreCappedAt240() {
        val body = Random(2).nextBytes(4_600)
        val reassembler = BleReassembler()
        var message: ByteArray? = null
        for (part in BleJsonFraming.frame(body, BleJsonProtocol.MAX_NOTIFY_CHUNK)) {
            assertTrue(part.size <= BleJsonProtocol.MAX_NOTIFY_CHUNK)
            message = reassembler.feed(part) ?: message
        }
        assertContentEquals(body, message)
    }

    @Test
    fun singleChunkUsesStartAndEnd() {
        val chunks = BleJsonFraming.frame("hi".encodeToByteArray(), chunkSize = 64)
        assertEquals(1, chunks.size)
        assertEquals(0xC0, chunks[0][0].toInt() and BleJsonProtocol.BYTE_MASK)
    }

    @Test
    fun startAbortsAnUnfinishedMessage() {
        val reassembler = BleReassembler()
        val long = BleJsonFraming.frame(ByteArray(700) { 'a'.code.toByte() }, chunkSize = 240)
        reassembler.feed(long[0])
        val hello = BleJsonFraming.frame("hello".encodeToByteArray(), chunkSize = 240).single()
        assertContentEquals("hello".encodeToByteArray(), reassembler.feed(hello))
    }

    @Test
    fun sequenceGapIsRejected() {
        val reassembler = BleReassembler()
        val chunks = BleJsonFraming.frame(ByteArray(700) { 1 }, chunkSize = 40)
        reassembler.feed(chunks[0])
        assertFailsWith<BleFramingException> { reassembler.feed(chunks[2]) }
    }

    @Test
    fun lengthMismatchIsRejected() {
        val chunks = BleJsonFraming.frame("hello".encodeToByteArray(), chunkSize = 64, declaredLength = 9)
        val reassembler = BleReassembler()
        assertFailsWith<BleFramingException> { reassembler.feed(chunks.single()) }
        assertContentEquals(
            "ok".encodeToByteArray(),
            reassembler.feed(BleJsonFraming.frame("ok".encodeToByteArray(), 64).single()),
        )
    }
}
