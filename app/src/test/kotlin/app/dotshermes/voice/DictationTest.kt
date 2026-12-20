package app.dotshermes.voice

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictationTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun signedLittleEndianPeakUsesOnlyTheReadBlock() {
        val audio = byteArrayOf(0, 0, 0, 32, 0, -128)
        assertEquals(0f, peakLevel(audio, 2), 0f)
        assertEquals(.5f, peakLevel(audio, 4), 0f)
        assertEquals(1f, peakLevel(audio, 6), 0f)
    }

    private fun longRecording(): File = tmp.newFile().apply {
        val samples = ByteArray(125 * BYTES_PER_SECOND) { 8 }
        samples.fill(0, 109 * BYTES_PER_SECOND, 110 * BYTES_PER_SECOND)
        writeBytes(samples)
    }

    @Test fun recoverySplitsOnAQuietFrameWithoutSkippingSamples() = runBlocking {
        val file = longRecording()
        val expected = file.readBytes()
        var offset = 0
        val result = transcribeSaved(file) { chunk ->
            assertTrue(chunk.size <= 120 * BYTES_PER_SECOND && chunk.size % 2 == 0)
            assertArrayEquals(expected.copyOfRange(offset, offset + chunk.size), chunk)
            offset += chunk.size
            if (offset == expected.size) " second" else {
                assertEquals(109, offset / BYTES_PER_SECOND)
                "first "
            }
        }
        assertEquals(expected.size, offset)
        assertEquals("first second", result)
    }

    @Test fun partialAndBlankTranscriptionsCanNeverReplaceAudio() = runBlocking {
        val file = longRecording()
        for (failure in listOf(null, "  ")) {
            var requests = 0
            val response = runCatching { transcribeSaved(file) { if (++requests == 1) "start" else failure } }
            assertTrue(response.isFailure)
            assertEquals(2, requests)
            assertEquals(125L * BYTES_PER_SECOND, file.length())
        }
    }
}
