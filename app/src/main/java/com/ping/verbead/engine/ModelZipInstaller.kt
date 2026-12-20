package com.ping.verbead.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.ping.verbead.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Utility for restoring offline AI models (ASR & OCR) from a single ZIP package.
 * Supports loading from SAF content Uri or direct local file, with progress tracking,
 * Zip Slip security protection, and automatic model readiness activation.
 */
object ModelZipInstaller {

    private const val TAG = "Verbead_Zip"

    /** 解壓完成時回報的檔名（空字串），由介面層顯示「復原完成」 */
    const val PROGRESS_COMPLETE = ""

    enum class Status { SUCCESS, NO_MODELS_IN_ARCHIVE, STREAM_UNREADABLE, FILE_NOT_FOUND, EXTRACT_FAILED, INVALID_SOURCE, INSUFFICIENT_SPACE }

    data class InstallResult(
        val isSuccess: Boolean,
        val xAsrReady: Boolean,
        val qwen3Ready: Boolean,
        val ocrReady: Boolean,
        val restoredModels: List<Int> = emptyList(), // 字串資源 ID
        val restoredModelShortNames: List<String> = emptyList(),
        val fileCount: Int,
        val totalBytes: Long,
        val status: Status,
        val detail: String = ""
    )

    data class ExtractionReport(
        val fileCount: Int,
        val totalBytes: Long,
        val extractedEntries: List<String>,
        /** 非模型檔案（不在 qwen3_asr/、x_asr/、ocr/ 之下）而被略過的項目數 */
        val skippedCount: Int = 0
    )

    private val MODEL_ROOT_DIRS: List<String>
        get() = (AsrCatalog.models.map { it.dir } + ModelConfig.OCR_DIR).distinct()

    /** 只解壓已知模型資料夾內的檔案，避免壓縮檔中的雜物被寫入模型目錄 */
    internal fun isModelEntry(normalizedName: String): Boolean =
        MODEL_ROOT_DIRS.any { normalizedName.startsWith("$it/") }

    /** 預留 5% 餘裕；已知壓縮檔大小時，若可用空間不足則提前中止 */
    internal fun requiredSpaceBytes(archiveSize: Long): Long =
        if (archiveSize > 0) archiveSize + archiveSize / 20 else 0L

    private fun cleanupTempFiles(dir: File) {
        runCatching {
            dir.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.forEach { it.delete() }
        }
    }

    /**
     * Installs models from a content Uri (e.g., from SAF OpenDocument picker).
     */
    suspend fun installFromUri(
        context: Context,
        uri: Uri,
        onProgress: suspend (currentFile: String, percent: Int) -> Unit
    ): InstallResult = withContext(Dispatchers.IO) {
        val contentResolver = context.contentResolver
        var totalSize: Long = -1L
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex != -1) {
                        totalSize = cursor.getLong(sizeIndex)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query size for uri $uri", e)
        }

        val inputStream = contentResolver.openInputStream(uri)
            ?: return@withContext InstallResult(
                isSuccess = false,
                xAsrReady = false,
                qwen3Ready = false,
                ocrReady = false,
                fileCount = 0,
                totalBytes = 0,
                status = Status.STREAM_UNREADABLE
            )

