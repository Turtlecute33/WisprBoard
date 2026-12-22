// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import helium314.keyboard.latin.R
import helium314.keyboard.latin.voice.ParakeetModel.ModelFile
import helium314.keyboard.latin.voice.ParakeetModel.RangeResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ParakeetTest {
    private val dir: File = Files.createTempDirectory("parakeet-test").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private val content = ByteArray(200_000) { (it * 31 + it / 7).toByte() }
    private val modelFile = ModelFile("model.bin", content.size.toLong(), sha256(content))

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** A server that has [bytes] and obeys the range, as the real host does. */
    private fun server(bytes: ByteArray = content, requests: MutableList<Long> = ArrayList()) =
        { _: ModelFile, offset: Long ->
            requests.add(offset)
            RangeResponse(ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt()), partial = offset > 0L)
        }

    private fun fetch(
        open: (ModelFile, Long) -> RangeResponse,
        file: ModelFile = modelFile,
        onBytes: (Long) -> Unit = { },
    ) = ParakeetModel.fetch(dir, file, { }, open, onBytes)

    @Test
    fun aFullDownloadGetsItsFinalNameAfterTheHashCheck() {
        var progress = 0L
        fetch(server()) { progress += it }

        assertContentEquals(content, File(dir, "model.bin").readBytes())
        assertFalse(File(dir, "model.bin.part").exists())
        assertEquals(content.size.toLong(), progress)
    }

    @Test
    fun aDownloadThatStoppedContinuesFromTheBytesOnThePhone() {
        File(dir, "model.bin.part").writeBytes(content.copyOf(70_000))
        val requests = ArrayList<Long>()
        var progress = 0L
        fetch(server(requests = requests)) { progress += it }

        assertEquals(listOf(70_000L), requests)
        assertContentEquals(content, File(dir, "model.bin").readBytes())
        // The bytes on the phone count one time, not two times.
        assertEquals(content.size.toLong(), progress)
    }

    @Test
    fun aServerThatIgnoresTheRangeStartsTheFileAgain() {
        File(dir, "model.bin.part").writeBytes(content.copyOf(70_000))
        var progress = 0L
        fetch({ _, _ -> RangeResponse(ByteArrayInputStream(content), partial = false) }) { progress += it }

        assertContentEquals(content, File(dir, "model.bin").readBytes())
        assertEquals(content.size.toLong(), progress)
    }

    @Test
    fun aFileWithAWrongHashIsDeletedAndNeverGetsItsFinalName() {
        val changed = content.copyOf().also { it[1234] = (it[1234] + 1).toByte() }
        var progress = 0L
        val e = assertFailsWith<ParakeetModel.ModelException> { fetch(server(changed)) { progress += it } }

        assertEquals(R.string.voice_parakeet_error_corrupt, e.messageRes)
        assertFalse(File(dir, "model.bin").exists())
        assertFalse(File(dir, "model.bin.part").exists())
        assertEquals(0L, progress)
    }

    @Test
    fun wrongBytesFromAnEarlierDownloadDoNotPassTheHashCheck() {
        // The first part on the phone is not from the published file. The rest from the server is correct.
        File(dir, "model.bin.part").writeBytes(ByteArray(70_000))
        assertFailsWith<ParakeetModel.ModelException> { fetch(server()) }
        assertFalse(File(dir, "model.bin").exists())
    }

    @Test
    fun aFileThatIsLongerThanThePublishedSizeIsRefused() {
        val longer = content + ByteArray(10)
        assertFailsWith<ParakeetModel.ModelException> { fetch(server(longer)) }
        assertFalse(File(dir, "model.bin").exists())
    }

    @Test
    fun aConnectionThatClosesEarlyKeepsTheBytesForTheNextTry() {
        val half = { _: ModelFile, _: Long -> RangeResponse(ByteArrayInputStream(content, 0, 90_000), partial = false) }
        assertFailsWith<IOException> { fetch(half) }

        assertFalse(File(dir, "model.bin").exists())
        assertEquals(90_000L, File(dir, "model.bin.part").length())
        assertEquals(90_000L, ParakeetModel.bytesOnDisk(dir, listOf(modelFile)))
        fetch(server())
        assertContentEquals(content, File(dir, "model.bin").readBytes())
    }

    @Test
    fun aStopDuringTheDownloadKeepsTheBytes() {
        var reads = 0
        val stopAfterTwoReads = {
            if (reads++ >= 2) throw InterruptedException()
        }
        assertFailsWith<InterruptedException> {
            ParakeetModel.fetch(dir, modelFile, stopAfterTwoReads, server()) { }
        }
        assertTrue(File(dir, "model.bin.part").length() in 1 until content.size)
    }

    @Test
    fun aFileThatIsThereIsNotRequestedAgain() {
        File(dir, "model.bin").writeBytes(content)
        val requests = ArrayList<Long>()
        var progress = 0L
        fetch(server(requests = requests)) { progress += it }

        assertTrue(requests.isEmpty())
        assertEquals(content.size.toLong(), progress)
    }

    @Test
    fun theResponseIsClosedAlsoAfterAnError() {
        var closed = false
        val body = object : InputStream() {
            override fun read(): Int = throw IOException()
            override fun close() {
                closed = true
            }
        }
        assertFailsWith<IOException> { fetch({ _, _ -> RangeResponse(body, partial = false) }) }
        assertTrue(closed)
    }

    @Test
    fun theModelIsInstalledOnlyWithAllFilesOfTheCorrectSize() {
        assertFalse(ParakeetModel.isInstalled(dir))
        ParakeetModel.FILES.forEach { File(dir, it.name).writeBytes(ByteArray(0)) }
        assertFalse(ParakeetModel.isInstalled(dir))
    }

    @Test
    fun theDownloadSizeIsTheSumOfThePublishedFiles() {
        assertEquals(671_724_799L, ParakeetModel.TOTAL_BYTES)
        // Each hash is a full SHA-256 in lower-case hex, as the check makes it.
        assertTrue(ParakeetModel.FILES.all { it.sha256.matches(Regex("[0-9a-f]{64}")) })
        assertEquals(5, ParakeetModel.FILES.map { it.name }.toSet().size)
    }

    @Test
    fun pcmBecomesNumbersFromMinusOneToOne() {
        // 0, 16384, -32768, 32767 as 16-bit little-endian, after a header of 2 bytes.
        val pcm = byteArrayOf(9, 9, 0, 0, 0, 0x40, 0, 0x80.toByte(), 0xFF.toByte(), 0x7F)
        val samples = pcm16ToFloat(pcm, offset = 2)
        assertEquals(listOf(0f, 0.5f, -1f, 32767 / 32768f), samples.toList())
        // An odd last byte and an offset after the end give no sample and no exception.
        assertEquals(1, pcm16ToFloat(byteArrayOf(0, 0, 7)).size)
        assertEquals(0, pcm16ToFloat(byteArrayOf(1, 2), offset = 44).size)
    }

    @Test
    fun aShortClipIsOnePiece() {
        assertEquals(listOf(0), chunkEnds(FloatArray(0), sampleRate = 100))
        assertEquals(listOf(3000), chunkEnds(FloatArray(3000) { 1f }, sampleRate = 100, maxSeconds = 30))
        // One second more than the maximum is still one piece: no cut for a very short rest.
        assertEquals(listOf(3100), chunkEnds(FloatArray(3100) { 1f }, sampleRate = 100, maxSeconds = 30))
    }

    @Test
    fun aLongClipIsCutAtTheQuietMoment() {
        val sampleRate = 100
        // 70 s of sound with two pauses: at 25.0-25.5 s and at 52.0-52.5 s.
        val samples = FloatArray(70 * sampleRate) { i ->
            if (i in 2500 until 2550 || i in 5200 until 5250) 0f else 0.5f
        }
        val ends = chunkEnds(samples, sampleRate, maxSeconds = 30, searchSeconds = 8)

        assertEquals(3, ends.size)
        assertTrue(ends[0] in 2500 until 2550, "first cut at ${ends[0]}")
        assertTrue(ends[1] in 5200 until 5250, "second cut at ${ends[1]}")
        assertEquals(samples.size, ends[2])
    }

    @Test
    fun aClipWithNoPauseIsCutBeforeTheMaximum() {
        val sampleRate = 100
        val ends = chunkEnds(FloatArray(100 * sampleRate) { 0.5f }, sampleRate, maxSeconds = 30, searchSeconds = 8)

        var start = 0
        for (end in ends) {
            assertTrue(end - start in 1..31 * sampleRate, "piece of ${end - start} samples")
            start = end
        }
        assertEquals(100 * sampleRate, ends.last())
    }

    @Test
    fun onlyA64BitArmPhoneRunsTheModel() {
        assertTrue(isParakeetAbi(arrayOf("arm64-v8a", "armeabi-v7a", "armeabi")))
        assertFalse(isParakeetAbi(arrayOf("armeabi-v7a", "armeabi")))
        assertFalse(isParakeetAbi(arrayOf("x86_64", "arm64-v8a")))
        assertFalse(isParakeetAbi(emptyArray()))
    }
}
