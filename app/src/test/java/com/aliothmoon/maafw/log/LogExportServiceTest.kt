package com.aliothmoon.maafw.log

import com.aliothmoon.maafw.MaaDispatchers
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipFile
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.createTempDirectory
import kotlin.random.Random

class LogExportServiceTest {

    private lateinit var base: File

    @Before
    fun setUp() {
        base = createTempDirectory("log-export-service").toFile()
        mockkObject(MaaDispatchers)
        every { MaaDispatchers.IO } returns Dispatchers.Unconfined
    }

    @After
    fun tearDown() {
        unmockkObject(MaaDispatchers)
        base.deleteRecursively()
    }

    @Test
    fun `empty exports still contain device info`() = runTest {
        val (name, bytes) = readEntries(service().prepareSave()!!.files.single()).single()
        assertEquals("device_info.txt", name)
        assertEquals("device snapshot", bytes.decodeToString())
    }

    @Test
    fun `log entries are packed and properties stay debug only`() = runTest {
        val log = write("log/app.log", "app log".encodeToByteArray())
        val entries = readEntries(service().prepareSave()!!.files.single())
        assertEquals(listOf("device_info.txt", "log/app.log"), entries.map { it.first })
        assertEquals("app log", entries[1].second.decodeToString())
        assertTrue(log.exists())
    }

    /** MaaFramework 会把替换后的 pipeline_override 原样写进 maafw.log，只能在导出这一步打码 */
    @Test
    fun `password plaintexts are masked in text logs only`() = runTest {
        write("log/maafw.log", "override={\"pin\":\"secret12\",\"code\":\"abc\"}\r\nsecret1234 again".encodeToByteArray())
        val image = "secret12".encodeToByteArray()
        write("debug/on_error/shot.png", image)

        val batch = service(secrets = listOf("secret12", "secret1234", "abc")).prepareSave()!!
        val entries = readEntries(batch.files.single()).toMap()
        assertEquals("override={\"pin\":\"***\",\"code\":\"abc\"}\n*** again\n", entries.getValue("log/maafw.log").decodeToString())
        assertArrayEquals(image, entries.getValue("debug/on_error/shot.png"))
    }

    @Test
    fun `unreadable log file is skipped without failing export`() = runTest {
        assumeTrue(Files.getFileStore(base.toPath()).supportsFileAttributeView(PosixFileAttributeView::class.java))
        val readable = write("log/app.log", "app log".encodeToByteArray())
        val unreadable = write("debug/logcat/service.log", "privileged log".encodeToByteArray()).toPath()
        val permissions = Files.getPosixFilePermissions(unreadable)
        try {
            Files.setPosixFilePermissions(unreadable, setOf(PosixFilePermission.OWNER_WRITE))
            assumeTrue(!Files.isReadable(unreadable))
            val entries = readEntries(service().prepareSave()!!.files.single()).toMap()

            assertEquals(setOf("device_info.txt", "log/app.log", "export_skipped.txt"), entries.keys)
            assertEquals("app log", entries.getValue("log/app.log").decodeToString())
            assertTrue(entries.getValue("export_skipped.txt").decodeToString().startsWith("debug/logcat/service.log:"))
        } finally {
            Files.setPosixFilePermissions(unreadable, permissions)
        }
        assertTrue(readable.exists())
        assertTrue(Files.exists(unreadable))
    }

    @Test
    fun `multiple backups and error images continue in independent parts`() = runTest {
        val random = Random(7474)
        val expected = mapOf(
            "log/maafw.log" to "current".repeat(3_000).encodeToByteArray(),
            "log/maafw.bak.2026.10.08-10.34.10.978.log.gz" to gzip(random.nextBytes(7_000)),
            "log/maafw.bak.2026.10.08-10.34.11.978.log.gz" to gzip(random.nextBytes(7_000)),
            "debug/on_error/现场.png" to random.nextBytes(3_000),
        )
        expected.forEach { (path, bytes) -> write(path, bytes) }

        val budget = 12_000L
        val batch = service(maxZipBytes = budget).prepareSave()!!
        val prefix = batch.files.first().name.substringBeforeLast("-part")
        assertEquals(listOf("$prefix-part01.zip", "$prefix-part02.zip"), batch.files.map { it.name })
        assertTrue(batch.files.all { it.length() <= budget })
        val entries = batch.files.flatMap(::readEntries)
        assertEquals((expected.keys + "device_info.txt").sorted(), entries.map { it.first }.sorted())
        entries.filter { it.first in expected }.forEach { (name, bytes) ->
            assertArrayEquals(name, expected.getValue(name), bytes)
        }
    }

    @Test
    fun `compressible log fits without opening another part`() = runTest {
        val log = "repeated log line\n".repeat(2_000).encodeToByteArray()
        write("log/maafw.log", log)

        val zip = service(maxZipBytes = 1_024).prepareSave()!!.files.single()
        assertTrue(zip.length() <= 1_024)
        assertArrayEquals(log, readEntries(zip).toMap().getValue("log/maafw.log"))
    }