        installFromInputStream(context, inputStream, totalSize, onProgress)
    }

    /**
     * Installs models from a local File.
     */
    suspend fun installFromFile(
        context: Context,
        file: File,
        onProgress: suspend (currentFile: String, percent: Int) -> Unit
    ): InstallResult = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.canRead()) {
            return@withContext InstallResult(
                isSuccess = false,
                xAsrReady = false,
                qwen3Ready = false,
                ocrReady = false,
                fileCount = 0,
                totalBytes = 0,
                status = Status.FILE_NOT_FOUND,
                detail = file.absolutePath
            )
        }
        val totalSize = file.length()
        val inputStream = FileInputStream(file)
        installFromInputStream(context, inputStream, totalSize, onProgress)
    }

    fun normalizeEntryName(raw: String): String {
        var entryName = raw.replace('\\', '/').trim()
        while (entryName.startsWith("/")) {
            entryName = entryName.substring(1)
        }
        if (entryName.startsWith("models/")) {
            entryName = entryName.removePrefix("models/")
        } else if (entryName.startsWith("verbead_models/")) {
            entryName = entryName.removePrefix("verbead_models/")
        }
        if (entryName.isEmpty() || entryName.endsWith("/")) {
            return entryName
        }

        val fileName = entryName.substringAfterLast('/')
        // Smartly map flat PP-OCRv6 files into ocr/ directory
        if (!entryName.contains('/') &&
            (fileName.startsWith("pp_ocrv6_", ignoreCase = true) || fileName.startsWith("pp_ocrv5_", ignoreCase = true))
        ) {
            return "ocr/$fileName"
        }

        // Smartly map upstream sherpa-onnx-qwen3-asr folder prefix into qwen3_asr/
        if (entryName.startsWith("sherpa-onnx-qwen3-asr") && entryName.contains('/')) {
            val rest = entryName.substringAfter('/')
            if (rest.isNotEmpty()) {
                return "qwen3_asr/$rest"
            }
        }

        return entryName
    }

    /**
     * Analyzes the normalized paths extracted from the ZIP package alongside the target directory
     * to determine which specific models were contained in and restored by the imported package.
     */
    fun analyzeRestoredPackage(
        extractedEntries: Collection<String>,
        targetDir: File
    ): RestoredPackageAnalysis {
        val hasQwen3Entry = extractedEntries.any { it.startsWith("qwen3_asr/") }
        val hasXAsrEntry = extractedEntries.any { it.startsWith("x_asr/") }
        val hasOcrSmallEntry = extractedEntries.any { it.startsWith("ocr/pp_ocrv6_small_") }
        val hasOcrTinyEntry = extractedEntries.any { it.startsWith("ocr/pp_ocrv6_tiny_") }

        val qwen3Dir = File(targetDir, "qwen3_asr")
        val qwen3Restored = hasQwen3Entry &&
            File(qwen3Dir, "conv_frontend.onnx").exists() &&
            File(qwen3Dir, "encoder.int8.onnx").exists() &&
            File(qwen3Dir, "decoder.int8.onnx").exists() &&
            File(qwen3Dir, ModelConfig.QWEN3_ASR_TOKENIZER_DIR).isDirectory

        val xAsrDir = File(targetDir, "x_asr")
        val xAsrRestored = hasXAsrEntry &&
            File(xAsrDir, "encoder.int8.onnx").exists() &&
            File(xAsrDir, "decoder.onnx").exists() &&
            File(xAsrDir, "joiner.int8.onnx").exists() &&
            File(xAsrDir, "tokens.txt").exists()

        val ocrDir = File(targetDir, "ocr")
        val ocrSmallRestored = hasOcrSmallEntry &&
            ModelConfig.requiredOcrFiles(ModelConfig.OCR_MODEL_SMALL).all { File(ocrDir, it).exists() }

        val ocrTinyRestored = hasOcrTinyEntry &&
            ModelConfig.requiredOcrFiles(ModelConfig.OCR_MODEL_TINY).all { File(ocrDir, it).exists() }

        val hasOcrKoreanEntry = extractedEntries.any { it.startsWith("ocr/${ModelConfig.OCR_MODEL_KOREAN}_") }
        val ocrKoreanRestored = hasOcrKoreanEntry &&
            ModelConfig.requiredOcrKoreanFiles().all { File(ocrDir, it).exists() }

        val detailedLabels = mutableListOf<Int>()
        val shortLabels = mutableListOf<String>()

        if (qwen3Restored) {
            detailedLabels.add(R.string.model_label_qwen3_detail)
            shortLabels.add("Qwen3-ASR")
        }
        if (xAsrRestored) {
            detailedLabels.add(R.string.model_label_xasr_detail)
            shortLabels.add("X-ASR")
        }
        if (ocrSmallRestored) {
            detailedLabels.add(R.string.model_label_ocr_small_detail)
            shortLabels.add("PP-OCRv6 Small")
        }
        if (ocrTinyRestored) {
            detailedLabels.add(R.string.model_label_ocr_tiny_detail)
            shortLabels.add("PP-OCRv6 Tiny")
        }

        if (ocrKoreanRestored) {
            detailedLabels.add(R.string.model_label_ocr_korean_detail)
            shortLabels.add("PP-OCRv5 Korean")
        }

        // The other speech models of the catalog (Parakeet, Moonshine, Nemotron ...)
        for (model in AsrCatalog.models) {
            if (model.id == AsrCatalog.X_ASR || model.id == AsrCatalog.QWEN3) continue
            if (extractedEntries.none { it.startsWith("${model.dir}/") }) continue
            val dir = File(targetDir, model.dir)
            val complete = AsrModelFiles.isComplete(model, dir)
            if (complete) shortLabels.add(model.name)
        }

        return RestoredPackageAnalysis(
            qwen3Restored = qwen3Restored,
            xAsrRestored = xAsrRestored,
            ocrSmallRestored = ocrSmallRestored,
            ocrTinyRestored = ocrTinyRestored,
            ocrKoreanRestored = ocrKoreanRestored,
            detailedLabels = detailedLabels,
            shortLabels = shortLabels
        )
    }

    data class RestoredPackageAnalysis(
        val qwen3Restored: Boolean,
        val xAsrRestored: Boolean,
        val ocrSmallRestored: Boolean,
        val ocrTinyRestored: Boolean,
        val ocrKoreanRestored: Boolean = false,
        val detailedLabels: List<Int>, // 字串資源 ID
        val shortLabels: List<String>
    )

    private suspend fun installFromInputStream(
        context: Context,
        rawStream: InputStream,
        totalSize: Long,
        onProgress: suspend (currentFile: String, percent: Int) -> Unit
    ): InstallResult {
        val targetDir = ModelConfig.getPrimaryModelsDir(context)
        Log.d(TAG, "installFromInputStream: targetDir=$targetDir, totalSize=$totalSize")
        if (!targetDir.exists()) {
            targetDir.mkdirs()
        }

        val needed = requiredSpaceBytes(totalSize)
        if (needed > 0 && targetDir.usableSpace < needed) {
            runCatching { rawStream.close() }
            return InstallResult(
                isSuccess = false,
                xAsrReady = false,
                qwen3Ready = false,
                ocrReady = false,
                fileCount = 0,
                totalBytes = 0,
                status = Status.INSUFFICIENT_SPACE,
                detail = ((needed + 1024 * 1024 - 1) / (1024 * 1024)).toString()
            )
        }

        val report = try {
            extractZipToDirectoryWithReport(rawStream, totalSize, targetDir, onProgress)
        } catch (e: Exception) {
            Log.e(TAG, "Extraction failed: ${e.message}", e)
            cleanupTempFiles(targetDir)
            return InstallResult(
                isSuccess = false,
                xAsrReady = false,
                qwen3Ready = false,
                ocrReady = false,
                fileCount = 0,
                totalBytes = 0,
                status = Status.EXTRACT_FAILED,
                detail = e.message ?: ""
            )
        }

        onProgress(PROGRESS_COMPLETE, 100)

        val analysis = analyzeRestoredPackage(report.extractedEntries, targetDir)

        // Activate newly restored speech models: each goes into its slot when that slot is empty
        for (model in AsrCatalog.models) {
            if (report.extractedEntries.any { it.startsWith("${model.dir}/") } && ModelConfig.isModelReady(context, model)) {
                ModelConfig.useIfSlotEmpty(context, model)
            }
        }

        if (analysis.ocrSmallRestored) {
            ModelConfig.setSelectedOcrModel(context, ModelConfig.ENGINE_PP_OCR_SMALL)
        } else if (analysis.ocrTinyRestored) {
            ModelConfig.setSelectedOcrModel(context, ModelConfig.ENGINE_PP_OCR_TINY)
        }

        // Overall readiness across disk
        val xAsrReady = ModelConfig.isXAsrReady(context)
        val qwen3Ready = ModelConfig.isQwen3Ready(context)
        val ocrSmallReady = ModelConfig.isOcrSmallReady(context)
        val ocrTinyReady = ModelConfig.isOcrTinyReady(context)
        val ocrReady = ocrSmallReady || ocrTinyReady

        // 只有實際還原出至少一個完整模型才算成功（避免空包或殘缺包被誤報為成功）
        val restoredAny = analysis.shortLabels.isNotEmpty()

        return InstallResult(
            isSuccess = restoredAny,
            xAsrReady = xAsrReady,
            qwen3Ready = qwen3Ready,
            ocrReady = ocrReady,
            restoredModels = analysis.detailedLabels,
            restoredModelShortNames = analysis.shortLabels,
            fileCount = report.fileCount,
            totalBytes = report.totalBytes,
            status = if (restoredAny) Status.SUCCESS else Status.NO_MODELS_IN_ARCHIVE
        )
    }

    internal suspend fun extractZipToDirectory(
        rawStream: InputStream,
        totalSize: Long,
        targetDir: File,
        onProgress: suspend (currentFile: String, percent: Int) -> Unit = { _, _ -> }
    ): Pair<Int, Long> {
        val report = extractZipToDirectoryWithReport(rawStream, totalSize, targetDir, onProgress)
        return Pair(report.fileCount, report.totalBytes)
    }

    internal suspend fun extractZipToDirectoryWithReport(
        rawStream: InputStream,
        totalSize: Long,
        targetDir: File,
        onProgress: suspend (currentFile: String, percent: Int) -> Unit = { _, _ -> }
    ): ExtractionReport {
        var extractedCount = 0
        var skippedCount = 0
        var totalBytesExtracted = 0L
        val extractedEntries = mutableListOf<String>()

        val progressStream = ProgressInputStream(rawStream, totalSize) { _, _ -> }
        val stagingDir = File(targetDir.parentFile ?: targetDir, ".zip_staging_${System.nanoTime()}")
        stagingDir.deleteRecursively()
        stagingDir.mkdirs()
        val stagedFiles = mutableListOf<Pair<File, File>>()

        try {
            ZipInputStream(BufferedInputStream(progressStream, 64 * 1024)).use { zis ->
                val buffer = ByteArray(64 * 1024)
                var entry = zis.nextEntry

                while (entry != null) {
                    val rawName = entry.name.replace('\\', '/').trim()
                    if (rawName.startsWith("__MACOSX/") || rawName.endsWith(".DS_Store")) {
                        zis.closeEntry()
                        entry = zis.nextEntry
                        continue
                    }

                    val entryName = normalizeEntryName(rawName)
                    if (entryName.isEmpty()) {
                        zis.closeEntry()
                        entry = zis.nextEntry
                        continue
                    }

                    val outFile = File(targetDir, entryName)
                    val canonicalDest = outFile.canonicalPath
                    val canonicalTarget = targetDir.canonicalPath
                    if (!canonicalDest.startsWith(canonicalTarget + File.separator) && canonicalDest != canonicalTarget) {
                        throw SecurityException("Illegal zip entry path (Zip Slip): $entryName")
                    }

                    if (!isModelEntry(entryName)) {
                        skippedCount++
                        zis.closeEntry()
                        entry = zis.nextEntry
                        continue
                    }

                    val stagedFile = File(stagingDir, entryName)
                    val canonicalStaged = stagedFile.canonicalPath
                    val canonicalStagingRoot = stagingDir.canonicalPath
                    if (!canonicalStaged.startsWith(canonicalStagingRoot + File.separator) && canonicalStaged != canonicalStagingRoot) {
                        throw SecurityException("Illegal zip entry path (Zip Slip): $entryName")
                    }

                    if (entry.isDirectory) {
                        stagedFile.mkdirs()
                    } else {
                        stagedFile.parentFile?.mkdirs()
                        val currentFileName = outFile.name
                        val currentPct = if (totalSize > 0) {
                            ((progressStream.bytesRead * 100) / totalSize).toInt().coerceIn(0, 100)
                        } else 0
                        onProgress(currentFileName, currentPct)

                        FileOutputStream(stagedFile).use { fos ->
                            BufferedOutputStream(fos, 64 * 1024).use { bos ->
                                var len: Int
                                while (zis.read(buffer).also { len = it } > 0) {
                                    bos.write(buffer, 0, len)
                                    totalBytesExtracted += len
                                }
                                bos.flush()
                            }
                        }

                        stagedFiles.add(stagedFile to outFile)
                        extractedCount++
                        extractedEntries.add(entryName)

                        val updatedPct = if (totalSize > 0) {
                            ((progressStream.bytesRead * 100) / totalSize).toInt().coerceIn(0, 100)
                        } else 0
                        onProgress(currentFileName, updatedPct)
                    }

                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            // Move staged files into targetDir only after the entire archive extracted cleanly.
            for ((stagedFile, outFile) in stagedFiles) {
                outFile.parentFile?.mkdirs()
                if (outFile.exists()) {
                    outFile.delete()
                }
                if (!stagedFile.renameTo(outFile)) {
                    stagedFile.copyTo(outFile, overwrite = true)
                    stagedFile.delete()
                }
            }
        } finally {
            stagingDir.deleteRecursively()
        }
        return ExtractionReport(extractedCount, totalBytesExtracted, extractedEntries, skippedCount)
    }

    private class ProgressInputStream(
        stream: InputStream,
        private val totalBytes: Long,
        private val onBytesRead: (bytesRead: Long, percent: Int) -> Unit
    ) : FilterInputStream(stream) {
        var bytesRead: Long = 0L
            private set
        private var lastReportedPercent = -1

        override fun read(): Int {
            val b = super.read()
            if (b != -1) {
                bytesRead++
                checkReport()
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count > 0) {
                bytesRead += count
                checkReport()
            }
            return count
        }

        private fun checkReport() {
            if (totalBytes > 0) {
                val pct = ((bytesRead * 100) / totalBytes).toInt().coerceIn(0, 100)
                if (pct != lastReportedPercent) {
                    lastReportedPercent = pct
                    onBytesRead(bytesRead, pct)
                }
            }
        }
    }
}
