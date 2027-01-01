package me.rerere.rikkahub.data.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.workspace.deleteRecursivelyNoFollow
import java.io.File
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import kotlin.uuid.Uuid

/**
 * 持久化配置资源（助手头像、用户头像、助手聊天背景）的纯文件与引用逻辑。
 *
 * 与聊天历史附件目录 [FileFolders.UPLOAD] 物理隔离，存放在 [FileFolders.AVATARS] / [FileFolders.BACKGROUNDS]，
 * 避免在“清理历史文件”时被误删；同时负责旧目录存量资源的幂等迁移、引用校验删除和孤儿文件回收。
 */
internal object PersistentAssetFiles {
    /** 孤儿回收宽限期：避免与刚写盘、尚未写入 Settings 的并发编辑产生竞态。 */
    const val DEFAULT_ORPHAN_GRACE_PERIOD_MS = 5L * 60 * 1000

    internal const val TEMP_SUFFIX = ".tmp"

    internal val PERSISTENT_FOLDERS = setOf(FileFolders.AVATARS, FileFolders.BACKGROUNDS)
    private val KNOWN_ASSET_FOLDERS = setOf(FileFolders.UPLOAD, FileFolders.AVATARS, FileFolders.BACKGROUNDS)
    private val FILE_SCHEME_PREFIX_REGEX = Regex("^file:(//)?", RegexOption.IGNORE_CASE)
    private val SAFE_EXTENSION_REGEX = Regex("^[a-z0-9]{1,10}$")
    private val KNOWN_IMAGE_EXTENSIONS =
        setOf("png", "jpg", "jpeg", "webp", "gif", "heic", "heif", "avif", "bmp", "svg")
    private val IMAGE_MIME_TO_EXTENSION = mapOf(
        "image/png" to "png",
        "image/jpeg" to "jpg",
        "image/jpg" to "jpg",
        "image/webp" to "webp",
        "image/gif" to "gif",
        "image/heic" to "heic",
        "image/heif" to "heif",
        "image/avif" to "avif",
        "image/bmp" to "bmp",
        "image/svg+xml" to "svg",
    )

    private data class MigrationCandidate(
        val uriString: String,
        val relativePath: String,
        val sourceFile: File,
        val targetFolder: String,
    )

    data class MigrationPlan(
        /** (原 URI 字符串, 目标目录名) -> 迁移后的新 file:// URI 字符串 */
        val uriReplacements: Map<Pair<String, String>, String>,
        /** 从 legacy upload/ 成功复制出去、待设置更新后可清理的相对路径（如 upload/xxx.jpg） */
        val migratedUploadPaths: Set<String>,
    ) {
        val isEmpty: Boolean get() = uriReplacements.isEmpty()
    }

    data class PruneResult(
        val deletedCount: Int,
        val failedCount: Int,
    )

    /** 备份打包时是否应跳过未落盘完成的持久化资源临时文件。 */
    fun shouldSkipInBackup(folder: String, fileName: String): Boolean =
        folder in PERSISTENT_FOLDERS && fileName.endsWith(TEMP_SUFFIX)

    /**
     * 生成与 Android `Uri.fromFile(file).toString()` 及 web-ui `resolveFileUrl` 一致的 `file:///...` URI 字符串。
     * 对空格、中文及 `#`/`%` 等特殊字符统一做 UTF-8 百分号编码。
     */
    fun toFileUriString(file: File): String {
        val encodedPath = file.toURI().toASCIIString().removePrefix("file:")
        return "file://$encodedPath"
    }