    @Test
    fun `oversized entries stay whole and only parts above attachment limit are flagged`() = runTest {
        val random = Random(7474)
        val margin = write("log/maafw.log", random.nextBytes(24_600_000))
        val large = write("debug/on_error/large.png", random.nextBytes(25_100_000))
        val tail = byteArrayOf(1, 2, 3)
        val small = write("debug/on_error/later.png", tail)
        assertTrue(small.setLastModified(large.lastModified() - 60_000L))

        val batch = service(maxZipBytes = 24_500_000L).prepareSave()!!
        val nearLimit = batch.files.single { it.length() in 24_500_001L..25_000_000L }
        val aboveLimit = batch.files.single { it.length() > 25_000_000L }
        assertEquals(listOf(aboveLimit.name), batch.oversizedParts)
        for ((zip, file) in listOf(nearLimit to margin, aboveLimit to large)) {
            val (name, bytes) = readEntries(zip).single()
            assertEquals(file.relativeTo(base).invariantSeparatorsPath, name)
            assertArrayEquals(file.readBytes(), bytes)
        }
        val regular = batch.files.filter { it.length() <= 24_500_000L }.flatMap(::readEntries)
        assertEquals(listOf("debug/on_error/later.png", "device_info.txt"), regular.map { it.first }.sorted())
        assertArrayEquals(tail, regular.toMap().getValue("debug/on_error/later.png"))
    }

    @Test
    fun `compressed log members are redacted and damaged streams are skipped`() = runTest {
        val valid = "log/maafw.bak.2026.10.08-10.34.10.978.log.gz"
        val corrupt = "log/maafw.bak.2026.10.08-10.34.11.978.log.gz"
        val truncated = "log/maafw.bak.2026.10.08-10.34.12.978.log.gz"
        val pristine = gzip("first secret12\n".encodeToByteArray()) + gzip("second secret1234\n".encodeToByteArray())
        val source = write(valid, pristine)
        val damaged = gzip("private secret12\n".encodeToByteArray())
        damaged[damaged.size - 8] = (damaged[damaged.size - 8].toInt() xor 1).toByte()
        write(corrupt, damaged)
        write(truncated, pristine + damaged.copyOf(5))

        val batch = service(secrets = listOf("secret12", "secret1234")).prepareSave()!!
        val entries = batch.files.flatMap(::readEntries).toMap()
        GZIPInputStream(entries.getValue(valid).inputStream()).use {
            assertEquals("first ***\nsecond ***\n", it.readBytes().decodeToString())
        }
        for (skipped in listOf(corrupt, truncated)) {
            assertFalse(skipped in entries)
            assertTrue(entries.getValue("export_skipped.txt").decodeToString().lineSequence().any { it.startsWith("$skipped:") })
        }
        assertArrayEquals(pristine, source.readBytes())
    }

    @Test
    fun `prepare save prunes old exports and cancellation discards only its batch`() = runTest {
        val exports = File(base, "log/export")
        val now = System.currentTimeMillis()
        val hour = 3_600_000L
        val recent = listOf(".share-newest", ".share-second", ".share-third", ".pending-recent")
        val old = listOf(".share-over-limit", ".share-expired", ".pending-expired")
        for ((name, age) in (recent + old).zip(listOf(hour, 2 * hour, 3 * hour, 0L, 4 * hour, 25 * hour, 2 * hour))) {
            val zip = write("log/export/$name/part.zip", name.encodeToByteArray())
            assertTrue(zip.parentFile!!.setLastModified(now - age))
        }
        write("log/export/maafw_logs_old.zip", byteArrayOf(1))

        val ioTasks = ArrayDeque<Runnable>()
        every { MaaDispatchers.IO } returns object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                ioTasks.addLast(block)
            }
        }
        val export = service()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { export.prepareSave() }
        try {
            // IO 已完成写入，调用方尚未在测试调度器上恢复
            ioTasks.removeFirst().run()
            val active = exports.listFiles().orEmpty().map { it.name }
            val pending = active.filterNot { it in recent }.single()
            assertTrue(pending.startsWith(".pending-"))
            assertTrue(active.containsAll(recent))
            assertEquals(listOf("device_info.txt"), readEntries(File(exports, pending).listFiles()!!.single()).map { it.first })
            assertFalse(job.isCompleted)
        } finally {
            job.cancel()
            testScheduler.runCurrent()
            while (ioTasks.isNotEmpty()) {
                ioTasks.removeFirst().run()
                testScheduler.runCurrent()
            }
        }
        assertTrue(job.isCancelled)
        assertEquals(recent.toSet(), exports.listFiles().orEmpty().map { it.name }.toSet())
    }

    private fun write(path: String, bytes: ByteArray): File = File(base, path).apply {
        parentFile!!.mkdirs()
        writeBytes(bytes)
    }

    private fun readEntries(file: File): List<Pair<String, ByteArray>> = ZipFile(file).use { archive ->
        archive.entries().toList().map { entry -> entry.name to archive.getInputStream(entry).use { it.readBytes() } }
    }

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(bytes) }
    }.toByteArray()

    private fun service(secrets: List<String> = emptyList(), maxZipBytes: Long = Long.MAX_VALUE) = LogExportService(
        context = mockk(),
        baseDir = { base },
        roots = { listOf(File(base, "log"), File(base, "debug")) },
        debugMode = { false },
        deviceInfo = { "device snapshot" },
        secrets = { secrets },
        maxZipBytes = maxZipBytes,
    )
}
