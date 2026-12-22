// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.StringRes
import helium314.keyboard.compat.credentialProtectedDataDir
import helium314.keyboard.latin.R
import helium314.keyboard.latin.utils.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The files of the Parakeet TDT 0.6B v3 (int8) speech model: the source, the location on the phone,
 * and the download. The model is not in the APK. The user downloads it one time from Hugging Face.
 *
 * Each file has a pinned size and SHA-256. A file gets its final name only after the check of its
 * SHA-256, so [ParakeetEngine] never opens a file that is not the published one.
 */
object ParakeetModel {
    private const val TAG = "ParakeetModel"

    internal class ModelFile(val name: String, val size: Long, val sha256: String)

    /** The commit of the model repository. The file hashes below are for this commit. */
    private const val REVISION = "47ae16ffe8296c615b38407145d645adf5f9e8c0"
    private const val BASE_URL =
        "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/$REVISION/"

    /** The small files are first, so that a network problem shows before the large download. */
    internal val FILES = listOf(
        ModelFile("tokens.txt", 93_939L, "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
        // The word pieces of the model: the engine needs them to put the dictionary words into the search.
        ModelFile("bpe.vocab", 117_408L, "41d5e71b3591642eff088151efd7acd4e750124cc0054c8ba9fa3245187a4804"),
        ModelFile("joiner.int8.onnx", 6_355_277L, "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98"),
        ModelFile("decoder.int8.onnx", 11_845_274L, "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5"),
        ModelFile("encoder.int8.onnx", 653_312_901L, "269c3819b33395c9a85b68afa6378d76cb52ccb2f38cb9e657285c23e0a1ebe8"),
    )

    /** The download size, which is also the size on the phone. */
    val TOTAL_BYTES: Long = FILES.sumOf { it.size }

    private const val DIR_NAME = "parakeet-v3-int8"
    private const val PART_SUFFIX = ".part"
    /** Written after the last file. Its text is [REVISION], so a later model version is a new download. */
    private const val MARKER = "installed"
    /** Free space that must stay after the download. */
    private const val SPACE_MARGIN_BYTES = 64L * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUFFER_BYTES = 64 * 1024
    private const val PROGRESS_STEP_BYTES = 1024L * 1024

    sealed interface State {
        /** No download runs. [partialBytes] are on the phone from a download that did not finish. */
        data class Idle(val partialBytes: Long = 0L, @StringRes val error: Int? = null) : State
        data class Downloading(val doneBytes: Long) : State
        data object Ready : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow<State>(State.Idle())
    val state: StateFlow<State> = mutableState
    @Volatile private var job: Job? = null
    @Volatile private var connection: HttpURLConnection? = null

    internal fun modelDir(context: Context): File =
        File(credentialProtectedDataDir(context)?.let { File(it, "no_backup") } ?: context.noBackupFilesDir, DIR_NAME)

    internal fun file(context: Context, name: String): File = File(modelDir(context), name)

    /** True when all files are there with the correct size. A few file checks, no hash. */
    fun isInstalled(context: Context): Boolean = isInstalled(modelDir(context))

    internal fun isInstalled(dir: File): Boolean = runCatching {
        File(dir, MARKER).takeIf { it.isFile }?.readText() == REVISION &&
            FILES.all { File(dir, it.name).length() == it.size }
    }.getOrDefault(false)

    /** Reads the state from the files. Call it off the main thread when the settings screen opens. */
    fun refresh(context: Context) {
        if (job?.isActive == true) return
        val dir = modelDir(context)
        val error = (mutableState.value as? State.Idle)?.error
        mutableState.value = if (isInstalled(dir)) State.Ready else State.Idle(bytesOnDisk(dir), error)
    }

    internal fun bytesOnDisk(dir: File, files: List<ModelFile> = FILES): Long = files.sumOf { f ->
        val done = File(dir, f.name)
        if (done.length() == f.size) f.size else File(dir, f.name + PART_SUFFIX).length().coerceAtMost(f.size)
    }

    /** Starts the download, or continues one that did not finish. */
    fun download(context: Context) {
        val previous = job
        if (previous?.isActive == true) return
        val dir = modelDir(context.applicationContext)
        mutableState.value = State.Downloading(0L)
        job = scope.launch(CoroutineName("ParakeetDownload")) {
            // A download that got a stop can still write for a moment. Two writers must not share a file.
            previous?.join()
            mutableState.value = State.Downloading(0L)
            val error = try {
                downloadAll(dir)
                null
            } catch (e: ModelException) {
                e.messageRes
            } catch (e: CancellationException) {
                null
            } catch (e: IOException) {
                // Only the class: the message of a network error can contain the URL.
                Log.w(TAG, "Download failed: ${e.javaClass.simpleName}")
                R.string.voice_parakeet_error_network
            } catch (e: SecurityException) {
                R.string.voice_parakeet_error_network
            }
            // After a stop, the closed connection is not an error to show.
            mutableState.value =
                if (isInstalled(dir)) State.Ready else State.Idle(bytesOnDisk(dir), error.takeIf { isActive })
        }
    }

    /** Stops the download. The bytes that came stay, so the next download continues. */
    fun pause() {
        job?.cancel()
        // Ends a read that waits for the network, so that the stop shows at once.
        connection?.disconnect()
    }

    /** Stops a download and deletes all model files. */
    fun delete(context: Context) {
        val dir = modelDir(context.applicationContext)
        val running = job
        pause()
        scope.launch {
            running?.join()
            ParakeetEngine.release()
            dir.deleteRecursively()
            mutableState.value = State.Idle()
        }
    }

    // The files come in small pieces with no reserved space, so only the space that is free now counts.
    @SuppressLint("UsableSpace")
    private fun CoroutineScope.downloadAll(dir: File) {
        if (!dir.isDirectory && !dir.mkdirs()) throw ModelException(R.string.voice_parakeet_error_storage)
        // A marker of an older revision must not make new partial files count as installed.
        File(dir, MARKER).delete()
        val missing = TOTAL_BYTES - bytesOnDisk(dir)
        if (dir.usableSpace < missing + SPACE_MARGIN_BYTES) throw ModelException(R.string.voice_parakeet_error_space)
        var done = 0L
        var reported = 0L
        for (file in FILES) {
            fetch(dir, file, { ensureActive() }) { bytes ->
                done += bytes
                if (done - reported >= PROGRESS_STEP_BYTES || done == TOTAL_BYTES) {
                    reported = done
                    mutableState.value = State.Downloading(done)
                }
            }
        }
        File(dir, MARKER).writeText(REVISION)
    }

    /**
     * Gets one file. Bytes of an earlier download stay and count: the request then asks for the
     * rest only. The SHA-256 is of the full file, so the bytes on the phone go through it first.
     */
    internal fun fetch(
        dir: File,
        file: ModelFile,
        checkActive: () -> Unit,
        open: (ModelFile, Long) -> RangeResponse = ::openRange,
        onBytes: (Long) -> Unit,
    ) {
        val target = File(dir, file.name)
        if (target.length() == file.size) {
            onBytes(file.size)
            return
        }
        target.delete()
        val part = File(dir, file.name + PART_SUFFIX)
        if (part.length() > file.size) part.delete()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        var offset = 0L
        // Deletes the bytes of this file and takes them out of the progress.
        fun discard() {
            part.delete()
            onBytes(-offset)
            offset = 0L
            digest.reset()
        }
        if (part.length() > 0L) {
            part.inputStream().use { input ->
                while (true) {
                    checkActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                    offset += n
                    onBytes(n.toLong())
                }
            }
        }
        var tooLong = false
        if (offset < file.size) {
            val response = open(file, offset)
            response.use {
                // The server sent the full file again: start this file from zero.
                if (!response.partial && offset > 0L) discard()
                FileOutputStream(part, offset > 0L).use { out ->
                    while (true) {
                        checkActive()
                        val n = response.body.read(buffer)
                        if (n < 0) break
                        if (offset + n > file.size) {
                            tooLong = true
                            break
                        }
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        offset += n
                        onBytes(n.toLong())
                    }
                    out.fd.sync()
                }
            }
        }
        // A connection that closed early: the bytes stay for the next try.
        if (!tooLong && offset < file.size) throw IOException("incomplete")
        if (tooLong || digest.digest().toHex() != file.sha256) {
            discard()
            throw ModelException(R.string.voice_parakeet_error_corrupt)
        }
        if (!part.renameTo(target)) throw ModelException(R.string.voice_parakeet_error_storage)
    }

    /** The body of a download response. [partial] is true when it starts at the requested offset. */
    internal class RangeResponse(val body: InputStream, val partial: Boolean, private val onClose: () -> Unit = {}) {
        fun use(block: () -> Unit) = try {
            block()
        } finally {
            runCatching { body.close() }
            onClose()
        }
    }

    private fun openRange(file: ModelFile, offset: Long): RangeResponse {
        val connection = URL(BASE_URL + file.name).openConnection() as HttpURLConnection
        this.connection = connection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        // The default value contains the phone model and the build number.
        connection.setRequestProperty("User-Agent", "WisprBoard")
        // No gzip: the byte count must be that of the file.
        connection.setRequestProperty("Accept-Encoding", "identity")
        if (offset > 0L) connection.setRequestProperty("Range", "bytes=$offset-")
        try {
            return when (connection.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> RangeResponse(connection.inputStream, true, connection::disconnect)
                HttpURLConnection.HTTP_OK -> RangeResponse(connection.inputStream, false, connection::disconnect)
                else -> throw IOException("status")
            }
        } catch (e: Exception) {
            connection.disconnect()
            throw e
        }
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { ((it.toInt() and 0xff) + 0x100).toString(16).substring(1) }

    internal class ModelException(@StringRes val messageRes: Int) : Exception()
}
