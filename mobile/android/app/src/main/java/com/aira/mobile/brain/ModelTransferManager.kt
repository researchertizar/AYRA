package com.aira.mobile.brain

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

sealed interface TransferState {
    data object Idle : TransferState
    data class Active(
        val label: String,
        val detail: String,
        val progress: Float,
        val isImport: Boolean,
        val modelId: String? = null
    ) : TransferState
    data class Success(val message: String) : TransferState
    data class Error(val message: String) : TransferState
}

/**
 * Application-scoped persistent manager for both 1-tap Hugging Face downloads
 * and local SAF `.task`/`.bin` imports. Operations survive tab switches and backgrounding.
 */
class ModelTransferManager(
    private val context: Context,
    private val modelsDir: File
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    private val _state = MutableStateFlow<TransferState>(TransferState.Idle)
    val state: StateFlow<TransferState> = _state.asStateFlow()

    val isBusy: Boolean
        get() = _state.value is TransferState.Active

    fun clearBanner() {
        if (_state.value !is TransferState.Active) {
            _state.value = TransferState.Idle
        }
    }

    fun pauseOrCancel() {
        val current = _state.value
        activeJob?.cancel()
        activeJob = null
        if (current is TransferState.Active) {
            _state.value = if (current.isImport) {
                TransferState.Error("Import cancelled.")
            } else {
                TransferState.Idle
            }
        }
    }

    fun importModelUri(uri: Uri, onSelected: (String) -> Unit = {}) {
        if (isBusy) return
        activeJob = scope.launch {
            var tmpFile: File? = null
            try {
                modelsDir.mkdirs()
                val (rawName, reportedSize) = queryMeta(uri)
                val safeName = sanitizeModelFileName(rawName)
                val lowerExt = safeName.substringAfterLast('.', "").lowercase()
                if (lowerExt in REJECTED_EXTS) {
                    _state.value = TransferState.Error(
                        when (lowerExt) {
                            "gguf" -> "That's a PC llama.cpp (.gguf) model. Android needs LiteRT (.task) files — tap Download on Qwen2.5 0.5B (521 MB) or 1.5B below!"
                            else -> "Unsupported file type (.$lowerExt). Select a LiteRT .task or .bin model."
                        }
                    )
                    return@launch
                }

                val freeBytes = ModelDownloader.freeStorageBytes(modelsDir)
                if (reportedSize > 0L && freeBytes > 0L && freeBytes < reportedSize + 100L * 1024L * 1024L) {
                    val needMb = (reportedSize + 100L * 1024L * 1024L) / (1024L * 1024L)
                    val haveMb = freeBytes / (1024L * 1024L)
                    _state.value = TransferState.Error("Not enough storage to import: need ~$needMb MB free, have $haveMb MB.")
                    return@launch
                }

                _state.value = TransferState.Active(
                    label = "Importing $safeName",
                    detail = "Validating file header…",
                    progress = 0f,
                    isImport = true
                )

                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Android couldn't open that file stream. Try picking it from Downloads/Files directly.")

                input.use { inp ->
                    val header = ByteArray(16)
                    val headerRead = inp.read(header)
                    if (headerRead <= 0) {
                        throw IllegalStateException("Selected file is empty.")
                    }
                    if (headerRead >= 4 &&
                        header[0] == 'G'.code.toByte() &&
                        header[1] == 'G'.code.toByte() &&
                        header[2] == 'U'.code.toByte() &&
                        header[3] == 'F'.code.toByte()
                    ) {
                        _state.value = TransferState.Error(
                            "That is a PC llama.cpp (.gguf) file. Android uses LiteRT (.task) models — tap Download on Qwen2.5 0.5B (521 MB) or 1.5B below!"
                        )
                        return@launch
                    }

                    val targetName = if (safeName.endsWith(".task") || safeName.endsWith(".bin")) safeName else "$safeName.task"
                    val dest = File(modelsDir, targetName)
                    val tmp = File(modelsDir, "$targetName.tmp")
                    tmpFile = tmp
                    if (tmp.exists()) tmp.delete()

                    var copied = 0L
                    var lastEmit = 0L
                    val startedAt = System.currentTimeMillis()
                    FileOutputStream(tmp).use { out ->
                        out.write(header, 0, headerRead)
                        copied += headerRead
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            if (!isActive) throw CancellationException("Import cancelled")
                            val n = inp.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            copied += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 150L) {
                                lastEmit = now
                                val pct = if (reportedSize > 0L) (copied.toFloat() / reportedSize).coerceIn(0f, 1f) else 0f
                                val mb = copied / (1024 * 1024)
                                val totMb = if (reportedSize > 0L) reportedSize / (1024 * 1024) else 0L
                                val speed = (copied / (1024f * 1024f)) / ((now - startedAt).coerceAtLeast(1L) / 1000f)
                                val detail = if (totMb > 0L) {
                                    String.format(Locale.getDefault(), "%d / %d MB · %.0f MB/s", mb, totMb, speed)
                                } else {
                                    String.format(Locale.getDefault(), "%d MB copied · %.0f MB/s", mb, speed)
                                }
                                _state.value = TransferState.Active(
                                    label = "Importing $targetName",
                                    detail = detail,
                                    progress = pct,
                                    isImport = true
                                )
                            }
                        }
                    }

                    if (tmp.length() < MIN_VALID_MODEL_BYTES) {
                        tmp.delete()
                        throw IllegalStateException("File is too small (<1 MB) to be a valid LiteRT LLM model.")
                    }
                    if (dest.exists()) dest.delete()
                    if (!tmp.renameTo(dest)) {
                        throw IllegalStateException("Couldn't finalize imported model in app storage.")
                    }
                    tmpFile = null
                    onSelected(dest.name)
                    _state.value = TransferState.Success(
                        "Imported ${dest.name} (${dest.length() / (1024 * 1024)} MB) — active & ready!"
                    )
                }
            } catch (_: CancellationException) {
                tmpFile?.delete()
                _state.value = TransferState.Error("Import cancelled.")
            } catch (exc: Throwable) {
                tmpFile?.delete()
                _state.value = TransferState.Error("Import failed: ${exc.message ?: exc.javaClass.simpleName}")
            } finally {
                activeJob = null
            }
        }
    }

    fun startDownload(spec: LocalModelSpec, onSelected: (String) -> Unit = {}) {
        if (isBusy) return
        val dest = File(modelsDir, spec.fileName)
        val existingPart = ModelDownloader.partialFileFor(dest).let { if (it.exists()) it.length() else 0L }
        _state.value = TransferState.Active(
            label = "Downloading ${spec.displayName}",
            detail = if (existingPart > 0L) "Resuming from ${existingPart / (1024 * 1024)} MB…" else "Connecting…",
            progress = if (spec.approxSizeMb > 0 && existingPart > 0L) {
                (existingPart.toFloat() / (spec.approxSizeMb.toFloat() * 1024f * 1024f)).coerceIn(0f, 0.99f)
            } else 0f,
            isImport = false,
            modelId = spec.id
        )
        activeJob = scope.launch {
            try {
                ModelDownloader.download(
                    url = spec.directDownloadUrl,
                    destFile = dest,
                    expectedSizeMb = spec.approxSizeMb
                ) { prog ->
                    val doneMb = prog.downloadedBytes / (1024 * 1024)
                    val totalMb = prog.totalBytes / (1024 * 1024)
                    val speedTxt = String.format(Locale.getDefault(), "%.1f MB/s", prog.speedMbps)
                    _state.value = TransferState.Active(
                        label = "Downloading ${spec.displayName}",
                        detail = "$doneMb / $totalMb MB · $speedTxt",
                        progress = prog.progress,
                        isImport = false,
                        modelId = spec.id
                    )
                }
                onSelected(dest.name)
                _state.value = TransferState.Success("Ready offline: ${spec.displayName}")
            } catch (_: CancellationException) {
                // Keep .part file so user can resume seamlessly
                _state.value = TransferState.Idle
            } catch (exc: Throwable) {
                _state.value = TransferState.Error("Download failed: ${exc.message ?: exc.javaClass.simpleName}")
            } finally {
                activeJob = null
            }
        }
    }

    private fun queryMeta(uri: Uri): Pair<String, Long> {
        var displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "imported.task"
        var size = -1L
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        val n = cursor.getString(nameIdx)?.trim().orEmpty()
                        if (n.isNotEmpty()) displayName = n
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        } catch (_: Exception) {
            // Fall back to URI segment
        }
        return displayName to size
    }

    private fun sanitizeModelFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").trim('_')
        return if (cleaned.isEmpty()) "imported-${System.currentTimeMillis()}.task" else cleaned
    }

    companion object {
        private const val MIN_VALID_MODEL_BYTES = 1_048_576L // 1 MB
        private val REJECTED_EXTS = setOf("gguf", "exe", "apk", "pdf", "jpg", "jpeg", "png", "mp4", "mp3", "txt", "json")
    }
}