    /**
     * 同目录原子移动：优先 `ATOMIC_MOVE`，仅在文件系统不支持原子移动时回退同目录 `REPLACE_EXISTING`，
     * 绝不做非原子的流式拷贝降级，避免留下截断目标文件。
     */
    fun moveAtomically(source: File, target: File) {
        val sourcePath = source.toPath()
        val targetPath = target.toPath()
        try {
            Files.move(sourcePath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /**
     * 为持久化图片资源生成安全且带有效扩展名的 UUID 文件名。
     *
     * 优先采信有效 MIME 扩展名或已净化的已知图片扩展名，避免 `lastPathSegment` 含 `/`
     * 或文件名含日期点号（如 `Screenshot_2026.01.01`）导致路径错误或跳过魔数嗅探。
     */
    fun buildSafeImageFileName(
        displayName: String?,
        mimeType: String?,
        sniffedMimeType: String? = null,
        uuid: String = Uuid.random().toString(),
    ): String {
        val baseName = displayName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            .orEmpty()
        val extFromName = baseName
            .substringAfterLast('.', "")
            .takeIf { it.isNotEmpty() && it != baseName }
            ?.lowercase()
            ?.takeIf { SAFE_EXTENSION_REGEX.matches(it) }
        val extFromMime = extensionFromImageMime(mimeType)
        val extFromSniff = extensionFromImageMime(sniffedMimeType)

        val resolvedExt = when {
            extFromMime != null -> extFromMime
            extFromName in KNOWN_IMAGE_EXTENSIONS -> extFromName
            extFromSniff != null -> extFromSniff
            extFromName != null -> extFromName
            else -> "bin"
        }
        return "$uuid.$resolvedExt"
    }

    /**
     * 判断当前文件名是否缺少已知图片扩展名（需要通过文件头魔数嗅探补齐）。
     */
    fun needsImageMimeSniff(displayName: String?, mimeType: String?): Boolean {
        if (extensionFromImageMime(mimeType) != null) return false
        val baseName = displayName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            .orEmpty()
        val extFromName = baseName
            .substringAfterLast('.', "")
            .takeIf { it.isNotEmpty() && it != baseName }
            ?.lowercase()
        return extFromName !in KNOWN_IMAGE_EXTENSIONS
    }

    /**
     * 将本地 `file:` URI 解析为 [filesDir] 下已知单层目录（`upload/`、`avatars/`、`backgrounds/`）中的相对路径。
     *
     * 对 `http(s)://`、`content://`、`data:`、远端 authority、目录外路径、多级子路径或不存在的跨包旧路径返回 `null`。
     */
    fun resolveLocalAssetRelativePath(filesDir: File, uriString: String): String? {
        val file = parseLocalFile(uriString) ?: return null
        val directRelative = FileUtils.getRelativePathInFilesDir(filesDir, file)
        if (directRelative != null) {
            return directRelative.takeIf(::isTopLevelAssetRelativePath)
        }
        // 兼容跨设备/跨包名恢复备份时 settings.json 里保留的旧前缀：仅当目标文件在当前 filesDir 中真实存在时识别
        val fallbackRelative = extractKnownAssetRelativePath(file.path) ?: return null
        val candidate = resolveSafeAssetFile(filesDir, fallbackRelative) ?: return null
        return fallbackRelative.takeIf { Files.isRegularFile(candidate.toPath(), LinkOption.NOFOLLOW_LINKS) }
    }

    /**
     * 收集 [settings] 中所有正在被引用的本地持久化资源相对路径（涵盖用户头像、全部助手头像与背景图）。
     */
    fun collectReferencedRelativePaths(filesDir: File, settings: Settings): Set<String> = buildSet {
        (settings.displaySetting.userAvatar as? Avatar.Image)?.let { avatar ->
            resolveLocalAssetRelativePath(filesDir, avatar.url)?.let(::add)
        }
        settings.assistants.forEach { assistant ->
            (assistant.avatar as? Avatar.Image)?.let { avatar ->
                resolveLocalAssetRelativePath(filesDir, avatar.url)?.let(::add)
            }
            assistant.background?.let { bg ->
                resolveLocalAssetRelativePath(filesDir, bg)?.let(::add)
            }
        }
    }

    /**
     * 收集仍位于 `upload/` 且正在被 [settings] 引用的相对路径（用于清理与统计兜底保护）。
     */
    fun collectReferencedUploadPaths(filesDir: File, settings: Settings): Set<String> =
        collectReferencedRelativePaths(filesDir, settings)
            .filterTo(mutableSetOf()) { it.startsWith("${FileFolders.UPLOAD}/") }

    /**
     * 判断 [uriString] 对应的本地文件是否仍被 [settings] 中的任意头像或背景引用。
     */
    fun isReferencedInSettings(filesDir: File, uriString: String, settings: Settings): Boolean {
        val relativePath = resolveLocalAssetRelativePath(filesDir, uriString) ?: return false
        return relativePath in collectReferencedRelativePaths(filesDir, settings)
    }

    /**
     * 阶段一（非破坏性）：扫描 [settings] 中仍在 `upload/`（或旧包名前缀）的本地头像与背景，
     * 通过临时文件原子落盘复制到对应目标目录（`avatars/` 或 `backgrounds/`），不删除任何原文件。
     */
    fun prepareMigration(filesDir: File, settings: Settings): MigrationPlan {
        val seenKeys = hashSetOf<Pair<String, String>>()
        val candidates = mutableListOf<MigrationCandidate>()

        fun collect(uriString: String?, targetFolder: String) {
            if (uriString.isNullOrBlank()) return
            val key = uriString to targetFolder
            if (key in seenKeys) return
            val relativePath = resolveLocalAssetRelativePath(filesDir, uriString) ?: return
            val sourceFile = resolveSafeAssetFile(filesDir, relativePath) ?: return
            if (!Files.isRegularFile(sourceFile.toPath(), LinkOption.NOFOLLOW_LINKS)) return

            val currentFolder = relativePath.substringBefore('/')
            val expectedUri = toFileUriString(sourceFile)
            // 位于旧 upload/ 目录，或跨设备恢复后文件已在目标目录但 URI 前缀仍指向旧包名/旧用户目录
            if (currentFolder == FileFolders.UPLOAD || (currentFolder == targetFolder && uriString != expectedUri)) {
                seenKeys.add(key)
                candidates.add(
                    MigrationCandidate(
                        uriString = uriString,
                        relativePath = relativePath,
                        sourceFile = sourceFile,
                        targetFolder = targetFolder,
                    )
                )
            }
        }

        collect((settings.displaySetting.userAvatar as? Avatar.Image)?.url, FileFolders.AVATARS)
        settings.assistants.forEach { assistant ->
            collect((assistant.avatar as? Avatar.Image)?.url, FileFolders.AVATARS)
            collect(assistant.background, FileFolders.BACKGROUNDS)
        }

        if (candidates.isEmpty()) {
            return MigrationPlan(emptyMap(), emptySet())
        }

        val replacements = linkedMapOf<Pair<String, String>, String>()
        val migratedUploadPaths = linkedSetOf<String>()

        candidates.forEach { candidate ->
            val currentFolder = candidate.relativePath.substringBefore('/')
            val fileName = candidate.relativePath.substringAfter('/')
            val key = candidate.uriString to candidate.targetFolder

            if (currentFolder == candidate.targetFolder) {
                // 文件已经在正确目录中，仅需修正跨设备/跨包名恢复造成的旧 URI 前缀
                replacements[key] = toFileUriString(candidate.sourceFile)
                return@forEach
            }

            val targetDir = File(filesDir, candidate.targetFolder)
            if (Files.isSymbolicLink(targetDir.toPath())) {
                return@forEach
            }
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                return@forEach
            }
            val targetFile = resolveSafeAssetFile(filesDir, "${candidate.targetFolder}/$fileName") ?: return@forEach
            if (!Files.isRegularFile(targetFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (!copyFileAtomically(candidate.sourceFile, targetFile)) {
                    return@forEach
                }
            }
            replacements[key] = toFileUriString(targetFile)
            if (currentFolder == FileFolders.UPLOAD) {
                migratedUploadPaths.add(candidate.relativePath)
            }
        }

        return MigrationPlan(
            uriReplacements = replacements,
            migratedUploadPaths = migratedUploadPaths,
        )
    }

    /**
     * 阶段二：仅重写在最新 [settings] 中依然匹配迁移映射的字段，不覆盖并发产生的新头像/新背景。
     */
    fun applyMigration(settings: Settings, plan: MigrationPlan): Settings {
        if (plan.isEmpty) return settings

        var changed = false

        fun rewrite(uriString: String, targetFolder: String): String {
            val rewritten = plan.uriReplacements[uriString to targetFolder] ?: return uriString
            if (rewritten != uriString) {
                changed = true
            }
            return rewritten
        }

        fun rewriteAvatar(avatar: Avatar): Avatar {
            if (avatar !is Avatar.Image) return avatar
            val rewritten = rewrite(avatar.url, FileFolders.AVATARS)
            return if (rewritten != avatar.url) avatar.copy(url = rewritten) else avatar
        }

        val newUserAvatar = rewriteAvatar(settings.displaySetting.userAvatar)
        val newAssistants = settings.assistants.map { assistant ->
            val updatedAvatar = rewriteAvatar(assistant.avatar)
            val updatedBg = assistant.background?.let { rewrite(it, FileFolders.BACKGROUNDS) }
            if (updatedAvatar !== assistant.avatar || updatedBg != assistant.background) {
                assistant.copy(avatar = updatedAvatar, background = updatedBg)
            } else {
                assistant
            }
        }

        if (!changed) return settings
        return settings.copy(
            displaySetting = settings.displaySetting.copy(userAvatar = newUserAvatar),
            assistants = newAssistants,
        )
    }

    /**
     * 阶段三：删除已成功迁移且在最新 [updatedSettings] 中不再被引用的旧 `upload/` 文件，
     * 返回实际从磁盘删除（或已不存在）的相对路径集合，供调用方同步清理 `managed_files` 表。
     */
    fun cleanupMigratedUploadFiles(
        filesDir: File,
        plan: MigrationPlan,
        updatedSettings: Settings,
    ): Set<String> {
        if (plan.migratedUploadPaths.isEmpty()) return emptySet()
        val stillReferenced = collectReferencedRelativePaths(filesDir, updatedSettings)
        val removedPaths = linkedSetOf<String>()
        plan.migratedUploadPaths.forEach { relativePath ->
            if (relativePath in stillReferenced) return@forEach
            val file = resolveSafeAssetFile(filesDir, relativePath) ?: return@forEach
            if (deleteNonDirectoryNoFollow(file)) {
                removedPaths.add(relativePath)
            }
        }
        return removedPaths
    }

    /**
     * 批量校验并删除在最新 [settings] 中已不再被引用的本地持久化资源，仅扫描一次引用集合。
     * 返回成功删除（或已不存在）的相对路径集合。
     */
    fun deleteUnreferenced(
        filesDir: File,
        uriStrings: Iterable<String>,
        settings: Settings,
    ): Set<String> {
        val uniqueUris = uriStrings.distinct()
        if (uniqueUris.isEmpty()) return emptySet()
        val referenced = collectReferencedRelativePaths(filesDir, settings)
        val deletedPaths = linkedSetOf<String>()
        uniqueUris.forEach { uriString ->
            val relativePath = resolveLocalAssetRelativePath(filesDir, uriString) ?: return@forEach
            if (relativePath in referenced) return@forEach
            val file = resolveSafeAssetFile(filesDir, relativePath) ?: return@forEach
            if (deleteNonDirectoryNoFollow(file)) {
                deletedPaths.add(relativePath)
            }
        }
        return deletedPaths
    }

    /**
     * 单条便捷重载：若 [uriString] 对应的本地文件不再被 [settings] 中任何项引用，则安全删除磁盘文件并返回其相对路径。
     */
    fun deleteIfUnreferenced(
        filesDir: File,
        uriString: String,
        settings: Settings,
    ): String? = deleteUnreferenced(filesDir, listOf(uriString), settings).firstOrNull()

    /**
     * Mark-and-Sweep 孤儿文件回收：清扫 `avatars/` 与 `backgrounds/` 中未被 [settings] 引用
     * 且修改时间早于 [nowMillis] - [gracePeriodMillis] 的残留文件（含残留临时文件）。
     */
    fun pruneOrphanAssets(
        filesDir: File,
        settings: Settings,
        nowMillis: Long = System.currentTimeMillis(),
        gracePeriodMillis: Long = DEFAULT_ORPHAN_GRACE_PERIOD_MS,
    ): PruneResult {
        val referenced = collectReferencedRelativePaths(filesDir, settings)
        val cutoff = nowMillis - gracePeriodMillis
        var deletedCount = 0
        var failedCount = 0

        PERSISTENT_FOLDERS.forEach { folder ->
            val dir = File(filesDir, folder)
            if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return@forEach
            dir.listFiles().orEmpty().forEach { entry ->
                val path = entry.toPath()
                val isRegular = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                val isSymlink = Files.isSymbolicLink(path)
                if (!isRegular && !isSymlink) return@forEach

                val relativePath = "$folder/${entry.name}"
                if (isRegular && !entry.name.endsWith(TEMP_SUFFIX) && relativePath in referenced) {
                    return@forEach
                }
                if (isRegular && entry.lastModified() > cutoff) {
                    return@forEach
                }

                try {
                    if (Files.deleteIfExists(path)) {
                        deletedCount += 1
                    }
                } catch (_: Exception) {
                    failedCount += 1
                }
            }
        }

        return PruneResult(deletedCount = deletedCount, failedCount = failedCount)
    }

    /**
     * 与 [FilesManager] 共用的持久化资源协同逻辑（无 Android 依赖，便于纯 JVM 端到端单测）。
     */
    internal class Coordinator(
        private val filesDir: File,
        private val repository: FilesRepository,
        private val documentReader: DocumentReader,
        private val settingsStore: SettingsStore?,
        private val mutex: Mutex = Mutex(),
    ) {
        suspend fun migrateLegacyAssets(store: SettingsStore? = settingsStore): Boolean {
            val targetStore = store ?: return false
            return mutex.withLock {
                val initial = targetStore.awaitLoaded()
                val plan = prepareMigration(filesDir, initial)
                if (plan.isEmpty) return@withLock false

                var updatedSettings = initial
                targetStore.update { latest ->
                    applyMigration(latest, plan).also { updatedSettings = it }
                }
                val latestAfterUpdate = targetStore.settingsFlow.value.takeIf { !it.init } ?: updatedSettings
                val removedUploadPaths = cleanupMigratedUploadFiles(
                    filesDir = filesDir,
                    plan = plan,
                    updatedSettings = latestAfterUpdate,
                )
                removedUploadPaths.forEach { relativePath ->
                    documentReader.forget(listOf(File(filesDir, relativePath)))
                    deleteManagedPathQuietly(relativePath)
                }
                true
            }
        }

        suspend fun pruneOrphanAssets(
            store: SettingsStore? = settingsStore,
            nowMillis: Long = System.currentTimeMillis(),
            gracePeriodMillis: Long = DEFAULT_ORPHAN_GRACE_PERIOD_MS,
        ): PruneResult {
            val targetStore = store ?: return PruneResult(0, 0)
            return mutex.withLock {
                val settings = targetStore.awaitLoaded()
                pruneOrphanAssets(
                    filesDir = filesDir,
                    settings = settings,
                    nowMillis = nowMillis,
                    gracePeriodMillis = gracePeriodMillis,
                )
            }
        }

        suspend fun deleteAssetsIfUnreferenced(
            urls: List<String>,
            fallbackSettings: Settings? = null,
        ): Set<String> {
            if (urls.isEmpty()) return emptySet()
            return mutex.withLock {
                val currentSettings = settingsStore?.awaitLoaded() ?: fallbackSettings ?: return@withLock emptySet()
                val deletedPaths = deleteUnreferenced(filesDir, urls, currentSettings)
                deletedPaths.forEach { relativePath ->
                    if (relativePath.startsWith("${FileFolders.UPLOAD}/")) {
                        documentReader.forget(listOf(File(filesDir, relativePath)))
                        deleteManagedPathQuietly(relativePath)
                    }
                }
                deletedPaths
            }
        }

        suspend fun protectedUploadPathsForCleanup(
            folder: String,
            onMigrationError: (Throwable) -> Unit = {},
        ): Set<String> {
            if (folder != FileFolders.UPLOAD) return emptySet()
            val store = settingsStore ?: return emptySet()
            try {
                migrateLegacyAssets(store)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                onMigrationError(t)
            }
            val settings = store.awaitLoaded()
            return collectReferencedUploadPaths(filesDir, settings)
        }

        fun loadedProtectedUploadPaths(): Set<String> {
            val settings = settingsStore?.settingsFlow?.value?.takeIf { !it.init } ?: return emptySet()
            return collectReferencedUploadPaths(filesDir, settings)
        }

        suspend fun deleteManagedEntity(
            id: Long,
            deleteFromDisk: Boolean = true,
            onMigrationError: (Throwable) -> Unit = {},
        ): Boolean {
            val initial = repository.getById(id) ?: return false
            val protectedPaths = protectedUploadPathsForCleanup(initial.folder, onMigrationError)
            // 若清理前迁移刚刚将该文件移走，重新查询避免误删
            val entity = repository.getById(id) ?: return false
            if (entity.relativePath in protectedPaths) {
                return false
            }
            if (deleteFromDisk) {
                val file = File(filesDir, entity.relativePath)
                try {
                    file.delete()
                } catch (_: Exception) {
                }
                documentReader.forget(listOf(file))
            }
            return repository.deleteById(id) > 0
        }

        private suspend fun deleteManagedPathQuietly(relativePath: String) {
            try {
                repository.deleteByPath(relativePath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        suspend fun deleteAllInFolder(
            folder: String = FileFolders.UPLOAD,
            onMigrationError: (Throwable) -> Unit = {},
        ): Boolean {
            val protectedPaths = protectedUploadPathsForCleanup(folder, onMigrationError)
            val dir = File(filesDir, folder)
            val entries = dir.listFiles()
            if (dir.exists() && entries == null) {
                return false
            }

            var allDeletedFromDisk = true
            val deletedEntries = mutableListOf<File>()
            entries.orEmpty().forEach { entry ->
                val relativePath = "$folder/${entry.name}"
                if (relativePath in protectedPaths) {
                    return@forEach
                }
                if (runCatching { entry.deleteRecursivelyNoFollow() }.getOrDefault(false)) {
                    deletedEntries.add(entry)
                } else {
                    allDeletedFromDisk = false
                }
            }
            documentReader.forget(deletedEntries)

            if (allDeletedFromDisk && protectedPaths.isEmpty()) {
                repository.deleteByFolder(folder)
                return true
            }

            repository.listByFolder(folder).first().forEach { entity ->
                if (entity.relativePath !in protectedPaths && !File(filesDir, entity.relativePath).exists()) {
                    repository.deleteById(entity.id)
                }
            }
            return allDeletedFromDisk
        }

        suspend fun deleteOlderThanInFolder(
            folder: String = FileFolders.UPLOAD,
            cutoffMillis: Long,
            onMigrationError: (Throwable) -> Unit = {},
        ): Boolean {
            val protectedPaths = protectedUploadPathsForCleanup(folder, onMigrationError)
            var allDeleted = true
            val expired = repository.listByFolder(folder).first().filter {
                it.createdAt < cutoffMillis && it.relativePath !in protectedPaths
            }
            expired.forEach { entity ->
                val file = File(filesDir, entity.relativePath)
                val deletedFromDisk = !file.exists() || runCatching {
                    file.deleteRecursivelyNoFollow()
                }.getOrDefault(false)

                if (deletedFromDisk) {
                    if (repository.deleteById(entity.id) == 0) {
                        allDeleted = false
                    }
                } else {
                    allDeleted = false
                }
            }
            documentReader.forget(expired.map { File(filesDir, it.relativePath) })
            return allDeleted
        }
    }

    internal fun resolveSafeAssetFile(filesDir: File, relativePath: String): File? {
        if (!isTopLevelAssetRelativePath(relativePath)) return null
        val canonicalRoot = runCatching { filesDir.canonicalFile }.getOrNull() ?: return null
        val target = File(canonicalRoot, relativePath)
        val targetParentCanonical = runCatching { target.parentFile?.canonicalFile }.getOrNull() ?: return null
        val expectedParent = File(canonicalRoot, relativePath.substringBefore('/'))
        if (targetParentCanonical.path != expectedParent.path) return null
        return target
    }

    private fun deleteNonDirectoryNoFollow(file: File): Boolean {
        val path = file.toPath()
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            Files.deleteIfExists(path)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun extensionFromImageMime(mimeType: String?): String? {
        val normalized = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return null
        return IMAGE_MIME_TO_EXTENSION[normalized]
    }

    private fun isTopLevelAssetRelativePath(relativePath: String): Boolean {
        val slashIndex = relativePath.indexOf('/')
        if (slashIndex <= 0) return false
        val folder = relativePath.substring(0, slashIndex)
        val fileName = relativePath.substring(slashIndex + 1)
        if (folder !in KNOWN_ASSET_FOLDERS) return false
        if (fileName.isBlank() || '/' in fileName || '\\' in fileName || fileName == "." || fileName == "..") {
            return false
        }
        return true
    }

    private fun parseLocalFile(uriString: String): File? {
        if (!uriString.startsWith("file:", ignoreCase = true)) return null
        return runCatching {
            val uri = URI(uriString)
            val validAuthority = uri.authority.isNullOrEmpty() || uri.authority.equals("localhost", ignoreCase = true)
            if (uri.scheme.equals("file", ignoreCase = true) && validAuthority && !uri.path.isNullOrBlank()) {
                File(uri.path)
            } else {
                null
            }
        }.getOrElse {
            // 兜底处理未做 percent-encoding 的本地路径（先匹配完整路径避免截断含 #/? 的文件名，再尝试剥离 query/fragment）
            val rawPath = uriString.replaceFirst(FILE_SCHEME_PREFIX_REGEX, "")
            if (!rawPath.startsWith("/")) return null
            val direct = File(rawPath)
            if (Files.exists(direct.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                direct
            } else {
                rawPath.substringBefore('?').substringBefore('#')
                    .takeIf { it.startsWith("/") }
                    ?.let(::File)
            }
        }
    }

    private fun extractKnownAssetRelativePath(path: String): String? {
        val normalized = path.replace('\\', '/')
        val marker = "/files/"
        val idx = normalized.lastIndexOf(marker)
        if (idx < 0) return null
        val candidate = normalized.substring(idx + marker.length)
        return candidate.takeIf(::isTopLevelAssetRelativePath)
    }

    private fun copyFileAtomically(source: File, target: File): Boolean {
        val tempFile = File(target.parentFile, "${target.name}$TEMP_SUFFIX")
        return try {
            Files.deleteIfExists(tempFile.toPath())
            source.inputStream().use { input ->
                tempFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            moveAtomically(tempFile, target)
            true
        } catch (_: Exception) {
            try {
                Files.deleteIfExists(tempFile.toPath())
            } catch (_: Exception) {
            }
            false
        }
    }
}
