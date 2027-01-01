package me.rerere.rikkahub.ui.pages.extensions.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceStorageArea
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 工作区图片预览目标。
 *
 * [path] 是可供 Coil 加载和 [me.rerere.rikkahub.data.files.FilesManager.saveMessageImage] 保存的本地绝对路径；
 * [cacheKey] 显式绑定工作区、路径与文件版本，避免同路径覆写后命中 Coil 旧内存缓存。
 */
data class WorkspaceImagePreview(
    val path: String,
    val cacheKey: String,
)

/**
 * 解析工作区图片预览目标：
 * - 本地工作区优先直读原文件，零拷贝且天然按路径隔离；
 * - 远程工作区（或不可直接读取的文件）导出到独立的版本隔离缓存目录，按 LRU 控制磁盘占用。
 */
internal class WorkspaceImagePreviewCache(
    cacheDir: File,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
    private val stalePartTtlMs: Long = DEFAULT_STALE_PART_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val rootDir = File(cacheDir, CACHE_DIR_NAME)

    suspend fun resolve(
        workspaceId: String,
        area: WorkspaceStorageArea,
        entry: WorkspaceFileEntry,
        resolveLocalFile: suspend () -> File?,
        exportFile: suspend (OutputStream) -> Unit,
    ): WorkspaceImagePreview = withContext(ioDispatcher) {
        val localFile = try {
            resolveLocalFile()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (localFile != null && localFile.isFile && localFile.canRead()) {
            val version = "${localFile.lastModified()}:${localFile.length()}"
            return@withContext WorkspaceImagePreview(
                path = localFile.absolutePath,
                cacheKey = buildCacheKey(workspaceId, area, entry.path, version),
            )
        }

        resolveCached(workspaceId, area, entry, exportFile)
    }

    private suspend fun resolveCached(
        workspaceId: String,
        area: WorkspaceStorageArea,
        entry: WorkspaceFileEntry,
        exportFile: suspend (OutputStream) -> Unit,
    ): WorkspaceImagePreview {
        val safeName = sanitizePreviewFileName(entry.name)
        val hasStableVersion = entry.updatedAt > 0L && entry.sizeBytes > 0L
        val mutex = lockFor(rootDir)

        if (hasStableVersion) {
            val version = "${entry.updatedAt}:${entry.sizeBytes}"
            val slot = slotDirectoryName(workspaceId, area, entry.path, version)
            mutex.withLock {
                val entryDir = File(rootDir, slot)
                val cachedFile = File(entryDir, safeName)
                if (cachedFile.isFile && cachedFile.length() == entry.sizeBytes) {
                    touch(entryDir, cachedFile)
                    return WorkspaceImagePreview(
                        path = cachedFile.absolutePath,
                        cacheKey = buildCacheKeyFromSlot(slot),
                    )
                }
            }
        }

        rootDir.mkdirs()
        // 慢速网络导出在锁外写入独立临时文件，既不阻塞并发请求也不阻塞取消
        val tempFile = File.createTempFile("tmp_", ".part", rootDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(tempFile.outputStream(), digest).use { exportFile(it) }
            currentCoroutineContext().ensureActive()

            // 若远端文件在列表刷新后被修改导致实际大小与元数据不一致，改按内容哈希定址避免污染版本槽
            val actualSize = tempFile.length()
            val version = if (hasStableVersion && actualSize == entry.sizeBytes) {
                "${entry.updatedAt}:${entry.sizeBytes}"
            } else {
                "sha256:${digest.digest().toHex()}"
            }
            val slot = slotDirectoryName(workspaceId, area, entry.path, version)

            return mutex.withLock {
                currentCoroutineContext().ensureActive()
                val entryDir = File(rootDir, slot)
                val createdDir = !entryDir.exists()
                entryDir.mkdirs()
                val targetFile = File(entryDir, safeName)
                try {
                    Files.move(tempFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (error: Throwable) {
                    if (createdDir && entryDir.list().isNullOrEmpty()) {
                        entryDir.delete()
                    }
                    throw error
                }
                touch(entryDir, targetFile)
                trimCache(keepDir = entryDir)
                WorkspaceImagePreview(
                    path = targetFile.absolutePath,
                    cacheKey = buildCacheKeyFromSlot(slot),
                )
            }
        } finally {
            tempFile.delete()
        }
    }

    private fun touch(entryDir: File, file: File) {
        val now = clock()
        file.setLastModified(now)
        entryDir.setLastModified(now)
    }

    private fun trimCache(keepDir: File) {
        val now = clock()
        val children = rootDir.listFiles() ?: return

        // 清理进程异常中断后残留的过期临时文件
        for (child in children) {
            if (child.isFile && child.name.startsWith("tmp_") && child.name.endsWith(".part") &&
                now - child.lastModified() >= stalePartTtlMs
            ) {
                child.delete()
            }
        }

        val slots = children
            .filter { it.isDirectory }
            .map { dir ->
                val files = dir.listFiles { child -> child.isFile }.orEmpty()
                val size = files.sumOf { it.length() }
                val lastUsed = maxOf(dir.lastModified(), files.maxOfOrNull { it.lastModified() } ?: 0L)
                CacheSlot(dir = dir, sizeBytes = size, lastUsedAt = lastUsed)
            }

        var totalBytes = slots.sumOf { it.sizeBytes }
        if (totalBytes <= maxCacheBytes) return

        for (slot in slots.sortedBy { it.lastUsedAt }) {
            if (totalBytes <= maxCacheBytes) break
            if (slot.dir == keepDir) continue
            if (slot.dir.deleteRecursively()) {
                totalBytes -= slot.sizeBytes
            }
        }
    }

    private data class CacheSlot(
        val dir: File,
        val sizeBytes: Long,
        val lastUsedAt: Long,
    )

    companion object {
        const val CACHE_DIR_NAME = "workspace_preview"
        const val DEFAULT_MAX_CACHE_BYTES = 64L * 1024 * 1024
        const val DEFAULT_STALE_PART_TTL_MS = 10L * 60 * 1000
        private const val CACHE_VERSION = 1
        private const val MAX_FILE_NAME_BYTES = 200
        private val locks = ConcurrentHashMap<String, Mutex>()

        private fun lockFor(dir: File): Mutex {
            val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            return locks.computeIfAbsent(key) { Mutex() }
        }

        internal fun buildCacheKey(
            workspaceId: String,
            area: WorkspaceStorageArea,
            path: String,
            version: String,
        ): String = buildCacheKeyFromSlot(slotDirectoryName(workspaceId, area, path, version))

        private fun buildCacheKeyFromSlot(slot: String): String =
            "workspace_preview:$CACHE_VERSION:$slot"

        internal fun sanitizePreviewFileName(name: String): String {
            val stripped = name
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .filter { ch -> ch.code >= 0x20 && ch != '\u007f' }
                .trim()
            if (stripped.isEmpty() || stripped == "." || stripped == "..") return "image"
            return clampUtf8FileName(stripped, MAX_FILE_NAME_BYTES)
        }

        private fun clampUtf8FileName(name: String, maxBytes: Int): String {
            if (name.toByteArray(Charsets.UTF_8).size <= maxBytes) return name
            val dotIndex = name.lastIndexOf('.')
            val extension = if (dotIndex in 1 until name.lastIndex) name.substring(dotIndex) else ""
            val extBytes = extension.toByteArray(Charsets.UTF_8).size
            val safeExt = if (extBytes < maxBytes - 1) extension else ""
            val stemBudget = maxBytes - safeExt.toByteArray(Charsets.UTF_8).size
            val stem = if (safeExt.isEmpty()) name else name.substring(0, dotIndex)
            val truncatedStem = truncateUtf8(stem, stemBudget).ifEmpty { "image" }
            return truncatedStem + safeExt
        }

        private fun truncateUtf8(text: String, maxBytes: Int): String {
            val builder = StringBuilder()
            var usedBytes = 0
            var index = 0
            while (index < text.length) {
                val codePoint = text.codePointAt(index)
                val charCount = Character.charCount(codePoint)
                val utf8Size = when {
                    codePoint <= 0x7F -> 1
                    codePoint <= 0x7FF -> 2
                    codePoint <= 0xFFFF -> 3
                    else -> 4
                }
                if (usedBytes + utf8Size > maxBytes) break
                builder.append(text, index, index + charCount)
                usedBytes += utf8Size
                index += charCount
            }
            return builder.toString()
        }

        // 长度前缀编码避免路径或版本中包含分隔符造成哈希输入歧义
        private fun slotDirectoryName(
            workspaceId: String,
            area: WorkspaceStorageArea,
            path: String,
            version: String,
        ): String = sha256(
            listOf(CACHE_VERSION.toString(), workspaceId, area.name, path, version)
                .joinToString("|") { "${it.length}:$it" },
        )
    }
}

private val HEX_DIGITS = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7',
    '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
)

private fun sha256(input: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .toHex()

private fun ByteArray.toHex(): String {
    val chars = CharArray(size * 2)
    for (i in indices) {
        val value = this[i].toInt() and 0xFF
        chars[i * 2] = HEX_DIGITS[value ushr 4]
        chars[i * 2 + 1] = HEX_DIGITS[value and 0x0F]
    }
    return String(chars)
}
