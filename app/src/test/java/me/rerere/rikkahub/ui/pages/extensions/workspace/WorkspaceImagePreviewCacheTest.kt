package me.rerere.rikkahub.ui.pages.extensions.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.ui.components.ui.resolveImageRequestData
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceStorageArea
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class WorkspaceImagePreviewCacheTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun entry(
        path: String,
        name: String = path.substringAfterLast('/'),
        sizeBytes: Long = 16L,
        updatedAt: Long = 1_000L,
    ) = WorkspaceFileEntry(
        path = path,
        name = name,
        isDirectory = false,
        sizeBytes = sizeBytes,
        updatedAt = updatedAt,
    )

    @Test
    fun `local workspace resolves original files without copying to cache`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val localDirA = tempFolder.newFolder("local_a")
        val localDirB = tempFolder.newFolder("local_b")
        val fileA = File(localDirA, "image.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val fileB = File(localDirB, "image.png").apply { writeBytes(byteArrayOf(4, 5, 6, 7)) }

        var exportCalls = 0
        val cache = WorkspaceImagePreviewCache(cacheDir)

        val previewA = cache.resolve(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "a/image.png", sizeBytes = fileA.length()),
            resolveLocalFile = { fileA },
            exportFile = { exportCalls++ },
        )
        val previewB = cache.resolve(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "b/image.png", sizeBytes = fileB.length()),
            resolveLocalFile = { fileB },
            exportFile = { exportCalls++ },
        )

        assertEquals(0, exportCalls)
        assertEquals(fileA.absolutePath, previewA.path)
        assertEquals(fileB.absolutePath, previewB.path)
        assertNotEquals(previewA.path, previewB.path)
        assertNotEquals(previewA.cacheKey, previewB.cacheKey)
        assertFalse(File(cacheDir, WorkspaceImagePreviewCache.CACHE_DIR_NAME).exists())
    }

    @Test
    fun `local file modified in place produces a new cache key`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val localFile = File(tempFolder.newFolder("local"), "image.png").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(10_000L)
        }
        val cache = WorkspaceImagePreviewCache(cacheDir)
        val fileEntry = entry(path = "dir/image.png", sizeBytes = 3L, updatedAt = 10_000L)

        val before = cache.resolve(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.FILES,
            entry = fileEntry,
            resolveLocalFile = { localFile },
            exportFile = { error("Should not export local file") },
        )

        localFile.writeBytes(byteArrayOf(9, 8, 7, 6))
        localFile.setLastModified(20_000L)

        val after = cache.resolve(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.FILES,
            entry = fileEntry,
            resolveLocalFile = { localFile },
            exportFile = { error("Should not export local file") },
        )

        assertEquals(before.path, after.path)
        assertNotEquals(before.cacheKey, after.cacheKey)
    }

    @Test
    fun `remote same-name images in different directories do not collide`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val bytesA = "first-image-content".toByteArray()
        val bytesB = "second-image-content".toByteArray()
        val cache = WorkspaceImagePreviewCache(cacheDir)

        val previewA = cache.resolve(
            workspaceId = "ws-remote",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "dir1/image.png", sizeBytes = bytesA.size.toLong(), updatedAt = 1_000L),
            resolveLocalFile = { null },
            exportFile = { it.write(bytesA) },
        )
        val previewB = cache.resolve(
            workspaceId = "ws-remote",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "dir2/image.png", sizeBytes = bytesB.size.toLong(), updatedAt = 1_000L),
            resolveLocalFile = { null },
            exportFile = { it.write(bytesB) },
        )

        assertNotEquals(previewA.path, previewB.path)
        assertNotEquals(previewA.cacheKey, previewB.cacheKey)
        assertEquals("image.png", File(previewA.path).name)
        assertEquals("image.png", File(previewB.path).name)
        assertArrayEquals(bytesA, File(previewA.path).readBytes())
        assertArrayEquals(bytesB, File(previewB.path).readBytes())
    }

    @Test
    fun `remote preview reuses cache for same version and refreshes on new version`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val v1 = "version-1".toByteArray()
        val v2 = "version-2-updated".toByteArray()
        val cache = WorkspaceImagePreviewCache(cacheDir)
        var exports = 0

        val first = cache.resolve(
            workspaceId = "ws-remote",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "shot/image.png", sizeBytes = v1.size.toLong(), updatedAt = 1_000L),
            resolveLocalFile = { null },
            exportFile = {
                exports++
                it.write(v1)
            },
        )
        val hit = cache.resolve(
            workspaceId = "ws-remote",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "shot/image.png", sizeBytes = v1.size.toLong(), updatedAt = 1_000L),
            resolveLocalFile = { null },
            exportFile = {
                exports++
                it.write(v1)
            },
        )
        val updated = cache.resolve(
            workspaceId = "ws-remote",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "shot/image.png", sizeBytes = v2.size.toLong(), updatedAt = 2_000L),
            resolveLocalFile = { null },
            exportFile = {
                exports++
                it.write(v2)
            },
        )

        assertEquals(2, exports)
        assertEquals(first, hit)
        assertNotEquals(first.path, updated.path)
        assertNotEquals(first.cacheKey, updated.cacheKey)
        assertArrayEquals(v2, File(updated.path).readBytes())
    }

    @Test
    fun `stale remote size metadata falls back to content hash without poisoning version slot`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val cache = WorkspaceImagePreviewCache(cacheDir)
        // 列表快照声称文件为 10 字节，但远端文件已原地变更为 18 字节，随后又变更为 24 字节
        val staleEntry = entry(path = "chart/image.png", sizeBytes = 10L, updatedAt = 1_000L)
        var remoteBytes = "remote-bytes-v1-18".toByteArray()

        val first = cache.resolve(
            workspaceId = "ws-remote",
            area = WorkspaceStorageArea.FILES,
            entry = staleEntry,
            resolveLocalFile = { null },
            exportFile = { it.write(remoteBytes) },
        )

        remoteBytes = "remote-bytes-v2-changed!".toByteArray()

        val second = cache.resolve(
            workspaceId = "ws-remote",
            area = WorkspaceStorageArea.FILES,
            entry = staleEntry,
            resolveLocalFile = { null },
            exportFile = { it.write(remoteBytes) },
        )

        assertNotEquals(first.path, second.path)
        assertNotEquals(first.cacheKey, second.cacheKey)
        assertArrayEquals("remote-bytes-v1-18".toByteArray(), File(first.path).readBytes())
        assertArrayEquals("remote-bytes-v2-changed!".toByteArray(), File(second.path).readBytes())
    }

    @Test
    fun `remote entries with missing or half-missing metadata use content hash`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val cache = WorkspaceImagePreviewCache(cacheDir)
        val cases = listOf(
            entry(path = "a/image.png", sizeBytes = 0L, updatedAt = 0L),
            entry(path = "b/image.png", sizeBytes = 0L, updatedAt = 5_000L),
            entry(path = "c/image.png", sizeBytes = 8L, updatedAt = 0L),
        )

        for (fileEntry in cases) {
            var payload = "image-v1".toByteArray()
            var exports = 0

            val first = cache.resolve(
                workspaceId = "ws-remote",
                area = WorkspaceStorageArea.FILES,
                entry = fileEntry,
                resolveLocalFile = { null },
                exportFile = {
                    exports++
                    it.write(payload)
                },
            )

            payload = "image-v2".toByteArray()

            val second = cache.resolve(
                workspaceId = "ws-remote",
                area = WorkspaceStorageArea.FILES,
                entry = fileEntry,
                resolveLocalFile = { null },
                exportFile = {
                    exports++
                    it.write(payload)
                },
            )

            assertEquals(2, exports)
            assertNotEquals(first.path, second.path)
            assertNotEquals(first.cacheKey, second.cacheKey)
            assertArrayEquals("image-v2".toByteArray(), File(second.path).readBytes())
        }
    }

    @Test
    fun `corrupted cached file with mismatched length triggers clean re-export`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val cache = WorkspaceImagePreviewCache(cacheDir)
        val expected = "valid-image-data".toByteArray()
        val fileEntry = entry(path = "shot/image.png", sizeBytes = expected.size.toLong(), updatedAt = 1_000L)
        var exports = 0

        val initial = cache.resolve(
            workspaceId = "ws-remote",
            area = WorkspaceStorageArea.FILES,
            entry = fileEntry,
            resolveLocalFile = { null },
            exportFile = {
                exports++
                it.write(expected)
            },
        )
        // 模拟磁盘上的缓存文件被截断损坏
        File(initial.path).writeBytes(byteArrayOf(1, 2))

        val repaired = cache.resolve(
            workspaceId = "ws-remote",
            area = WorkspaceStorageArea.FILES,
            entry = fileEntry,
            resolveLocalFile = { null },
            exportFile = {
                exports++
                it.write(expected)
            },
        )

        assertEquals(2, exports)
        assertEquals(initial.path, repaired.path)
        assertArrayEquals(expected, File(repaired.path).readBytes())
    }

    @Test
    fun `different areas and workspaces with identical relative path are isolated`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val cache = WorkspaceImagePreviewCache(cacheDir)
        val payload = "same-size".toByteArray()
        val fileEntry = entry(path = "image.png", sizeBytes = payload.size.toLong(), updatedAt = 1_000L)

        val filesArea = cache.resolve(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.FILES,
            entry = fileEntry,
            resolveLocalFile = { null },
            exportFile = { it.write(payload) },
        )
        val linuxArea = cache.resolve(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.LINUX,
            entry = fileEntry,
            resolveLocalFile = { null },
            exportFile = { it.write(payload) },
        )
        val otherWorkspace = cache.resolve(
            workspaceId = "ws-2",
            area = WorkspaceStorageArea.FILES,
            entry = fileEntry,
            resolveLocalFile = { null },
            exportFile = { it.write(payload) },
        )

        assertEquals(3, setOf(filesArea.path, linuxArea.path, otherWorkspace.path).size)
        assertEquals(3, setOf(filesArea.cacheKey, linuxArea.cacheKey, otherWorkspace.cacheKey).size)
    }

    @Test
    fun `falls back to export when local target is missing directory or fails and propagates cancellation`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val cache = WorkspaceImagePreviewCache(cacheDir)
        val payload = "fallback-bytes".toByteArray()
        val directoryTarget = tempFolder.newFolder("not_a_file")

        val fromException = cache.resolve(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "a/image.png", sizeBytes = payload.size.toLong(), updatedAt = 1_000L),
            resolveLocalFile = { throw IOException("unreadable") },
            exportFile = { it.write(payload) },
        )
        assertArrayEquals(payload, File(fromException.path).readBytes())

        val fromDirectory = cache.resolve(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "b/image.png", sizeBytes = payload.size.toLong(), updatedAt = 1_000L),
            resolveLocalFile = { directoryTarget },
            exportFile = { it.write(payload) },
        )
        assertArrayEquals(payload, File(fromDirectory.path).readBytes())

        var cancelled = false
        try {
            cache.resolve(
                workspaceId = "ws-1",
                area = WorkspaceStorageArea.FILES,
                entry = entry(path = "a/image.png"),
                resolveLocalFile = { throw CancellationException("cancelled") },
                exportFile = { error("Should not export after cancellation") },
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun `cancellation during export deletes temp file and does not commit slot`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val cache = WorkspaceImagePreviewCache(cacheDir)
        val exportStarted = CompletableDeferred<Unit>()
        val releaseExport = CompletableDeferred<Unit>()

        val job = launch {
            cache.resolve(
                workspaceId = "ws-remote",
                area = WorkspaceStorageArea.FILES,
                entry = entry(path = "slow/image.png", sizeBytes = 4L, updatedAt = 1_000L),
                resolveLocalFile = { null },
                exportFile = { output ->
                    output.write(byteArrayOf(1, 2, 3, 4))
                    exportStarted.complete(Unit)
                    releaseExport.await()
                },
            )
        }

        exportStarted.await()
        job.cancelAndJoin()

        val rootDir = File(cacheDir, WorkspaceImagePreviewCache.CACHE_DIR_NAME)
        val leftover = rootDir.listFiles().orEmpty()
        assertTrue("Expected no committed slot or temp file, found: ${leftover.map { it.name }}", leftover.isEmpty())
    }

    @Test
    fun `failed export leaves no stray temp files behind`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val cache = WorkspaceImagePreviewCache(cacheDir)

        var failed = false
        try {
            cache.resolve(
                workspaceId = "ws-remote",
                area = WorkspaceStorageArea.FILES,
                entry = entry(path = "broken/image.png", sizeBytes = 10L, updatedAt = 1_000L),
                resolveLocalFile = { null },
                exportFile = {
                    it.write(byteArrayOf(1, 2, 3))
                    throw IOException("network reset")
                },
            )
        } catch (_: IOException) {
            failed = true
        }

        assertTrue(failed)
        val rootDir = File(cacheDir, WorkspaceImagePreviewCache.CACHE_DIR_NAME)
        val leftover = rootDir.listFiles().orEmpty()
        assertTrue("Expected no leftover files, found: ${leftover.map { it.name }}", leftover.isEmpty())
    }

    @Test
    fun `concurrent resolves on same cache dir stay consistent under lru trim`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val cache = WorkspaceImagePreviewCache(cacheDir, maxCacheBytes = 64L)

        val jobs = (1..12).map { index ->
            async {
                val payload = "img-$index-payload".toByteArray()
                cache.resolve(
                    workspaceId = "ws-concurrent",
                    area = WorkspaceStorageArea.FILES,
                    entry = entry(
                        path = "dir_$index/image.png",
                        sizeBytes = payload.size.toLong(),
                        updatedAt = 1_000L + index,
                    ),
                    resolveLocalFile = { null },
                    exportFile = { it.write(payload) },
                )
            }
        }
        val previews = jobs.awaitAll()

        assertEquals(12, previews.map { it.cacheKey }.toSet().size)
        assertEquals(12, previews.map { it.path }.toSet().size)
        val rootDir = File(cacheDir, WorkspaceImagePreviewCache.CACHE_DIR_NAME)
        val remainingBytes = rootDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        assertTrue("Remaining cache $remainingBytes exceeded limit", remainingBytes <= 64L)
    }

    @Test
    fun `lru trim evicts least recently used slots sweeps stale part files and keeps active entry`() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        var now = 10_000L
        // 容量刚好容下 2 个 10 字节的文件
        val cache = WorkspaceImagePreviewCache(
            cacheDir = cacheDir,
            maxCacheBytes = 20L,
            stalePartTtlMs = 5_000L,
            clock = { now },
        )

        val rootDir = File(cacheDir, WorkspaceImagePreviewCache.CACHE_DIR_NAME).apply { mkdirs() }
        val stalePart = File(rootDir, "tmp_old.part").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(1_000L)
        }
        val freshPart = File(rootDir, "tmp_active.part").apply {
            writeBytes(byteArrayOf(4, 5, 6))
            setLastModified(9_000L)
        }

        val a = cache.resolve(
            workspaceId = "ws",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "a/image.png", sizeBytes = 10L, updatedAt = 1L),
            resolveLocalFile = { null },
            exportFile = { it.write(ByteArray(10) { 1 }) },
        )
        assertFalse(stalePart.exists())
        assertTrue(freshPart.exists())

        now = 11_000L
        val b = cache.resolve(
            workspaceId = "ws",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "b/image.png", sizeBytes = 10L, updatedAt = 1L),
            resolveLocalFile = { null },
            exportFile = { it.write(ByteArray(10) { 2 }) },
        )
        // 再次访问 a 刷新它的 LRU 时间戳，使 b 成为最旧条目
        now = 12_000L
        cache.resolve(
            workspaceId = "ws",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "a/image.png", sizeBytes = 10L, updatedAt = 1L),
            resolveLocalFile = { null },
            exportFile = { error("Expected cache hit for a") },
        )
        now = 13_000L
        val c = cache.resolve(
            workspaceId = "ws",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "c/image.png", sizeBytes = 10L, updatedAt = 1L),
            resolveLocalFile = { null },
            exportFile = { it.write(ByteArray(10) { 3 }) },
        )

        assertTrue(File(a.path).isFile)
        assertFalse(File(b.path).exists())
        assertTrue(File(c.path).isFile)

        // 单张图片超过上限时仍保留当前刚写入的文件
        now = 14_000L
        val oversized = cache.resolve(
            workspaceId = "ws",
            area = WorkspaceStorageArea.FILES,
            entry = entry(path = "big/image.png", sizeBytes = 32L, updatedAt = 1L),
            resolveLocalFile = { null },
            exportFile = { it.write(ByteArray(32) { 4 }) },
        )
        assertTrue(File(oversized.path).isFile)
        assertFalse(File(a.path).exists())
        assertFalse(File(c.path).exists())
    }

    @Test
    fun `sanitizePreviewFileName strips traversal control chars and clamps long utf8 names`() {
        assertEquals("image.png", WorkspaceImagePreviewCache.sanitizePreviewFileName("a/b/image.png"))
        assertEquals("image.png", WorkspaceImagePreviewCache.sanitizePreviewFileName("a\\b\\image.png"))
        assertEquals("image.png", WorkspaceImagePreviewCache.sanitizePreviewFileName("ima\u0000ge\n.png"))
        assertEquals("image", WorkspaceImagePreviewCache.sanitizePreviewFileName(".."))
        assertEquals("image", WorkspaceImagePreviewCache.sanitizePreviewFileName("."))
        assertEquals("image", WorkspaceImagePreviewCache.sanitizePreviewFileName("   "))

        val longChinese = "图片".repeat(80) + ".webp"
        val clamped = WorkspaceImagePreviewCache.sanitizePreviewFileName(longChinese)
        assertTrue(clamped.endsWith(".webp"))
        assertTrue(clamped.toByteArray(Charsets.UTF_8).size <= 200)
    }

    @Test
    fun `cache keys with delimiter characters do not collide`() {
        val key1 = WorkspaceImagePreviewCache.buildCacheKey("ws:1", WorkspaceStorageArea.FILES, "a|b", "1:2")
        val key2 = WorkspaceImagePreviewCache.buildCacheKey("ws", WorkspaceStorageArea.FILES, "1:a|b", "1:2")
        val key3 = WorkspaceImagePreviewCache.buildCacheKey("ws:1", WorkspaceStorageArea.FILES, "a", "b|1:2")
        assertEquals(3, setOf(key1, key2, key3).size)
    }

    @Test
    fun `resolveImageRequestData wraps local paths with special chars as File and preserves urls`() {
        val specialPath = "/data/user/0/app/workspaces/C#/issue#2126/100%?v=1/image.png"
        val localData = resolveImageRequestData(specialPath)
        assertTrue(localData is File)
        assertEquals(specialPath, (localData as File).path)

        val httpsUrl = "https://example.com/a#b?c=1"
        assertEquals(httpsUrl, resolveImageRequestData(httpsUrl))
        assertEquals("file:///tmp/image.png", resolveImageRequestData("file:///tmp/image.png"))
        assertEquals("//cdn.example.com/img.png", resolveImageRequestData("//cdn.example.com/img.png"))
    }
}
