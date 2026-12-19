package app.dotshermes.data.gateway

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class AttachmentTest {
    @Test fun chunkBoundaries() {
        assertEquals(1, partCount(1))
        assertEquals(1, partCount(PART_BYTES.toLong()))
        assertEquals(2, partCount(PART_BYTES + 1L))
        assertEquals(7, partCount(20L * 1024 * 1024))
    }
    @Test fun partsDecodeAsOneFile() {
        val bytes = ByteArray(PART_BYTES + 1001) { (it % 257).toByte() }
        val first = Base64.getEncoder().encodeToString(bytes.copyOfRange(0, PART_BYTES))
        val second = Base64.getEncoder().encodeToString(bytes.copyOfRange(PART_BYTES, bytes.size))
        assertEquals(4194304, first.length)
        assertArrayEquals(bytes, Base64.getDecoder().decode(first + second))
    }
}
