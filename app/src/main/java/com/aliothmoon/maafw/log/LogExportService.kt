package com.aliothmoon.maafw.log

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import com.aliothmoon.maafw.MaaDispatchers
import com.aliothmoon.maafw.util.displayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipOutputStream

internal data class LogExportBatch(val files: List<File>, val oversizedParts: List<String>)

internal data class PreparedShare(val batch: LogExportBatch, val intent: Intent)

/**
 * 把日志打成 zip 交出去
 *
 * 反馈问题时最费劲的一步是「把日志弄出来」——设备上没有文件管理入口，adb 又不是人人都有。
 * 打一个包直接分享出去，这一步就没了
 *
 * 不删源：导完还留在设备上，用户可以再导一次
 */
class LogExportService(
    private val context: Context,
    /** 要收的几棵目录；zip 里的路径相对 [baseDir] */
    private val baseDir: () -> File,
    private val roots: () -> List<File>,
    /** agent 自己写在 PI 根下的日志 */
    private val piLogs: () -> LogExportCollector.PiLogs? = { null },
    /** 调试模式下额外附一份 `getprop`：ROM 差异是排障时最先要问的 */
    private val debugMode: () -> Boolean,
    /** 设备快照文本；采集在 [DeviceInfoCollector] */
    private val deviceInfo: () -> String,
    /** 当前保存着的 PI password 明文，打包时在文本日志里换成掩码，见 [SecretRedaction] */
    private val secrets: suspend () -> Collection<String> = { emptyList() },
    /** 压缩后每卷的常规体积预算 */
    private val maxZipBytes: Long = MAX_ZIP_BYTES,
) {

    internal suspend fun prepareSave(): LogExportBatch? = prepareBatch(PENDING_PREFIX, MAX_RETAINED_SHARES) { it }

    internal suspend fun prepareShare(): PreparedShare? = prepareBatch(SHARE_PREFIX, MAX_RETAINED_SHARES - 1) {
        PreparedShare(it, createShareIntent(it.files))
    }

    internal suspend fun exportTo(target: Uri, zips: List<File>): String? {
        var createdDoc = target.takeIf { zips.size == 1 }
        return try {
            withContext(MaaDispatchers.IO) {
                if (zips.size > 1) {
                    saveParts(target, zips) { createdDoc = it }
                } else {
                    val zip = zips.single()
                    copyZip(zip, target)
                    context.contentResolver.displayName(target) ?: zip.name
                }
            }.also { createdDoc = null }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "write to export target failed: %s", target)
            null
        } finally {
            withContext(NonCancellable + MaaDispatchers.IO) {
                createdDoc?.let { doc ->
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, doc) }
                        .onFailure { Timber.w(it, "Could not remove incomplete log export: %s", doc) }
                        .onSuccess { if (!it) Timber.w("Could not remove incomplete log export: %s", doc) }
                }
                zips.firstOrNull()?.parentFile?.let(::deleteBatch)
            }
        }
    }

    internal suspend fun discard(zips: List<File>) = withContext(NonCancellable + MaaDispatchers.IO) {
        zips.firstOrNull()?.parentFile?.let(::deleteBatch)
        Unit
    }

    private fun deleteBatch(batch: File) {
        try {
            if (!batch.deleteRecursively()) Timber.w("Could not remove log export batch: %s", batch.name)
        } catch (e: SecurityException) {
            Timber.w(e, "Could not remove log export batch: %s", batch.name)
        }
    }

    private suspend fun saveParts(target: Uri, zips: List<File>, onCreated: (Uri) -> Unit): String {
        val resolver = context.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(target, DocumentsContract.getTreeDocumentId(target))
        val suggestedName = zips.first().name.substringBeforeLast("-part")
        val directory = DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, suggestedName)
            ?: throw IOException("Could not create log export directory")
        onCreated(directory)
        for (zip in zips) {
            currentCoroutineContext().ensureActive()
            val document = DocumentsContract.createDocument(resolver, directory, MIME_ZIP, zip.name)
                ?: throw IOException("Could not create ${zip.name}")
            copyZip(zip, document)
        }
        return resolver.displayName(directory) ?: suggestedName
    }

    private suspend fun copyZip(zip: File, target: Uri) {
        val coroutine = currentCoroutineContext()
        coroutine.ensureActive()
        val output = context.contentResolver.openOutputStream(target) ?: throw IOException("Could not open ${zip.name}")
        output.use { out ->
            zip.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    coroutine.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                }
            }
        }
    }

    private suspend fun <T> prepareBatch(prefix: String, keepShares: Int, deliver: (LogExportBatch) -> T): T? {
        var directory: File? = null
        return try {
            withContext(MaaDispatchers.IO) {
                val now = System.currentTimeMillis()
                val files = LogExportCollector.collect(roots(), now, piLogs())
                if (files.isEmpty()) Timber.w("no log files to export, packing device info only")
                val base = baseDir()
                val dir = File(base, "$LOG_DIR_NAME/${LogExportCollector.EXPORT_DIR_NAME}").apply { mkdirs() }
                val name = "maafw_logs_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
                val redactions = SecretRedaction.redactable(secrets())
                pruneExports(dir, now, keepShares)
                val batch = Files.createTempDirectory(dir.toPath(), prefix).toFile()
                directory = batch
                val zips = writeZips(base, batch, name, files, redactions)
                currentCoroutineContext().ensureActive()
                deliver(LogExportBatch(zips, zips.filter { it.length() > GITHUB_ATTACHMENT_LIMIT_BYTES }.map { it.name }))
            }.also { directory = null }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "export logs failed")
            null
        } finally {
            // 调用方在收到结果前取消时，仍可清理刚生成的批次
            directory?.let { batch ->
                withContext(NonCancellable + MaaDispatchers.IO) { deleteBatch(batch) }
            }
        }
    }

    private fun pruneExports(dir: File, now: Long, keepShares: Int) {
        val shares = mutableListOf<File>()
        for (file in dir.listFiles().orEmpty()) {
            val age = now - file.lastModified()
            when {
                file.isFile -> file.delete()
                file.name.startsWith(PENDING_PREFIX) -> if (age >= HOUR_MS) deleteBatch(file)
                file.name.startsWith(SHARE_PREFIX) -> if (age >= 24 * HOUR_MS) deleteBatch(file) else shares += file
            }
        }
        shares.sortedByDescending { it.lastModified() }.drop(keepShares).forEach(::deleteBatch)
    }

    private suspend fun writeZips(base: File, batch: File, name: String, files: List<File>, secrets: List<String>): List<File> {
        val plan = LogExportCollector.plan(files)
        val volumes = ZipVolumes(batch, name, files.size + 3, maxZipBytes)
        val staged = File(batch, ".entry")
        volumes.use { out ->
            if (debugMode()) appendDeviceProperties(out)
            appendDeviceInfo(out)
            val skipped = mutableListOf<String>()
            for (file in plan.required + plan.optional) {
                currentCoroutineContext().ensureActive()
                appendLogFile(out, file, base, secrets, skipped, staged)
            }
            if (skipped.isNotEmpty()) {
                out.append(SKIPPED_ENTRY, skipped.joinToString("\n").toByteArray(Charsets.UTF_8))
            }
        }
        Files.deleteIfExists(staged.toPath())
        return volumes.files
    }

    /** 提权进程写的文件可能对 App 不可读，逐个跳过，不拖垮整包 */
    private fun appendLogFile(
        out: ZipVolumes,
        file: File,
        base: File,
        secrets: List<String>,
        skipped: MutableList<String>,
        staged: File,
    ) {
        val name = file.relativeTo(base).invariantSeparatorsPath
        val entry = ZipEntry(name).apply { time = file.lastModified() }
        // 预压缩与写入读取同一份暂存内容，包含脱敏结果
        try {
            val redactGzip = secrets.isNotEmpty() && file.name.endsWith(".log.gz", ignoreCase = true)
            val input = object : FilterInputStream(readLog { openLog(file, redactGzip) }) {
                override fun read(): Int = readLog { super.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int = readLog { super.read(b, off, len) }
            }
            input.use {
                staged.outputStream().buffered().use { output ->
                    when {
                        redactGzip -> GZIPOutputStream(output).use { copyRedacted(input, it, secrets) }
                        secrets.isNotEmpty() && isText(file) -> copyRedacted(input, output, secrets)
                        else -> input.copyTo(output, BUFFER_SIZE)
                    }
                }
            }
            out.append(entry, staged.length()) { output -> staged.inputStream().use { it.copyTo(output) } }
        } catch (e: LogReadException) {
            val cause = e.cause
            Timber.w(cause, "Skip unreadable log file: %s", name)
            skipped += "$name: ${cause.message ?: cause.javaClass.simpleName}"
        }
    }

    private fun openLog(file: File, gzip: Boolean): InputStream {
        val raw = file.inputStream()
        if (!gzip) return raw
        return try {
            CompleteGzipInputStream(raw)
        } catch (e: IOException) {
            runCatching { raw.close() }.onFailure(e::addSuppressed)
            throw e
        }
    }

    private class CompleteGzipInputStream(private val raw: FileInputStream) : GZIPInputStream(raw, BUFFER_SIZE) {
        private var fillEnd = 0L

        override fun fill() {
            super.fill()
            fillEnd = raw.channel.position()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = super.read(buffer, offset, length)
            // 后续 gzip 成员的坏头可能被当作 EOF，核对最后一个已校验尾部的位置
            if (count < 0 && fillEnd - inf.remaining + 8 != raw.channel.size()) {
                throw ZipException("Trailing data after the last valid gzip member")
            }
            return count
        }
    }

    /** 只跳过源文件读取错误，暂存或 ZIP 写入失败时终止导出 */
    private inline fun <T> readLog(read: () -> T): T = try {
        read()
    } catch (e: IOException) {
        throw LogReadException(e)
    }

    private class LogReadException(override val cause: IOException) : Exception(cause)

    private fun isText(file: File): Boolean = file.extension.lowercase() in TEXT_EXTENSIONS

    /** 逐行替换，大文件不整份读进内存，换行统一成 LF */
    private fun copyRedacted(input: InputStream, out: OutputStream, secrets: List<String>) {
        val writer = out.bufferedWriter(Charsets.UTF_8)
        input.bufferedReader(Charsets.UTF_8).forEachLine { line ->
            writer.write(SecretRedaction.redact(line, secrets))
            writer.write("\n")
        }
        writer.flush()
    }

    /** 取不到就跳过：少一份设备属性不该让整个导出失败 */
    private fun appendDeviceProperties(out: ZipVolumes) {
        runCatching {
            val process = Runtime.getRuntime().exec("getprop")
            val properties = process.inputStream.use { it.readBytes() }
            process.waitFor()
            properties
        }.onFailure { Timber.w(it, "collect device properties failed") }
            .getOrNull()?.let { out.append(PROPERTIES_ENTRY, it) }
    }

    private fun appendDeviceInfo(out: ZipVolumes) {
        runCatching { deviceInfo().toByteArray(Charsets.UTF_8) }
            .onFailure { Timber.w(it, "collect device info failed") }
            .getOrNull()?.let { out.append(DEVICE_INFO_ENTRY, it) }
    }

    /** 走 FileProvider 而非 file://：API 24 起后者直接抛 FileUriExposedException */
    private fun createShareIntent(zips: List<File>): Intent {
        val uris = ArrayList(zips.map { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) })
        return Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = MIME_ZIP
            clipData = ClipData.newRawUri(null, uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.single())
            else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            putExtra(Intent.EXTRA_SUBJECT, context.getString(com.aliothmoon.maafw.R.string.log_export_subject))
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
        }
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }
    }

    /** 对齐 MXU：估算触及预算时预压缩，单个超大条目可独占一卷 */
    private class ZipVolumes(
        private val directory: File,
        private val name: String,
        maxEntries: Int,
        private val maxBytes: Long,
    ) : Closeable {
        val files = mutableListOf<File>()
        private val width = maxOf(2, maxEntries.toString().length)
        private lateinit var counter: CountingOutputStream
        private var directoryBytes = ZIP_END_BYTES
        private var zip = openVolume()

        fun append(name: String, bytes: ByteArray) =
            append(ZipEntry(name), bytes.size.toLong()) { it.write(bytes) }

        fun append(entry: ZipEntry, size: Long, write: (OutputStream) -> Unit) {
            // 文件名在本地头和中央目录各出现一次，另预留 ZIP64 等字段
            val header = ZIP_ENTRY_HEADER_BYTES + entry.name.toByteArray(Charsets.UTF_8).size
            val used = counter.count + directoryBytes + header
            val estimate = size + size / 8 + header
            if (counter.count > 0 && used + estimate > maxBytes &&
                (used >= maxBytes || used + measure(entry, write) > maxBytes)
            ) {
                close()
                zip = openVolume()
            }
            writeEntry(zip, entry, write)
            directoryBytes += header
        }

        private fun measure(entry: ZipEntry, write: (OutputStream) -> Unit): Long {
            val measured = CountingOutputStream(DiscardOutput)
            return ZipOutputStream(measured).use { probe ->
                writeEntry(probe, ZipEntry(entry), write)
                measured.count
            }
        }

        private fun writeEntry(zip: ZipOutputStream, entry: ZipEntry, write: (OutputStream) -> Unit) {
            zip.putNextEntry(entry)
            write(zip)
            zip.closeEntry()
        }

        private fun openVolume(): ZipOutputStream {
            val part = (files.size + 1).toString().padStart(width, '0')
            val file = File(directory, "$name-part$part.zip")
            counter = CountingOutputStream(file.outputStream().buffered())
            directoryBytes = ZIP_END_BYTES
            files += file
            return ZipOutputStream(counter)
        }

        override fun close() {
            zip.close()
            val file = files.last()
            if (file.length() > maxBytes) Timber.w("Log export part over size budget: %s (%d bytes)", file.name, file.length())
        }
    }

    private object DiscardOutput : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    private companion object {
        /** 和 MXU 的常规单卷预算一致，给 GitHub 附件限制留余量 */
        const val MAX_ZIP_BYTES = 24_500_000L
        const val GITHUB_ATTACHMENT_LIMIT_BYTES = 25_000_000L
        const val ZIP_ENTRY_HEADER_BYTES = 128L
        const val ZIP_END_BYTES = 98L
        const val MAX_RETAINED_SHARES = 3
        const val HOUR_MS = 60L * 60 * 1000
        const val PENDING_PREFIX = ".pending-"
        const val SHARE_PREFIX = ".share-"

        const val LOG_DIR_NAME = "log"
        const val PROPERTIES_ENTRY = "properties.txt"
        const val DEVICE_INFO_ENTRY = "device_info.txt"
        const val SKIPPED_ENTRY = "export_skipped.txt"
        const val MIME_ZIP = "application/zip"
        const val BUFFER_SIZE = 8 * 1024
        val TEXT_EXTENSIONS = setOf("log", "txt", "json", "jsonl")
    }
}
